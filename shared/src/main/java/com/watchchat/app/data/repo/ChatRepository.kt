// 共享模块：手机端与手表端共用
package com.watchchat.app.data.repo

import com.watchchat.app.data.remote.ApiErrorResponse
import com.watchchat.app.data.remote.ChatCompletionChunk
import com.watchchat.app.data.remote.ChatMessage
import com.watchchat.app.data.remote.ChatRequest
import com.watchchat.app.data.remote.OpenAiApi
import com.watchchat.app.data.remote.OpenAiService
import com.watchchat.app.data.settings.BUILT_IN_BASE_URLS
import com.watchchat.app.data.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import retrofit2.Response
import java.io.IOException

/**
 * 流式增量：区分思维链与正文。
 * 思维链只用于界面即时展示，**不落库**，也不会进入下一轮上下文。
 */
data class ChatDelta(
    val text: String,
    val reasoning: Boolean = false
)

/**
 * 对话业务核心：
 * 1. 把用户消息写入本地数据库（记忆）
 * 2. 取最近若干条消息（并受字符预算约束）作为上下文发给模型
 * 3. 流式接收回复并逐字下发（网络读取在 IO 线程，避免阻塞主线程导致"整段生成完才显示"）
 * 4. 回复由 ViewModel 落库，且只落正文，思维链不写入历史
 */
class ChatRepository(
    private val conversationRepository: ConversationRepository,
    private val settingsRepository: SettingsRepository
) {

    /**
     * 发送一轮对话。
     * @param model 会话级模型：由调用方显式传入，不再读取全局设置，
     *              避免"打开旧对话却用另一个模型发送"的问题。
     */
    fun streamAssistantReply(conversationId: Long, model: String, userText: String): Flow<ChatDelta> = flow {
        conversationRepository.addMessage(conversationId, ROLE_USER, userText)
        conversationRepository.touch(conversationId)

        val settings = settingsRepository.currentSettings()
        val messages = buildList {
            if (settings.systemPrompt.isNotBlank()) {
                add(ChatMessage(ROLE_SYSTEM, settings.systemPrompt))
            }
            addAll(buildContext(conversationId))
        }
        val request = ChatRequest(
            model = model,
            messages = messages,
            stream = settings.streamEnabled
        )

        // 多服务商：按所选模型解析服务地址与 Key（每模型配置 → 内置地址 → 全局默认）
        val provider = settings.providers[model]
        val baseUrl = provider?.baseUrl?.takeIf { it.isNotBlank() }
            ?: BUILT_IN_BASE_URLS[model]
            ?: settings.baseUrl
            ?: throw IOException("未配置服务地址，请到设置中填写 Base URL")
        val apiKey = provider?.apiKey?.takeIf { it.isNotBlank() }
            ?: settingsRepository.currentApiKey().orEmpty()

        val api = OpenAiService.create(baseUrl)
        val auth = "Bearer $apiKey"

        if (settings.streamEnabled) {
            // 只有"一个 chunk 都没收到"（网络/解析完全失败）才回退非流式，
            // 避免服务端已处理过请求时重复计费。
            var received = 0
            streamFromApi(api, auth, request) { delta ->
                received++
                emit(delta)
            }
            if (received == 0) {
                val text = requestFromApi(api, auth, request.copy(stream = false))
                if (text.isNotBlank()) emit(ChatDelta(text))
            }
        } else {
            val text = requestFromApi(api, auth, request)
            emit(ChatDelta(text))
        }
    }.flowOn(Dispatchers.IO)

    /** 上下文：最近 [CONTEXT_MESSAGE_LIMIT] 条，且总字符数不超过 [CONTEXT_CHAR_BUDGET]（从最新往回累加）。 */
    private suspend fun buildContext(conversationId: Long): List<ChatMessage> {
        val history = conversationRepository.recentMessages(conversationId, CONTEXT_MESSAGE_LIMIT)
        val kept = ArrayList<ChatMessage>(history.size)
        var budget = CONTEXT_CHAR_BUDGET
        for (i in history.indices.reversed()) {
            val (role, content) = history[i]
            if (kept.isNotEmpty() && content.length > budget) break
            budget -= content.length
            kept.add(ChatMessage(role, content))
        }
        kept.reverse()
        return kept
    }

    private suspend fun streamFromApi(
        api: OpenAiApi,
        auth: String,
        request: ChatRequest,
        onChunk: suspend (ChatDelta) -> Unit
    ) {
        val response = api.streamChat(auth, ACCEPT_STREAM, request)
        if (!response.isSuccessful) throw httpException(response)
        val body = response.body() ?: throw IOException("响应为空")
        val source = body.source()
        var contentStarted = false
        var sawReasoning = false
        try {
            while (!source.exhausted()) {
                val line = source.readUtf8Line() ?: break
                val data = line.trim().removePrefix("data:").trim()
                if (data.isEmpty()) continue
                if (data == "[DONE]") break
                val chunk = try {
                    OpenAiService.json.decodeFromString(ChatCompletionChunk.serializer(), data)
                } catch (e: Exception) {
                    continue
                }
                // 处理流式过程中的错误事件（HTTP 200 但 body 内含 error）
                chunk.error?.let { throw IOException("服务返回错误：${it.message ?: it.type}") }

                val delta = chunk.choices.firstOrNull()?.delta ?: continue
                // deepseek-reasoner 先输出 reasoning_content（思维链），再输出 content（正文）
                if (!delta.reasoningContent.isNullOrEmpty()) {
                    sawReasoning = true
                    onChunk(ChatDelta(delta.reasoningContent, reasoning = true))
                }
                if (!delta.content.isNullOrEmpty()) {
                    // 从思维链切换到正文时插入分隔符（仅用于展示，不进入落库内容）
                    if (!contentStarted) {
                        if (sawReasoning) onChunk(ChatDelta("\n\n"))
                        contentStarted = true
                    }
                    onChunk(ChatDelta(delta.content))
                }
            }
        } finally {
            body.close()
        }
    }

    private suspend fun requestFromApi(
        api: OpenAiApi,
        auth: String,
        request: ChatRequest
    ): String {
        val response = api.chat(auth, ACCEPT_JSON, request)
        if (!response.isSuccessful) throw httpException(response)
        val body = response.body()
        body?.error?.let { throw IOException("服务返回错误：${it.message ?: it.type}") }
        return body?.choices?.firstOrNull()?.message?.content.orEmpty()
    }

    private suspend fun httpException(response: Response<*>): IOException {
        val raw = response.errorBody()?.string().orEmpty()
        val message = try {
            OpenAiService.json.decodeFromString(ApiErrorResponse.serializer(), raw).error?.message
        } catch (e: Exception) {
            null
        } ?: raw.take(300)
        return IOException("HTTP ${response.code()}：$message")
    }

    companion object {
        const val ROLE_USER = "user"
        const val ROLE_ASSISTANT = "assistant"
        const val ROLE_SYSTEM = "system"
        const val CONTEXT_MESSAGE_LIMIT = 20

        /** 上下文总字符预算，避免长文粘贴直接把请求撑爆。 */
        const val CONTEXT_CHAR_BUDGET = 12_000

        /** 流式请求头：要求服务端按 SSE 逐块返回。 */
        const val ACCEPT_STREAM = "text/event-stream"

        /** 非流式请求头。 */
        const val ACCEPT_JSON = "application/json"
    }
}

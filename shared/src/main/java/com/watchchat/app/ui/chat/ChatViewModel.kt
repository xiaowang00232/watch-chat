// 共享模块：手机端与手表端共用
package com.watchchat.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.watchchat.app.data.local.MessageEntity
import com.watchchat.app.data.repo.ChatRepository
import com.watchchat.app.data.repo.ConversationRepository
import com.watchchat.app.data.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class UiMessage(
    val id: Long,
    val role: String,
    val content: String,
    val createdAt: Long
)

data class ChatUiState(
    val conversationId: Long? = null,
    val title: String = "新对话",
    val messages: List<UiMessage> = emptyList(),
    val streamingText: String? = null,
    /** 流结束后落库的那条 AI 消息 id，UI 在打字动画期间用它隐藏重复消息。 */
    val streamingMessageId: Long? = null,
    val isStreaming: Boolean = false,
    val input: String = "",
    val error: String? = null,
    val models: List<String> = emptyList(),
    val selectedModel: String = ""
)

class ChatViewModel(
    private val settingsRepository: SettingsRepository,
    private val chatRepository: ChatRepository,
    private val conversationRepository: ConversationRepository,
    initialConversationId: Long?,
    /** 为 true 且设置开启时，新建聊天页自动续接最近一次对话。 */
    private val resumeLast: Boolean = true
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChatUiState(conversationId = initialConversationId))
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private var messagesJob: Job? = null
    private var conversationJob: Job? = null

    init {
        viewModelScope.launch {
            settingsRepository.settingsFlow.collect { settings ->
                _uiState.update { state ->
                    // 已有会话时，模型以会话为准；全局默认只用于新建会话
                    state.copy(
                        models = settings.models,
                        selectedModel = if (state.conversationId == null) {
                            settings.selectedModel
                        } else {
                            state.selectedModel
                        }
                    )
                }
            }
        }

        if (initialConversationId != null) {
            attachConversation(initialConversationId)
        } else if (resumeLast) {
            // 打开 App 时续接最近一次对话；设置关闭或没有历史则保持新建对话
            viewModelScope.launch {
                val settings = settingsRepository.currentSettings()
                if (!settings.resumeLastConversation) return@launch
                val last = conversationRepository.mostRecentConversation()
                if (last != null) {
                    _uiState.update {
                        it.copy(conversationId = last.id, title = last.title, selectedModel = last.model)
                    }
                    attachConversation(last.id)
                }
            }
        }
    }

    fun onInputChange(text: String) {
        _uiState.update { it.copy(input = text) }
    }

    fun onSend() {
        val text = _uiState.value.input.trim()
        if (text.isNotEmpty()) sendText(text)
    }

    fun sendText(text: String) {
        val state = _uiState.value
        if (text.isBlank() || state.isStreaming) return
        val model = state.selectedModel.ifBlank { state.models.firstOrNull().orEmpty() }

        viewModelScope.launch {
            _uiState.update { it.copy(input = "", error = null) }
            var conversationId: Long? = null
            try {
                conversationId = ensureConversation(text, model)
                val cid = conversationId

                _uiState.update {
                    it.copy(isStreaming = true, streamingText = "", streamingMessageId = null)
                }

                // display 用于打字机展示（含思维链），content 只累计正文并落库
                val display = StringBuilder()
                val content = StringBuilder()
                chatRepository.streamAssistantReply(cid, model, text).collect { delta ->
                    display.append(delta.text)
                    if (!delta.reasoning) content.append(delta.text)
                    _uiState.update { it.copy(streamingText = display.toString()) }
                }

                finishStreaming(cid, content.toString(), display.toString())
            } catch (e: CancellationException) {
                // 页面销毁/主动取消：不要当成"回复失败"处理，也不要吞掉取消语义
                throw e
            } catch (e: Exception) {
                // 已生成的内容不能丢：先落库再报错，用户可以看到并复制
                val partial = _uiState.value.streamingText.orEmpty().trim()
                if (conversationId != null && partial.isNotBlank()) {
                    val savedId = conversationRepository.addMessage(
                        conversationId, ChatRepository.ROLE_ASSISTANT, partial
                    )
                    conversationRepository.touch(conversationId)
                    _uiState.update {
                        it.copy(
                            isStreaming = false,
                            streamingMessageId = savedId,
                            error = "回复中断：${friendlyMessage(e)}"
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            isStreaming = false,
                            streamingText = null,
                            streamingMessageId = null,
                            error = friendlyMessage(e)
                        )
                    }
                }
            }
        }
    }

    /** 返回当前会话 id；没有会话时新建（标题去掉换行）并开始观察消息。 */
    private suspend fun ensureConversation(text: String, model: String): Long {
        _uiState.value.conversationId?.let { return it }
        val title = text.replace('\n', ' ').trim().take(24)
        val id = conversationRepository.createConversation(title = title, model = model)
        _uiState.update { it.copy(conversationId = id, title = title) }
        observeMessages(id)
        return id
    }

    /** 流正常结束：只把正文落库；正文为空则提示，不落占位符。 */
    private suspend fun finishStreaming(conversationId: Long, content: String, display: String) {
        val finalText = content.ifBlank { display }.trim()
        if (finalText.isBlank()) {
            _uiState.update {
                it.copy(
                    isStreaming = false,
                    streamingText = null,
                    streamingMessageId = null,
                    error = "模型没有返回内容，请重试"
                )
            }
            return
        }
        val savedId = conversationRepository.addMessage(
            conversationId, ChatRepository.ROLE_ASSISTANT, finalText
        )
        conversationRepository.touch(conversationId)
        _uiState.update { it.copy(isStreaming = false, streamingMessageId = savedId) }
    }

    /** UI 打字动画播完时调用，切走流式气泡、显示正式消息。 */
    fun onStreamingFinished() {
        _uiState.update { it.copy(streamingText = null, streamingMessageId = null) }
    }

    /**
     * 切换模型：会话内切换只改该会话，不影响全局默认；
     * 没有会话时（新对话页）才写全局默认，供下一个新会话继承。
     */
    fun onModelSelect(model: String) {
        viewModelScope.launch {
            val conversationId = _uiState.value.conversationId
            if (conversationId == null) {
                settingsRepository.setSelectedModel(model)
            } else {
                conversationRepository.updateModel(conversationId, model)
            }
            _uiState.update { it.copy(selectedModel = model) }
        }
    }

    fun onErrorShown() {
        _uiState.update { it.copy(error = null) }
    }

    private fun attachConversation(conversationId: Long) {
        conversationJob?.cancel()
        conversationJob = viewModelScope.launch {
            conversationRepository.observeConversation(conversationId).collect { conversation ->
                if (conversation != null) {
                    _uiState.update {
                        it.copy(title = conversation.title, selectedModel = conversation.model)
                    }
                }
            }
        }
        observeMessages(conversationId)
    }

    private fun observeMessages(conversationId: Long) {
        messagesJob?.cancel()
        messagesJob = viewModelScope.launch {
            conversationRepository.observeMessages(conversationId).collect { list ->
                _uiState.update { it.copy(messages = list.map { message -> message.toUiMessage() }) }
            }
        }
    }

    private fun friendlyMessage(e: Exception): String {
        val message = e.message?.lowercase() ?: "未知错误"
        return when {
            message.contains("401") -> "API Key 无效或已过期，请到设置中检查"
            message.contains("403") -> "没有权限访问该模型，请检查 Key 的模型权限"
            message.contains("404") -> "接口地址错误，请检查 Base URL（例如 https://api.openai.com/v1）"
            message.contains("429") -> "请求过于频繁或额度不足"
            message.contains("timeout") -> "请求超时，请检查网络"
            message.contains("cleartext") -> "明文 HTTP 被系统拦截，请改用 HTTPS 地址"
            message.contains("failed to connect") || message.contains("unable to resolve host") ->
                "网络连接失败，请检查网络"
            message.contains("400") -> "请求参数有误：${e.message}"
            else -> "请求失败：${e.message?.take(200)}"
        }
    }

    private fun MessageEntity.toUiMessage() = UiMessage(id, role, content, createdAt)
}

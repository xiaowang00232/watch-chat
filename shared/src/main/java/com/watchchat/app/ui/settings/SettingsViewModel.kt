// 共享模块：手机端与手表端共用
package com.watchchat.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.watchchat.app.data.export.ChatExporter
import com.watchchat.app.data.export.ExportData
import com.watchchat.app.data.remote.ChatMessage
import com.watchchat.app.data.remote.ChatRequest
import com.watchchat.app.data.remote.OpenAiService
import com.watchchat.app.data.repo.ConversationRepository
import com.watchchat.app.data.settings.AppSettings
import com.watchchat.app.data.settings.BUILT_IN_BASE_URLS
import com.watchchat.app.data.settings.ProviderConfig
import com.watchchat.app.data.settings.SettingsRepository
import com.watchchat.app.data.sync.BleSppSyncStrategy
import com.watchchat.app.data.sync.NetworkSyncStrategy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsViewModel(
    private val settingsRepository: SettingsRepository,
    private val conversationRepository: ConversationRepository
) : ViewModel() {

    suspend fun loadSettings(): AppSettings = settingsRepository.currentSettings()

    suspend fun loadApiKey(): String? = settingsRepository.currentApiKey()

    fun save(
        apiKey: String,
        baseUrl: String,
        selectedModel: String,
        models: List<String>,
        systemPrompt: String,
        streamEnabled: Boolean,
        resumeLastConversation: Boolean,
        providers: Map<String, ProviderConfig>,
        onDone: (String) -> Unit
    ) {
        viewModelScope.launch {
            settingsRepository.saveApiKey(apiKey)
            settingsRepository.saveAll(
                baseUrl, selectedModel, models, systemPrompt, streamEnabled,
                resumeLastConversation, providers
            )
            onDone("设置已保存")
        }
    }

    /** 生成备份 JSON：includeSettings=true 时附带设置（Key 为加密值）。 */
    suspend fun exportJson(includeSettings: Boolean): String = withContext(Dispatchers.IO) {
        val conversations = conversationRepository.exportConversations()
        val settings = if (includeSettings) settingsRepository.exportSettings() else null
        ChatExporter.encode(
            ExportData(conversations = conversations, settings = settings)
        )
    }

    /** 解析并导入备份 JSON（对话 + 可选设置），返回结果提示。 */
    suspend fun importJson(json: String): String = withContext(Dispatchers.IO) {
        val data = try {
            ChatExporter.decode(json)
        } catch (e: Exception) {
            return@withContext "导入失败：文件格式错误或版本不支持"
        }
        val count = conversationRepository.importConversations(data.conversations)
        val skipped = data.settings?.let { settingsRepository.importSettings(it) } ?: 0
        val base = if (data.settings != null) {
            "已导入 $count 个对话及设置"
        } else {
            "已导入 $count 个对话"
        }
        if (skipped > 0) {
            "$base；$skipped 个 Key 无法在本机解密，已保留原配置，请重新填写"
        } else {
            base
        }
    }

    /**
     * 测试连接：与发消息使用同一套解析顺序（每模型配置 → 内置地址 → 全局默认），
     * 且**不写入任何设置**（旧实现会把测试用的 Key 存成全局 Key）。
     */
    fun testConnection(
        apiKey: String,
        baseUrl: String,
        selectedModel: String,
        onDone: (String) -> Unit
    ) {
        viewModelScope.launch {
            onDone("正在测试…")
            try {
                val settings = settingsRepository.currentSettings()
                val provider = settings.providers[selectedModel]
                val resolvedBaseUrl = provider?.baseUrl?.takeIf { it.isNotBlank() }
                    ?: BUILT_IN_BASE_URLS[selectedModel]
                    ?: baseUrl.trim().trimEnd('/')
                val resolvedKey = apiKey.trim().takeIf { it.isNotBlank() }
                    ?: provider?.apiKey?.takeIf { it.isNotBlank() }
                    ?: settingsRepository.currentApiKey().orEmpty()
                if (resolvedKey.isBlank()) {
                    onDone("请先填写 API Key")
                    return@launch
                }
                val api = OpenAiService.create(resolvedBaseUrl.trimEnd('/'))
                val response = api.chat(
                    "Bearer $resolvedKey",
                    "application/json",
                    ChatRequest(
                        model = selectedModel,
                        messages = listOf(ChatMessage("user", "ping")),
                        stream = false
                    )
                )
                if (!response.isSuccessful) {
                    val raw = response.errorBody()?.string().orEmpty()
                    onDone("连接失败：HTTP ${response.code()} ${raw.take(200)}（$resolvedBaseUrl · $selectedModel）")
                } else {
                    val body = response.body()
                    val apiError = body?.error
                    if (apiError != null) {
                        onDone("连接失败：${apiError.message ?: apiError.type ?: "未知错误"}")
                    } else {
                        val reply = body?.choices?.firstOrNull()?.message?.content.orEmpty()
                        val suffix = "（$resolvedBaseUrl · $selectedModel）"
                        onDone(
                            if (reply.isNotBlank()) "连接成功，模型已回复$suffix"
                            else "连接成功（模型未返回内容）$suffix"
                        )
                    }
                }
            } catch (e: Exception) {
                onDone("连接失败：${e.message?.take(100) ?: "未知错误"}")
            }
        }
    }

    fun clearAllConversations(onDone: (String) -> Unit) {
        viewModelScope.launch {
            conversationRepository.clearAll()
            onDone("已清空所有对话")
        }
    }

    // ---------- 跨设备 API Key 同步 ----------

    /** 手机端：局域网同步（UDP 广播 + HTTP 拉取）。 */
    suspend fun syncPushViaNetwork(): Result<Unit> {
        val key = currentSyncKey() ?: return Result.failure(IllegalStateException("请先保存 API Key"))
        return NetworkSyncStrategy().pushKeyToWatch(key)
    }

    /** 手机端：蓝牙同步（经典 SPP）。 */
    suspend fun syncPushViaBluetooth(deviceAddress: String): Result<Unit> {
        val key = currentSyncKey() ?: return Result.failure(IllegalStateException("请先保存 API Key"))
        return BleSppSyncStrategy(deviceAddress).pushKeyToWatch(key)
    }

    /** 手表端：蓝牙接收（SPP 服务端）。 */
    suspend fun syncReceiveViaBluetooth(): Result<String> = BleSppSyncStrategy().receiveKeyFromPhone()

    /** 手表端：把收到的 Key 写入本地存储。 */
    suspend fun saveSyncKey(key: String) {
        settingsRepository.saveApiKey(key)
    }

    private suspend fun currentSyncKey(): String? {
        val saved = settingsRepository.currentApiKey()
        if (!saved.isNullOrBlank()) return saved
        return null
    }
}

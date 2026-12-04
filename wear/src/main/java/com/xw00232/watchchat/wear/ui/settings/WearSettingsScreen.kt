package com.xw00232.watchchat.wear.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.watchchat.app.data.settings.BUILT_IN_BASE_URLS
import com.watchchat.app.data.settings.ProviderConfig
import com.watchchat.app.ui.settings.SettingsViewModel
import com.xw00232.watchchat.wear.sync.KeySyncService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 导入备份大小上限（20MB）。 */
private const val MAX_IMPORT_BYTES = 20 * 1024 * 1024

@Composable
fun WearSettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ready by remember { mutableStateOf(false) }
    var apiKey by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("") }
    var selectedModel by remember { mutableStateOf("") }
    var models by remember { mutableStateOf(listOf<String>()) }
    var systemPrompt by remember { mutableStateOf("") }
    var streamEnabled by remember { mutableStateOf(true) }
    var resumeLastConversation by remember { mutableStateOf(true) }
    var providers by remember { mutableStateOf(mapOf<String, ProviderConfig>()) }
    var newModel by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }

    // 每模型配置弹窗
    var editingModel by remember { mutableStateOf<String?>(null) }
    var editBaseUrl by remember { mutableStateOf("") }
    var editApiKey by remember { mutableStateOf("") }
    var showEditKey by remember { mutableStateOf(false) }

    // 导出/导入
    var exportMenuExpanded by remember { mutableStateOf(false) }
    var exportIncludeSettings by remember { mutableStateOf(false) }

    // 跨设备同步
    var showSyncDialog by remember { mutableStateOf(false) }
    var pendingBtAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    // 蓝牙运行时权限（Android 12+ 需要 BLUETOOTH_CONNECT）
    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingBtAction
        pendingBtAction = null
        if (granted) action?.invoke() else toast("需要蓝牙连接权限才能同步")
    }
    fun requireBtPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingBtAction = action
            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            action()
        }
    }

    fun receiveViaBluetooth() {
        scope.launch {
            toast("正在等待手机连接…")
            val r = viewModel.syncReceiveViaBluetooth()
            r.onSuccess { key ->
                viewModel.saveSyncKey(key)
                toast("同步成功，Key 已写入")
            }.onFailure {
                toast("同步失败：${it.message}")
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val json = viewModel.exportJson(exportIncludeSettings)
                // 手表上主线程写云盘文件很容易 ANR，统一放到 IO
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(json.toByteArray(Charsets.UTF_8))
                        } ?: error("无法打开输出流")
                    }.isSuccess
                }
                toast(if (ok) "已导出备份" else "导出失败：无法写入文件")
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val text = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            val bytes = input.readBytes()
                            if (bytes.size > MAX_IMPORT_BYTES) null else String(bytes, Charsets.UTF_8)
                        }
                    }.getOrNull()
                }
                if (text == null) {
                    toast("导入失败：文件过大或无法读取")
                } else {
                    toast(viewModel.importJson(text))
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        val settings = viewModel.loadSettings()
        apiKey = viewModel.loadApiKey().orEmpty()
        baseUrl = settings.baseUrl
        selectedModel = settings.selectedModel
        models = settings.models
        systemPrompt = settings.systemPrompt
        streamEnabled = settings.streamEnabled
        resumeLastConversation = settings.resumeLastConversation
        providers = settings.providers
        ready = true
    }

    // 监听前台同步服务结果
    LaunchedEffect(Unit) {
        KeySyncService.result.collect { res ->
            res?.let { (ok, msg) ->
                toast(if (ok) msg else "同步失败：$msg")
                // 消费后清空，避免再次进入设置页重复弹上次的结果
                KeySyncService.result.value = null
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(horizontal = 6.dp)
    ) {
        if (!ready) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    color = Color(0xFF1A73E8),
                    modifier = Modifier.size(24.dp)
                )
            }
            return@Box
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Default.KeyboardArrowLeft,
                        contentDescription = "返回",
                        modifier = Modifier.size(18.dp),
                        tint = Color.White
                    )
                }
                Text(
                    text = "设置",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.padding(vertical = 6.dp)
                )
            }

            WearSectionLabel("模型管理")
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "默认: ${selectedModel.ifBlank { "未选" }}",
                    fontSize = 10.sp,
                    color = Color(0xFF9AA0A6),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { newModel = ""; showAddDialog = true },
                    modifier = Modifier.height(26.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF1A73E8),
                        contentColor = Color.White
                    )
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("添加", fontSize = 10.sp)
                }
            }
            Spacer(Modifier.height(4.dp))
            models.forEach { model ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = model,
                        fontSize = 11.sp,
                        color = Color.White,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = {
                            editingModel = model
                            val saved = providers[model]
                            editBaseUrl = saved?.baseUrl ?: BUILT_IN_BASE_URLS[model] ?: baseUrl
                            editApiKey = saved?.apiKey.orEmpty()
                        },
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = "配置",
                            modifier = Modifier.size(13.dp),
                            tint = Color(0xFF9AA0A6)
                        )
                    }
                    IconButton(
                        onClick = { selectedModel = model; toast("已设为默认: $model") },
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            Icons.Default.Check,
                            contentDescription = "设为默认",
                            modifier = Modifier.size(13.dp),
                            tint = if (model == selectedModel) Color(0xFF1A73E8) else Color(0xFF9AA0A6)
                        )
                    }
                    if (models.size > 1) {
                        IconButton(
                            onClick = {
                                val updated = models - model
                                models = updated
                                providers = providers - model
                                if (selectedModel == model) selectedModel = updated.firstOrNull().orEmpty()
                                toast("已删除 $model")
                            },
                            modifier = Modifier.size(26.dp)
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "删除",
                                modifier = Modifier.size(13.dp),
                                tint = Color(0xFFF28B82)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            WearSectionLabel("默认服务配置")
            WearLabel("Base URL（未单独配置的模型使用）")
            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("https://api.deepseek.com", fontSize = 10.sp, color = Color(0xFF6F767E)) },
                textStyle = TextStyle(color = Color.White, fontSize = 11.sp),
                shape = RoundedCornerShape(8.dp),
                colors = wearTfColors()
            )
            WearLabel("API Key")
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("sk-…", fontSize = 10.sp, color = Color(0xFF6F767E)) },
                textStyle = TextStyle(color = Color.White, fontSize = 11.sp),
                shape = RoundedCornerShape(8.dp),
                colors = wearTfColors()
            )
            WearLabel("系统提示词")
            OutlinedTextField(
                value = systemPrompt,
                onValueChange = { systemPrompt = it },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 4,
                placeholder = { Text("留空即无预设", fontSize = 10.sp, color = Color(0xFF6F767E)) },
                textStyle = TextStyle(color = Color.White, fontSize = 11.sp),
                shape = RoundedCornerShape(8.dp),
                colors = wearTfColors()
            )
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(text = "流式输出", fontSize = 11.sp, color = Color.White)
                Switch(
                    checked = streamEnabled,
                    onCheckedChange = { streamEnabled = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF1A73E8),
                        checkedTrackColor = Color(0xFF1A73E8).copy(alpha = 0.4f)
                    )
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "打开时继续上次对话", fontSize = 11.sp, color = Color.White)
                    Text(
                        text = "启动后自动加载最近一次对话",
                        fontSize = 9.sp,
                        color = Color(0xFF9AA0A6)
                    )
                }
                Switch(
                    checked = resumeLastConversation,
                    onCheckedChange = { resumeLastConversation = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF1A73E8),
                        checkedTrackColor = Color(0xFF1A73E8).copy(alpha = 0.4f)
                    )
                )
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Button(
                    onClick = {
                        when {
                            baseUrl.isBlank() -> toast("请填写默认 Base URL")
                            selectedModel.isBlank() -> toast("请至少保留一个模型")
                            else -> viewModel.save(
                                apiKey = apiKey,
                                baseUrl = baseUrl,
                                selectedModel = selectedModel,
                                models = models,
                                systemPrompt = systemPrompt,
                                streamEnabled = streamEnabled,
                                resumeLastConversation = resumeLastConversation,
                                providers = providers
                            ) { message -> toast(message) }
                        }
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF1A73E8),
                        contentColor = Color.White
                    )
                ) { Text("保存", fontSize = 10.sp) }
                Button(
                    onClick = {
                        if (baseUrl.isBlank()) toast("请先填写默认 Base URL")
                        else viewModel.testConnection(apiKey, baseUrl, selectedModel) { message -> toast(message) }
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF232A33),
                        contentColor = Color.White
                    )
                ) { Text("测试连接", fontSize = 10.sp) }
                Button(
                    onClick = onBack,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF3C4043),
                        contentColor = Color.White
                    )
                ) { Text("返回", fontSize = 10.sp) }
            }

            Spacer(Modifier.height(6.dp))
            WearSectionLabel("跨设备同步")
            Button(
                onClick = { showSyncDialog = true },
                modifier = Modifier.fillMaxWidth().height(28.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF232A33),
                    contentColor = Color.White
                )
            ) { Text("从手机同步", fontSize = 10.sp) }

            Spacer(Modifier.height(6.dp))
            WearSectionLabel("数据管理")
            Button(
                onClick = { exportMenuExpanded = true },
                modifier = Modifier.fillMaxWidth().height(28.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF232A33),
                    contentColor = Color.White
                )
            ) { Text("导出对话", fontSize = 10.sp) }
            DropdownMenu(
                expanded = exportMenuExpanded,
                onDismissRequest = { exportMenuExpanded = false }
            ) {
                DropdownMenuItem(
                    text = { Text("仅导出对话", fontSize = 11.sp) },
                    onClick = {
                        exportMenuExpanded = false
                        exportIncludeSettings = false
                        exportLauncher.launch("watchchat-chats-${timestamp()}.json")
                    }
                )
                DropdownMenuItem(
                    text = { Text("导出对话和设置", fontSize = 11.sp) },
                    onClick = {
                        exportMenuExpanded = false
                        exportIncludeSettings = true
                        exportLauncher.launch("watchchat-full-${timestamp()}.json")
                    }
                )
            }
            Button(
                onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                modifier = Modifier.fillMaxWidth().height(28.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF232A33),
                    contentColor = Color.White
                )
            ) { Text("导入对话", fontSize = 10.sp) }

            Spacer(Modifier.height(6.dp))
            TextButton(
                onClick = { showClearDialog = true },
                modifier = Modifier.fillMaxWidth().height(28.dp)
            ) { Text("清空所有对话", color = Color(0xFFF28B82), fontSize = 10.sp) }
            Spacer(Modifier.height(20.dp))
        }
    }

    if (editingModel != null) {
        AlertDialog(
            containerColor = Color(0xFF1F232B),
            onDismissRequest = { editingModel = null },
            title = { Text("配置 ${editingModel}", color = Color.White, fontSize = 13.sp) },
            text = {
                Column {
                    OutlinedTextField(
                        value = editBaseUrl,
                        onValueChange = { editBaseUrl = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Base URL", fontSize = 10.sp, color = Color(0xFF9AA0A6)) },
                        placeholder = { Text("https://...", fontSize = 10.sp, color = Color(0xFF6F767E)) },
                        textStyle = TextStyle(color = Color.White, fontSize = 11.sp),
                        colors = wearTfColors()
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = editApiKey,
                        onValueChange = { editApiKey = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("API Key（可选）", fontSize = 10.sp, color = Color(0xFF9AA0A6)) },
                        placeholder = { Text("留空用默认 Key", fontSize = 10.sp, color = Color(0xFF6F767E)) },
                        textStyle = TextStyle(color = Color.White, fontSize = 11.sp),
                        // 默认隐藏 Key，避免旁人直接看到 sk-...
                        visualTransformation = if (showEditKey) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showEditKey = !showEditKey }) {
                                Icon(
                                    if (showEditKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = "显示/隐藏 Key",
                                    tint = Color(0xFF9AA0A6),
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        },
                        colors = wearTfColors()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val model = editingModel
                    if (model != null) {
                        val cfg = ProviderConfig(editBaseUrl.trim(), editApiKey.trim())
                        providers = if (cfg.baseUrl.isBlank() && cfg.apiKey.isBlank()) {
                            providers - model
                        } else {
                            providers + (model to cfg)
                        }
                    }
                    editingModel = null
                }) {
                    Text("保存", color = Color(0xFF1A73E8), fontSize = 11.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { editingModel = null }) {
                    Text("取消", color = Color(0xFF9AA0A6), fontSize = 11.sp)
                }
            }
        )
    }

    if (showSyncDialog) {
        AlertDialog(
            containerColor = Color(0xFF1F232B),
            onDismissRequest = { showSyncDialog = false },
            title = { Text("从手机同步", color = Color.White, fontSize = 13.sp) },
            text = {
                Column {
                    TextButton(onClick = {
                        showSyncDialog = false
                        KeySyncService.start(context)
                        toast("正在监听（45 秒内请在手机上点击同步）")
                    }) {
                        Text("局域网同步（同一 Wi-Fi）", color = Color.White, fontSize = 11.sp)
                    }
                    TextButton(onClick = {
                        showSyncDialog = false
                        requireBtPermission { receiveViaBluetooth() }
                    }) {
                        Text("蓝牙同步", color = Color.White, fontSize = 11.sp)
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showSyncDialog = false }) {
                    Text("取消", color = Color(0xFF9AA0A6), fontSize = 11.sp)
                }
            }
        )
    }

    if (showAddDialog) {
        AlertDialog(
            containerColor = Color(0xFF1F232B),
            onDismissRequest = { showAddDialog = false },
            title = { Text("添加模型", color = Color.White, fontSize = 13.sp) },
            text = {
                OutlinedTextField(
                    value = newModel,
                    onValueChange = { newModel = it },
                    singleLine = true,
                    label = { Text("模型名", fontSize = 10.sp, color = Color(0xFF9AA0A6)) },
                    placeholder = { Text("deepseek-v4-flash", fontSize = 10.sp, color = Color(0xFF6F767E)) },
                    textStyle = TextStyle(color = Color.White, fontSize = 11.sp),
                    colors = wearTfColors()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val model = newModel.trim()
                    if (model.isNotBlank()) {
                        if (model !in models) models = models + model
                        if (selectedModel.isBlank()) selectedModel = model
                        toast("已添加 $model")
                        showAddDialog = false
                    }
                }) {
                    Text("添加", color = Color(0xFF1A73E8), fontSize = 11.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) {
                    Text("取消", color = Color(0xFF9AA0A6), fontSize = 11.sp)
                }
            }
        )
    }

    if (showClearDialog) {
        AlertDialog(
            containerColor = Color(0xFF1F232B),
            onDismissRequest = { showClearDialog = false },
            title = { Text("清空所有对话？", color = Color.White, fontSize = 13.sp) },
            text = {
                Text("删除后将无法恢复。", color = Color(0xFF9AA0A6), fontSize = 11.sp)
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearDialog = false
                    viewModel.clearAllConversations { message -> toast(message) }
                }) {
                    Text("清空", color = Color(0xFFF28B82), fontSize = 11.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text("取消", color = Color(0xFF9AA0A6), fontSize = 11.sp)
                }
            }
        )
    }
}

@Composable
private fun wearTfColors() = TextFieldDefaults.colors(
    focusedContainerColor = Color(0xFF232A33),
    unfocusedContainerColor = Color(0xFF232A33),
    focusedIndicatorColor = Color(0xFF1A73E8),
    unfocusedIndicatorColor = Color(0xFF444A53)
)

@Composable
private fun WearSectionLabel(text: String) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        color = Color(0xFF1A73E8),
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
    )
}

@Composable
private fun WearLabel(text: String) {
    Text(
        text = text,
        fontSize = 10.sp,
        color = Color(0xFF9AA0A6),
        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
    )
}

private fun timestamp(): String =
    SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())

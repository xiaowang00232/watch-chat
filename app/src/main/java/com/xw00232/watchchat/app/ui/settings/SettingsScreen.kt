package com.xw00232.watchchat.app.ui.settings

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.watchchat.app.data.settings.BUILT_IN_BASE_URLS
import com.watchchat.app.data.settings.ProviderConfig
import com.watchchat.app.ui.settings.SettingsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 导入备份的大小上限：与 SettingsViewModel 的提示保持一致的 20MB。 */
private const val MAX_IMPORT_BYTES = 20 * 1024 * 1024

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var ready by remember { mutableStateOf(false) }
    var apiKey by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("") }
    var selectedModel by remember { mutableStateOf("") }
    var models by remember { mutableStateOf(listOf<String>()) }
    var systemPrompt by remember { mutableStateOf("") }
    var streamEnabled by remember { mutableStateOf(true) }
    var resumeLastConversation by remember { mutableStateOf(true) }
    var providers by remember { mutableStateOf(mapOf<String, ProviderConfig>()) }
    var showKey by remember { mutableStateOf(false) }
    var newModel by remember { mutableStateOf("") }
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
    var showBtDeviceDialog by remember { mutableStateOf(false) }
    var pendingBtAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val json = viewModel.exportJson(exportIncludeSettings)
                // 写文件放到 IO 线程：云盘 URI 的写入可能耗时几秒，主线程会 ANR
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(json.toByteArray(Charsets.UTF_8))
                        } ?: error("无法打开输出流")
                    }.isSuccess
                }
                snackbarHostState.showSnackbar(if (ok) "已导出备份文件" else "导出失败：无法写入文件")
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                // 读文件同样在 IO 线程，并限制大小，避免超大文件 OOM
                val text = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            val bytes = input.readBytes()
                            if (bytes.size > MAX_IMPORT_BYTES) null else String(bytes, Charsets.UTF_8)
                        }
                    }.getOrNull()
                }
                if (text == null) {
                    snackbarHostState.showSnackbar("导入失败：文件过大（>20MB）或无法读取")
                } else {
                    val msg = viewModel.importJson(text)
                    snackbarHostState.showSnackbar(msg)
                }
            }
        }
    }

    // 蓝牙运行时权限（Android 12+ 需要 BLUETOOTH_CONNECT）
    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingBtAction
        pendingBtAction = null
        if (granted) {
            action?.invoke()
        } else {
            scope.launch { snackbarHostState.showSnackbar("需要蓝牙连接权限才能同步") }
        }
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

    fun startNetworkSync() {
        scope.launch {
            snackbarHostState.showSnackbar("正在启动局域网同步服务（40 秒内请在手表端接收）…")
            val r = viewModel.syncPushViaNetwork()
            r.onSuccess {
                snackbarHostState.showSnackbar("同步服务已结束")
            }.onFailure {
                snackbarHostState.showSnackbar("同步失败：${it.message}")
            }
        }
    }

    fun startBtSync(address: String) {
        scope.launch {
            val r = viewModel.syncPushViaBluetooth(address)
            r.onSuccess {
                snackbarHostState.showSnackbar("已发送，等待手表写入")
            }.onFailure {
                snackbarHostState.showSnackbar("同步失败：${it.message}")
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

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("设置") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        if (!ready) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            SectionTitle("模型管理")
            Text(
                "点 ✎ 可为模型单独配置服务地址与 Key，切换模型时自动使用",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("默认模型", modifier = Modifier.weight(1f))
                ModelDropdown(
                    models = models,
                    selected = selectedModel,
                    onSelect = { selectedModel = it }
                )
            }
            Spacer(Modifier.height(8.dp))

            models.forEach { model ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        model,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    IconButton(
                        onClick = {
                            editingModel = model
                            val saved = providers[model]
                            editBaseUrl = saved?.baseUrl
                                ?: BUILT_IN_BASE_URLS[model]
                                ?: baseUrl
                            editApiKey = saved?.apiKey.orEmpty()
                        },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = "配置 $model",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.outline
                        )
                    }
                    IconButton(
                        onClick = {
                            val updated = models - model
                            models = updated
                            providers = providers - model
                            if (selectedModel == model) {
                                selectedModel = updated.firstOrNull().orEmpty()
                            }
                        },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "删除 $model",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = newModel,
                    onValueChange = { newModel = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("添加模型") },
                    placeholder = { Text("如 gpt-4o-mini") },
                    singleLine = true
                )
                Spacer(Modifier.size(8.dp))
                Button(
                    onClick = {
                        val model = newModel.trim()
                        if (model.isNotEmpty() && model !in models) {
                            models = models + model
                            if (selectedModel.isBlank()) selectedModel = model
                        }
                        newModel = ""
                    },
                    enabled = newModel.isNotBlank()
                ) { Text("添加") }
            }

            Spacer(Modifier.height(16.dp))
            SectionTitle("默认服务配置")
            Text(
                "未单独配置的模型使用此地址与 Key；已知模型会自动匹配内置服务商地址",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline
            )

            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("API Key") },
                placeholder = { Text("sk-...") },
                singleLine = true,
                visualTransformation = if (showKey) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = { showKey = !showKey }) {
                        Icon(
                            if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (showKey) "隐藏 Key" else "显示 Key"
                        )
                    }
                }
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Base URL") },
                placeholder = { Text("https://api.openai.com/v1") },
                singleLine = true
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("流式输出", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "AI 回复逐字显示；如果接口不支持流式，请关闭",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
                Switch(checked = streamEnabled, onCheckedChange = { streamEnabled = it })
            }

            Spacer(Modifier.height(16.dp))
            SectionTitle("通用")

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("打开时继续上次对话", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "启动 App 后自动加载最近一次对话；关闭则每次新建",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
                Switch(
                    checked = resumeLastConversation,
                    onCheckedChange = { resumeLastConversation = it }
                )
            }

            Spacer(Modifier.height(16.dp))
            SectionTitle("高级")
            OutlinedTextField(
                value = systemPrompt,
                onValueChange = { systemPrompt = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("系统提示词（可选）") },
                minLines = 3,
                maxLines = 6
            )

            Spacer(Modifier.height(24.dp))
            Button(
                onClick = {
                    when {
                        baseUrl.isBlank() -> scope.launch {
                            snackbarHostState.showSnackbar("请填写默认 Base URL")
                        }
                        selectedModel.isBlank() -> scope.launch {
                            snackbarHostState.showSnackbar("请至少保留一个模型")
                        }
                        else -> viewModel.save(
                            apiKey = apiKey,
                            baseUrl = baseUrl,
                            selectedModel = selectedModel,
                            models = models,
                            systemPrompt = systemPrompt,
                            streamEnabled = streamEnabled,
                            resumeLastConversation = resumeLastConversation,
                            providers = providers
                        ) { message -> scope.launch { snackbarHostState.showSnackbar(message) } }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("保存设置") }

            TextButton(
                onClick = {
                    if (baseUrl.isBlank()) {
                        scope.launch { snackbarHostState.showSnackbar("请先填写默认 Base URL") }
                    } else {
                        viewModel.testConnection(
                            apiKey = apiKey,
                            baseUrl = baseUrl,
                            selectedModel = selectedModel
                        ) { message -> scope.launch { snackbarHostState.showSnackbar(message) } }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("测试连接") }

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            SectionTitle("数据管理")

            TextButton(
                onClick = { exportMenuExpanded = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("导出对话")
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(
                expanded = exportMenuExpanded,
                onDismissRequest = { exportMenuExpanded = false }
            ) {
                DropdownMenuItem(
                    text = { Text("仅导出对话") },
                    onClick = {
                        exportMenuExpanded = false
                        exportIncludeSettings = false
                        exportLauncher.launch("watchchat-chats-${timestamp()}.json")
                    }
                )
                DropdownMenuItem(
                    text = { Text("导出对话和设置") },
                    onClick = {
                        exportMenuExpanded = false
                        exportIncludeSettings = true
                        exportLauncher.launch("watchchat-full-${timestamp()}.json")
                    }
                )
            }
            TextButton(
                onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                modifier = Modifier.fillMaxWidth()
            ) { Text("导入对话") }

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            SectionTitle("跨设备同步")
            TextButton(
                onClick = { showSyncDialog = true },
                modifier = Modifier.fillMaxWidth()
            ) { Text("同步到手表") }

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            TextButton(
                onClick = { showClearDialog = true },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                )
            ) { Text("清空所有对话") }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (showSyncDialog) {
        AlertDialog(
            onDismissRequest = { showSyncDialog = false },
            title = { Text("同步到手表") },
            text = {
                Column {
                    TextButton(
                        onClick = {
                            showSyncDialog = false
                            startNetworkSync()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("局域网同步（同一 Wi-Fi）") }
                    TextButton(
                        onClick = {
                            showSyncDialog = false
                            requireBtPermission { showBtDeviceDialog = true }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("蓝牙同步") }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showSyncDialog = false }) { Text("取消") }
            }
        )
    }

    if (showBtDeviceDialog) {
        val adapter = remember { runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull() }
        val devices = runCatching { adapter?.bondedDevices?.toList().orEmpty() }.getOrDefault(emptyList())
        AlertDialog(
            onDismissRequest = { showBtDeviceDialog = false },
            title = { Text("选择手表设备") },
            text = {
                Column {
                    if (devices.isEmpty()) {
                        Text(
                            "没有已配对的蓝牙设备，请先在系统蓝牙设置中配对手表",
                            color = MaterialTheme.colorScheme.outline
                        )
                    } else {
                        devices.forEach { device ->
                            TextButton(
                                onClick = {
                                    showBtDeviceDialog = false
                                    startBtSync(device.address)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(device.name ?: device.address) }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showBtDeviceDialog = false }) { Text("取消") }
            }
        )
    }

    if (editingModel != null) {
        AlertDialog(
            onDismissRequest = { editingModel = null },
            title = { Text("配置模型：${editingModel}") },
            text = {
                Column {
                    OutlinedTextField(
                        value = editBaseUrl,
                        onValueChange = { editBaseUrl = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Base URL") },
                        placeholder = { Text("https://...") },
                        singleLine = true
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = editApiKey,
                        onValueChange = { editApiKey = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("API Key（可选）") },
                        placeholder = { Text("留空使用默认 Key") },
                        singleLine = true,
                        // 与默认 Key 输入框一致：默认隐藏，可切换显示
                        visualTransformation = if (showEditKey) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showEditKey = !showEditKey }) {
                                Icon(
                                    if (showEditKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showEditKey) "隐藏 Key" else "显示 Key"
                                )
                            }
                        }
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "地址留空则使用内置服务商地址或默认配置；两项都留空则恢复默认",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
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
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editingModel = null }) { Text("取消") }
            }
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("清空所有对话？") },
            text = { Text("删除后将无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearDialog = false
                        viewModel.clearAllConversations { message ->
                            scope.launch { snackbarHostState.showSnackbar(message) }
                        }
                    }
                ) { Text("清空") }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(vertical = 8.dp)
    )
}

@Composable
private fun ModelDropdown(
    models: List<String>,
    selected: String,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) {
            Text(
                selected.ifBlank { "选择模型" },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(Icons.Default.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            models.forEach { model ->
                DropdownMenuItem(
                    text = { Text(model) },
                    onClick = {
                        expanded = false
                        onSelect(model)
                    },
                    trailingIcon = if (model == selected) {
                        {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                    } else null
                )
            }
        }
    }
}

private fun timestamp(): String =
    SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())

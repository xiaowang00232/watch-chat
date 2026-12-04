package com.xw00232.watchchat.wear.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.watchchat.app.data.settings.SettingsRepository
import com.watchchat.app.data.sync.NetworkSyncStrategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 手表端：局域网同步前台服务。
 * 绑定 UDP 8888 监听手机广播 → HTTP 拉取 → 解密校验 → 写入本地设置。
 * 结果通过 [result] 暴露给 UI（成功时 Key 已自动保存）。
 */
class KeySyncService : Service() {

    companion object {
        private const val CHANNEL_ID = "key_sync"
        private const val NOTIFICATION_ID = 1

        /** (是否成功, 提示文本)。每次真正启动监听前重置为 null。 */
        val result = MutableStateFlow<Pair<Boolean, String>?>(null)

        /** 防止重复点击「局域网同步」时起第二个监听实例（UDP 8888 会端口占用）。 */
        private val running = AtomicBoolean(false)

        fun start(context: Context) {
            val intent = Intent(context, KeySyncService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        // 已有监听在进行：直接复用那次的结果，不再起第二个 socket
        if (!running.compareAndSet(false, true)) return START_NOT_STICKY
        result.value = null
        scope.launch {
            try {
                val outcome = NetworkSyncStrategy().receiveKeyFromPhone()
                outcome.onSuccess { key ->
                    SettingsRepository(this@KeySyncService).saveApiKey(key)
                    result.value = true to "同步成功，Key 已写入"
                }.onFailure {
                    result.value = false to (it.message ?: "同步失败")
                }
            } finally {
                running.set(false)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("WatchChat 同步")
            .setContentText("正在监听手机同步广播…")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID, "跨设备同步", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }
}

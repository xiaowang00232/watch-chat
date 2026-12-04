// 共享模块：手机端与手表端共用
package com.watchchat.app.data.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * 方案一：局域网同步（UDP 发现 + HTTP 拉取）
 *
 * 手机端（pushKeyToWatch）：
 *   1. 先取本机局域网 IP，只在该地址上启动 HTTP 服务（不绑 0.0.0.0）；
 *   2. 向广播地址每 2 秒发一次 `{"ip","port","timestamp","nonce"}`，共 30 秒；
 *   3. 30 秒内任意时刻手表都能收到广播并回拉。
 *
 * 手表端（receiveKeyFromPhone）：
 *   1. 绑定 UDP [udpPort] 监听广播，校验 timestamp；
 *   2. 用 OkHttp 拉取 http://{ip}:{port}/sync?nonce={nonce}；
 *   3. 解密响应并校验（JSON / timestamp / nonce）。
 *
 * 注意：这里的 AES 用的是**公开派生密钥**，只防随手抓包，不防看过源码的同网段攻击者；
 *      应用层还应加设备配对确认（后续版本）。
 */
class NetworkSyncStrategy(
    private val broadcastAddress: String = "255.255.255.255",
    private val udpPort: Int = 8888,
    private val httpPort: Int = 8080
) : KeySyncStrategy {

    /** 手机端：发送方。 */
    override suspend fun pushKeyToWatch(apiKey: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            check(apiKey.isNotBlank()) { "API Key 为空" }
            val ip = localIpv4() ?: error("未获取到局域网 IP，请确认已连接 Wi-Fi")
            val nonce = SyncPayload.randomNonce()
            val server = KeyHttpServer(httpPort, ip, apiKey, nonce).apply { start() }
            try {
                val msg = SyncBroadcast(
                    ip = ip,
                    port = httpPort,
                    timestamp = System.currentTimeMillis(),
                    nonce = nonce
                )
                val payload = Json.encodeToString(SyncBroadcast.serializer(), msg).toByteArray()
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    val packet = DatagramPacket(
                        payload, payload.size, InetAddress.getByName(broadcastAddress), udpPort
                    )
                    // 持续重播而不是只发 3 次：用户「先点手机、再点手表」也能收到
                    val deadline = System.currentTimeMillis() + BROADCAST_WINDOW_MS
                    while (System.currentTimeMillis() < deadline) {
                        socket.send(packet)
                        delay(BROADCAST_INTERVAL_MS)
                    }
                }
                // 广播结束后再留一小段：收到最后一条广播的手表还来得及回拉
                delay(SERVER_GRACE_MS)
            } finally {
                server.stop()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 手表端：接收方。 */
    override suspend fun receiveKeyFromPhone(): Result<String> = withContext(Dispatchers.IO) {
        try {
            val key = DatagramSocket(udpPort).use { socket ->
                socket.broadcast = true
                socket.soTimeout = RECEIVE_TIMEOUT_MS
                val buf = ByteArray(4096)
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                val msg = Json.decodeFromString(
                    SyncBroadcast.serializer(),
                    String(packet.data, 0, packet.length)
                )
                check(abs(System.currentTimeMillis() - msg.timestamp) <= SyncPayload.MAX_AGE_MS) {
                    "广播已过期"
                }
                val client = OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .build()
                val request = Request.Builder()
                    .url("http://${msg.ip}:${msg.port}/sync?nonce=${msg.nonce}")
                    .build()
                client.newCall(request).execute().use { resp ->
                    check(resp.isSuccessful) { "HTTP ${resp.code}" }
                    SyncPayload.decryptAndValidate(
                        resp.body?.string().orEmpty(),
                        expectedNonce = msg.nonce
                    ).getOrThrow()
                }
            }
            Result.success(key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 本机局域网 IPv4 地址（跳过回环）。 */
    companion object {
        /** 广播窗口：30 秒内每 2 秒重播一次。 */
        private const val BROADCAST_WINDOW_MS = 30_000L
        private const val BROADCAST_INTERVAL_MS = 2_000L

        /** 广播结束后 HTTP 服务多留的时间，给最后一条广播留出回拉窗口。 */
        private const val SERVER_GRACE_MS = 10_000L

        /** 手表等待广播的最长时间。 */
        private const val RECEIVE_TIMEOUT_MS = 45_000

        fun localIpv4(): String? {
            return runCatching {
                Collections.list(NetworkInterface.getNetworkInterfaces())
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { Collections.list(it.inetAddresses).toList() }
                    .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
                    ?.hostAddress
            }.getOrNull()
        }
    }

    /**
     * 极简单端点 HTTP 服务（无第三方依赖）：
     * GET /sync?nonce=... → 校验 nonce 与时效后返回 AES 加密载荷。
     *
     * 加固点（相对于最初版本）：
     * 1. 只绑定本机局域网地址，不监听 0.0.0.0；
     * 2. 固定大小线程池，避免局域网内大量连接耗尽线程；
     * 3. socket 设置读超时，只连不发的客户端不会长期占住句柄；
     * 4. 只接受 GET 请求。
     */
    private class KeyHttpServer(
        private val port: Int,
        private val bindAddress: String,
        private val apiKey: String,
        private val expectedNonce: String
    ) {
        private val server = ServerSocket(port, BACKLOG, InetAddress.getByName(bindAddress))
        private val issuedAt = System.currentTimeMillis()
        private val running = AtomicBoolean(true)
        private val workers = Executors.newFixedThreadPool(MAX_THREADS)

        private val acceptThread = Thread {
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (e: Exception) {
                    break
                }
                workers.execute { handle(socket) }
            }
        }

        private fun handle(socket: Socket) {
            try {
                socket.use { s ->
                    s.soTimeout = REQUEST_TIMEOUT_MS
                    val reader = s.getInputStream().bufferedReader()
                    val requestLine = reader.readLine() ?: return
                    // 读完请求头（到空行即止，不读请求体）
                    var line = reader.readLine()
                    while (!line.isNullOrEmpty()) {
                        line = reader.readLine()
                    }
                    if (!requestLine.startsWith("GET ")) {
                        respond(s, "405 Method Not Allowed", "method not allowed")
                        return
                    }
                    val path = requestLine.split(" ").getOrNull(1) ?: "/"
                    val query = path.substringAfter("?", "")
                    val nonce = query.split("&")
                        .firstOrNull { it.startsWith("nonce=") }
                        ?.substringAfter("=")
                    val valid = path.startsWith("/sync") &&
                        nonce == expectedNonce &&
                        System.currentTimeMillis() - issuedAt < SERVER_LIFETIME_MS
                    if (!valid) {
                        respond(s, "403 Forbidden", "invalid nonce")
                        return
                    }
                    respond(s, "200 OK", SyncPayload.encryptWith(apiKey, expectedNonce))
                }
            } catch (_: Exception) {
                // 单连接失败不影响服务
            }
        }

        private fun respond(socket: Socket, status: String, body: String) {
            val bytes = body.toByteArray()
            val head = "HTTP/1.1 $status\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = socket.getOutputStream()
            out.write(head.toByteArray())
            out.write(bytes)
            out.flush()
        }

        fun start() {
            acceptThread.isDaemon = true
            acceptThread.start()
        }

        fun stop() {
            running.set(false)
            runCatching { server.close() }
            workers.shutdownNow()
        }

        private companion object {
            const val BACKLOG = 8
            const val MAX_THREADS = 4
            const val REQUEST_TIMEOUT_MS = 5_000
            /** 服务端生命周期：覆盖 30 秒广播窗口 + 手表拉取延迟。 */
            const val SERVER_LIFETIME_MS = 60_000L
        }
    }
}

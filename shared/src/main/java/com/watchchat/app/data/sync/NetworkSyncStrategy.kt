// 共享模块：手机端与手表端共用
package com.watchchat.app.data.sync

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
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * 方案一：局域网同步（UDP 发现 + HTTP 拉取）
 *
 * 手机端（pushKeyToWatch）：
 *   1. 启动轻量 HTTP 服务监听 [httpPort]，提供 /sync?nonce=... 接口，返回 AES 加密载荷；
 *   2. 向 [broadcastAddress]:[udpPort] 广播 {"ip","port","timestamp","nonce"}，
 *      指数退避重发 3 次（200ms / 400ms / 800ms）；
 *   3. 保持服务在线约 30 秒等待手表拉取。
 *
 * 手表端（receiveKeyFromPhone）：
 *   1. 绑定 UDP [udpPort] 监听广播，校验 timestamp；
 *   2. 用 OkHttp 拉取 http://{ip}:{port}/sync?nonce={nonce}；
 *   3. 解密响应并校验（JSON / timestamp / nonce），返回 API Key。
 */
class NetworkSyncStrategy(
    private val broadcastAddress: String = "255.255.255.255",
    private val udpPort: Int = 8888,
    private val httpPort: Int = 8080
) : KeySyncStrategy {

    /** 手机端：发送方。 */
    override suspend fun pushKeyToWatch(apiKey: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            check(apiKey.isNotBlank()) { "API Key 为空" }
            val nonce = SyncPayload.randomNonce()
            val server = KeyHttpServer(httpPort, apiKey, nonce).apply { start() }
            try {
                val ip = localIpv4() ?: error("未获取到局域网 IP，请确认已连接 Wi-Fi")
                val msg = SyncBroadcast(ip = ip, port = httpPort, timestamp = System.currentTimeMillis(), nonce = nonce)
                val payload = Json.encodeToString(SyncBroadcast.serializer(), msg).toByteArray()
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    val packet = DatagramPacket(
                        payload, payload.size, InetAddress.getByName(broadcastAddress), udpPort
                    )
                    var backoff = 200L
                    repeat(3) { i ->
                        socket.send(packet)
                        if (i < 2) { delay(backoff); backoff *= 2 }
                    }
                }
                // 保持 HTTP 服务在线约 30 秒，等待手表拉取
                delay(30_000)
            } finally {
                server.stop()
            }
        }
    }

    /** 手表端：接收方。 */
    override suspend fun receiveKeyFromPhone(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            DatagramSocket(udpPort).use { socket ->
                socket.broadcast = true
                socket.soTimeout = 30_000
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
        }
    }

    /** 本机局域网 IPv4 地址（跳过回环）。 */
    companion object {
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
     * 极简单端点 HTTP 服务（等价轻量 HTTP Server，无第三方依赖）：
     * GET /sync?nonce=... → 校验 nonce 与时效后返回 AES 加密载荷。
     */
    private class KeyHttpServer(
        private val port: Int,
        private val apiKey: String,
        private val expectedNonce: String
    ) {
        private val server = ServerSocket(port)
        private val issuedAt = System.currentTimeMillis()
        private val running = AtomicBoolean(true)

        private val acceptThread = Thread {
            while (running.get()) {
                val socket = try { server.accept() } catch (e: Exception) { break }
                Thread {
                    try {
                        socket.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val requestLine = reader.readLine() ?: return@Thread
                            // 读完请求头（到空行即止，不读请求体）
                            var line = reader.readLine()
                            while (!line.isNullOrEmpty()) { line = reader.readLine() }
                            val path = requestLine.split(" ").getOrNull(1) ?: "/"
                            val query = path.substringAfter("?", "")
                            val nonce = query.split("&")
                                .firstOrNull { it.startsWith("nonce=") }
                                ?.substringAfter("=")
                            val valid = path.startsWith("/sync") &&
                                nonce == expectedNonce &&
                                System.currentTimeMillis() - issuedAt < 30_000
                            val body = if (valid) {
                                SyncPayload.encryptWith(apiKey, expectedNonce)
                            } else {
                                "invalid nonce"
                            }
                            val status = if (valid) "200 OK" else "403 Forbidden"
                            val bytes = body.toByteArray()
                            val head = "HTTP/1.1 $status\r\n" +
                                "Content-Type: text/plain; charset=utf-8\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            val out = s.getOutputStream()
                            out.write(head.toByteArray())
                            out.write(bytes)
                            out.flush()
                        }
                    } catch (_: Exception) { }
                }.start()
            }
        }

        fun start() { acceptThread.start() }

        fun stop() {
            running.set(false)
            runCatching { server.close() }
        }
    }
}

// 共享模块：手机端与手表端共用
package com.watchchat.app.data.sync

import android.bluetooth.BluetoothAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 方案二：经典蓝牙 SPP 同步
 *
 * 手表端（receiveKeyFromPhone，Server）：
 *   1. listenUsingRfcommWithServiceRecord 监听固定 UUID；
 *   2. accept 等待手机连接（30 秒超时）；
 *   3. 读取"4 字节长度 + 密文"字节流，解密校验后返回 API Key。
 *
 * 手机端（pushKeyToWatch，Client）：
 *   1. 连接指定（或第一个已配对）设备的 RFCOMM 通道；
 *   2. 写入"4 字节长度 + AES 加密载荷"。
 *
 * 注意：Android 12+ 需要 BLUETOOTH_CONNECT 运行时权限，由调用方（UI）申请。
 */
class BleSppSyncStrategy(
    /** 目标手表蓝牙地址；为空时使用第一个已配对设备。 */
    private val deviceAddress: String? = null
) : KeySyncStrategy {

    override suspend fun pushKeyToWatch(apiKey: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            check(apiKey.isNotBlank()) { "API Key 为空" }
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: error("设备不支持蓝牙")
            val device = deviceAddress?.let { adapter.getRemoteDevice(it) }
                ?: adapter.bondedDevices.firstOrNull()
                ?: error("未找到已配对的手表设备")
            val socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
            try {
                socket.connect()
                val bytes = SyncPayload.encrypt(apiKey).toByteArray()
                socket.outputStream.write(lengthPrefixed(bytes))
                socket.outputStream.flush()
            } finally {
                runCatching { socket.close() }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun receiveKeyFromPhone(): Result<String> = withContext(Dispatchers.IO) {
        try {
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: error("设备不支持蓝牙")
            val server = adapter.listenUsingRfcommWithServiceRecord("WatchChatSync", SPP_UUID)
            val key = try {
                val socket = server.accept(30_000) ?: error("等待手机连接超时")
                socket.use { it ->
                    val bytes = readLengthPrefixed(it.inputStream)
                    SyncPayload.decryptAndValidate(String(bytes)).getOrThrow()
                }
            } finally {
                runCatching { server.close() }
            }
            Result.success(key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 4 字节大端长度前缀 + 数据。 */
    private fun lengthPrefixed(data: ByteArray): ByteArray {
        val out = ByteArray(4 + data.size)
        out[0] = (data.size ushr 24).toByte()
        out[1] = (data.size ushr 16).toByte()
        out[2] = (data.size ushr 8).toByte()
        out[3] = data.size.toByte()
        data.copyInto(out, 4)
        return out
    }

    private fun readLengthPrefixed(input: java.io.InputStream): ByteArray {
        val lenBuf = ByteArray(4)
        var read = 0
        while (read < 4) {
            val n = input.read(lenBuf, read, 4 - read)
            if (n < 0) error("连接已断开")
            read += n
        }
        val length = ((lenBuf[0].toInt() and 0xFF) shl 24) or
            ((lenBuf[1].toInt() and 0xFF) shl 16) or
            ((lenBuf[2].toInt() and 0xFF) shl 8) or
            (lenBuf[3].toInt() and 0xFF)
        check(length in 1..64 * 1024) { "非法数据长度 $length" }
        val data = ByteArray(length)
        read = 0
        while (read < length) {
            val n = input.read(data, read, length - read)
            if (n < 0) error("连接已断开")
            read += n
        }
        return data
    }

    companion object {
        /** 标准 SPP 服务 UUID。 */
        val SPP_UUID: java.util.UUID = java.util.UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}

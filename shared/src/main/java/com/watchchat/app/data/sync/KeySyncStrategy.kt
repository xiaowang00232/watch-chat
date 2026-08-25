// 共享模块：手机端与手表端共用
package com.watchchat.app.data.sync

/**
 * 跨设备 API Key 同步策略（策略模式）。
 *
 * - 手机端（发送方）调用 pushKeyToWatch
 * - 手表端（接收方）调用 receiveKeyFromPhone
 */
interface KeySyncStrategy {
    suspend fun pushKeyToWatch(apiKey: String): Result<Unit>
    suspend fun receiveKeyFromPhone(): Result<String>
}

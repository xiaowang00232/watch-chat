// 共享模块：手机端与手表端共用
package com.watchchat.app.data.remote

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object OpenAiService {
    val json = Json { ignoreUnknownKeys = true }

    /**
     * 全局共享一个 OkHttpClient：连接池与线程池复用，
     * 避免每次发送都新建 client（旧实现每次请求都重建，手表上线程与 GC 压力明显）。
     */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            // BASIC 只打印请求行与响应行，不包含 Header，避免泄露 API Key
            .addInterceptor(HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BASIC })
            .build()
    }

    /** 按 Base URL 缓存 Retrofit 实例（切换模型时复用，切回来也不必重建）。 */
    private val cache = ConcurrentHashMap<String, OpenAiApi>()

    fun create(baseUrl: String): OpenAiApi {
        val normalized = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        return cache.getOrPut(normalized) {
            Retrofit.Builder()
                .baseUrl(normalized)
                .client(client)
                .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
                .build()
                .create(OpenAiApi::class.java)
        }
    }
}

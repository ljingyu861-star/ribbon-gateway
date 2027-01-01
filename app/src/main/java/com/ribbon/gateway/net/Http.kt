package com.ribbon.gateway.net

import okhttp3.OkHttpClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.DisposableHandle
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 全局 HTTP 客户端。
 *
 * 一个实例复用整个进程 —— OkHttp 的连接池、线程池都是为复用设计的，
 * 每个渠道 new 一个会导致连接池互相独立，无法复用已建立的 TLS 连接。
 */
object Http {

    val client: OkHttpClient = OkHttpClient.Builder()
        // 连接 15 秒：上游服务端可能冷启动，太短会误判为不可达
        .connectTimeout(15, TimeUnit.SECONDS)
        // 读超时 25 秒：流式上游首帧通常 10 秒内回；不回就换号，别单号烧满 60 秒
        .readTimeout(25, TimeUnit.SECONDS)
        // 写超时 120 秒：500K 上下文请求体约 2MB，慢网络上传需要时间
        .writeTimeout(120, TimeUnit.SECONDS)
        // 调用总时限 120 秒：非流式请求（登录/签到/额度/续期）没有理由跑这么久；
        // 协程取消对阻塞 execute 无效，这是孤儿请求唯一的硬上限
        .callTimeout(120, TimeUnit.SECONDS)
        // 失败重连：连接抖动时 OkHttp 内部先重试一次，减少无谓换号
        .retryOnConnectionFailure(true)
        .build()

    /** 流式对话专用：读超时不限，长思考（数分钟静默推理）不被掐断。 */
    val chatClient: OkHttpClient = client.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        // newBuilder 会继承 120s 总时限，流式对话必须显式覆盖回 0
        .callTimeout(0, TimeUnit.MILLISECONDS)
        // 固定 HTTP/1.1：与 TRAE 官方客户端一致，避开 h2 协商。
        // 注：上游是否拒绝 h2 未能证实——本机测试环境不支持 h2 出站
        // （对照组 www.baidu.com 同样回 ERR_HTTP2_ERROR），所以这一条是保守取值，
        // 不是已验证的修复。
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .build()
}

/** 执行阻塞 OkHttp Call；仅 execute 阶段绑定取消，响应体生命周期交调用方管理。 */
suspend fun okhttp3.Call.executeCancellable(): okhttp3.Response =
    kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { cancel() } }
        if (!cont.isActive) return@suspendCancellableCoroutine
        try {
            val response = execute()
            if (cont.isActive) cont.resume(response) else response.close()
        } catch (t: Throwable) {
            if (cont.isActive) cont.resumeWithException(t)
        }
    }

/** 响应体取消绑定：Job 结束时关闭响应；读完或交出 Streaming 前必须 dispose。 */
suspend fun okhttp3.Response.bindCancellation(): DisposableHandle {
    val job = kotlin.coroutines.coroutineContext[Job]
    return job?.invokeOnCompletion { runCatching { close() } }
        ?: DisposableHandle { }
}

/** 同步读完响应文本，局部绑定取消，随后解绑并关闭响应。 */
suspend fun okhttp3.Response.readTextCancellable(): String {
    val binding = bindCancellation()
    return try {
        body?.string().orEmpty()
    } finally {
        binding.dispose()
        close()
    }
}

/** 同步读完响应字节，局部绑定取消，随后解绑并关闭响应。 */
suspend fun okhttp3.Response.readBytesCancellable(): ByteArray {
    val binding = bindCancellation()
    return try {
        body?.bytes() ?: ByteArray(0)
    } finally {
        binding.dispose()
        close()
    }
}

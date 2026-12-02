package com.todoassistant.ui.common

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Maps internal exceptions into concise Chinese user-facing messages (`02-交互与易用性改造.md` §2.6).
 * Raw exception details belong in Developer Options logs only.
 */
object ErrorText {
    fun from(error: Throwable?, fallback: String = "操作失败，请稍后重试"): String {
        if (error == null) return fallback
        val msg = error.message.orEmpty()
        return when {
            error is SocketTimeoutException -> "连接超时，请检查网络或重试"
            error is UnknownHostException -> "无法连接服务器，请检查地址与网络"
            error is ConnectException -> "目标设备未响应，请确认电脑端已运行"
            error is SSLException -> "安全连接握手失败，请检查接口配置"
            msg.contains("401") || msg.contains("403") -> "认证失败，请检查密钥是否有效"
            msg.contains("429") -> "请求过于频繁，请稍后再试"
            msg.contains("500") || msg.contains("502") || msg.contains("503") -> "服务暂时不可用，请稍后再试"
            msg.contains("离线", ignoreCase = true) -> msg
            msg.contains("密钥", ignoreCase = true) -> msg
            error is SecurityException -> "缺少必要系统权限，请前往设置授权"
            error is IllegalArgumentException && msg.isNotBlank() && msg.length <= 48 -> msg
            error is IOException -> "网络或读写异常，请重试"
            else -> fallback
        }
    }
}

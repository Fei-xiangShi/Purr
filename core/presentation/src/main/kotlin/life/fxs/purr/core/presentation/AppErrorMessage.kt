package life.fxs.purr.core.presentation

import life.fxs.purr.core.common.AppError

/**
 * Maps an [AppError] to text that is safe to show to a user.
 *
 * Transport and unexpected failures carry exception text (host names, socket errors,
 * "HTTP 502") that is meaningless to a user, so they always map to a stable message.
 * Server-authored validation and authorization messages are passed through.
 */
fun AppError.toUserMessage(): String = when (this) {
    is AppError.Network -> NETWORK_ERROR_MESSAGE
    is AppError.Unauthorized -> message.takeUnless { it.isBlank() || it == DEFAULT_UNAUTHORIZED_MESSAGE }
        ?: UNAUTHORIZED_ERROR_MESSAGE
    is AppError.Validation -> message.ifBlank { VALIDATION_ERROR_MESSAGE }
    is AppError.Unexpected -> UNEXPECTED_ERROR_MESSAGE
}

fun AppError.toCallUserMessage(fallbackMessage: String): String = when (this) {
    is AppError.Network -> NETWORK_ERROR_MESSAGE
    is AppError.Unexpected -> fallbackMessage
    else -> toUserMessage().takeIf { text ->
        text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
    } ?: fallbackMessage
}

private const val NETWORK_ERROR_MESSAGE = "网络连接失败，请检查网络后重试"
private const val UNAUTHORIZED_ERROR_MESSAGE = "登录已失效，请重新登录"
private const val VALIDATION_ERROR_MESSAGE = "请求失败，请稍后重试"
private const val UNEXPECTED_ERROR_MESSAGE = "服务暂时不可用，请稍后重试"
private const val DEFAULT_UNAUTHORIZED_MESSAGE = "Unauthorized"

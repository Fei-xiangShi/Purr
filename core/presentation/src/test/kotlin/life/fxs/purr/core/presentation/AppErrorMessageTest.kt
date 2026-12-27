package life.fxs.purr.core.presentation

import com.google.common.truth.Truth.assertThat
import java.net.UnknownHostException
import life.fxs.purr.core.common.AppError
import org.junit.Test

class AppErrorMessageTest {
    @Test
    fun `call errors separate internal state descriptions from user messages`() {
        val fallback = "无法接通电话"
        assertThat(AppError.Validation("Call media unavailable").toCallUserMessage(fallback)).isEqualTo(fallback)
        assertThat(AppError.Unexpected().toCallUserMessage(fallback)).isEqualTo(fallback)
        assertThat(AppError.Validation("对方已挂断").toCallUserMessage(fallback)).isEqualTo("对方已挂断")
        assertThat(AppError.Network().toCallUserMessage(fallback)).isEqualTo(AppError.Network().toUserMessage())
    }

    @Test
    fun `passes through server authored messages`() {
        assertThat(AppError.Unauthorized("expired").toUserMessage()).isEqualTo("expired")
        assertThat(AppError.Validation("invalid").toUserMessage()).isEqualTo("invalid")
    }

    @Test
    fun `never exposes transport or exception text`() {
        val network = AppError.Network(UnknownHostException("Unable to resolve host \"api.test\"").message)
        assertThat(network.toUserMessage()).isEqualTo("网络连接失败，请检查网络后重试")
        assertThat(AppError.Network().toUserMessage()).isEqualTo("网络连接失败，请检查网络后重试")
        assertThat(AppError.Unexpected(IllegalStateException("HTTP 502 Bad Gateway")).toUserMessage())
            .isEqualTo("服务暂时不可用，请稍后重试")
        assertThat(AppError.Unexpected().toUserMessage()).isEqualTo("服务暂时不可用，请稍后重试")
    }

    @Test
    fun `replaces placeholder messages with readable fallbacks`() {
        assertThat(AppError.Unauthorized().toUserMessage()).isEqualTo("登录已失效，请重新登录")
        assertThat(AppError.Validation(" ").toUserMessage()).isEqualTo("请求失败，请稍后重试")
    }
}

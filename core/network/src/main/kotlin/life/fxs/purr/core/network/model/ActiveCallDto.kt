package life.fxs.purr.core.network.model

import kotlinx.serialization.Serializable

@Serializable
data class ActiveCallDto(
    val callId: String,
    val pairId: String,
    val callerUserId: String,
    val isIncoming: Boolean,
    val startedAtEpochMillis: Long,
    val callState: String? = null,
)

@Serializable
data class ActiveCallResponseDto(
    val activeCall: ActiveCallDto? = null,
)

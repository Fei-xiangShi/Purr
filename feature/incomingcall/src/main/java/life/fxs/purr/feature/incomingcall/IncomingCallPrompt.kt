package life.fxs.purr.feature.incomingcall

import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import android.annotation.SuppressLint
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import life.fxs.purr.core.designsystem.component.VoiceCallScaffold

@Composable
@SuppressLint("ModifierParameter")
fun IncomingCallPromptRoute(
    partnerName: String,
    partnerAvatarUrl: String?,
    avatarModifier: Modifier = Modifier,
    callId: String,
    acceptImmediately: Boolean = false,
    recoveryInProgress: Boolean = false,
    onOpenCall: (pairId: String, callId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    IncomingCallPromptRoute(
        partnerName = partnerName,
        partnerAvatarUrl = partnerAvatarUrl,
        avatarModifier = avatarModifier,
        callId = callId,
        acceptImmediately = acceptImmediately,
        recoveryInProgress = recoveryInProgress,
        onOpenCall = onOpenCall,
        onDismiss = onDismiss,
        viewModel = hiltViewModel(),
    )
}

@Composable
@SuppressLint("ModifierParameter")
internal fun IncomingCallPromptRoute(
    partnerName: String,
    partnerAvatarUrl: String?,
    avatarModifier: Modifier,
    callId: String,
    acceptImmediately: Boolean,
    onOpenCall: (pairId: String, callId: String) -> Unit,
    onDismiss: () -> Unit,
    viewModel: IncomingCallPromptViewModel,
    recoveryInProgress: Boolean = false,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val matchesExpectedCall = state.call?.callId == callId
    var immediateAcceptConsumed by rememberSaveable(callId, acceptImmediately) {
        mutableStateOf(false)
    }

    LaunchedEffect(viewModel, context) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is IncomingCallPromptEffect.NavigateToCall -> onOpenCall(effect.pairId, effect.callId)
                is IncomingCallPromptEffect.ShowError -> {
                    Toast.makeText(context, effect.message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    LaunchedEffect(
        acceptImmediately,
        immediateAcceptConsumed,
        matchesExpectedCall,
        state.call?.callId,
        state.isResponding,
    ) {
        if (
            acceptImmediately &&
            !immediateAcceptConsumed &&
            matchesExpectedCall &&
            state.call != null &&
            !state.isResponding
        ) {
            immediateAcceptConsumed = true
            viewModel.onIntent(IncomingCallPromptIntent.Accept, expectedCallId = callId)
        }
    }
    LaunchedEffect(state.isReady, state.call?.callId, callId, state.isResponding, recoveryInProgress) {
        if (!state.isReady || state.isResponding || recoveryInProgress) return@LaunchedEffect
        when {
            state.call != null && !matchesExpectedCall -> onDismiss()
            state.call == null -> {
                delay(EXPECTED_CALL_RECOVERY_GRACE_MILLIS)
                onDismiss()
            }
        }
    }

    IncomingCallPrompt(
        partnerName = partnerName,
        partnerAvatarUrl = partnerAvatarUrl,
        avatarModifier = avatarModifier,
        enabled = state.call != null && matchesExpectedCall && !state.isResponding,
        onAccept = { viewModel.onIntent(IncomingCallPromptIntent.Accept, expectedCallId = callId) },
        onDecline = { viewModel.onIntent(IncomingCallPromptIntent.Decline, expectedCallId = callId) },
    )
}

private const val EXPECTED_CALL_RECOVERY_GRACE_MILLIS = 5_000L

@Composable
@SuppressLint("ModifierParameter")
internal fun IncomingCallPrompt(
    partnerName: String,
    partnerAvatarUrl: String?,
    avatarModifier: Modifier,
    enabled: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    VoiceCallScaffold(
        partnerName = partnerName,
        partnerAvatarUrl = partnerAvatarUrl,
        status = "语音来电",
        detail = "Purr 语音",
        avatarModifier = avatarModifier,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.Top,
        ) {
            IncomingCallAction(
                label = "拒绝",
                color = Color(0xFFE84B4B),
                enabled = enabled,
                onClick = onDecline,
            ) {
                Icon(Icons.Rounded.CallEnd, contentDescription = "拒绝来电", modifier = Modifier.size(34.dp))
            }
            IncomingCallAction(
                label = "接听",
                color = Color(0xFF35C86F),
                enabled = enabled,
                onClick = onAccept,
            ) {
                Icon(Icons.Rounded.Call, contentDescription = "接听来电", modifier = Modifier.size(34.dp))
            }
        }
    }
}

@Composable
private fun IncomingCallAction(
    label: String,
    color: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        val haptics = LocalHapticFeedback.current
        FilledIconButton(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onClick()
            },
            enabled = enabled,
            modifier = Modifier.size(76.dp),
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = color,
                contentColor = Color.White,
                disabledContainerColor = color.copy(alpha = 0.45f),
                disabledContentColor = Color.White.copy(alpha = 0.55f),
            ),
        ) { icon() }
        Text(
            text = label,
            // The button already announces the action; the caption is visual only.
            modifier = Modifier.clearAndSetSemantics {},
            style = MaterialTheme.typography.labelLarge,
            color = Color.White.copy(alpha = if (enabled) 0.9f else 0.5f),
            textAlign = TextAlign.Center,
        )
    }
}

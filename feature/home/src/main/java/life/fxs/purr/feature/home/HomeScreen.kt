package life.fxs.purr.feature.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.text.style.TextOverflow
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.flow.collect
import life.fxs.purr.core.designsystem.component.PurrPanel
import life.fxs.purr.core.designsystem.system.BatteryOptimizationIntents
import life.fxs.purr.core.designsystem.component.PurrAvatar
import life.fxs.purr.core.designsystem.component.PurrPrimaryButton
import life.fxs.purr.core.designsystem.component.PurrScreen
import life.fxs.purr.core.designsystem.component.PurrSectionTitle
import life.fxs.purr.core.designsystem.component.PurrSecondaryButton
import life.fxs.purr.core.designsystem.component.PurrStatusChip
import life.fxs.purr.core.model.CallSessionSummary

@Composable
fun HomeScreenRoute(
    onOpenCall: (HomeCallTarget) -> Unit,
    onOpenCallHistory: () -> Unit,
    onOpenSettings: () -> Unit,
    partnerAvatarModifier: Modifier = Modifier,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onIntent(HomeIntent.RefreshStatus)
        viewModel.onIntent(HomeIntent.CheckBatteryPrompt(BatteryOptimizationIntents.isIgnoring(context)))
    }

    LaunchedEffect(viewModel, context) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is HomeEffect.NavigateToCall -> onOpenCall(effect.target)
                is HomeEffect.ShowError -> Toast.makeText(context, effect.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    if (state.showBatteryPrompt) {
        AlertDialog(
            onDismissRequest = { viewModel.onIntent(HomeIntent.BatteryPromptDismissed) },
            title = { Text("允许后台运行") },
            text = { Text("为了在后台及时收到来电，请允许 Purr 不受电池优化限制。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.onIntent(HomeIntent.BatteryPromptAccepted)
                        try {
                            context.startActivity(BatteryOptimizationIntents.requestIntent(context, ignoring = false))
                        } catch (_: ActivityNotFoundException) {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            }
                        }
                    },
                ) { Text("去设置") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.onIntent(HomeIntent.BatteryPromptDismissed) }) { Text("以后再说") }
            },
        )
    }

    HomeScreen(
        state = state,
        onStartCall = { viewModel.onIntent(HomeIntent.StartCall) },
        onRefreshStatus = { viewModel.onIntent(HomeIntent.RefreshStatus) },
        onOpenCallHistory = onOpenCallHistory,
        onOpenSettings = onOpenSettings,
        partnerAvatarModifier = partnerAvatarModifier,
    )
}

@Composable
fun HomeScreen(
    state: HomeState,
    onStartCall: () -> Unit,
    onRefreshStatus: () -> Unit,
    onOpenCallHistory: () -> Unit,
    onOpenSettings: () -> Unit,
    partnerAvatarModifier: Modifier = Modifier,
) {
    val selfName = state.self?.displayName ?: "用户"
    val partnerName = state.partner?.displayName
        ?: if (state.hasLoadedStatus) "暂无配对对象" else "加载中…"

    PurrScreen {
        PurrSectionTitle(
            eyebrow = "首页",
            title = "你好，$selfName",
            subtitle = "",
            modifier = Modifier,
        )

        PurrPanel(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.34f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                PurrAvatar(
                    avatarUrl = state.partner?.avatarUrl,
                    contentDescription = "对方头像",
                    modifier = partnerAvatarModifier,
                    size = 64.dp,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = partnerName,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            PurrStatusChip(
                label = when (state.partnerPresenceOnline) {
                    true -> "对方在线"
                    false -> "对方离线"
                    null -> "对方状态未知"
                },
                detail = when {
                    state.isEndingCall -> "正在结束通话"
                    state.hasActiveCall -> "可继续通话"
                    state.isCallable -> "可发起通话"
                    else -> "暂不可通话"
                },
                accentColor = when (state.partnerPresenceOnline) {
                    true -> MaterialTheme.colorScheme.tertiary
                    false, null -> MaterialTheme.colorScheme.secondary
                },
            )
            // Refresh runs on every resume; animate the chip so the panel and everything
            // below it does not jump when it appears and disappears.
            AnimatedVisibility(visible = state.isLoading) {
                PurrStatusChip(
                    label = "刷新中",
                    accentColor = MaterialTheme.colorScheme.primary,
                )
            }
        }

        PurrPanel(title = "操作") {
            PurrPrimaryButton(
                text = when {
                    state.isStartingCall -> "正在准备通话..."
                    state.hasActiveCall -> "继续通话"
                    state.isEndingCall -> "正在结束通话"
                    state.isCallable -> "发起通话"
                    else -> "暂不可通话"
                },
                onClick = onStartCall,
                enabled = !state.isStartingCall && !state.isEndingCall &&
                    (state.hasActiveCall || state.isCallable),
            )
            PurrSecondaryButton(
                text = if (state.isLoading) "刷新中..." else "刷新状态",
                onClick = onRefreshStatus,
                enabled = !state.isLoading,
            )
            PurrSecondaryButton(
                text = "通话历史",
                onClick = onOpenCallHistory,
            )
            PurrSecondaryButton(
                text = "设置",
                onClick = onOpenSettings,
            )
        }

        state.lastSessionSummary?.let { summary ->
            LastSessionPanel(summary = summary)
        }
    }
}

@Composable
private fun LastSessionPanel(summary: CallSessionSummary) {
    PurrPanel(title = "最近一次通话") {
        PurrStatusChip(
            label = "时长",
            detail = summary.durationSeconds?.toReadableDuration() ?: "同步中",
            accentColor = MaterialTheme.colorScheme.primary,
        )
        PurrStatusChip(
            label = "录音",
            detail = if (summary.recordingActive) "已开启" else "未开启",
            accentColor = if (summary.recordingActive) {
                MaterialTheme.colorScheme.tertiary
            } else {
                MaterialTheme.colorScheme.secondary
            },
        )
        Text(
            text = "通话 #${summary.callId}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun Long.toReadableDuration(): String {
    val minutes = this / 60
    val seconds = this % 60
    return if (minutes > 0) {
        "${minutes}分${seconds}秒"
    } else {
        "${seconds}秒"
    }
}

package com.example.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.notifications.DoorbellNotificationHelper
import com.example.ui.viewmodel.NestInstantUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    uiState: NestInstantUiState,
    onPreferWebRtcChanged: (Boolean) -> Unit,
    onMuteOnStartChanged: (Boolean) -> Unit,
    onRtspBufferChanged: (Int) -> Unit,
    onShowStreamingDiagnosticsChanged: (Boolean) -> Unit,
    onDoorbellAlertsEnabledChanged: (Boolean) -> Unit = {},
    onSignOut: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var notificationsEnabled by remember {
        mutableStateOf(DoorbellNotificationHelper.areNotificationsEnabled(context))
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        notificationsEnabled = DoorbellNotificationHelper.areNotificationsEnabled(context)
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsEnabled = DoorbellNotificationHelper.areNotificationsEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("settings_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                        )
                    }
                },
                title = { Text(text = "Settings") },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 24.dp),
            ) {
                SectionHeader("Streaming")
                SwitchItem(
                    title = "Prefer WebRTC over RTSP",
                    subtitle = "Starts video faster on cameras that support both.",
                    checked = uiState.preferences.preferWebRtc,
                    onCheckedChange = onPreferWebRtcChanged,
                    testTag = "switch_prefer_webrtc",
                )
                SwitchItem(
                    title = "Mute audio on start",
                    subtitle = "Avoids feedback when you quickly check the front door.",
                    checked = uiState.preferences.muteOnStart,
                    onCheckedChange = onMuteOnStartChanged,
                    testTag = "switch_mute_on_start",
                )
                Text(
                    text = "RTSP playback buffer",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                )
                Column(modifier = Modifier.selectableGroup()) {
                    listOf(
                        Triple(100, "100 ms", "Lowest latency on strong Wi-Fi"),
                        Triple(150, "150 ms", "Balanced"),
                        Triple(400, "400 ms", "Smoother on weaker connections"),
                    ).forEach { (ms, label, subtitle) ->
                        val selected = uiState.preferences.rtspBufferMs == ms
                        ListItem(
                            headlineContent = { Text(label) },
                            supportingContent = { Text(subtitle) },
                            leadingContent = { RadioButton(selected = selected, onClick = null) },
                            modifier = Modifier
                                .selectable(
                                    selected = selected,
                                    onClick = { onRtspBufferChanged(ms) },
                                    role = Role.RadioButton,
                                )
                                .testTag("rtsp_buffer_$ms"),
                        )
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                SectionHeader("Doorbell notifications")
                SwitchItem(
                    title = "Doorbell ring alerts",
                    subtitle = "Notify this phone when someone rings, even when the app is closed.",
                    checked = uiState.preferences.doorbellAlertsEnabled,
                    onCheckedChange = onDoorbellAlertsEnabledChanged,
                    testTag = "switch_doorbell_alerts",
                )
                val pushRegistrationStatus = when {
                    !uiState.isPushAccountLinked -> "Pending sign-in"
                    !uiState.pushSyncError.isNullOrBlank() -> "Sync failed"
                    uiState.isPushSynced -> {
                        val count = uiState.syncedPushCameraCount
                        val noun = if (count == 1) "camera" else "cameras"
                        "Synced ($count $noun)"
                    }
                    else -> "Syncing…"
                }
                ListItem(
                    headlineContent = { Text("Alert registration") },
                    supportingContent = {
                        Text(
                            text = pushRegistrationStatus,
                            modifier = Modifier.testTag("push_registration_status"),
                        )
                    },
                )
                val pushError = uiState.pushSyncError
                if (!pushError.isNullOrBlank()) {
                    Text(
                        text = pushError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                            .testTag("push_sync_error_text"),
                    )
                }
                ListItem(
                    headlineContent = { Text("Notification permission") },
                    supportingContent = { Text(if (notificationsEnabled) "Enabled" else "Off or blocked") },
                )
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!notificationsEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        Button(
                            onClick = {
                                if (DoorbellNotificationHelper.hasNotificationPermission(context)) {
                                    runCatching {
                                        context.startActivity(
                                            DoorbellNotificationHelper.createOpenNotificationSettingsIntent(context)
                                        )
                                    }
                                } else {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            },
                            modifier = Modifier.testTag("enable_notifications_button"),
                        ) {
                            Text("Allow notifications")
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    DoorbellNotificationHelper.createOpenNotificationSettingsIntent(context)
                                )
                            }
                        },
                        modifier = Modifier.testTag("open_system_notification_settings_button"),
                    ) {
                        Text("Notification Settings")
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                SectionHeader("Advanced")
                SwitchItem(
                    title = "Show streaming diagnostics",
                    subtitle = "Show the protocol and startup time on camera feeds.",
                    checked = uiState.preferences.showStreamingDiagnostics,
                    onCheckedChange = onShowStreamingDiagnosticsChanged,
                    testTag = "switch_streaming_diagnostics",
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                SectionHeader("Account")
                ListItem(
                    headlineContent = { Text("Google account") },
                    supportingContent = { Text(uiState.verifiedAccountEmail ?: "Signed in with Google") },
                )
                OutlinedButton(
                    onClick = onSignOut,
                    enabled = !uiState.isSigningOut,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag("sign_out_button"),
                ) {
                    if (uiState.isSigningOut) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(ButtonDefaults.IconSize),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(modifier = Modifier.width(ButtonDefaults.IconSpacing))
                        Text(text = "Logging out…")
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Logout,
                            contentDescription = null,
                            modifier = Modifier.size(ButtonDefaults.IconSize),
                        )
                        Spacer(modifier = Modifier.width(ButtonDefaults.IconSpacing))
                        Text(text = "Log out")
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
    )
}

@Composable
private fun SwitchItem(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = null)
        },
        // The whole row toggles, as in system Settings.
        modifier = Modifier
            .toggleable(value = checked, onValueChange = onCheckedChange, role = Role.Switch)
            .testTag(testTag),
    )
}

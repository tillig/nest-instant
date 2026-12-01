package com.example.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.data.model.CameraDeviceType
import com.example.notifications.DoorbellNotificationHelper
import com.example.ui.viewmodel.NestInstantUiState
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    uiState: NestInstantUiState,
    onPreferWebRtcChanged: (Boolean) -> Unit,
    onMuteOnStartChanged: (Boolean) -> Unit,
    onRtspBufferChanged: (Int) -> Unit,
    onShowStreamingDiagnosticsChanged: (Boolean) -> Unit,
    onPubSubSubscriptionChanged: (String) -> Unit = {},
    onPubSubMonitorEnabledChanged: (Boolean) -> Unit = {},
    onTestPubSubConnection: () -> Unit = {},
    onSignOut: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showSignOutDialog by remember { mutableStateOf(false) }
    var notificationsEnabled by remember {
        mutableStateOf(DoorbellNotificationHelper.areNotificationsEnabled(context))
    }
    var testAlertFeedback by remember { mutableStateOf<String?>(null) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        notificationsEnabled = DoorbellNotificationHelper.areNotificationsEnabled(context)
        testAlertFeedback = if (notificationsEnabled) {
            "Notifications enabled for Doorbell Rings."
        } else {
            "Permission denied. Use System notification settings below to enable alerts."
        }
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
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("settings_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                        )
                    }
                },
                title = {
                    Text(
                        text = "Streaming & Account",
                        style = MaterialTheme.typography.headlineSmall,
                    )
                },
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
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(
                            text = "LATENCY OPTIMIZATIONS",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )

                        ToggleSettingRow(
                            title = "Prefer WebRTC over RTSP",
                            subtitle = "Uses direct peer-to-peer WebRTC signaling for sub-second video startup.",
                            checked = uiState.preferences.preferWebRtc,
                            onCheckedChange = onPreferWebRtcChanged,
                            testTag = "switch_prefer_webrtc",
                        )

                        ToggleSettingRow(
                            title = "Mute audio on start",
                            subtitle = "Avoids feedback loops when quickly checking your front door.",
                            checked = uiState.preferences.muteOnStart,
                            onCheckedChange = onMuteOnStartChanged,
                            testTag = "switch_mute_on_start",
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectableGroup(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "RTSP playback buffer (legacy cameras)",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            listOf(
                                Triple(100, "100 ms · Ultra-low latency", "Fastest startup on strong Wi-Fi"),
                                Triple(150, "150 ms · Fast", "Balanced startup speed and smoothness"),
                                Triple(400, "400 ms · Stable", "Extra buffering for weaker connections"),
                            ).forEach { (ms, label, subtitle) ->
                                val selected = uiState.preferences.rtspBufferMs == ms
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .selectable(
                                            selected = selected,
                                            onClick = { onRtspBufferChanged(ms) },
                                            role = Role.RadioButton,
                                        )
                                        .minimumInteractiveComponentSize()
                                        .padding(horizontal = 4.dp, vertical = 6.dp)
                                        .testTag("rtsp_buffer_$ms"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    RadioButton(
                                        selected = selected,
                                        onClick = null,
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.bodyLarge,
                                        )
                                        Text(
                                            text = subtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "DOORBELL NOTIFICATIONS",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )

                        DiagnosticRow(
                            label = "Phone Notification Permission",
                            value = if (notificationsEnabled) "Enabled" else "Off or blocked",
                        )

                        if (!notificationsEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            FilledTonalButton(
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
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("enable_notifications_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.NotificationsActive,
                                    contentDescription = null,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Enable Doorbell Notifications")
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
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("open_system_notification_settings_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Tune,
                                contentDescription = null,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Configure Phone Notification Settings")
                        }

                        FilledTonalButton(
                            onClick = {
                                if (!DoorbellNotificationHelper.areNotificationsEnabled(context) &&
                                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    !DoorbellNotificationHelper.hasNotificationPermission(context)
                                ) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    val doorbellName = uiState.cameras
                                        .firstOrNull { it.type == CameraDeviceType.DOORBELL }
                                        ?.displayName
                                        ?: "Front Doorbell"
                                    val posted = DoorbellNotificationHelper.showDoorbellRingNotification(
                                        context = context,
                                        cameraName = doorbellName,
                                        isTest = true,
                                    )
                                    testAlertFeedback = if (posted) {
                                        "Test doorbell alert sent to notification shade."
                                    } else {
                                        "Notifications are blocked in Android system settings."
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("test_doorbell_notification_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.NotificationsActive,
                                contentDescription = null,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Send Test Doorbell Alert")
                        }

                        testAlertFeedback?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }

                        val buildPubSubSub = uiState.configStatus.configuredPubSubSubscription
                        val isConfiguredViaBuild = buildPubSubSub.isNotBlank() &&
                            uiState.preferences.pubSubSubscription.isBlank()

                        if (isConfiguredViaBuild) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("pubsub_build_configured_row"),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                DiagnosticRow(
                                    label = "Pub/Sub Subscription",
                                    value = "Configured via build secret",
                                )
                                FilledTonalButton(
                                    onClick = onTestPubSubConnection,
                                    enabled = !uiState.isTestingPubSub,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("test_pubsub_button"),
                                ) {
                                    if (uiState.isTestingPubSub) {
                                        CircularProgressIndicator(
                                            modifier = Modifier
                                                .height(18.dp)
                                                .width(18.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Text("Test Pub/Sub Connection")
                                    }
                                }
                            }

                            ToggleSettingRow(
                                title = "Live Pub/Sub listener (while open)",
                                subtitle = "Long-polls your Google Cloud Pub/Sub subscription for doorbell rings and attaches snapshot thumbnails when supported.",
                                checked = uiState.preferences.pubSubMonitorEnabled,
                                onCheckedChange = onPubSubMonitorEnabledChanged,
                                testTag = "switch_pubsub_monitor",
                            )
                        } else {
                            var subscriptionDraft by remember(uiState.preferences.pubSubSubscription) {
                                mutableStateOf(uiState.preferences.pubSubSubscription)
                            }
                            val hasUnsavedPubSubChanges = subscriptionDraft.trim() != uiState.preferences.pubSubSubscription

                            OutlinedTextField(
                                value = subscriptionDraft,
                                onValueChange = { subscriptionDraft = it },
                                label = { Text("Google Cloud Pub/Sub Subscription") },
                                placeholder = { Text("projects/your-project/subscriptions/your-sub") },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("pubsub_subscription_input"),
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { onPubSubSubscriptionChanged(subscriptionDraft) },
                                    enabled = hasUnsavedPubSubChanges || subscriptionDraft.isNotBlank(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("save_pubsub_subscription_button"),
                                ) {
                                    Text("Save Path")
                                }

                                FilledTonalButton(
                                    onClick = {
                                        if (hasUnsavedPubSubChanges) {
                                            onPubSubSubscriptionChanged(subscriptionDraft)
                                        }
                                        onTestPubSubConnection()
                                    },
                                    enabled = !uiState.isTestingPubSub,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("test_pubsub_button"),
                                ) {
                                    if (uiState.isTestingPubSub) {
                                        CircularProgressIndicator(
                                            modifier = Modifier
                                                .height(18.dp)
                                                .width(18.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Text("Test Pub/Sub")
                                    }
                                }
                            }

                            ToggleSettingRow(
                                title = "Live Pub/Sub listener (while open)",
                                subtitle = "Long-polls your Google Cloud Pub/Sub subscription for doorbell rings and attaches snapshot thumbnails when supported.",
                                checked = uiState.preferences.pubSubMonitorEnabled,
                                onCheckedChange = { enabled ->
                                    if (hasUnsavedPubSubChanges && subscriptionDraft.isNotBlank()) {
                                        onPubSubSubscriptionChanged(subscriptionDraft)
                                    }
                                    onPubSubMonitorEnabledChanged(enabled)
                                },
                                testTag = "switch_pubsub_monitor",
                            )
                        }

                        uiState.pubSubStatusMessage?.let { status ->
                            Text(
                                text = status,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (status.startsWith("Connected") || status.startsWith("Listening")) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.testTag("pubsub_status_text"),
                            )
                        }

                        Text(
                            text = "How alerts work: NestInstant pulls real doorbell ring events and snapshots (on Nest Hello / RTSP doorbells) from Pub/Sub while the app is open. Set NEST_PUBSUB_SUBSCRIPTION as a build secret in GitHub/.env to preconfigure it without typing it here. Google's Nest SDM API does not include Familiar Face names, and battery/newer WebRTC-only doorbells do not provide snapshot images.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "ACCOUNT & PROJECT",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        DiagnosticRow(
                            label = "Google Account",
                            value = uiState.verifiedAccountEmail ?: "Nest OAuth Session",
                        )
                        DiagnosticRow(
                            label = "Device Access Project",
                            value = uiState.configStatus.projectId.ifBlank { "Not configured" },
                        )
                        DiagnosticRow(
                            label = "Cached Cameras",
                            value = "${uiState.cameras.size} device(s)",
                        )
                        val expiryText = uiState.tokenExpiresAtEpochMs?.let { ts ->
                            DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ts))
                        } ?: "Pending"
                        DiagnosticRow(
                            label = "Token Auto-Refresh Window",
                            value = expiryText,
                        )
                    }
                }

                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "ADVANCED",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        ToggleSettingRow(
                            title = "Show streaming diagnostics",
                            subtitle = "Display live connection protocol (WebRTC or RTSP) and startup time in milliseconds on camera feeds.",
                            checked = uiState.preferences.showStreamingDiagnostics,
                            onCheckedChange = onShowStreamingDiagnosticsChanged,
                            testTag = "switch_streaming_diagnostics",
                        )
                    }
                }

                OutlinedButton(
                    onClick = { showSignOutDialog = true },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("sign_out_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Logout,
                        contentDescription = null,
                    )
                    Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                    Text(text = "Disconnect Nest Account")
                }
            }
        }
    }

    if (showSignOutDialog) {
        AlertDialog(
            onDismissRequest = { showSignOutDialog = false },
            title = { Text("Disconnect Google Nest?") },
            text = {
                Text("This clears your encrypted OAuth tokens and cached camera topology from this device.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSignOutDialog = false
                        onSignOut()
                    },
                    modifier = Modifier.testTag("confirm_sign_out_button"),
                ) {
                    Text("Disconnect", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showSignOutDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun ToggleSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
        )
    }
}

@Composable
private fun DiagnosticRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

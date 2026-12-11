package tw.kevinzhang.moneylook.ui.home

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tw.kevinzhang.core.data.model.InstalledExtension

class BackgroundSyncRequester internal constructor(
    /** Asks for confirmation, then syncs every configured bank. */
    val requestAll: () -> Unit,
    val request: (InstalledExtension) -> Unit,
)

/** Confirmation and notification-permission flow shared by the home and bank pages. */
@Composable
fun rememberBackgroundSyncRequester(viewModel: HomeViewModel): BackgroundSyncRequester {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    var showSyncDialog by remember { mutableStateOf(false) }
    var pendingSyncAction by remember { mutableStateOf<PendingSyncAction?>(null) }
    var showNotificationSettingsDialog by remember { mutableStateOf(false) }
    var awaitingNotificationSettingsReturn by remember { mutableStateOf(false) }

    fun enqueueSync(action: PendingSyncAction) {
        when (action) {
            is PendingSyncAction.Single -> viewModel.sync(action.extension)
            PendingSyncAction.All -> viewModel.syncAll()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = pendingSyncAction
        if (granted && currentBackgroundSyncNotificationAccess(context) == BackgroundSyncNotificationAccess.ALLOWED) {
            pendingSyncAction = null
            action?.let(::enqueueSync)
        } else {
            showNotificationSettingsDialog = true
        }
    }

    fun requestBackgroundSync(action: PendingSyncAction) {
        when (currentBackgroundSyncNotificationAccess(context)) {
            BackgroundSyncNotificationAccess.ALLOWED -> enqueueSync(action)
            BackgroundSyncNotificationAccess.REQUEST_RUNTIME_PERMISSION -> {
                pendingSyncAction = action
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            BackgroundSyncNotificationAccess.OPEN_NOTIFICATION_SETTINGS -> {
                pendingSyncAction = action
                showNotificationSettingsDialog = true
            }
        }
    }

    DisposableEffect(lifecycleOwner, awaitingNotificationSettingsReturn) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && awaitingNotificationSettingsReturn) {
                awaitingNotificationSettingsReturn = false
                coroutineScope.launch {
                    repeat(20) {
                        if (currentBackgroundSyncNotificationAccess(context) ==
                            BackgroundSyncNotificationAccess.ALLOWED
                        ) {
                            pendingSyncAction?.let(::enqueueSync)
                            pendingSyncAction = null
                            return@launch
                        }
                        delay(250)
                    }
                    showNotificationSettingsDialog = true
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (showSyncDialog) {
        AlertDialog(
            onDismissRequest = { showSyncDialog = false },
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text("全部同步") },
            text = { Text("將同時重新登入並同步所有已設定帳密的銀行，確定要繼續？") },
            confirmButton = {
                TextButton(onClick = {
                    requestBackgroundSync(PendingSyncAction.All)
                    showSyncDialog = false
                }) { Text("同步") }
            },
            dismissButton = {
                TextButton(onClick = { showSyncDialog = false }) { Text("取消") }
            },
        )
    }

    if (showNotificationSettingsDialog) {
        AlertDialog(
            onDismissRequest = {
                pendingSyncAction = null
                showNotificationSettingsDialog = false
            },
            title = { Text("需要開啟通知") },
            text = { Text("背景同步需要顯示執行中的通知。請在系統設定開啟 Moneylook 通知後再試一次。") },
            confirmButton = {
                TextButton(onClick = {
                    showNotificationSettingsDialog = false
                    awaitingNotificationSettingsReturn = true
                    context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    })
                }) { Text("前往設定") }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingSyncAction = null
                    showNotificationSettingsDialog = false
                }) { Text("取消") }
            },
        )
    }

    return BackgroundSyncRequester(
        requestAll = { showSyncDialog = true },
        request = { requestBackgroundSync(PendingSyncAction.Single(it)) },
    )
}

private sealed interface PendingSyncAction {
    data class Single(val extension: InstalledExtension) : PendingSyncAction
    data object All : PendingSyncAction
}

private fun currentBackgroundSyncNotificationAccess(context: Context): BackgroundSyncNotificationAccess =
    backgroundSyncNotificationAccess(
        sdkInt = Build.VERSION.SDK_INT,
        runtimePermissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED,
        appNotificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled(),
    )

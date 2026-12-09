/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.components.ErrorBanner
import com.openappslabs.sync.ui.components.SnackbarBar
import com.openappslabs.sync.ui.nav.NavigationSidebar
import com.openappslabs.sync.ui.screens.AppsScreen
import com.openappslabs.sync.ui.screens.ClipboardScreen
import com.openappslabs.sync.ui.screens.DashboardScreen
import com.openappslabs.sync.ui.screens.DevicesScreen
import com.openappslabs.sync.ui.screens.NotificationsScreen
import com.openappslabs.sync.ui.screens.PairingDialog
import com.openappslabs.sync.ui.screens.SettingsScreen
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.AtenaTheme
import com.openappslabs.sync.ui.theme.Spacing
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Shell: adaptive navigation on the left, one screen on the right, dialogs and
 * snackbar on top. The daemon keeps running when the window closes; this
 * composable only owns the view state.
 */
@Composable
fun SyncUiApp() {
    val scope = rememberCoroutineScope()
    val state = remember { SyncUiState(scope = scope) }
    DisposableEffect(Unit) {
        state.start()
        onDispose { state.stop() }
    }

    AtenaTheme(state.themeMode) {
        val colors = Atena.colors
        BoxWithConstraints(Modifier.fillMaxSize().background(colors.background)) {
            val compact = maxWidth < 900.dp
            Row(Modifier.fillMaxSize()) {
                NavigationSidebar(
                    current = state.destination,
                    onSelect = { state.open(it) },
                    compact = compact,
                    daemonOnline = state.daemonOnline,
                    version = state.status.version,
                    pendingRequests = state.pendingRequestCount
                )
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    if (!state.daemonOnline) {
                        Box(Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)) {
                            ErrorBanner(
                                "Serviço local indisponível. Os dados na tela podem estar desatualizados.",
                                onRetry = { scope.launch { state.refresh() } }
                            )
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxSize()) {
                        when (state.destination) {
                            Destination.Home -> DashboardScreen(state)
                            Destination.Devices -> DevicesScreen(state)
                            Destination.Clipboard -> ClipboardScreen(state)
                            Destination.Notifications -> NotificationsScreen(state)
                            Destination.Apps -> AppsScreen(state)
                            Destination.Settings -> SettingsScreen(state)
                        }
                    }
                }
            }

            state.actionMessage?.let { message ->
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = Spacing.xl)
                ) {
                    SnackbarBar(message)
                }
            }
        }

        if (state.pairingOpen) {
            PairingDialog(state)
        }

        LaunchedEffect(state.actionMessage) {
            if (state.actionMessage != null) {
                delay(2_600)
                state.clearActionMessage()
            }
        }
    }
}

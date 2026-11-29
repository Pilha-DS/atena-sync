/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.openappslabs.sync.ui.theme.SyncUiTheme
import kotlin.io.path.Path

fun main() = application {
    val kdeglobals = Path(
        System.getenv("XDG_CONFIG_HOME")
            ?: (System.getProperty("user.home") + "/.config")
    ).resolve("kdeglobals")

    Window(
        onCloseRequest = ::exitApplication,
        title = "Atena Sync",
        state = rememberWindowState(size = DpSize(980.dp, 680.dp)),
        icon = painterResource("icons/atena-sync.png")
    ) {
        SyncUiTheme(file = kdeglobals) {
            SyncUiApp()
        }
    }
}

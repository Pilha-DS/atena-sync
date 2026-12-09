/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/**
 * Linear icon set used by every screen. Built from SVG path data so the app
 * ships no extra icon dependency and the strokes stay consistent (24dp box,
 * 1.7 stroke, round caps).
 */
object AtIcons {
    val Home = icon("home", "M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z")
    val Devices = icon("devices", "M2 4h15v11H2zM6 20h9M10 15v5M17 9h5v12h-5z")
    val Clipboard = icon("clipboard", "M5 5h14v16H5zM9 2h6v5H9zM9 12h6M9 16h6")
    val Bell = icon(
        "bell",
        "M18 8a6 6 0 1 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9M13.7 21a2 2 0 0 1-3.4 0"
    )
    val Apps = icon("apps", "M12 3l9 5-9 5-9-5 9-5zM3 12l9 5 9-5M3 16l9 5 9-5")
    val Settings = icon(
        "settings",
        "M12 4a8 8 0 1 0 0 16 8 8 0 0 0 0-16zM12 2v2M12 20v2M2 12h2M20 12h2" +
            "M5 5l1.4 1.4M17.6 17.6L19 19M5 19l1.4-1.4M17.6 6.4L19 5" +
            "M12 9.5a2.5 2.5 0 1 0 0 5 2.5 2.5 0 0 0 0-5z"
    )
    val ChevronRight = icon("chevronRight", "M9 5l7 7-7 7")
    val ChevronLeft = icon("chevronLeft", "M15 5l-7 7 7 7")
    val ChevronDown = icon("chevronDown", "M5 9l7 7 7-7")
    val Copy = icon("copy", "M9 9h11v11H9zM5 15H4V4h11v1")
    val Check = icon("check", "M4 12l5 5L20 6")
    val Close = icon("close", "M6 6l12 12M18 6L6 18")
    val Search = icon("search", "M11 4a7 7 0 1 0 0 14 7 7 0 0 0 0-14zM20 20l-4.2-4.2")
    val Refresh = icon("refresh", "M20 12a8 8 0 1 1-2.3-5.6M20 3v5h-5")
    val Send = icon("send", "M21 3L3 10l7 3 3 7 8-17z")
    val Trash = icon("trash", "M4 7h16M9 7V4h6v3M6 7l1 14h10l1-14")
    val Info = icon("info", "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18zM12 11v6M12 7h.01")
    val Alert = icon("alert", "M12 3l9 17H3zM12 9v5M12 17h.01")
    val Lock = icon("lock", "M6 11h12v10H6zM9 11V8a3 3 0 0 1 6 0v3")
    val Image = icon("image", "M4 4h16v16H4zM4 16l4-4 4 4 2-2 6 6M15 9h.01")
    val File = icon("file", "M13 3H6v18h12V8zM13 3v5h5")
    val Text = icon("text", "M5 5h14M5 12h14M5 19h9")
    val Wifi = icon("wifi", "M5 12a10 10 0 0 1 14 0M8 15.5a6 6 0 0 1 8 0M12 19h.01")
    val Laptop = icon("laptop", "M4 5h16v10H4zM2 19h20")
    val Phone = icon("phone", "M7 2h10v20H7zM10 18h4")
    val Link = icon(
        "link",
        "M9.5 14.5a4 4 0 0 0 5.7 0l3-3a4 4 0 0 0-5.7-5.7L11 7.3" +
            "M14.5 9.5a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1.5-1.5"
    )
    val ArrowUp = icon("arrowUp", "M12 19V5M6 11l6-6 6 6")
    val ArrowDown = icon("arrowDown", "M12 5v14M6 13l6 6 6-6")
    val Gauge = icon("gauge", "M3 12h4l2-5 3 10 2-5h7")
    val Shield = icon("shield", "M12 3l8 3v6c0 5-4 8-8 9-4-1-8-4-8-9V6z")
    val Power = icon("power", "M12 3v9M7 6a8 8 0 1 0 10 0")
    val Eye = icon(
        "eye",
        "M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12zM12 9a3 3 0 1 0 0 6 3 3 0 0 0 0-6z"
    )
    val EyeOff = icon(
        "eyeOff",
        "M3 3l18 18M10.6 6.2A9.6 9.6 0 0 1 22 12s-1.3 2.6-3.7 4.4" +
            "M6.4 7.6C4 9.4 2 12 2 12s3.5 7 10 7c1.6 0 3-.4 4.3-1M9.9 9.9a3 3 0 0 0 4.2 4.2"
    )
    val Plus = icon("plus", "M12 5v14M5 12h14")
    val Folder = icon("folder", "M3 6h6l2 3h10v11H3z")
    val Dots = icon("dots", "M12 6h.01M12 12h.01M12 18h.01")
    val Lan = icon(
        "lan",
        "M12 3a2.5 2.5 0 1 0 0 5 2.5 2.5 0 0 0 0-5zM12 8v6" +
            "M5 21a2.5 2.5 0 1 0 0-5 2.5 2.5 0 0 0 0 5zM19 21a2.5 2.5 0 1 0 0-5 2.5 2.5 0 0 0 0 5z" +
            "M5 16v-2h14v2"
    )
    val Server = icon("server", "M4 4h16v6H4zM4 14h16v6H4zM8 7h.01M8 17h.01")
    val Sync = icon("sync", "M4 12a8 8 0 0 1 14-5M18 3v4h-4M20 12a8 8 0 0 1-14 5M6 21v-4h4")

    private fun icon(name: String, pathData: String): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).addPath(
            pathData = PathParser().parsePathString(pathData).toNodes(),
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.7f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ).build()
}

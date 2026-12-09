/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui.nav

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.Destination
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.ButtonShape
import com.openappslabs.sync.ui.theme.IconShape
import com.openappslabs.sync.ui.theme.Motion
import com.openappslabs.sync.ui.theme.Spacing

private data class NavItem(
    val destination: Destination,
    val label: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector
)

private val navItems = listOf(
    NavItem(Destination.Home, "Início", AtIcons.Home),
    NavItem(Destination.Devices, "Dispositivos", AtIcons.Devices),
    NavItem(Destination.Clipboard, "Clipboard", AtIcons.Clipboard),
    NavItem(Destination.Notifications, "Notificações", AtIcons.Bell),
    NavItem(Destination.Apps, "Apps", AtIcons.Apps),
    NavItem(Destination.Settings, "Ajustes", AtIcons.Settings)
)

/**
 * Adaptive navigation: full labels when there is room, icon rail when the
 * window is narrow. Same destinations in both shapes.
 */
@Composable
fun NavigationSidebar(
    current: Destination,
    onSelect: (Destination) -> Unit,
    compact: Boolean,
    daemonOnline: Boolean,
    version: String,
    pendingRequests: Int
) {
    val colors = Atena.colors
    Column(
        Modifier
            .width(if (compact) 78.dp else 236.dp)
            .fillMaxHeight()
            .background(colors.surface)
            .padding(horizontal = if (compact) 8.dp else 12.dp, vertical = Spacing.lg)
    ) {
        if (compact) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Logo()
            }
        } else {
            Row(
                Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Logo()
                Column {
                    Text(
                        "Atena Sync",
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "Console local",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted
                    )
                }
            }
        }
        Spacer(Modifier.height(Spacing.lg))
        navItems.forEach { item ->
            NavButton(
                item = item,
                selected = current == item.destination,
                compact = compact,
                badge = if (item.destination == Destination.Devices) pendingRequests else 0,
                onClick = { onSelect(item.destination) }
            )
            Spacer(Modifier.height(2.dp))
        }
        Spacer(Modifier.weight(1f))
        if (!compact) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(ButtonShape)
                    .background(colors.background)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (daemonOnline) colors.success else colors.error)
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        if (daemonOnline) "Serviço local online" else "Serviço indisponível",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.text
                    )
                    if (version.isNotBlank()) {
                        Text("v$version", style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
                    }
                }
            }
        } else {
            Box(
                Modifier.fillMaxWidth().padding(bottom = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (daemonOnline) colors.success else colors.error)
                )
            }
        }
    }
}

@Composable
private fun Logo() {
    val colors = Atena.colors
    Box(
        Modifier.size(40.dp).clip(IconShape).background(colors.primary),
        contentAlignment = Alignment.Center
    ) {
        Icon(AtIcons.Sync, "Atena Sync", tint = colors.onPrimary, modifier = Modifier.size(22.dp))
    }
}

@Composable
private fun NavButton(
    item: NavItem,
    selected: Boolean,
    compact: Boolean,
    badge: Int,
    onClick: () -> Unit
) {
    val colors = Atena.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background by animateColorAsState(
        targetValue = when {
            selected -> colors.primaryContainer
            hovered -> colors.surfaceAlt
            else -> Color.Transparent
        },
        animationSpec = tween(Motion.fast),
        label = "nav-bg"
    )
    val content = if (selected) colors.accentText else if (hovered) colors.text else colors.textMuted

    if (compact) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(ButtonShape)
                .background(background)
                .hoverable(interaction)
                .clickable { onClick() }
                .padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(contentAlignment = Alignment.TopEnd) {
                Icon(item.icon, item.label, tint = content, modifier = Modifier.size(21.dp))
                if (badge > 0) Badge(badge, offsetX = 10.dp)
            }
            Spacer(Modifier.height(3.dp))
            Text(
                item.label,
                style = MaterialTheme.typography.labelSmall,
                color = content,
                maxLines = 1
            )
        }
    } else {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(ButtonShape)
                .background(background)
                .hoverable(interaction)
                .clickable { onClick() }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp)
        ) {
            Icon(item.icon, item.label, tint = content, modifier = Modifier.size(19.dp))
            Text(
                item.label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = content,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (badge > 0) Badge(badge)
        }
    }
}

@Composable
private fun Badge(count: Int, offsetX: androidx.compose.ui.unit.Dp = 0.dp) {
    val colors = Atena.colors
    Box(
        Modifier
            .padding(start = offsetX)
            .height(18.dp)
            .width(if (count > 9) 22.dp else 18.dp)
            .clip(CircleShape)
            .background(colors.primary),
        contentAlignment = Alignment.Center
    ) {
        Text(
            if (count > 9) "9+" else "$count",
            style = MaterialTheme.typography.labelSmall,
            color = colors.onPrimary
        )
    }
}

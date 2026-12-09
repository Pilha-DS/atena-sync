/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.LinkDto
import com.openappslabs.sync.ui.PeerDto
import com.openappslabs.sync.ui.deviceIcon
import com.openappslabs.sync.ui.deviceKindLabel
import com.openappslabs.sync.ui.humanLane
import com.openappslabs.sync.ui.theme.Atena

/**
 * One paired device. Only what fits a glance: name, kind, lane, latency and
 * both directions. IP, port and identifiers live in the detail screen.
 */
@Composable
fun DeviceCard(
    peer: PeerDto,
    link: LinkDto?,
    online: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: @Composable (() -> Unit)? = null
) {
    val colors = Atena.colors
    val directions = link?.directions
    AtCard(modifier.fillMaxWidth(), padding = 14.dp, onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(
                deviceIcon(peer.deviceName.ifBlank { peer.deviceId }),
                tone = if (online) Tone.Accent else Tone.Neutral
            )
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        peer.deviceName.ifBlank { peer.deviceId.take(8) },
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    StatusPill(
                        if (online) "Conectado" else "Offline",
                        if (online) Tone.Success else Tone.Neutral
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    buildString {
                        append(deviceKindLabel(peer.deviceName))
                        if (online && link != null) {
                            append(" · ")
                            append(humanLane(link.kind))
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (online) {
                    Spacer(Modifier.height(4.dp))
                    TransferMetrics(
                        latencyMs = directions?.outbound?.latencyMs ?: link?.latencyMs,
                        upBytesPerSec = directions?.outbound?.bytesPerSec,
                        downBytesPerSec = directions?.inbound?.bytesPerSec
                    )
                }
            }
            if (trailing != null) {
                trailing()
            } else {
                Icon(
                    AtIcons.ChevronRight,
                    null,
                    tint = colors.textMuted,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

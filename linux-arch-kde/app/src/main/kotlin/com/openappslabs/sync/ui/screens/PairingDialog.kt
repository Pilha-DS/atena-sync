/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.SyncUiState
import com.openappslabs.sync.ui.components.AtButton
import com.openappslabs.sync.ui.components.AtCard
import com.openappslabs.sync.ui.components.AtDialog
import com.openappslabs.sync.ui.components.AtIcons
import com.openappslabs.sync.ui.components.AtTextField
import com.openappslabs.sync.ui.components.ButtonVariant
import com.openappslabs.sync.ui.components.CardDivider
import com.openappslabs.sync.ui.components.DialogHeader
import com.openappslabs.sync.ui.components.EmptyState
import com.openappslabs.sync.ui.components.FilterChip
import com.openappslabs.sync.ui.components.IconBadge
import com.openappslabs.sync.ui.components.StatusPill
import com.openappslabs.sync.ui.components.TokenBox
import com.openappslabs.sync.ui.components.Tone
import com.openappslabs.sync.ui.deviceIcon
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing

/**
 * Pairing flow. Keeps the existing shared-token semantics: both devices end up
 * with the same token, so nothing about the protocol changes here.
 */
@Composable
fun PairingDialog(state: SyncUiState) {
    if (!state.pairingOpen) return
    var tab by remember { mutableStateOf(0) }
    val colors = Atena.colors

    AtDialog(onDismiss = { state.pairingOpen = false }) {
        DialogHeader(
            title = "Vincular dispositivo",
            subtitle = "Descoberta automática ou token compartilhado",
            onClose = { state.pairingOpen = false }
        )
        Spacer(Modifier.height(Spacing.lg))

        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            FilterChip("Descoberta automática", tab == 0) { tab = 0 }
            FilterChip("Pareamento manual", tab == 1) { tab = 1 }
        }
        Spacer(Modifier.height(Spacing.md))

        if (tab == 0) {
            val nearby = state.pair.nearby.filter { !it.paired }
            if (nearby.isEmpty()) {
                EmptyState(
                    icon = AtIcons.Wifi,
                    title = "Nenhum dispositivo visível",
                    hint = "Abra o Atena Sync no outro aparelho, mantenha os dois na mesma rede e tente de novo. " +
                        "Você também pode usar o pareamento manual."
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    nearby.forEach { peer ->
                        AtCard(Modifier.fillMaxWidth(), padding = 12.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconBadge(deviceIcon(peer.deviceName), tone = Tone.Accent, size = 34.dp)
                                Spacer(Modifier.size(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        peer.deviceName.ifBlank { peer.deviceId.take(8) },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = colors.text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        "${peer.host}:${peer.port}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textMuted
                                    )
                                }
                                AtButton(
                                    "Pedir pareamento",
                                    { state.linkDevice(peer.deviceId) },
                                    variant = ButtonVariant.Secondary,
                                    enabled = !state.busy
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(Spacing.sm))
                Text(
                    "O outro aparelho recebe a solicitação e precisa aceitar.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted
                )
            }
        } else {
            Text(
                "Token deste dispositivo",
                style = MaterialTheme.typography.labelMedium,
                color = colors.textMuted
            )
            Spacer(Modifier.height(6.dp))
            TokenBox(
                token = state.setup.token,
                revealed = state.tokenRevealed,
                onToggleReveal = { state.tokenRevealed = !state.tokenRevealed },
                onCopy = { state.copyLocalToken() }
            )
            Spacer(Modifier.height(Spacing.sm))
            Text(
                "Os dois aparelhos usam o mesmo token. Ele é um segredo: só revele quando precisar copiar.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted
            )
            Spacer(Modifier.height(Spacing.md))
            CardDivider()
            Spacer(Modifier.height(Spacing.md))
            AtTextField(
                value = state.manualToken,
                onValueChange = { state.manualToken = it },
                label = "Token do outro dispositivo",
                placeholder = "Cole aqui o token do outro aparelho",
                mono = true
            )
            Spacer(Modifier.height(Spacing.md))
            Row(verticalAlignment = Alignment.CenterVertically) {
                AtButton(
                    "Aplicar token",
                    { state.applyManualToken() },
                    enabled = !state.busy && state.manualToken.trim().length >= 8,
                    icon = AtIcons.Check
                )
                Spacer(Modifier.size(Spacing.sm))
                if (state.manualToken.isNotBlank() && state.manualToken.trim().length < 8) {
                    StatusPill("Muito curto", Tone.Warning)
                }
            }
            Spacer(Modifier.height(Spacing.sm))
            Text(
                "Depois de aplicar, os pedidos de pareamento usam este token. Toque em Pedir pareamento " +
                    "na descoberta automática para o outro aparelho aceitar.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted
            )
        }
    }
}

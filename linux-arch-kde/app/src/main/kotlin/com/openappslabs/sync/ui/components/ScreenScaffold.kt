/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openappslabs.sync.ui.theme.Atena
import com.openappslabs.sync.ui.theme.Spacing

/**
 * Common page frame: back button, title, subtitle, actions and a lazy body.
 * Every screen goes through here so the header-to-content gap and the maximum
 * content width stay identical across the app.
 */
@Composable
fun ScreenScaffold(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    contentMaxWidth: Dp = 1080.dp,
    actions: (@Composable RowScope.() -> Unit)? = null,
    content: LazyListScope.() -> Unit
) {
    val colors = Atena.colors
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val horizontal = if (maxWidth < 720.dp) 16.dp else 28.dp
        LazyColumn(
            Modifier
                .widthIn(max = contentMaxWidth)
                .fillMaxSize()
                .align(Alignment.TopCenter),
            contentPadding = PaddingValues(horizontal = horizontal, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            item(key = "page-header") {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    if (onBack != null) {
                        AtIconButton(AtIcons.ChevronLeft, "Voltar", onBack)
                    }
                    androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.headlineSmall, color = colors.text)
                        if (!subtitle.isNullOrBlank()) {
                            Spacer(Modifier.height(3.dp))
                            Text(
                                subtitle,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textMuted
                            )
                        }
                    }
                    if (actions != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                            content = actions
                        )
                    }
                }
            }
            content()
        }
    }
}

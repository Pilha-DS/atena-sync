/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

private val STREAM_COLORS = mapOf(
    "jotter" to Color(0xFF3DAEE9),
    "agenda" to Color(0xFF27AE60),
    "agenda-timers" to Color(0xFFF39C12)
)

@Composable
fun SyncHistoryChart(
    samples: List<SyncHistorySampleDto>,
    modifier: Modifier = Modifier
        .fillMaxWidth()
        .height(280.dp)
) {
    val grid = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)

    Canvas(modifier = modifier.fillMaxSize()) {
        val padL = 24f
        val padR = 16f
        val padT = 16f
        val padB = 28f
        val w = size.width - padL - padR
        val h = size.height - padT - padB
        if (w <= 0f || h <= 0f) return@Canvas

        // baseline grid
        for (i in 0..4) {
            val y = padT + h * i / 4f
            drawLine(grid, Offset(padL, y), Offset(padL + w, y), strokeWidth = 1f)
        }

        if (samples.isEmpty()) {
            return@Canvas
        }

        val tMin = samples.minOf { it.t }.toFloat()
        val tMax = samples.maxOf { it.t }.toFloat().coerceAtLeast(tMin + 1f)
        val byStream = samples.groupBy { it.stream }

        // Cumulative count per stream over time → y = activity intensity (0..n)
        for ((stream, streamSamples) in byStream) {
            val color = STREAM_COLORS[stream] ?: muted
            val ordered = streamSamples.sortedBy { it.t }
            if (ordered.isEmpty()) continue
            var score = 0f
            val points = ordered.map { sample ->
                if (sample.ok) {
                    score += 1f + (sample.pushed + sample.pulled).coerceAtMost(20) * 0.05f
                } else {
                    score = (score - 0.5f).coerceAtLeast(0f)
                }
                val x = padL + ((sample.t - tMin) / (tMax - tMin)) * w
                sample.t to (x to score)
            }
            val maxScore = points.maxOf { it.second.second }.coerceAtLeast(1f)
            val path = Path()
            points.forEachIndexed { index, (_, xy) ->
                val (x, rawY) = xy
                val y = padT + h - (rawY / maxScore) * h
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, color, style = Stroke(width = 3f, cap = StrokeCap.Round))
            // dots for failures
            ordered.forEach { sample ->
                if (!sample.ok) {
                    val x = padL + ((sample.t - tMin) / (tMax - tMin)) * w
                    drawCircle(Color(0xFFE74C3C), radius = 4f, center = Offset(x, padT + 8f))
                }
            }
        }
    }
}

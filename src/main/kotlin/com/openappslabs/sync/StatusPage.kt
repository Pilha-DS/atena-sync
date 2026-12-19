/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Server-rendered status page for the loopback API (auto-refresh + pairing actions). */
object StatusPage {
    private val clock = DateTimeFormatter.ofPattern("dd MMM yyyy · HH:mm:ss")
        .withZone(ZoneId.systemDefault())

    fun render(status: StatusResponse): String {
        val preferred = status.preferredLink?.let { id ->
            val link = status.links.firstOrNull { it.id == id }
            if (link == null) id else "${link.kind} · ${link.label.ifBlank { link.id }}"
        } ?: "nenhum"

        val apps = if (status.apps.isEmpty()) {
            "<p class=\"muted\">Nenhum app sincronizou desde que o daemon subiu.</p>"
        } else {
            status.apps.joinToString("") { app ->
                """
                <div class="row">
                  <strong>${esc(streamLabel(app.stream))}</strong>
                  <span>${esc(app.deviceName)}</span>
                  <span class="muted">${app.lastPushed}↑ ${app.lastPulled}↓ · ${fmt(app.lastSyncAt)}</span>
                </div>
                """.trimIndent()
            }
        }

        val streams = status.streams.joinToString("") { stream ->
            val state = when {
                stream.lastSyncAt <= 0L -> "ainda não"
                stream.lastOk -> "ok"
                else -> "falhou"
            }
            val via = when {
                stream.lastVia.isBlank() -> "—"
                stream.lastTarget.isBlank() -> stream.lastVia
                else -> "${stream.lastVia} → ${stream.lastTarget}"
            }
            val reason = if (!stream.lastOk && stream.lastError.isNotBlank()) {
                """<span class="error">${esc(stream.lastError)}</span>"""
            } else {
                ""
            }
            """
            <div class="row">
              <strong>${esc(streamLabel(stream.id))}</strong>
              <span class="${if (stream.lastOk && stream.lastSyncAt > 0L) "ok" else "muted"}">$state</span>
              <span class="muted">${esc(via)} · ${fmt(stream.lastSyncAt)}</span>
              $reason
            </div>
            """.trimIndent()
        }

        val moduleRows = if (status.modules.isEmpty()) {
            "<p class=\"muted\">Nenhum módulo registrado.</p>"
        } else {
            status.modules.joinToString("") { module ->
                val stateClass = when (module.state) {
                    "ACTIVE" -> "ok"
                    "FAILED" -> "error"
                    "STANDBY", "WAITING", "STARTING" -> "warn"
                    else -> "muted"
                }
                val detail = buildString {
                    append(esc(module.state))
                    if (module.reason.isNotBlank()) append(" · ").append(esc(module.reason))
                    if (module.activations > 0) append(" · ").append(module.activations).append("x")
                    if (module.lastError.isNotBlank()) append(" · ").append(esc(module.lastError))
                }
                """
                <div class="row">
                  <strong>${esc(module.id)}</strong>
                  <span class="$stateClass">$detail</span>
                </div>
                """.trimIndent()
            }
        }

        return """
        <!DOCTYPE html>
        <html lang="pt-BR">
        <head>
          <meta charset="utf-8"/>
          <meta name="viewport" content="width=device-width, initial-scale=1"/>
          <title>Atena Sync</title>
          <style>
            :root { color-scheme: dark; }
            body { margin: 0; font: 15px/1.45 system-ui, sans-serif; background: #121417; color: #e8eaed; }
            main { max-width: 720px; margin: 0 auto; padding: 28px 20px 48px; }
            h1 { font-size: 1.4rem; margin: 0 0 4px; }
            h2 { font-size: 0.95rem; margin: 22px 0 8px; color: #7dd3c7; text-transform: uppercase; letter-spacing: .04em; }
            .muted { color: #9aa0a6; }
            .ok { color: #81c995; }
            .error { color: #f28b82; }
            .warn { color: #fdd663; }
            .card { background: #1c1f24; border-radius: 14px; padding: 14px 16px; margin-top: 8px; }
            .row { display: flex; flex-direction: column; gap: 6px; padding: 10px 0; border-bottom: 1px solid #2a2f36; }
            .row:last-child { border-bottom: 0; }
            .grid { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
            @media (max-width: 560px) { .grid { grid-template-columns: 1fr; } }
            .stat { background: #1c1f24; border-radius: 12px; padding: 12px 14px; }
            .stat b { display: block; font-size: 1.15rem; margin-top: 2px; }
            .actions { display: flex; flex-wrap: wrap; gap: 8px; }
            button {
              appearance: none; border: 0; border-radius: 10px; padding: 8px 14px;
              font: inherit; cursor: pointer; background: #7dd3c7; color: #102a27;
              font-weight: 600;
            }
            button.secondary { background: #2a2f36; color: #e8eaed; }
            button.danger { background: #5f2b2b; color: #ffdad6; }
            #toast { min-height: 1.2em; margin-top: 8px; }
          </style>
        </head>
        <body>
          <main>
            <h1>Atena Sync ${esc(status.version)}</h1>
            <p class="muted">Este aparelho: <strong>${esc(status.deviceName)}</strong></p>

            <div class="grid">
              <div class="stat"><span class="muted">Canal preferido</span><b>${esc(preferred)}</b></div>
              <div class="stat"><span class="muted">Hub</span><b>${if (status.hubConfigured) esc(status.hubUrl.ifBlank { "configurado" }) else "não configurado"}</b></div>
              <div class="stat"><span class="muted">Réplica Jotter</span><b>${status.replicas.notes} notas</b></div>
              <div class="stat"><span class="muted">Réplica Agenda</span><b>${status.replicas.events} eventos · ${status.replicas.timers} timers</b></div>
            </div>

            <h2>Linkar aparelhos (LAN)</h2>
            <p class="muted">No celular, toque em <strong>Linkar</strong> neste PC. Aqui aparece o pedido para <strong>Aceitar</strong>. O token deste PC passa a valer nos dois — sem colar nada.</p>
            <div id="pair-inbox" class="card"><p class="muted">Carregando…</p></div>
            <div id="pair-nearby" class="card" style="margin-top:10px"><p class="muted">Procurando aparelhos…</p></div>
            <p id="toast" class="muted"></p>

            <h2>Apps que sincronizaram</h2>
            <div class="card">$apps</div>

            <h2>Streams</h2>
            <div class="card">$streams</div>

            <h2>Módulos</h2>
            <div class="card">$moduleRows</div>

            <p class="muted" style="margin-top:24px">Loopback ${status.loopbackPort} · LAN ${status.lanPort}</p>
          </main>
          <script>
            const toast = (msg, ok) => {
              const el = document.getElementById('toast');
              el.textContent = msg || '';
              el.className = ok === false ? 'warn' : 'muted';
            };
            async function postPair(path, deviceId) {
              toast('Enviando…');
              try {
                const res = await fetch(path, {
                  method: 'POST',
                  headers: { 'Content-Type': 'application/json' },
                  body: JSON.stringify({ deviceId })
                });
                const body = await res.json();
                toast(body.message || (body.ok ? 'ok' : 'falhou'), body.ok !== false);
                refreshPair();
              } catch (e) {
                toast(String(e), false);
              }
            }
            function rowPeer(p) {
              const badge = p.paired ? '<span class="ok">linkado</span>' : '<span class="muted">visível</span>';
              const btn = p.paired
                ? ''
                : '<div class="actions"><button onclick="postPair(\'/v1/pair/request\',\'' + p.deviceId + '\')">Linkar dispositivos</button></div>';
              return '<div class="row"><strong>' + esc(p.deviceName || p.deviceId) + '</strong>' +
                '<span class="muted">' + esc(p.host) + ':' + p.port + ' · ' + badge + '</span>' + btn + '</div>';
            }
            function rowOffer(o) {
              return '<div class="row"><strong>Pedido de ' + esc(o.fromDeviceName || o.fromDeviceId) + '</strong>' +
                '<span class="muted">Quer linkar com este PC</span>' +
                '<div class="actions">' +
                '<button onclick="postPair(\'/v1/pair/accept\',\'' + o.fromDeviceId + '\')">Aceitar</button>' +
                '<button class="danger" onclick="postPair(\'/v1/pair/reject\',\'' + o.fromDeviceId + '\')">Recusar</button>' +
                '</div></div>';
            }
            function esc(s) {
              return String(s || '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
            }
            async function refreshPair() {
              try {
                const res = await fetch('/v1/pair/status');
                const data = await res.json();
                const inbox = document.getElementById('pair-inbox');
                const nearby = document.getElementById('pair-nearby');
                if (!data.inbox || data.inbox.length === 0) {
                  inbox.innerHTML = '<p class="muted">Nenhum pedido pendente.</p>';
                } else {
                  inbox.innerHTML = data.inbox.map(rowOffer).join('');
                }
                if (!data.nearby || data.nearby.length === 0) {
                  nearby.innerHTML = '<p class="muted">Nenhum aparelho na LAN agora. Abra o Atena Sync no celular na mesma Wi‑Fi.</p>';
                } else {
                  nearby.innerHTML = data.nearby.map(rowPeer).join('');
                }
              } catch (e) {
                document.getElementById('pair-nearby').innerHTML =
                  '<p class="warn">Não deu para listar peers: ' + esc(e) + '</p>';
              }
            }
            refreshPair();
            setInterval(refreshPair, 3000);
          </script>
        </body>
        </html>
        """.trimIndent()
    }

    private fun streamLabel(id: String): String = when (id) {
        SyncStreams.JOTTER -> "Jotter"
        SyncStreams.AGENDA -> "Agenda"
        SyncStreams.AGENDA_TIMERS -> "Agenda timers"
        else -> id
    }

    private fun fmt(epochMs: Long): String =
        if (epochMs <= 0L) "nunca" else clock.format(Instant.ofEpochMilli(epochMs))

    private fun esc(value: String): String = buildString(value.length) {
        value.forEach { ch ->
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }
}

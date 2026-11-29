/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Desktop-parity console: sidebar Dashboard / Sync / Apps + horizontal submenus.
 */
class MainActivity : Activity() {
    private enum class Master { Dashboard, Sync, Clipboard, Notifications, Apps }
    private enum class DashboardTab { Overview, KeepAlive }
    private enum class SyncTab { Devices, Requests, Manual, Transports }
    private enum class AppsTab { Connected, Streams }

    private val handler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var master = Master.Dashboard
    private var dashboardTab = DashboardTab.Overview
    private var syncTab = SyncTab.Devices
    private var appsTab = AppsTab.Connected
    private var refreshInFlight = false
    /** Last SSID suggested in this session, used by "Esquecer". */
    private var lastApSsid: String = ""
    /** Clipboard timestamp already sent, so onResume does not repeat it. */
    private var lastClipboardStamp: Long = 0L
    private val requestNearby = 4201
    private val requestMedia = 4202
    private var openedKeepAliveOnce = false

    private lateinit var masterBar: LinearLayout
    private lateinit var submenuBar: LinearLayout
    private lateinit var contentBox: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView

    private var lastStatus: StatusResponse? = null
    private var lastPair: PairStatusResponse? = null
    private var lastHistory: List<SyncHistorySample> = emptyList()
    private var lastInstances: List<InstanceDto> = emptyList()
    private var lastClipboardItems: List<ClipboardItemDto> = emptyList()
    private var lastClipboardState: ClipboardStateResponse = ClipboardStateResponse()
    private var lastNotificationItems: List<NotificationItemDto> = emptyList()
    private var lastNotificationState: NotificationStateResponse = NotificationStateResponse()
    private var hubUrlDraft: String = ""
    private var hubTokenDraft: String = ""
    private var manualTokenDraft: String = ""
    private var pendingJoin: ApLinkData? = null

    private val refresh = object : Runnable {
        override fun run() {
            refreshAsync()
            handler.postDelayed(this, 8_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val statusBarPad = run {
            val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) resources.getDimensionPixelSize(resId) else dp(28)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.surface_elevated))
            setPadding(dp(16), statusBarPad + dp(8), dp(16), dp(10))
        }
        header.addView(
            TextView(this).apply {
                text = "Atena Sync"
                setTextColor(color(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.DEFAULT_BOLD
            }
        )
        header.addView(
            TextView(this).apply {
                text = "Console local"
                setTextColor(color(R.color.text_muted))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(2), 0, dp(12))
            }
        )
        masterBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }
        header.addView(masterBar)
        root.addView(header)
        rebuildMasterBar()

        submenuBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.surface_elevated))
            setPadding(dp(12), dp(8), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(submenuBar)
        root.addView(divider())

        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(4))
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).also { it.marginEnd = dp(8) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.text_muted))
            }
        }
        statusText = TextView(this).apply {
            text = "Iniciando…"
            setTextColor(color(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        statusRow.addView(statusDot)
        statusRow.addView(statusText)
        root.addView(statusRow)

        contentBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(20))
        }
        root.addView(
            ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
                addView(contentBox)
            }
        )

        setContentView(root)

        rebuildSubmenu()
        renderContent()

        runCatching { SyncForegroundService.start(this) }
            .onFailure {
                statusText.text = "Falha ao iniciar"
                (statusDot.background as? GradientDrawable)?.setColor(color(R.color.danger))
            }

        ensureMediaPermission()
        ensurePostNotifications()
        maybeOpenKeepAlive()
        handleJoinLink(intent)
        handleShare(intent)
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        handleJoinLink(intent)
        handleShare(intent)
    }

    /**
     * Share sheet: `ACTION_SEND` from any app publishes straight to the PC.
     * Text goes inline; images and files are stored as a blob first, so the
     * other side never receives a dangling reference.
     */
    private fun handleShare(intent: android.content.Intent?) {
        if (intent?.action != android.content.Intent.ACTION_SEND) return
        val server = SyncApp.serverOrNull() ?: run {
            toast("Servidor ainda subindo; tente de novo")
            return
        }
        val clipboard = server.clipboard() ?: return
        val type = intent.type.orEmpty().ifBlank { "text/plain" }
        val maxBytes = clipboard.stats().maxBytes

        if (type.startsWith("text/")) {
            val text = intent.getStringExtra(android.content.Intent.EXTRA_TEXT) ?: return
            val item = ClipboardItemDto(kind = ClipboardService.KIND_TEXT, text = text, mimeType = type)
            publishShared(server, item)
            return
        }

        val uri = intent.clipData?.getItemAt(0)?.uri
            ?: @Suppress("DEPRECATION") (intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM) as? android.net.Uri)
            ?: return
        val bytes = runCatching {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull() ?: run { toast("Não consegui ler o arquivo"); return }
        val name = queryFileName(uri) ?: "atena-share"

        if (bytes.size.toLong() > maxBytes) {
            publishShared(
                server,
                ClipboardItemDto(
                    kind = if (type.startsWith("image/")) ClipboardService.KIND_IMAGE else ClipboardService.KIND_FILES,
                    fileName = name,
                    mimeType = type,
                    sizeBytes = bytes.size.toLong(),
                    skipped = true
                )
            )
            return
        }
        val blobId = server.blobs()?.put(bytes)?.getOrNull()
        if (blobId == null) {
            toast("Falha ao guardar o arquivo")
            return
        }
        publishShared(
            server,
            ClipboardItemDto(
                kind = if (type.startsWith("image/")) ClipboardService.KIND_IMAGE else ClipboardService.KIND_FILES,
                blobId = blobId,
                fileName = name,
                mimeType = type,
                sizeBytes = bytes.size.toLong()
            )
        )
    }

    private fun publishShared(server: AndroidServer, item: ClipboardItemDto, notify: Boolean = true) {
        val response = server.clipboard()?.publish(item) ?: return
        if (response.stored) {
            server.clipboardSync()?.publishToPeers(response.item)
            if (notify) toast("Enviado para o PC")
        } else if (notify) {
            toast("Nada novo para enviar")
        }
    }

    /**
     * Copies whatever is on the system clipboard right now to the PC.
     *
     * Android 10+ only lets the foreground app read the clipboard, and the IME
     * bridge only runs when a text field opens — which never happens when the
     * user copies a FILE in a file manager. This activity is in the foreground
     * in exactly that case, so it reads the clip (text, image or file URI) and
     * publishes it.
     */
    private fun sendLocalClipboard(notify: Boolean) {
        uiScope.launch(Dispatchers.IO) { runCatching { readClipboardAndPublish(notify) } }
    }

    private fun readClipboardAndPublish(notify: Boolean) {
        val server = SyncApp.serverOrNull() ?: return
        val clipboard = server.clipboard() ?: return
        if (clipboard.isPaused()) {
            if (notify) toastLater("Clipboard pausado")
            return
        }
        val manager = getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return
        val clip = runCatching { manager.primaryClip }.getOrNull() ?: return
        if (clip.itemCount == 0) return
        val description = clip.description
        // Resuming the activity must not re-send the same clip (or re-read a
        // large file) on every onResume; the timestamp changes on each copy.
        val stamp = description?.timestamp ?: 0L
        if (stamp != 0L && stamp == lastClipboardStamp) return
        lastClipboardStamp = stamp

        val uri = clip.getItemAt(0)?.uri
        val mime = description?.takeIf { it.mimeTypeCount > 0 }?.getMimeType(0).orEmpty()
            .ifBlank { uri?.let { contentResolver.getType(it) }.orEmpty() }
        if (uri != null && !mime.startsWith("text/")) {
            sendClipboardUri(server, clipboard, uri, mime, notify)
            return
        }
        val text = clip.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isEmpty()) return
        publishShared(
            server,
            ClipboardItemDto(kind = ClipboardService.KIND_TEXT, text = text, mimeType = "text/plain"),
            notify
        )
    }

    private fun sendClipboardUri(
        server: AndroidServer,
        clipboard: ClipboardService,
        uri: android.net.Uri,
        mime: String,
        notify: Boolean
    ) {
        val type = mime.ifBlank { "application/octet-stream" }
        val kind = if (type.startsWith("image/")) ClipboardService.KIND_IMAGE else ClipboardService.KIND_FILES
        val name = queryFileName(uri) ?: "atena-clipboard"
        val maxBytes = clipboard.stats().maxBytes
        val bytes = runCatching {
            contentResolver.openInputStream(uri)?.use { stream -> stream.readBytes() }
        }.getOrNull()
        if (bytes == null) {
            if (notify) toastLater("Sem acesso ao arquivo copiado")
            return
        }
        if (bytes.size.toLong() > maxBytes) {
            publishShared(
                server,
                ClipboardItemDto(
                    kind = kind,
                    fileName = name,
                    mimeType = type,
                    sizeBytes = bytes.size.toLong(),
                    skipped = true
                ),
                notify
            )
            return
        }
        val blobId = server.blobs()?.put(bytes)?.getOrNull()
        if (blobId == null) {
            if (notify) toastLater("Falha ao guardar o arquivo")
            return
        }
        publishShared(
            server,
            ClipboardItemDto(
                kind = kind,
                blobId = blobId,
                fileName = name,
                mimeType = type,
                sizeBytes = bytes.size.toLong()
            ),
            notify
        )
    }

    /** Toast from a worker thread. */
    private fun toastLater(message: String) {
        handler.post { toast(message) }
    }

    private fun queryFileName(uri: android.net.Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }.getOrNull()

    /**
     * `atena-sync://join?ssid=…&psk=…&token=…&host=…&port=…`
     *
     * Shared from the PC's GUI. Adopts the pairing token and registers the
     * private AP as a hidden Wi‑Fi suggestion, so the user only taps allow.
     */
    private fun handleJoinLink(intent: android.content.Intent?) {
        val data = ApLink.parse(intent?.dataString) ?: return
        // Let the foreground service finish booting so the token can be
        // applied to the live server, not only to the preference.
        handler.postDelayed({ applyJoinLink(data) }, 800L)
    }

    private fun applyJoinLink(data: ApLinkData) {
        if (data.token.length >= 8) {
            PairingPrefs.saveToken(this, data.token)
            SyncApp.serverOrNull()?.database()?.setAuthToken(data.token)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingJoin = data
            requestPermissions(arrayOf(android.Manifest.permission.NEARBY_WIFI_DEVICES), requestNearby)
            return
        }
        val result = ApSuggestion.suggest(
            this,
            ApCredentials(ssid = data.ssid, psk = data.psk)
        )
        if (result.ok) lastApSsid = data.ssid
        toast(result.message)
        master = Master.Sync
        syncTab = SyncTab.Devices
        rebuildMasterBar()
        rebuildSubmenu()
        refreshAsync()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == requestMedia) {
            SyncApp.serverOrNull()?.onPermissionsChanged()
            return
        }
        if (requestCode == SurvivalGuide.REQUEST_POST_NOTIFICATIONS) {
            if (master == Master.Dashboard && dashboardTab == DashboardTab.KeepAlive) {
                renderContent()
            }
            return
        }
        if (requestCode == requestNearby &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        ) {
            pendingJoin?.let { link ->
                pendingJoin = null
                applyJoinLink(link)
            }
        }
    }

    private fun ensurePostNotifications() {
        if (SurvivalGuide.hasPostNotifications(this)) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        requestPermissions(
            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
            SurvivalGuide.REQUEST_POST_NOTIFICATIONS
        )
    }

    /** First launch with pending switches: land on the survival checklist. */
    private fun maybeOpenKeepAlive() {
        if (openedKeepAliveOnce) return
        if (!SurvivalGuide.needsAttention(this)) return
        openedKeepAliveOnce = true
        master = Master.Dashboard
        dashboardTab = DashboardTab.KeepAlive
        rebuildMasterBar()
        rebuildSubmenu()
        renderContent()
    }

    /**
     * Screenshots land in MediaStore, never in the clipboard, so the watcher
     * needs media read access; without it the feature stays silently off.
     */
    private fun ensureMediaPermission() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            android.Manifest.permission.READ_MEDIA_IMAGES
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            SyncApp.serverOrNull()?.onPermissionsChanged()
            return
        }
        requestPermissions(arrayOf(permission), requestMedia)
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
        // Granted from Settings while the app was away: the watcher can start now.
        SyncApp.serverOrNull()?.onPermissionsChanged()
        // File managers never open a text field, so the IME bridge cannot see a
        // copied file. Being in the foreground is what allows this read.
        handler.post { sendLocalClipboard(false) }
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private fun rebuildMasterBar() {
        masterBar.removeAllViews()
        Master.entries.forEach { section ->
            val selected = master == section
            val label = when (section) {
                Master.Dashboard -> "Dashboard"
                Master.Sync -> "Sync"
                Master.Clipboard -> "Clipboard"
                Master.Notifications -> "Notificações"
                Master.Apps -> "Apps"
            }
            val cell = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (selected) color(R.color.on_accent) else color(R.color.text_primary))
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(if (selected) color(R.color.accent) else color(R.color.surface))
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .also { it.marginEnd = dp(6) }
                setOnClickListener {
                    master = section
                    rebuildMasterBar()
                    rebuildSubmenu()
                    renderContent()
                }
            }
            masterBar.addView(cell)
        }
    }

    private fun rebuildSubmenu() {
        submenuBar.removeAllViews()
        val tabs: List<Pair<String, () -> Unit>> = when (master) {
            Master.Dashboard -> listOf(
                "Visão geral" to { dashboardTab = DashboardTab.Overview },
                "Manter vivo" to { dashboardTab = DashboardTab.KeepAlive }
            )
            Master.Sync -> listOf(
                "Dispositivos" to { syncTab = SyncTab.Devices },
                "Pedidos" to { syncTab = SyncTab.Requests },
                "Manual" to { syncTab = SyncTab.Manual },
                "Transportes" to { syncTab = SyncTab.Transports }
            )
            Master.Clipboard -> listOf("Histórico" to {})
            Master.Notifications -> listOf("Histórico" to {})
            Master.Apps -> listOf(
                "Conectados" to { appsTab = AppsTab.Connected },
                "Streams" to { appsTab = AppsTab.Streams }
            )
        }
        val selectedIndex = when (master) {
            Master.Dashboard -> dashboardTab.ordinal
            Master.Sync -> syncTab.ordinal
            Master.Clipboard -> 0
            Master.Notifications -> 0
            Master.Apps -> appsTab.ordinal
        }
        // 2-column chip grid so every submenu label stays fully visible on phone.
        val columns = if (tabs.size <= 2) tabs.size.coerceAtLeast(1) else 2
        var row: LinearLayout? = null
        tabs.forEachIndexed { index, (label, onSelect) ->
            if (index % columns == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    weightSum = columns.toFloat()
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).also { if (index > 0) it.topMargin = dp(8) }
                }
                submenuBar.addView(row)
            }
            val selected = index == selectedIndex
            val chip = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(12), dp(8), dp(12))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (selected) color(R.color.on_accent) else color(R.color.text_primary))
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(if (selected) color(R.color.accent) else color(R.color.surface))
                    setStroke(dp(1), color(R.color.outline))
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .also {
                        if (index % columns < columns - 1) it.marginEnd = dp(8)
                    }
                setOnClickListener {
                    onSelect()
                    rebuildSubmenu()
                    renderContent()
                }
            }
            row!!.addView(chip)
        }
    }

    private fun refreshAsync() {
        if (refreshInFlight) return
        val server = SyncApp.serverOrNull()
        if (server == null) {
            statusText.text = "Serviço iniciando…"
            (statusDot.background as? GradientDrawable)?.setColor(color(R.color.text_muted))
            return
        }
        refreshInFlight = true
        uiScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runCatching {
                    val clipboard = server.clipboard()
                    val notifications = server.notifications()
                    Snapshot(
                        status = server.statusSnapshot(),
                        pair = server.pairing()?.status(),
                        history = server.orchestrator()?.activity()?.history(200).orEmpty(),
                        instances = server.instances()?.listLocal().orEmpty(),
                        clipboardItems = clipboard?.listSince(0L, 200)?.items.orEmpty(),
                        clipboardState = clipboard?.stats() ?: ClipboardStateResponse(enabled = false),
                        notificationItems = notifications?.listSince(0L, 200)?.items.orEmpty(),
                        notificationState = notifications?.stats()
                            ?: NotificationStateResponse(enabled = false)
                    )
                }.getOrNull()
            }
            refreshInFlight = false
            if (snap == null) {
                statusText.text = "Daemon ocupado…"
                return@launch
            }
            lastStatus = snap.status
            lastPair = snap.pair
            lastHistory = snap.history
            lastInstances = snap.instances
            lastClipboardItems = snap.clipboardItems
            lastClipboardState = snap.clipboardState
            lastNotificationItems = snap.notificationItems
            lastNotificationState = snap.notificationState
            if (hubUrlDraft.isBlank()) {
                hubUrlDraft = snap.status?.hubUrl.orEmpty()
            }
            statusText.text = "Daemon online"
            (statusDot.background as? GradientDrawable)?.setColor(color(R.color.ok))
            renderContent()
        }
    }

    private fun renderContent() {
        contentBox.removeAllViews()
        when (master) {
            Master.Dashboard -> when (dashboardTab) {
                DashboardTab.Overview -> renderDashboard()
                DashboardTab.KeepAlive -> renderKeepAlive()
            }
            Master.Sync -> when (syncTab) {
                SyncTab.Devices -> renderDevices()
                SyncTab.Requests -> renderRequests()
                SyncTab.Manual -> renderManual()
                SyncTab.Transports -> renderTransports()
            }
            Master.Clipboard -> renderClipboard()
            Master.Notifications -> renderNotifications()
            Master.Apps -> when (appsTab) {
                AppsTab.Connected -> renderAppsConnected()
                AppsTab.Streams -> renderStreams()
            }
        }
    }

    private fun renderDashboard() {
        val status = lastStatus
        contentBox.addView(title("Dashboard"))
        contentBox.addView(
            muted(
                "${status?.deviceName?.ifBlank { "este aparelho" } ?: "…"} · v${status?.version ?: "—"}"
            )
        )
        if (SurvivalGuide.needsAttention(this)) {
            contentBox.addView(spacer(12))
            val warn = cardColumn()
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            body.addView(
                TextView(this).apply {
                    text = "O Sync pode morrer em segundo plano"
                    setTextColor(color(R.color.danger))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                }
            )
            body.addView(
                muted(
                    "No Oppo/ColorOS falta liberar notificações, bateria e " +
                        "inicialização automática. Sem isso o clipboard e a Agenda param."
                )
            )
            body.addView(spacer(8))
            body.addView(
                primaryButton("Abrir guia Manter vivo") {
                    dashboardTab = DashboardTab.KeepAlive
                    rebuildSubmenu()
                    renderContent()
                }
            )
            warn.addView(body)
            contentBox.addView(warn)
        }
        contentBox.addView(spacer(12))
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 4f
        }
        chips.addView(statChip("Peers", "${status?.peers?.size ?: 0}", 1f))
        chips.addView(statChip("Hub", if (status?.hubConfigured == true) "ativo" else "off", 1f))
        chips.addView(statChip("Canal", status?.preferredLink ?: "—", 1f))
        chips.addView(statChip("Rede", humanNetwork(status?.network.orEmpty()), 1f))
        contentBox.addView(chips)
        contentBox.addView(spacer(16))
        contentBox.addView(section("Sincronizações"))
        contentBox.addView(muted("Atividade por stream desde o início do daemon"))
        contentBox.addView(spacer(8))
        contentBox.addView(
            HistoryChartView(this, lastHistory).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(180)
                )
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_card)
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
        )
        contentBox.addView(spacer(8))
        contentBox.addView(muted("jotter · agenda · agenda-timers"))
    }

    /**
     * Explains each OEM/AOSP switch in plain Portuguese, then opens the
     * matching Settings screen. States refresh when the user comes back
     * or taps Atualizar on the checklist card.
     */
    private fun renderKeepAlive() {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        header.addView(
            title("Manter vivo").also {
                it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        header.addView(
            primaryButton("Atualizar") {
                renderContent()
                toast("Status atualizado")
            }
        )
        contentBox.addView(header)
        contentBox.addView(
            muted(
                "Sem root e sem reset. Cada item explica o porquê; o botão abre " +
                    "a tela certa. Use Atualizar depois de mudar uma chave."
            )
        )
        contentBox.addView(spacer(12))
        val steps = SurvivalGuide.steps(this)
        val card = cardColumn()
        steps.forEachIndexed { index, step ->
            if (index > 0) card.addView(thinDivider())
            val block = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val statusLabel = when {
                step.ok -> "OK"
                step.unknown -> "Manual"
                else -> "Pendente"
            }
            val statusColor = when {
                step.ok -> R.color.ok
                step.unknown -> R.color.text_muted
                else -> R.color.danger
            }
            block.addView(
                TextView(this).apply {
                    text = "${step.title} · $statusLabel"
                    setTextColor(color(statusColor))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                }
            )
            block.addView(spacer(4))
            block.addView(
                TextView(this).apply {
                    text = "Por quê: ${step.why}"
                    setTextColor(color(R.color.text_primary))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                }
            )
            block.addView(spacer(4))
            block.addView(muted("O que fazer: ${step.how}"))
            if (!step.ok) {
                block.addView(spacer(10))
                block.addView(
                    primaryButton(
                        when (step.id) {
                            "notifications" -> "Pedir / abrir notificações"
                            "battery" -> "Abrir bateria"
                            "autostart" -> "Abrir ficha do app"
                            "listener" -> "Abrir acesso a notificações"
                            "recents" -> "Abrir info do app"
                            else -> "Abrir"
                        }
                    ) {
                        if (!SurvivalGuide.open(this@MainActivity, step.id)) {
                            toast("Não achei essa tela neste aparelho")
                        }
                    }
                )
            }
            card.addView(block)
        }
        contentBox.addView(card)
        contentBox.addView(spacer(12))
        contentBox.addView(
            muted(
                "Dica Oppo: em Bateria do app escolha Sem restrições; em " +
                    "Inicialização automática permita o Atena Sync; nos recentes " +
                    "use o cadeado no cartão do app."
            )
        )
    }

    private fun renderDevices() {
        contentBox.addView(title("Dispositivos linkados"))
        val pair = lastPair
        val card = cardColumn()
        if (pair == null || pair.pairedDevices.isEmpty()) {
            card.addView(emptyHint("Nenhum dispositivo linkado ainda."))
        } else {
            pair.pairedDevices.forEachIndexed { i, peer ->
                if (i > 0) card.addView(thinDivider())
                card.addView(
                    deviceRow(
                        peer.deviceName.ifBlank { peer.deviceId },
                        pairedSubtitle(peer.host, peer.port) + directionSuffix(peer)
                    )
                )
            }
        }
        contentBox.addView(card)
        renderPrivateAp(pair)
        contentBox.addView(spacer(16))
        contentBox.addView(title("Na mesma Wi‑Fi"))
        val nearbyCard = cardColumn()
        val unpaired = pair?.nearby?.filter { !it.paired }.orEmpty()
        if (unpaired.isEmpty()) {
            nearbyCard.addView(
                emptyHint("Nenhum peer na Wi‑Fi. PC e celular precisam da mesma rede (não guest/VLAN).")
            )
        } else {
            unpaired.forEachIndexed { i, peer ->
                if (i > 0) nearbyCard.addView(thinDivider())
                nearbyCard.addView(
                    deviceRow(
                        peer.deviceName.ifBlank { peer.deviceId },
                        "Visível · ${peer.host}:${peer.port}"
                    ) {
                        addView(
                            primaryButton("Linkar") {
                                runPairAction("request", peer.deviceId)
                            }
                        )
                    }
                )
            }
        }
        contentBox.addView(nearbyCard)
    }

    private fun renderPrivateAp(pair: PairStatusResponse?) {
        contentBox.addView(spacer(16))
        contentBox.addView(title("Rede privada (sem senha)"))
        val card = cardColumn()
        card.addView(
            muted(
                "Somente o PC hospeda esta rede. O celular entra nela e continua com " +
                    "internet pelo próprio Wi‑Fi do PC. Nome e senha são derivados do " +
                    "pareamento, então você não digita nada."
            )
        )
        card.addView(spacer(10))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(primaryButton("Conectar sem senha") { joinPrivateAp() })
        row.addView(spacerH(8))
        row.addView(dangerButton("Esquecer") { forgetPrivateAp() })
        card.addView(row)
        card.addView(spacer(8))
        card.addView(
            muted("No PC: atena-sync ap up --peer <id-deste-celular> (precisa root).")
        )
        val targets = pair?.pairedDevices.orEmpty()
        if (targets.isNotEmpty()) {
            card.addView(spacer(8))
            card.addView(muted("Pares disponíveis: " + targets.joinToString { it.deviceName.ifBlank { it.deviceId.take(8) } }))
        }
        contentBox.addView(card)
    }

    private fun joinPrivateAp() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.NEARBY_WIFI_DEVICES), requestNearby)
            toast("Autorize 'Wi‑Fi por perto' e toque de novo")
            return
        }
        val server = SyncApp.serverOrNull() ?: run {
            toast("Serviço não está pronto")
            return
        }
        val db = server.database() ?: return
        val ids = (lastPair?.pairedDevices.orEmpty().map { it.deviceId })
            .ifEmpty { db.pairedDeviceIds().toList() }
            .filter { it != db.deviceId() }
        if (ids.isEmpty()) {
            toast("Pareie com o PC primeiro")
            return
        }
        var lastSsid = ""
        val messages = ids.map { peerId ->
            val creds = ApIdentity.derive(db.authToken(), db.deviceId(), peerId)
            lastSsid = creds.ssid
            ApSuggestion.suggest(this, creds).message
        }
        lastApSsid = lastSsid
        toast(messages.lastOrNull() ?: "nada a fazer")
    }

    private fun forgetPrivateAp() {
        val ssid = lastApSsid
        if (ssid.isBlank()) {
            toast("Nenhuma rede privada registrada nesta sessão")
            return
        }
        val result = ApSuggestion.forget(this, ssid)
        toast(result.message)
        if (result.ok) lastApSsid = ""
    }

    /** `→ ok 12ms 3 itens 120 KB/s` for the link that reaches this peer. */
    private fun directionSuffix(peer: PeerDto): String {
        val link = lastStatus?.links?.firstOrNull { it.peerDeviceId == peer.deviceId } ?: return ""
        val directions = link.directions ?: return ""
        val lane = if (link.kind == "ap") "AP privado" else "LAN"
        fun fmt(dir: DirectionDto): String = buildString {
            append(if (dir.ok) "✓" else "✗")
            dir.latencyMs?.let { append(" ${it}ms") }
            if (dir.items > 0) append(" · ${dir.items} itens")
            if (dir.bytesPerSec > 1) append(" · ${humanRate(dir.bytesPerSec)}")
        }
        return "\n$lane  → ${fmt(directions.outbound)}    ← ${fmt(directions.inbound)}"
    }

    private fun humanRate(bytesPerSec: Double): String = when {
        bytesPerSec >= 1_048_576 -> String.format("%.1f MB/s", bytesPerSec / 1_048_576.0)
        bytesPerSec >= 1024 -> String.format("%.0f KB/s", bytesPerSec / 1024.0)
        else -> String.format("%.0f B/s", bytesPerSec)
    }

    private fun humanBytes(bytes: Long): String = when {
        bytes >= 1_048_576 -> String.format("%.1f MB", bytes / 1_048_576.0)
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun renderRequests() {
        contentBox.addView(title("Pedidos para aceitar"))
        val pair = lastPair
        val inbox = cardColumn()
        if (pair == null || pair.inbox.isEmpty()) {
            inbox.addView(emptyHint("Nenhum pedido agora."))
        } else {
            pair.inbox.forEachIndexed { i, offer ->
                if (i > 0) inbox.addView(thinDivider())
                inbox.addView(
                    deviceRow(
                        offer.fromDeviceName.ifBlank { offer.fromDeviceId },
                        "Quer linkar · ${fmt(offer.at)}"
                    ) {
                        addView(
                            primaryButton("Aceitar") {
                                runPairAction("accept", offer.fromDeviceId)
                            }.also { (it.layoutParams as LinearLayout.LayoutParams).weight = 1f }
                        )
                        addView(spacerH(8))
                        addView(
                            dangerButton("Recusar") {
                                runPairAction("reject", offer.fromDeviceId)
                            }.also { (it.layoutParams as LinearLayout.LayoutParams).weight = 1f }
                        )
                    }
                )
            }
        }
        contentBox.addView(inbox)
        contentBox.addView(spacer(16))
        contentBox.addView(title("Pedidos enviados"))
        val out = cardColumn()
        if (pair == null || pair.outgoing.isEmpty()) {
            out.addView(emptyHint("Nada pendente."))
        } else {
            pair.outgoing.forEachIndexed { i, offer ->
                if (i > 0) out.addView(thinDivider())
                out.addView(
                    deviceRow(
                        "Aguardando aceite",
                        "${offer.fromDeviceName.ifBlank { "peer" }} · ${fmt(offer.at)}"
                    )
                )
            }
        }
        contentBox.addView(out)
    }

    private fun renderManual() {
        contentBox.addView(title("Linkar manualmente"))
        contentBox.addView(muted("Cole o token do outro Atena Sync (mesmo valor nos dois)."))
        contentBox.addView(spacer(10))
        val card = cardColumn()
        card.setPadding(dp(14), dp(14), dp(14), dp(14))
        card.addView(muted("Token deste aparelho"))
        card.addView(
            TextView(this).apply {
                text = SyncApp.serverOrNull()?.token?.ifBlank { "—" } ?: "—"
                typeface = Typeface.MONOSPACE
                setTextColor(color(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(4), 0, dp(12))
            }
        )
        val input = EditText(this).apply {
            setText(manualTokenDraft)
            hint = "Token do outro dispositivo"
            setHintTextColor(color(R.color.text_muted))
            setTextColor(color(R.color.text_primary))
            inputType = InputType.TYPE_CLASS_TEXT
            background = fieldBg()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addTextChangedListener(SimpleWatcher { manualTokenDraft = it })
        }
        card.addView(input)
        card.addView(spacer(10))
        card.addView(
            primaryButton("Aplicar token") {
                val token = manualTokenDraft.trim()
                if (token.length < 8) {
                    toast("Token muito curto")
                    return@primaryButton
                }
                val db = SyncApp.serverOrNull()?.database() ?: run {
                    toast("Serviço não está pronto")
                    return@primaryButton
                }
                uiScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching {
                            db.setAuthToken(token)
                            PairingPrefs.saveToken(this@MainActivity, token)
                            true
                        }.getOrDefault(false)
                    }
                    toast(if (ok) "Token atualizado" else "Falha ao salvar token")
                    refreshAsync()
                }
            }
        )
        contentBox.addView(card)
    }

    private fun renderTransports() {
        val status = lastStatus
        contentBox.addView(title("Transportes"))
        contentBox.addView(muted("Rede atual: ${humanNetwork(status?.network.orEmpty())}"))
        contentBox.addView(spacer(10))
        val card = cardColumn()
        val transports = status?.transports.orEmpty()
        if (transports.isEmpty()) {
            card.addView(emptyHint("Carregando transportes…"))
        } else {
            transports.forEachIndexed { i, t ->
                if (i > 0) card.addView(thinDivider())
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                }
                val texts = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                texts.addView(
                    TextView(this).apply {
                        text = humanTransport(t.id)
                        setTextColor(color(R.color.text_primary))
                        typeface = Typeface.DEFAULT_BOLD
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    }
                )
                texts.addView(
                    TextView(this).apply {
                        text = transportDetail(t)
                        setTextColor(color(R.color.text_muted))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    }
                )
                row.addView(texts)
                row.addView(
                    Switch(this).apply {
                        isChecked = t.enabled
                        isEnabled = t.implemented
                        setOnCheckedChangeListener { _, checked ->
                            setTransport(t.id, checked)
                        }
                    }
                )
                card.addView(row)
            }
        }
        contentBox.addView(card)
        contentBox.addView(spacer(16))
        contentBox.addView(title("Hub (fallback internet)"))
        val hubCard = cardColumn()
        hubCard.setPadding(dp(14), dp(14), dp(14), dp(14))
        val url = EditText(this).apply {
            setText(hubUrlDraft)
            hint = "URL do hub"
            setHintTextColor(color(R.color.text_muted))
            setTextColor(color(R.color.text_primary))
            background = fieldBg()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addTextChangedListener(SimpleWatcher { hubUrlDraft = it })
        }
        val token = EditText(this).apply {
            setText(hubTokenDraft)
            hint = "Token do hub"
            setHintTextColor(color(R.color.text_muted))
            setTextColor(color(R.color.text_primary))
            background = fieldBg()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addTextChangedListener(SimpleWatcher { hubTokenDraft = it })
        }
        hubCard.addView(url)
        hubCard.addView(spacer(8))
        hubCard.addView(token)
        hubCard.addView(spacer(10))
        hubCard.addView(
            primaryButton("Salvar hub") {
                val db = SyncApp.serverOrNull()?.database() ?: run {
                    toast("Serviço não está pronto")
                    return@primaryButton
                }
                uiScope.launch {
                    withContext(Dispatchers.IO) {
                        db.setHub(
                            hubUrlDraft.trim().ifBlank { null },
                            hubTokenDraft.trim().ifBlank { null }
                        )
                        SyncApp.serverOrNull()?.orchestrator()?.refreshHubLink()
                    }
                    toast("Hub salvo")
                    refreshAsync()
                }
            }
        )
        contentBox.addView(hubCard)
    }

    private fun renderAppsConnected() {
        contentBox.addView(title("Apps conectados"))
        val card = cardColumn()
        val apps = lastStatus?.apps.orEmpty()
        if (apps.isEmpty() && lastInstances.isEmpty()) {
            card.addView(emptyHint("Nenhum app sincronizou ainda. Abra Jotter ou Agenda."))
        } else {
            apps.forEachIndexed { i, app ->
                if (i > 0) card.addView(thinDivider())
                card.addView(
                    deviceRow(
                        "${app.deviceName.ifBlank { app.deviceId }} · ${app.stream}",
                        "${app.lastPushed}↑ ${app.lastPulled}↓ · ${fmt(app.lastSyncAt)}"
                    )
                )
            }
        }
        contentBox.addView(card)
        if (lastInstances.isNotEmpty()) {
            contentBox.addView(spacer(16))
            contentBox.addView(title("Instâncias registradas"))
            val instCard = cardColumn()
            lastInstances.forEachIndexed { i, inst ->
                if (i > 0) instCard.addView(thinDivider())
                instCard.addView(
                    deviceRow(
                        inst.name.ifBlank { inst.instanceId },
                        "markers: ${inst.markers.joinToString().ifBlank { "—" }} · ${inst.deviceId.take(8)}"
                    )
                )
            }
            contentBox.addView(instCard)
        }
    }

    private fun renderStreams() {
        contentBox.addView(title("Streams"))
        val card = cardColumn()
        val streams = lastStatus?.streams.orEmpty()
        if (streams.isEmpty()) {
            card.addView(emptyHint("Sem dados de stream ainda."))
        } else {
            streams.forEachIndexed { i, stream ->
                if (i > 0) card.addView(thinDivider())
                val via = when {
                    stream.lastVia.isBlank() -> "—"
                    stream.lastTarget.isBlank() -> stream.lastVia
                    else -> "${stream.lastVia} → ${stream.lastTarget}"
                }
                card.addView(
                    deviceRow(
                        stream.id,
                        buildString {
                            append(if (stream.lastSyncAt > 0) fmt(stream.lastSyncAt) else "ainda não")
                            append(" · ")
                            append(if (stream.lastOk) "ok" else "erro")
                            append(" · ")
                            append(via)
                        }
                    )
                )
            }
        }
        contentBox.addView(card)
        val r = lastStatus?.replicas
        if (r != null) {
            contentBox.addView(spacer(10))
            contentBox.addView(
                muted("Réplicas · notes ${r.notes} · events ${r.events} · timers ${r.timers}")
            )
        }
    }

    private fun setTransport(id: String, enabled: Boolean) {
        val server = SyncApp.serverOrNull() ?: return
        uiScope.launch {
            withContext(Dispatchers.IO) {
                val policy = server.connections()?.policy() ?: return@withContext
                policy.apply(mapOf(id to enabled))
                server.database()?.let { policy.persist(it) }
            }
            toast("Transportes atualizados")
            refreshAsync()
        }
    }

    private fun runPairAction(kind: String, deviceId: String) {
        val pairing = SyncApp.serverOrNull()?.pairing() ?: run {
            toast("Serviço não está pronto")
            return
        }
        uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                when (kind) {
                    "request" -> pairing.requestLink(deviceId)
                    "accept" -> pairing.accept(deviceId)
                    "reject" -> pairing.reject(deviceId)
                    else -> PairActionResponse(ok = false, message = "ação desconhecida")
                }
            }
            toast(result.message)
            refreshAsync()
        }
    }

    private data class Snapshot(
        val status: StatusResponse?,
        val pair: PairStatusResponse?,
        val history: List<SyncHistorySample>,
        val instances: List<InstanceDto>,
        val clipboardItems: List<ClipboardItemDto>,
        val clipboardState: ClipboardStateResponse,
        val notificationItems: List<NotificationItemDto>,
        val notificationState: NotificationStateResponse
    )

    /**
     * Clipboard history that follows the PC. The keyboard is what reads the
     * phone clipboard (Android blocks background reads for the app); this tab
     * is where the user sends, pauses and copies an entry by hand.
     */
    private fun renderClipboard() {
        val cs = lastClipboardState
        contentBox.addView(title("Clipboard"))
        contentBox.addView(
            muted(
                if (!cs.enabled) "Desligado neste aparelho"
                else "${cs.items} itens · ${humanBytes(cs.bytes)} · teto ${humanBytes(cs.maxBytes)} por item"
            )
        )
        contentBox.addView(spacer(12))

        val control = cardColumn()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(
            TextView(this).apply {
                text = if (cs.paused) "Pausado" else "Sincronizando"
                setTextColor(color(if (cs.paused) R.color.danger else R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
            }
        )
        info.addView(muted(if (cs.paused) "Nada entra nem sai" else "Texto, imagem e arquivo com o PC"))
        row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(
            primaryButton(if (cs.paused) "Retomar" else "Pausar") {
                val server = SyncApp.serverOrNull() ?: return@primaryButton
                uiScope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching { server.clipboard()?.setPaused(!cs.paused) }
                    }
                    refreshAsync()
                }
            }
        )
        control.addView(row)
        control.addView(thinDivider())
        val clearBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        clearBar.addView(
            dangerButton("Limpar histórico") {
                val server = SyncApp.serverOrNull() ?: return@dangerButton
                uiScope.launch {
                    withContext(Dispatchers.IO) { runCatching { server.clipboard()?.clear() } }
                    refreshAsync()
                }
            }
        )
        clearBar.addView(spacerH(8))
        clearBar.addView(
            primaryButton("Enviar clipboard agora") { sendLocalClipboard(true) }
        )
        control.addView(clearBar)
        control.addView(thinDivider())
        val shareBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(0), dp(14), dp(12))
        }
        shareBar.addView(muted("Arquivo copiado? O app envia ao abrir esta tela."))
        control.addView(shareBar)
        contentBox.addView(control)

        contentBox.addView(spacer(16))
        contentBox.addView(section("Histórico"))
        contentBox.addView(spacer(6))
        val card = cardColumn()
        if (lastClipboardItems.isEmpty()) {
            card.addView(emptyHint("Nada ainda. Copie algo no PC ou use o teclado Atena."))
        } else {
            lastClipboardItems.asReversed().forEachIndexed { i, item ->
                if (i > 0) card.addView(thinDivider())
                val preview = when (item.kind) {
                    "image" -> "Imagem · ${item.fileName.ifBlank { "clipboard" }}"
                    "files" -> "Arquivo · ${item.fileName.ifBlank { "arquivo" }}"
                    else -> item.text.take(120).ifBlank { "(vazio)" }
                }
                card.addView(
                    deviceRow(
                        preview + if (item.skipped) " · grande demais" else "",
                        "${kindLabel(item.kind)} · ${item.originName.ifBlank { item.originDeviceId.take(8) }}" +
                            "${if (item.sizeBytes > 0) " · ${humanBytes(item.sizeBytes)}" else ""}"
                    ) {
                        if (!item.skipped && item.kind == "text") {
                            addView(
                                primaryButton("Copiar") {
                                    val manager = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    manager.setPrimaryClip(android.content.ClipData.newPlainText("Atena", item.text))
                                    toast("Copiado")
                                }
                            )
                        }
                    }
                )
            }
        }
        contentBox.addView(card)
    }

    private fun renderNotifications() {
        val ns = lastNotificationState
        val accessOk = notificationAccessEnabled()
        contentBox.addView(title("Notificações"))
        contentBox.addView(
            muted(
                if (!ns.enabled) "Desligado neste aparelho"
                else "${ns.items} itens · histórico ${ns.history}"
            )
        )
        contentBox.addView(spacer(12))

        val control = cardColumn()
        if (!accessOk) {
            val warn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            warn.addView(
                TextView(this).apply {
                    text = "Acesso a notificações desligado"
                    setTextColor(color(R.color.danger))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                }
            )
            warn.addView(muted("Sem isso o celular não envia WhatsApp/e-mail para o PC."))
            warn.addView(spacer(8))
            warn.addView(
                primaryButton("Abrir configuração") {
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
                        )
                    )
                }
            )
            control.addView(warn)
            control.addView(thinDivider())
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(
            TextView(this).apply {
                text = if (ns.paused) "Pausado" else "Sincronizando"
                setTextColor(color(if (ns.paused) R.color.danger else R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
            }
        )
        info.addView(muted(if (ns.paused) "Nada entra nem sai" else "Só envia: o que aparece aqui vai para o PC"))
        row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(
            primaryButton(if (ns.paused) "Retomar" else "Pausar") {
                val server = SyncApp.serverOrNull() ?: return@primaryButton
                uiScope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching { server.notifications()?.setPaused(!ns.paused) }
                    }
                    refreshAsync()
                }
            }
        )
        control.addView(row)
        control.addView(thinDivider())
        val clearBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        clearBar.addView(
            dangerButton("Limpar histórico") {
                val server = SyncApp.serverOrNull() ?: return@dangerButton
                uiScope.launch {
                    withContext(Dispatchers.IO) { runCatching { server.notifications()?.clear() } }
                    refreshAsync()
                }
            }
        )
        control.addView(clearBar)
        contentBox.addView(control)

        contentBox.addView(spacer(16))
        contentBox.addView(section("Histórico"))
        contentBox.addView(spacer(6))
        val card = cardColumn()
        if (lastNotificationItems.isEmpty()) {
            card.addView(emptyHint("Nada ainda. Espere um popup no celular ou no PC."))
        } else {
            lastNotificationItems.asReversed().forEachIndexed { i, item ->
                if (i > 0) card.addView(thinDivider())
                val headline = item.title.ifBlank { item.appName }.ifBlank { "(sem título)" }
                card.addView(
                    deviceRow(
                        headline,
                        buildString {
                            append(item.appName.ifBlank { item.appId })
                            append(" · ")
                            append(item.originName.ifBlank { item.originDeviceId.take(8) })
                            if (item.body.isNotBlank()) {
                                append(" · ")
                                append(item.body.take(80))
                            }
                        }
                    )
                )
            }
        }
        contentBox.addView(card)
    }

    private fun notificationAccessEnabled(): Boolean {
        val flat = android.provider.Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        return flat.split(':').any { it.contains(packageName) }
    }

    private fun kindLabel(kind: String): String = when (kind) {
        "image" -> "imagem"
        "files" -> "arquivo"
        else -> "texto"
    }

    private fun title(text: String): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(color(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        }

    private fun section(text: String): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(color(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }

    private fun muted(text: String): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(color(R.color.text_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }

    private fun emptyHint(text: String): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(color(R.color.text_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), dp(16), dp(14), dp(16))
        }

    private fun cardColumn(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_card)
        }

    private fun deviceRow(
        title: String,
        subtitle: String,
        actions: (LinearLayout.() -> Unit)? = null
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        row.addView(
            TextView(this).apply {
                text = title
                setTextColor(color(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
            }
        )
        row.addView(
            TextView(this).apply {
                text = subtitle
                setTextColor(color(R.color.text_muted))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(2), 0, if (actions != null) dp(10) else 0)
            }
        )
        if (actions != null) {
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            bar.actions()
            row.addView(bar)
        }
        return row
    }

    private fun statChip(label: String, value: String, weight: Float): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_chip)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
                .also { it.marginEnd = dp(6) }
        }
        box.addView(muted(label))
        box.addView(
            TextView(this).apply {
                text = value
                setTextColor(color(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(4), 0, 0)
            }
        )
        return box
    }

    private fun primaryButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(color(R.color.on_accent))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_button_primary)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }

    private fun dangerButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(color(R.color.danger))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_button_danger)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }

    private fun fieldBg() = GradientDrawable().apply {
        cornerRadius = dp(8).toFloat()
        setStroke(dp(1), color(R.color.outline))
        setColor(color(R.color.surface_elevated))
    }

    private fun divider(): View =
        View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(color(R.color.outline))
        }

    private fun thinDivider(): View =
        View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                .also { it.marginStart = dp(14); it.marginEnd = dp(14) }
            setBackgroundColor(color(R.color.outline))
        }

    private fun spacer(h: Int): View =
        View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(h))
        }

    private fun spacerH(w: Int): View =
        View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(w), 1) }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    private fun color(id: Int): Int = ContextCompat.getColor(this, id)

    private fun pairedSubtitle(host: String, port: Int): String {
        if (host.isNotBlank()) return "Linkado · $host:$port"
        val viaHub = lastStatus?.preferredLink?.startsWith("hub") == true ||
            lastStatus?.hubConfigured == true
        return if (viaHub) {
            "Linkado · sync via hub (LAN bloqueada nesta Wi‑Fi)"
        } else {
            "Linkado · offline na LAN (mesma Wi‑Fi necessária)"
        }
    }

    private fun humanTransport(id: String): String = when (id) {
        "lan" -> "LAN / AP local (PC)"
        "hub_wifi" -> "Hub via Wi‑Fi"
        "hub_cellular" -> "Hub via celular"
        "wifi_direct" -> "Wi‑Fi Direct"
        "bluetooth" -> "Bluetooth"
        else -> id
    }

    private fun transportDetail(t: TransportDto): String = when {
        !t.implemented -> "Ainda não disponível"
        !t.available -> when (t.reason) {
            "no_peers" -> "Nenhum peer na rede"
            "hub_not_configured" -> "Hub não configurado"
            "wrong_network" -> "Rede incompatível"
            else -> t.reason.ifBlank { "Indisponível" }
        }
        else -> "Disponível"
    }

    private fun humanNetwork(raw: String): String = when (raw) {
        "wifi_or_ethernet", "wifi", "ethernet" -> "Wi‑Fi / Ethernet"
        "cellular" -> "Celular"
        "unknown", "" -> "—"
        else -> raw
    }

    private fun fmt(epochMs: Long): String {
        if (epochMs <= 0L) return "—"
        return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(epochMs))
    }

    private class SimpleWatcher(private val onChange: (String) -> Unit) : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: android.text.Editable?) {
            onChange(s?.toString().orEmpty())
        }
    }

    private class HistoryChartView(
        context: android.content.Context,
        private val samples: List<SyncHistorySample>
    ) : View(context) {
        private val colors = mapOf(
            "jotter" to 0xFF3DAEE9.toInt(),
            "agenda" to 0xFF27AE60.toInt(),
            "agenda-timers" to 0xFFF39C12.toInt()
        )
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x33FFFFFF
            strokeWidth = 1f
            style = Paint.Style.STROKE
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 4f
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val padL = 16f
            val padR = 12f
            val padT = 12f
            val padB = 16f
            val w = width - padL - padR
            val h = height - padT - padB
            if (w <= 0f || h <= 0f) return
            for (i in 0..4) {
                val y = padT + h * i / 4f
                canvas.drawLine(padL, y, padL + w, y, gridPaint)
            }
            if (samples.isEmpty()) return
            val tMin = samples.minOf { it.t }.toFloat()
            val tMax = samples.maxOf { it.t }.toFloat().coerceAtLeast(tMin + 1f)
            samples.groupBy { it.stream }.forEach { (stream, list) ->
                val ordered = list.sortedBy { it.t }
                var score = 0f
                val points = ordered.map { sample ->
                    if (sample.ok) {
                        score += 1f + (sample.pushed + sample.pulled).coerceAtMost(20) * 0.05f
                    } else {
                        score = (score - 0.5f).coerceAtLeast(0f)
                    }
                    val x = padL + ((sample.t - tMin) / (tMax - tMin)) * w
                    x to score
                }
                val maxScore = points.maxOf { it.second }.coerceAtLeast(1f)
                val path = Path()
                points.forEachIndexed { index, (x, rawY) ->
                    val y = padT + h - (rawY / maxScore) * h
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                linePaint.color = colors[stream] ?: 0xFFB0B3B8.toInt()
                canvas.drawPath(path, linePaint)
            }
        }
    }
}

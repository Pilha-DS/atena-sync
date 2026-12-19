/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 *
 * Atena Sync is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Atena Sync is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Atena Sync.
 * If not, see <https://www.gnu.org/licenses/>.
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
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.openappslabs.sync.ui.AtUi
import com.openappslabs.sync.ui.fillWidth
import com.openappslabs.sync.ui.Tone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Native console for the local daemon.
 *
 * Navigation is a fixed bottom bar (mobile) over one scrollable screen at a
 * time; sub-screens push onto the same destination, so the back gesture returns
 * to the destination root instead of jumping between unrelated menus. All data
 * comes from the daemon snapshot in [refresh]; nothing here invents state.
 */
class MainActivity : Activity() {

    private enum class Destination { Home, Devices, Clipboard, Notifications, Apps, Settings }

    private enum class Route {
        Home,
        Devices,
        DeviceDetail,
        Requests,
        Clipboard,
        Notifications,
        Apps,
        Settings,
        Transports,
        PrivateNetwork,
        Diagnostics,
        KeepAlive,
        About
    }

    private enum class AppsTab { Connected, Streams }

    private enum class ClipFilter(val label: String) {
        All("Todos"),
        Text("Texto"),
        Image("Imagem"),
        Files("Arquivo")
    }

    private enum class HeroState(val title: String, val detail: String, val tone: Tone, val icon: Int) {
        Active("Sincronização ativa", "Tudo o que você copia chega aos outros dispositivos", Tone.Ok, R.drawable.ic_sync),
        Connecting("Conectando", "Dispositivo encontrado, fechando o link", Tone.Warning, R.drawable.ic_link),
        Offline("Sem conexão", "Nenhum transporte alcançou seus dispositivos", Tone.Warning, R.drawable.ic_lan),
        Unavailable("Serviço indisponível", "O daemon local não respondeu", Tone.Error, R.drawable.ic_alert)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ui by lazy { AtUi(this) }

    private var destination = Destination.Home
    private var route = Route.Home
    private var appsTab = AppsTab.Connected
    private var detailDeviceId: String = ""
    private var clipFilter = ClipFilter.All
    private var clipQuery: String = ""
    private var tokenRevealed = false
    private var apAdvancedOpen = false

    private var refreshInFlight = false
    private var serviceError: String? = null
    private var restartingDaemon = false

    /** Last SSID suggested in this session, used by "Esquecer". */
    private var lastApSsid: String = ""

    /** Clipboard timestamp already sent, so onResume does not repeat it. */
    private var lastClipboardStamp: Long = 0L
    private val requestNearby = 4201
    private val requestMedia = 4202
    private var openedKeepAliveOnce = false

    private lateinit var scroll: ScrollView
    private lateinit var contentBox: LinearLayout
    private lateinit var clipHistoryBox: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private val navIcons = LinkedHashMap<Destination, ImageView>()
    private val navLabels = LinkedHashMap<Destination, TextView>()
    private val navIconBoxes = LinkedHashMap<Destination, FrameLayout>()

    private var lastStatus: StatusResponse? = null
    private var lastPair: PairStatusResponse? = null
    private var lastHistory: List<SyncHistorySample> = emptyList()
    private var lastInstances: List<InstanceDto> = emptyList()
    private var lastClipboardItems: List<ClipboardItemDto> = emptyList()
    private var lastClipboardState: ClipboardStateResponse = ClipboardStateResponse()
    private var lastNotificationItems: List<NotificationItemDto> = emptyList()
    private var lastNotificationState: NotificationStateResponse = NotificationStateResponse()
    private var lastApAutoConnect: Boolean = false
    private var lastApRole: String = ApAuto.ROLE_AUTO
    private var lastApStatus: ApStatus? = null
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

    // --- lifecycle -------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.color(R.color.bg))
        }
        root.addView(buildHeader())

        scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isFillViewport = false
            isVerticalScrollBarEnabled = true
        }
        contentBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(28))
        }
        // Tablets: keep a readable column instead of stretching cards edge to edge.
        val maxContent = ui.dp(760)
        val available = resources.displayMetrics.widthPixels - ui.dp(32)
        val contentFrame = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        contentBox.layoutParams = FrameLayout.LayoutParams(
            minOf(maxContent, available),
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).also { it.gravity = Gravity.CENTER_HORIZONTAL }
        contentFrame.addView(contentBox)
        scroll.addView(contentFrame)
        root.addView(scroll)
        root.addView(buildBottomNav())
        setContentView(root)

        render()

        runCatching { SyncForegroundService.start(this) }
            .onFailure {
                serviceError = "Falha ao iniciar o serviço local"
                refreshHeader()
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

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (route != rootRoute(destination)) {
            route = rootRoute(destination)
            detailDeviceId = ""
            render(resetScroll = true)
            return
        }
        super.onBackPressed()
    }

    // --- chrome ----------------------------------------------------------

    private fun systemDimen(name: String, fallbackDp: Int): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else ui.dp(fallbackDp)
    }

    private fun buildHeader(): View {
        val statusBar = systemDimen("status_bar_height", 26)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.color(R.color.bg))
            setPadding(ui.dp(16), statusBar + ui.dp(10), ui.dp(12), ui.dp(6))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val identity = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        identity.addView(TextView(this).apply {
            text = "Atena Sync"
            setTextColor(ui.color(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        })
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ui.dp(4), 0, 0)
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ui.dp(7), ui.dp(7)).also { it.marginEnd = ui.dp(6) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ui.color(R.color.text_muted))
            }
        }
        statusText = TextView(this).apply {
            text = "Iniciando serviço local…"
            setTextColor(ui.color(R.color.text_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        statusRow.addView(statusDot)
        statusRow.addView(statusText)
        identity.addView(statusRow)
        top.addView(identity)
        top.addView(ui.iconButton(R.drawable.ic_settings, "Ajustes") { open(Destination.Settings) })
        header.addView(top)
        return header
    }

    private fun buildBottomNav(): View {
        val navBar = systemDimen("navigation_bar_height", 0)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_bottom_bar)
            setPadding(ui.dp(4), ui.dp(6), ui.dp(4), ui.dp(6) + navBar)
        }
        Destination.entries.forEach { dest ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                isClickable = true
                isFocusable = true
                minimumHeight = ui.dp(50)
                contentDescription = destinationLabel(dest)
                setOnClickListener { open(dest) }
            }
            val iconBox = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(ui.dp(46), ui.dp(26))
            }
            val image = ImageView(this).apply {
                setImageResource(destinationIcon(dest))
                layoutParams = FrameLayout.LayoutParams(ui.dp(20), ui.dp(20)).also { it.gravity = Gravity.CENTER }
            }
            iconBox.addView(image)
            val label = TextView(this).apply {
                text = destinationLabel(dest)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setPadding(ui.dp(1), ui.dp(3), ui.dp(1), 0)
            }
            cell.addView(iconBox)
            cell.addView(label)
            navIcons[dest] = image
            navIconBoxes[dest] = iconBox
            navLabels[dest] = label
            bar.addView(cell)
        }
        return bar
    }

    private fun destinationLabel(dest: Destination): String = when (dest) {
        Destination.Home -> "Início"
        Destination.Devices -> "Dispositivos"
        Destination.Clipboard -> "Clipboard"
        Destination.Notifications -> "Notificações"
        Destination.Apps -> "Apps"
        Destination.Settings -> "Ajustes"
    }

    private fun destinationIcon(dest: Destination): Int = when (dest) {
        Destination.Home -> R.drawable.ic_home
        Destination.Devices -> R.drawable.ic_devices
        Destination.Clipboard -> R.drawable.ic_clipboard
        Destination.Notifications -> R.drawable.ic_bell
        Destination.Apps -> R.drawable.ic_apps
        Destination.Settings -> R.drawable.ic_settings
    }

    private fun rootRoute(dest: Destination): Route = when (dest) {
        Destination.Home -> Route.Home
        Destination.Devices -> Route.Devices
        Destination.Clipboard -> Route.Clipboard
        Destination.Notifications -> Route.Notifications
        Destination.Apps -> Route.Apps
        Destination.Settings -> Route.Settings
    }

    private fun destinationFor(target: Route): Destination = when (target) {
        Route.Home -> Destination.Home
        Route.Devices, Route.DeviceDetail, Route.Requests -> Destination.Devices
        Route.Clipboard -> Destination.Clipboard
        Route.Notifications -> Destination.Notifications
        Route.Apps -> Destination.Apps
        Route.Settings, Route.Transports, Route.PrivateNetwork, Route.Diagnostics,
        Route.KeepAlive, Route.About -> Destination.Settings
    }

    private fun open(dest: Destination) {
        destination = dest
        route = rootRoute(dest)
        detailDeviceId = ""
        render(resetScroll = true)
    }

    private fun go(target: Route) {
        destination = destinationFor(target)
        route = target
        render(resetScroll = true)
    }

    private fun openDevice(deviceId: String) {
        detailDeviceId = deviceId
        destination = Destination.Devices
        route = Route.DeviceDetail
        render(resetScroll = true)
    }

    private fun refreshNav() {
        Destination.entries.forEach { dest ->
            val selected = dest == destination
            val tint = ui.color(if (selected) R.color.accent else R.color.text_muted)
            navIcons[dest]?.setColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_IN)
            navLabels[dest]?.setTextColor(tint)
            navLabels[dest]?.typeface = Typeface.create(
                "sans-serif-medium",
                if (selected) Typeface.BOLD else Typeface.NORMAL
            )
            navIconBoxes[dest]?.background = if (selected) {
                ContextCompat.getDrawable(this, R.drawable.bg_nav_selected)
            } else {
                null
            }
        }
    }

    private fun refreshHeader() {
        val status = lastStatus
        val (label, tone) = when {
            serviceError != null -> "Serviço local indisponível" to Tone.Error
            status == null -> "Iniciando serviço local…" to Tone.Warning
            else -> "Serviço local ativo" to Tone.Ok
        }
        val device = status?.deviceName.orEmpty().ifBlank { null }
        statusText.text = if (device != null) "$label · $device" else label
        (statusDot.background as? GradientDrawable)?.setColor(ui.toneColor(tone))
    }

    // --- rendering -------------------------------------------------------

    private fun render(resetScroll: Boolean = false) {
        val keepY = if (resetScroll) 0 else scroll.scrollY
        contentBox.removeAllViews()
        when (route) {
            Route.Home -> renderHome()
            Route.Devices -> renderDevices()
            Route.DeviceDetail -> renderDeviceDetail()
            Route.Requests -> renderRequests()
            Route.Clipboard -> renderClipboard()
            Route.Notifications -> renderNotifications()
            Route.Apps -> renderApps()
            Route.Settings -> renderSettings()
            Route.Transports -> renderTransports()
            Route.PrivateNetwork -> renderPrivateNetwork()
            Route.Diagnostics -> renderDiagnostics()
            Route.KeepAlive -> renderKeepAlive()
            Route.About -> renderAbout()
        }
        refreshNav()
        refreshHeader()
        scroll.post { scroll.scrollTo(0, keepY) }
    }

    private fun anyInputFocused(): Boolean {
        val focused = currentFocus ?: return false
        return focused is EditText && focused.isShown && focused.windowToken != null
    }

    private fun pageHeader(
        titleText: String,
        subtitleText: String? = null,
        back: Boolean = false,
        actions: LinearLayout.() -> Unit = {}
    ): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ui.dp(6), 0, ui.dp(10))
        }
        if (back) {
            header.addView(ui.iconButton(R.drawable.ic_chevron_left, "Voltar") {
                route = rootRoute(destination)
                render(resetScroll = true)
            })
            header.addView(ui.spacer(0, 10))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(ui.title(titleText))
        if (!subtitleText.isNullOrBlank()) {
            texts.addView(ui.spacer(3))
            texts.addView(ui.subtitle(subtitleText))
        }
        header.addView(texts)
        val actionBar = ui.row().apply { gravity = Gravity.END }
        actionBar.actions()
        header.addView(actionBar)
        return header
    }

    private fun cardHeader(titleText: String, subtitleText: String? = null): View {
        val box = ui.column()
        box.addView(ui.sectionTitle(titleText))
        if (!subtitleText.isNullOrBlank()) {
            box.addView(ui.spacer(3))
            box.addView(ui.subtitle(subtitleText))
        }
        return box
    }

    private fun sectionLabel(text: String, topDp: Int = 20): View {
        val box = ui.column().apply { setPadding(0, ui.dp(topDp), 0, ui.dp(8)) }
        box.addView(ui.label(text.uppercase(Locale.getDefault())))
        return box
    }

    // --- home ------------------------------------------------------------

    private fun renderHome() {
        val status = lastStatus
        contentBox.addView(
            pageHeader(
                titleText = "Início",
                subtitleText = status?.let { st ->
                    "${st.deviceName.ifBlank { "Este aparelho" }} · versão ${st.version}"
                } ?: "Conectando ao serviço local…",
                actions = {
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") { refreshAsync() })
                }
            )
        )

        if (SurvivalGuide.needsAttention(this)) {
            val warn = ui.surfaceCard(14)
            warn.addView(ui.row().apply {
                addView(ui.icon(R.drawable.ic_alert, 18, ui.color(R.color.warning)))
                addView(ui.spacer(0, 10))
                addView(ui.body("O Sync pode parar em segundo plano").also {
                    it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
            })
            warn.addView(ui.spacer(6))
            warn.addView(ui.muted("Faltam permissões de notificação, bateria ou inicialização automática."))
            warn.addView(ui.spacer(10))
            warn.addView(ui.secondaryButton("Abrir checklist", iconRes = R.drawable.ic_shield) {
                go(Route.KeepAlive)
            })
            contentBox.addView(warn)
            contentBox.addView(ui.spacer(12))
        }

        renderHeroCard()
        contentBox.addView(ui.spacer(12))
        renderSummaryGrid()
        contentBox.addView(ui.spacer(20))
        renderActiveConnections()
        contentBox.addView(ui.spacer(20))
        renderQuickActions()
        contentBox.addView(ui.spacer(20))
        renderActivityCard()
        contentBox.addView(ui.spacer(16))
        contentBox.addView(
            ui.muted("Interface e daemon são processos separados: fechar esta tela não interrompe a sincronização.")
                .also { it.gravity = Gravity.CENTER }
        )
    }

    private fun renderHeroCard() {
        val status = lastStatus
        val activeLinks = status?.links.orEmpty().filter { it.available }
        val state = when {
            serviceError != null || status == null -> HeroState.Unavailable
            activeLinks.isNotEmpty() -> HeroState.Active
            status.peers.isNotEmpty() -> HeroState.Connecting
            else -> HeroState.Offline
        }
        val card = ui.surfaceCard(16)
        val head = ui.row()
        head.addView(ui.avatar(state.icon, 46, ui.toneColor(state.tone)))
        head.addView(ui.spacer(0, 12))
        val titleColumn = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleColumn.addView(ui.body(state.title).also {
            it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        titleColumn.addView(ui.spacer(2))
        val connected = activeLinks.mapNotNull { it.peerDeviceId }.distinct().size
        titleColumn.addView(ui.subtitle(
            if (connected > 0) "$connected dispositivo(s) conectado(s) · ${state.detail}" else state.detail
        ))
        head.addView(titleColumn)
        card.addView(head)
        card.addView(ui.spacer(12))
        card.addView(ui.divider(0))
        card.addView(ui.spacer(8))

        val preferred = activeLinks.firstOrNull()
        card.addView(ui.kvRow("Serviço local", if (status != null && serviceError == null) "Ativo" else "Indisponível"))
        card.addView(ui.kvRow("Rede atual", humanNetwork(status?.network.orEmpty())))
        card.addView(ui.kvRow("Transporte ativo", preferred?.let { humanLane(it) } ?: "—"))
        card.addView(ui.kvRow("Última sincronização", lastHistory.maxByOrNull { it.t }?.let { fmt(it.t) } ?: "—"))
        if (state == HeroState.Unavailable) {
            card.addView(ui.spacer(10))
            card.addView(ui.secondaryButton("Reiniciar daemon", iconRes = R.drawable.ic_power) {
                restartDaemon()
            }.fillWidth())
        }
        contentBox.addView(card)
    }

    private fun renderSummaryGrid() {
        val status = lastStatus
        val connected = status?.links.orEmpty().filter { it.available }
            .mapNotNull { it.peerDeviceId }.distinct().size
        val paired = lastPair?.pairedDeviceIds?.size ?: 0
        val requests = lastPair?.inbox?.size ?: 0
        val clips = lastClipboardState.items
        val items = listOf(
            SummaryItem(R.drawable.ic_link, "$connected", "Conectados", Tone.Ok) { open(Destination.Devices) },
            SummaryItem(R.drawable.ic_devices, "$paired", "Vinculados", Tone.Neutral) { open(Destination.Devices) },
            SummaryItem(R.drawable.ic_bell, "$requests", "Solicitações", if (requests > 0) Tone.Warning else Tone.Neutral) {
                go(Route.Requests)
            },
            SummaryItem(R.drawable.ic_clipboard, "$clips", "No clipboard", Tone.Neutral) { open(Destination.Clipboard) }
        )
        contentBox.addView(statGrid(items))
    }

    private data class SummaryItem(
        val icon: Int,
        val value: String,
        val label: String,
        val tone: Tone,
        val onClick: () -> Unit
    )

    private fun statGrid(items: List<SummaryItem>): View {
        val wrapper = ui.column()
        items.chunked(2).forEachIndexed { rowIndex, rowItems ->
            if (rowIndex > 0) wrapper.addView(ui.spacer(8))
            val row = ui.row().apply { weightSum = 2f }
            rowItems.forEachIndexed { index, item ->
                if (index > 0) row.addView(ui.spacer(0, 8))
                row.addView(statCard(item))
            }
            if (rowItems.size == 1) {
                row.addView(ui.spacer(0, 8).also { filler ->
                    (filler.layoutParams as LinearLayout.LayoutParams).weight = 1f
                })
            }
            wrapper.addView(row)
        }
        return wrapper
    }

    private fun statCard(item: SummaryItem): View {
        val card = ui.surfaceCard(12)
        card.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        card.isClickable = true
        card.isFocusable = true
        card.setOnClickListener { item.onClick() }
        val head = ui.row()
        head.addView(ui.icon(item.icon, 16, ui.toneColor(item.tone)))
        head.addView(ui.spacer(0, 8))
        head.addView(ui.label(item.label.uppercase(Locale.getDefault())).also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        card.addView(head)
        card.addView(ui.spacer(6))
        card.addView(ui.body(item.value).also {
            it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        return card
    }

    private fun renderActiveConnections() {
        val header = ui.row()
        header.addView(ui.sectionTitle("Conexões ativas").also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val links = lastStatus?.links.orEmpty().filter { it.available }
        if (links.isNotEmpty()) {
            header.addView(ui.pill("${links.size}", Tone.Ok))
        }
        contentBox.addView(header)
        contentBox.addView(ui.spacer(8))

        if (links.isEmpty()) {
            contentBox.addView(emptyCard(
                R.drawable.ic_lan,
                "Nenhuma conexão ativa",
                "Abra o PC na mesma rede ou configure o hub em Ajustes."
            ))
            return
        }
        val card = ui.surfaceCard(0)
        links.forEachIndexed { index, link ->
            if (index > 0) card.addView(ui.divider(0))
            card.addView(connectionRow(link))
        }
        contentBox.addView(card)
    }

    private fun connectionRow(link: LinkDto): View {
        val peerId = link.peerDeviceId.orEmpty()
        val peer = peerById(peerId)
        val name = peer?.deviceName?.ifBlank { null } ?: "Dispositivo ${peerId.take(6).ifBlank { "?" }}"
        val row = ui.row().apply {
            setPadding(ui.dp(14), ui.dp(12), ui.dp(12), ui.dp(12))
            isClickable = peerId.isNotBlank()
            isFocusable = peerId.isNotBlank()
            if (peerId.isNotBlank()) setOnClickListener { openDevice(peerId) }
        }
        row.addView(ui.avatar(deviceIcon(peer), 38))
        row.addView(ui.spacer(0, 12))
        val texts = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(ui.body(name).also {
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        texts.addView(ui.spacer(3))
        texts.addView(ui.subtitle(
            listOfNotNull(
                humanLane(link),
                link.directions?.outbound?.latencyMs?.let { "${it} ms" },
                link.directions?.outbound?.bytesPerSec?.takeIf { it > 1 }?.let { "↑ ${humanRate(it)}" },
                link.directions?.inbound?.bytesPerSec?.takeIf { it > 1 }?.let { "↓ ${humanRate(it)}" }
            ).joinToString(" · ")
        ))
        row.addView(texts)
        if (peerId.isNotBlank()) {
            row.addView(ui.icon(R.drawable.ic_chevron_right, 16, ui.color(R.color.text_muted)))
        }
        return row
    }

    private fun renderQuickActions() {
        contentBox.addView(ui.sectionTitle("Ações rápidas"))
        contentBox.addView(ui.spacer(8))
        val grid = ui.column()
        val first = ui.row().apply { weightSum = 2f }
        first.addView(ui.primaryButton("Vincular dispositivo", iconRes = R.drawable.ic_plus) {
            openPairingDialog()
        }.also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        first.addView(ui.spacer(0, 8))
        first.addView(ui.secondaryButton("Enviar clipboard", iconRes = R.drawable.ic_send) {
            sendLocalClipboard(true)
        }.also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        grid.addView(first)
        grid.addView(ui.spacer(8))
        val second = ui.row().apply { weightSum = 2f }
        second.addView(ui.secondaryButton("Abrir clipboard", iconRes = R.drawable.ic_clipboard) {
            open(Destination.Clipboard)
        }.also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        second.addView(ui.spacer(0, 8))
        second.addView(ui.secondaryButton("Gerenciar conexões", iconRes = R.drawable.ic_devices) {
            open(Destination.Devices)
        }.also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        grid.addView(second)
        contentBox.addView(grid)
    }

    private fun renderActivityCard() {
        val card = ui.surfaceCard(14)
        val header = ui.row()
        val texts = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(ui.sectionTitle("Atividade de sincronização"))
        texts.addView(ui.spacer(2))
        texts.addView(ui.subtitle("Amostras desde o início do daemon"))
        header.addView(texts)
        header.addView(ui.pill("${lastHistory.size} amostras", Tone.Neutral))
        card.addView(header)
        card.addView(ui.spacer(10))
        card.addView(HistoryChartView(this, lastHistory).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(170))
        })
        card.addView(ui.spacer(4))
        card.addView(ui.muted("jotter · agenda · agenda-timers"))
        contentBox.addView(card)
    }

    // --- devices ---------------------------------------------------------

    private fun renderDevices() {
        val pair = lastPair
        val unpaired = pair?.nearby.orEmpty().filter { !it.paired }
        contentBox.addView(
            pageHeader(
                titleText = "Dispositivos",
                subtitleText = "${pair?.pairedDeviceIds?.size ?: 0} vinculado(s) · ${unpaired.size} disponível(is)",
                actions = {
                    addView(ui.iconButton(
                        R.drawable.ic_bell,
                        "Solicitações de pareamento",
                        badge = pair?.inbox?.size ?: 0
                    ) { go(Route.Requests) })
                    addView(ui.spacer(0, 8))
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") { refreshAsync() })
                }
            )
        )
        contentBox.addView(ui.primaryButton("Vincular dispositivo", iconRes = R.drawable.ic_plus) {
            openPairingDialog()
        }.fillWidth())
        contentBox.addView(ui.spacer(12))

        val inbox = pair?.inbox.orEmpty()
        if (inbox.isNotEmpty()) {
            val warn = ui.surfaceCard(14).apply {
                isClickable = true
                isFocusable = true
                setOnClickListener { go(Route.Requests) }
            }
            val row = ui.row()
            row.addView(ui.icon(R.drawable.ic_bell, 18, ui.color(R.color.warning)))
            row.addView(ui.spacer(0, 10))
            row.addView(ui.body(
                if (inbox.size == 1) "1 solicitação de pareamento" else "${inbox.size} solicitações de pareamento"
            ).also {
                it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            row.addView(ui.icon(R.drawable.ic_chevron_right, 16, ui.color(R.color.text_muted)))
            warn.addView(row)
            contentBox.addView(warn)
            contentBox.addView(ui.spacer(16))
        }

        contentBox.addView(sectionLabel("Dispositivos vinculados", topDp = 4))
        val paired = pair?.pairedDevices.orEmpty()
        if (paired.isEmpty()) {
            contentBox.addView(emptyCard(
                R.drawable.ic_devices,
                "Nenhum dispositivo vinculado",
                "Vincule o PC para começar a sincronizar."
            ))
        } else {
            val card = ui.surfaceCard(0)
            paired.forEachIndexed { index, peer ->
                if (index > 0) card.addView(ui.divider(0))
                card.addView(deviceRowView(peer))
            }
            contentBox.addView(card)
        }

        contentBox.addView(sectionLabel("Disponíveis na rede"))
        if (unpaired.isEmpty()) {
            contentBox.addView(emptyCard(
                R.drawable.ic_wifi,
                "Ninguém visível agora",
                "PC e celular precisam estar na mesma rede (sem guest/VLAN)."
            ))
        } else {
            val card = ui.surfaceCard(0)
            unpaired.forEachIndexed { index, peer ->
                if (index > 0) card.addView(ui.divider(0))
                val row = ui.row().apply { setPadding(ui.dp(14), ui.dp(12), ui.dp(12), ui.dp(12)) }
                row.addView(ui.avatar(deviceIcon(peer), 38))
                row.addView(ui.spacer(0, 12))
                val texts = ui.column().apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                texts.addView(ui.body(peer.deviceName.ifBlank { peer.deviceId.take(8) }).also {
                    it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                texts.addView(ui.subtitle("Visível · ${peer.host}:${peer.port}"))
                row.addView(texts)
                row.addView(ui.secondaryButton("Vincular") { runPairAction("request", peer.deviceId) })
                card.addView(row)
            }
            contentBox.addView(card)
        }

        contentBox.addView(ui.spacer(20))
        val apCard = ui.surfaceCard(14)
        apCard.addView(cardHeader("Rede privada", "Conexão direta hospedada pelo PC"))
        apCard.addView(ui.spacer(8))
        apCard.addView(ui.secondaryButton("Gerenciar rede privada", iconRes = R.drawable.ic_lock) {
            go(Route.PrivateNetwork)
        })
        contentBox.addView(apCard)
    }

    private fun deviceRowView(peer: PeerDto): View {
        val link = linkFor(peer.deviceId)
        val connected = link != null && link.available
        val row = ui.row().apply {
            setPadding(ui.dp(14), ui.dp(12), ui.dp(12), ui.dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { openDevice(peer.deviceId) }
        }
        row.addView(ui.avatar(deviceIcon(peer), 40))
        row.addView(ui.spacer(0, 12))
        val texts = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameRow = ui.row()
        nameRow.addView(ui.body(peer.deviceName.ifBlank { peer.deviceId.take(8) }).also {
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        nameRow.addView(ui.spacer(0, 8))
        nameRow.addView(ui.pill(if (connected) "Conectado" else "Offline", if (connected) Tone.Ok else Tone.Neutral))
        texts.addView(nameRow)
        texts.addView(ui.spacer(3))
        texts.addView(ui.subtitle(deviceMetrics(peer, link)))
        row.addView(texts)
        row.addView(ui.icon(R.drawable.ic_chevron_right, 16, ui.color(R.color.text_muted)))
        return row
    }

    private fun deviceMetrics(peer: PeerDto, link: LinkDto?): String {
        if (link == null) return pairedSubtitle(peer.host, peer.port)
        val parts = mutableListOf(humanLane(link))
        link.directions?.outbound?.latencyMs?.let { parts += "${it} ms" }
        link.directions?.outbound?.bytesPerSec?.takeIf { it > 1 }?.let { parts += "↑ ${humanRate(it)}" }
        link.directions?.inbound?.bytesPerSec?.takeIf { it > 1 }?.let { parts += "↓ ${humanRate(it)}" }
        return parts.joinToString(" · ")
    }

    private fun renderDeviceDetail() {
        val peer = peerById(detailDeviceId)
        val link = linkFor(detailDeviceId)
        val paired = lastPair?.pairedDeviceIds?.contains(detailDeviceId) == true
        contentBox.addView(
            pageHeader(
                titleText = peer?.deviceName?.ifBlank { null } ?: "Dispositivo",
                subtitleText = if (paired) "Vinculado a este aparelho" else "Disponível na rede",
                back = true,
                actions = {
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") { refreshAsync() })
                }
            )
        )
        val connected = link != null && link.available
        val card = ui.surfaceCard(16)
        val head = ui.row()
        head.addView(ui.avatar(deviceIcon(peer), 46))
        head.addView(ui.spacer(0, 12))
        val texts = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(ui.body(peer?.deviceName?.ifBlank { null } ?: "Dispositivo").also {
            it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        texts.addView(ui.spacer(4))
        texts.addView(ui.pill(if (connected) "Conectado" else "Offline", if (connected) Tone.Ok else Tone.Neutral))
        head.addView(texts)
        card.addView(head)
        card.addView(ui.spacer(12))
        card.addView(ui.divider(0))
        card.addView(ui.spacer(8))
        card.addView(ui.kvRow("Identificador", detailDeviceId.ifBlank { "—" }, mono = true))
        card.addView(ui.kvRow("Endereço IP", peer?.host?.ifBlank { "—" } ?: "—", mono = true))
        card.addView(ui.kvRow("Porta", peer?.port?.takeIf { it > 0 }?.toString() ?: "—", mono = true))
        card.addView(ui.kvRow("Transporte", link?.let { humanLane(it) } ?: "—"))
        card.addView(ui.kvRow(
            "Latência de envio",
            link?.directions?.outbound?.latencyMs?.let { "$it ms" } ?: "—"
        ))
        card.addView(ui.kvRow(
            "Latência de recebimento",
            link?.directions?.inbound?.latencyMs?.let { "$it ms" } ?: "—"
        ))
        card.addView(ui.kvRow(
            "Velocidade de envio",
            link?.directions?.outbound?.bytesPerSec?.takeIf { it > 1 }?.let { humanRate(it) } ?: "—"
        ))
        card.addView(ui.kvRow(
            "Velocidade de recebimento",
            link?.directions?.inbound?.bytesPerSec?.takeIf { it > 1 }?.let { humanRate(it) } ?: "—"
        ))
        card.addView(ui.kvRow("Última atividade", peer?.lastSeenAt?.takeIf { it > 0 }?.let { fmt(it) } ?: "—"))
        contentBox.addView(card)

        contentBox.addView(ui.spacer(16))
        contentBox.addView(ui.secondaryButton("Fazer novo pedido de vínculo", iconRes = R.drawable.ic_link) {
            runPairAction("request", detailDeviceId)
        })
        contentBox.addView(ui.spacer(8))
        contentBox.addView(ui.secondaryButton("Copiar identificador", iconRes = R.drawable.ic_copy) {
            ui.copyToClipboard("Atena device id", detailDeviceId)
        })
        contentBox.addView(ui.spacer(16))
        contentBox.addView(ui.note(
            "Desvincular ou cancelar um pedido ainda não é suportado pelo daemon. " +
                "Para trocar o vínculo, gere um novo token em Vincular dispositivo.",
            Tone.Neutral
        ))
    }

    private fun renderRequests() {
        val pair = lastPair
        contentBox.addView(
            pageHeader(
                titleText = "Solicitações",
                subtitleText = "Pareamento entre este aparelho e outros",
                back = true,
                actions = {
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") { refreshAsync() })
                }
            )
        )
        contentBox.addView(sectionLabel("Recebidas", topDp = 0))
        if (pair == null || pair.inbox.isEmpty()) {
            contentBox.addView(emptyCard(R.drawable.ic_bell, "Nenhuma solicitação", "Pedidos de pareamento aparecem aqui."))
        } else {
            pair.inbox.forEach { offer ->
                val card = ui.surfaceCard(14)
                val head = ui.row()
                head.addView(ui.avatar(R.drawable.ic_devices, 38))
                head.addView(ui.spacer(0, 12))
                val texts = ui.column().apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                texts.addView(ui.body(offer.fromDeviceName.ifBlank { offer.fromDeviceId.take(8) }).also {
                    it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                texts.addView(ui.subtitle("Quer vincular · ${fmt(offer.at)}"))
                head.addView(texts)
                card.addView(head)
                card.addView(ui.spacer(10))
                val actions = ui.row().apply { weightSum = 2f }
                actions.addView(ui.primaryButton("Aceitar") { runPairAction("accept", offer.fromDeviceId) }
                    .also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
                actions.addView(ui.spacer(0, 8))
                actions.addView(ui.secondaryButton("Recusar") { runPairAction("reject", offer.fromDeviceId) }
                    .also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
                card.addView(actions)
                contentBox.addView(card)
                contentBox.addView(ui.spacer(8))
            }
        }

        contentBox.addView(sectionLabel("Enviadas", topDp = 16))
        if (pair == null || pair.outgoing.isEmpty()) {
            contentBox.addView(emptyCard(R.drawable.ic_send, "Nada enviado", "Pedidos feitos por este aparelho aparecem aqui."))
        } else {
            val card = ui.surfaceCard(0)
            pair.outgoing.forEachIndexed { index, offer ->
                if (index > 0) card.addView(ui.divider(0))
                val row = ui.row().apply { setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12)) }
                row.addView(ui.avatar(R.drawable.ic_send, 36))
                row.addView(ui.spacer(0, 12))
                val texts = ui.column().apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                texts.addView(ui.body("Aguardando aceite").also {
                    it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                texts.addView(ui.subtitle("${offer.fromDeviceName.ifBlank { "peer" }} · ${fmt(offer.at)}"))
                row.addView(texts)
                row.addView(ui.pill("Pendente", Tone.Warning))
                card.addView(row)
            }
            contentBox.addView(card)
            contentBox.addView(ui.spacer(12))
            contentBox.addView(ui.note(
                "Cancelar um pedido enviado ainda não é suportado pelo daemon; " +
                    "o pedido expira quando o outro lado recusa.",
                Tone.Neutral
            ))
        }
    }

    // --- clipboard -------------------------------------------------------

    private fun renderClipboard() {
        val cs = lastClipboardState
        contentBox.addView(
            pageHeader(
                titleText = "Clipboard",
                subtitleText = when {
                    !cs.enabled -> "Desligado neste daemon"
                    cs.paused -> "Sincronização pausada"
                    else -> "Histórico compartilhado com seus dispositivos"
                },
                actions = {
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") { refreshAsync() })
                }
            )
        )

        val control = ui.surfaceCard(16)
        val toggleRow = ui.row()
        val texts = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(ui.body(if (cs.paused) "Sincronização pausada" else "Sincronização ativa").also {
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        texts.addView(ui.spacer(2))
        texts.addView(ui.subtitle(if (cs.paused) "Nada entra nem sai" else "Texto, imagem e arquivo"))
        toggleRow.addView(texts)
        toggleRow.addView(android.widget.Switch(this).apply {
            isChecked = !cs.paused
            isEnabled = cs.enabled
            setOnCheckedChangeListener { _, checked ->
                val server = SyncApp.serverOrNull() ?: return@setOnCheckedChangeListener
                uiScope.launch {
                    withContext(Dispatchers.IO) { runCatching { server.clipboard()?.setPaused(!checked) } }
                    refreshAsync()
                }
            }
        })
        control.addView(toggleRow)
        control.addView(ui.spacer(10))
        control.addView(ui.divider(0))
        control.addView(ui.spacer(6))
        control.addView(ui.kvRow("Itens", "${cs.items}"))
        control.addView(ui.kvRow("Armazenamento", humanBytes(cs.bytes)))
        control.addView(ui.kvRow("Limite por item", humanBytes(cs.maxBytes)))
        control.addView(ui.spacer(10))
        val actions = ui.row().apply { weightSum = 2f }
        actions.addView(ui.primaryButton("Enviar clipboard", iconRes = R.drawable.ic_send) {
            sendLocalClipboard(true)
        }.also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        actions.addView(ui.spacer(0, 8))
        actions.addView(ui.secondaryButton("Limpar histórico", iconRes = R.drawable.ic_trash) {
            ui.confirm(
                "Limpar histórico do clipboard",
                "Todos os itens sincronizados serão removidos deste aparelho. Não há como desfazer.",
                "Limpar",
                destructive = true
            ) {
                val server = SyncApp.serverOrNull() ?: return@confirm
                uiScope.launch {
                    withContext(Dispatchers.IO) { runCatching { server.clipboard()?.clear() } }
                    ui.toast("Histórico limpo")
                    refreshAsync()
                }
            }
        }.also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        control.addView(actions)
        contentBox.addView(control)

        contentBox.addView(ui.spacer(10))
        contentBox.addView(ui.note(
            "O Android só deixa o app ler o clipboard em primeiro plano. " +
                "Ao abrir esta tela o conteúdo copiado é enviado; em segundo plano quem envia é o teclado Atena.",
            Tone.Neutral
        ))

        contentBox.addView(ui.spacer(16))
        contentBox.addView(ui.searchField("Pesquisar no histórico", clipQuery) {
            clipQuery = it
            renderClipHistory()
        })
        contentBox.addView(ui.spacer(8))
        val chips = ui.row()
        ClipFilter.entries.forEachIndexed { index, filter ->
            if (index > 0) chips.addView(ui.spacer(0, 8))
            chips.addView(ui.chip(filter.label, clipFilter == filter) {
                clipFilter = filter
                render(resetScroll = false)
            })
        }
        contentBox.addView(chips)

        clipHistoryBox = ui.column()
        contentBox.addView(ui.spacer(12))
        contentBox.addView(clipHistoryBox)
        renderClipHistory()
    }

    /** Only the history list is rebuilt while the user types in the search box. */
    private fun renderClipHistory() {
        if (!::clipHistoryBox.isInitialized) return
        clipHistoryBox.removeAllViews()
        val items = filteredClipboard()
        if (items.isEmpty()) {
            clipHistoryBox.addView(emptyCard(
                R.drawable.ic_clipboard,
                if (clipQuery.isBlank() && clipFilter == ClipFilter.All) {
                    "Seu histórico está vazio"
                } else {
                    "Nada encontrado"
                },
                if (clipQuery.isBlank() && clipFilter == ClipFilter.All) {
                    "Copie algo no PC ou toque em Enviar clipboard para começar."
                } else {
                    "Tente outro termo ou troque o filtro de tipo."
                }
            ))
            return
        }
        val card = ui.surfaceCard(0)
        items.forEachIndexed { index, item ->
            if (index > 0) card.addView(ui.divider(0))
            card.addView(clipboardRow(item))
        }
        clipHistoryBox.addView(card)
    }

    private fun filteredClipboard(): List<ClipboardItemDto> {
        val query = clipQuery.trim().lowercase(Locale.getDefault())
        return lastClipboardItems.asReversed().filter { item ->
            val kindOk = when (clipFilter) {
                ClipFilter.All -> true
                ClipFilter.Text -> item.kind == ClipboardService.KIND_TEXT
                ClipFilter.Image -> item.kind == ClipboardService.KIND_IMAGE
                ClipFilter.Files -> item.kind == ClipboardService.KIND_FILES
            }
            if (!kindOk) return@filter false
            if (query.isBlank()) return@filter true
            item.text.lowercase(Locale.getDefault()).contains(query) ||
                item.fileName.lowercase(Locale.getDefault()).contains(query) ||
                item.originName.lowercase(Locale.getDefault()).contains(query)
        }
    }

    private fun clipboardRow(item: ClipboardItemDto): View {
        val row = ui.row().apply {
            setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { openClipboardItem(item) }
        }
        row.addView(ui.avatar(kindIcon(item.kind), 38))
        row.addView(ui.spacer(0, 12))
        val texts = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val preview = when (item.kind) {
            ClipboardService.KIND_IMAGE -> "Imagem · ${item.fileName.ifBlank { "clipboard" }}"
            ClipboardService.KIND_FILES -> "Arquivo · ${item.fileName.ifBlank { "arquivo" }}"
            else -> item.text.take(140).ifBlank { "(vazio)" }
        }
        texts.addView(ui.body(preview).also {
            it.maxLines = 2
            it.ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(ui.spacer(3))
        texts.addView(ui.subtitle(
            listOfNotNull(
                item.originName.ifBlank { item.originDeviceId.take(8) }.ifBlank { "desconhecido" },
                fmt(item.createdAt),
                item.sizeBytes.takeIf { it > 0 }?.let { humanBytes(it) },
                if (item.skipped) "grande demais" else null
            ).joinToString(" · ")
        ))
        row.addView(texts)
        row.addView(ui.pill(kindLabel(item.kind), Tone.Neutral))
        return row
    }

    private fun openClipboardItem(item: ClipboardItemDto) {
        ui.dialog(kindLabel(item.kind)) { _, parent ->
            if (item.kind == ClipboardService.KIND_TEXT) {
                val textScroll = ScrollView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ui.dp(160)
                    )
                    addView(ui.mono(item.text.ifBlank { "(vazio)" }, 12.5f).apply {
                        setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
                    })
                }
                parent.addView(textScroll)
            } else {
                parent.addView(ui.body(item.fileName.ifBlank { "arquivo" }))
            }
            parent.addView(ui.spacer(10))
            parent.addView(ui.kvRow("Origem", item.originName.ifBlank { item.originDeviceId.take(8) }.ifBlank { "—" }))
            parent.addView(ui.kvRow("Data", fmt(item.createdAt)))
            parent.addView(ui.kvRow("Tamanho", if (item.sizeBytes > 0) humanBytes(item.sizeBytes) else "—"))
            parent.addView(ui.kvRow("Tipo", item.mimeType.ifBlank { "—" }))
            parent.addView(ui.spacer(12))
            val actions = ui.row().apply { weightSum = 2f }
            if (item.kind == ClipboardService.KIND_TEXT) {
                actions.addView(ui.primaryButton("Copiar") {
                    val manager = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    manager.setPrimaryClip(android.content.ClipData.newPlainText("Atena", item.text))
                    ui.toast("Copiado")
                }.also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
                actions.addView(ui.spacer(0, 8))
            }
            actions.addView(ui.secondaryButton("Reenviar") {
                val sync = SyncApp.serverOrNull()?.clipboardSync() ?: run {
                    ui.toast("Serviço não está pronto")
                    return@secondaryButton
                }
                uiScope.launch {
                    withContext(Dispatchers.IO) { runCatching { sync.publishToPeers(item) } }
                    ui.toast("Reenviado")
                }
            }.also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
            parent.addView(actions)
            parent.addView(ui.spacer(6))
            parent.addView(ui.muted("Excluir um item individual ainda não é suportado; use Limpar histórico."))
        }
    }

    // --- notifications ---------------------------------------------------

    private fun renderNotifications() {
        val ns = lastNotificationState
        val accessOk = notificationAccessEnabled()
        contentBox.addView(
            pageHeader(
                titleText = "Notificações",
                subtitleText = when {
                    !ns.enabled -> "Desligado neste aparelho"
                    ns.paused -> "Espelhamento pausado"
                    else -> "${ns.items} itens · histórico ${ns.history}"
                },
                actions = {
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") { refreshAsync() })
                }
            )
        )

        if (!accessOk) {
            val warn = ui.surfaceCard(14)
            warn.addView(ui.row().apply {
                addView(ui.icon(R.drawable.ic_alert, 18, ui.color(R.color.danger)))
                addView(ui.spacer(0, 10))
                addView(ui.body("Acesso a notificações desligado").also {
                    it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
            })
            warn.addView(ui.spacer(6))
            warn.addView(ui.muted("Sem essa permissão o celular não envia WhatsApp/e-mail para o PC."))
            warn.addView(ui.spacer(10))
            warn.addView(ui.primaryButton("Abrir configuração") {
                startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                )
            }.fillWidth())
            contentBox.addView(warn)
            contentBox.addView(ui.spacer(12))
        }

        val control = ui.surfaceCard(16)
        val toggleRow = ui.row()
        val texts = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(ui.body(if (ns.paused) "Espelhamento pausado" else "Espelhando para o PC").also {
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        texts.addView(ui.spacer(2))
        texts.addView(ui.subtitle("Somente envio: o que aparece aqui vai para o PC"))
        toggleRow.addView(texts)
        toggleRow.addView(android.widget.Switch(this).apply {
            isChecked = !ns.paused
            isEnabled = ns.enabled
            setOnCheckedChangeListener { _, checked ->
                val server = SyncApp.serverOrNull() ?: return@setOnCheckedChangeListener
                uiScope.launch {
                    withContext(Dispatchers.IO) { runCatching { server.notifications()?.setPaused(!checked) } }
                    refreshAsync()
                }
            }
        })
        control.addView(toggleRow)
        control.addView(ui.spacer(10))
        control.addView(ui.secondaryButton("Limpar histórico", iconRes = R.drawable.ic_trash) {
            ui.confirm(
                "Limpar histórico de notificações",
                "Os itens espelhados serão removidos deste aparelho.",
                "Limpar",
                destructive = true
            ) {
                val server = SyncApp.serverOrNull() ?: return@confirm
                uiScope.launch {
                    withContext(Dispatchers.IO) { runCatching { server.notifications()?.clear() } }
                    ui.toast("Histórico limpo")
                    refreshAsync()
                }
            }
        })
        contentBox.addView(control)

        contentBox.addView(ui.spacer(16))
        contentBox.addView(sectionLabel("Histórico", topDp = 0))
        if (lastNotificationItems.isEmpty()) {
            contentBox.addView(emptyCard(
                R.drawable.ic_bell,
                "Nada por aqui",
                "Espere um popup no celular para ver o espelhamento."
            ))
            return
        }
        val card = ui.surfaceCard(0)
        lastNotificationItems.asReversed().take(100).forEachIndexed { index, item ->
            if (index > 0) card.addView(ui.divider(0))
            val row = ui.row().apply { setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12)) }
            row.addView(ui.avatar(R.drawable.ic_bell, 38))
            row.addView(ui.spacer(0, 12))
            val texts = ui.column().apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(ui.body(item.title.ifBlank { item.appName }.ifBlank { "(sem título)" }).also {
                it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                it.maxLines = 1
                it.ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (item.body.isNotBlank()) {
                texts.addView(ui.subtitle(item.body).also {
                    it.maxLines = 2
                    it.ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }
            texts.addView(ui.subtitle(
                "${item.appName.ifBlank { item.appId }} · ${fmt(item.createdAt)}"
            ))
            row.addView(texts)
            card.addView(row)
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

    // --- apps ------------------------------------------------------------

    private fun renderApps() {
        contentBox.addView(
            pageHeader(
                titleText = "Apps",
                subtitleText = "Apps e streams que usam este daemon",
                actions = {
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") { refreshAsync() })
                }
            )
        )
        val chips = ui.row()
        chips.addView(ui.chip("Conectados", appsTab == AppsTab.Connected) {
            appsTab = AppsTab.Connected
            render(resetScroll = true)
        })
        chips.addView(ui.spacer(0, 8))
        chips.addView(ui.chip("Streams", appsTab == AppsTab.Streams) {
            appsTab = AppsTab.Streams
            render(resetScroll = true)
        })
        contentBox.addView(chips)
        contentBox.addView(ui.spacer(14))
        when (appsTab) {
            AppsTab.Connected -> renderAppsConnected()
            AppsTab.Streams -> renderStreams()
        }
    }

    private fun renderAppsConnected() {
        val apps = lastStatus?.apps.orEmpty()
        contentBox.addView(sectionLabel("Apps conectados", topDp = 0))
        if (apps.isEmpty() && lastInstances.isEmpty()) {
            contentBox.addView(emptyCard(
                R.drawable.ic_apps,
                "Nenhum app sincronizou ainda",
                "Abra o Jotter ou a Agenda para registrar os primeiros dados."
            ))
            return
        }
        if (apps.isNotEmpty()) {
            val card = ui.surfaceCard(0)
            apps.forEachIndexed { index, app ->
                if (index > 0) card.addView(ui.divider(0))
                val row = ui.row().apply { setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12)) }
                row.addView(ui.avatar(R.drawable.ic_apps, 36))
                row.addView(ui.spacer(0, 12))
                val texts = ui.column().apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                texts.addView(ui.body("${app.deviceName.ifBlank { app.deviceId }} · ${app.stream}").also {
                    it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                texts.addView(ui.subtitle("${app.lastPushed}↑ ${app.lastPulled}↓ · ${fmt(app.lastSyncAt)}"))
                row.addView(texts)
                card.addView(row)
            }
            contentBox.addView(card)
        }
        if (lastInstances.isNotEmpty()) {
            contentBox.addView(sectionLabel("Instâncias registradas"))
            val card = ui.surfaceCard(0)
            lastInstances.forEachIndexed { index, inst ->
                if (index > 0) card.addView(ui.divider(0))
                val row = ui.row().apply { setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12)) }
                row.addView(ui.avatar(R.drawable.ic_server, 36))
                row.addView(ui.spacer(0, 12))
                val texts = ui.column().apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                texts.addView(ui.body(inst.name.ifBlank { inst.instanceId }).also {
                    it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                texts.addView(ui.subtitle(
                    "markers: ${inst.markers.joinToString().ifBlank { "—" }} · ${inst.deviceId.take(8)}"
                ))
                row.addView(texts)
                card.addView(row)
            }
            contentBox.addView(card)
        }
    }

    private fun renderStreams() {
        val streams = lastStatus?.streams.orEmpty()
        contentBox.addView(sectionLabel("Streams", topDp = 0))
        if (streams.isEmpty()) {
            contentBox.addView(emptyCard(R.drawable.ic_sync, "Sem streams ainda", "Os streams aparecem após a primeira sincronização."))
        } else {
            val card = ui.surfaceCard(0)
            streams.forEachIndexed { index, stream ->
                if (index > 0) card.addView(ui.divider(0))
                val via = when {
                    stream.lastVia.isBlank() -> "—"
                    stream.lastTarget.isBlank() -> stream.lastVia
                    else -> "${stream.lastVia} → ${stream.lastTarget}"
                }
                val row = ui.row().apply { setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12)) }
                row.addView(ui.avatar(R.drawable.ic_sync, 36))
                row.addView(ui.spacer(0, 12))
                val texts = ui.column().apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                texts.addView(ui.body(stream.id).also {
                    it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                texts.addView(ui.subtitle(
                    "${if (stream.lastSyncAt > 0) fmt(stream.lastSyncAt) else "ainda não"} · $via"
                ))
                if (!stream.lastOk && stream.lastError.isNotBlank()) {
                    texts.addView(ui.subtitle(stream.lastError).also {
                        it.setTextColor(ui.toneColor(Tone.Error))
                        it.maxLines = 2
                        it.ellipsize = TextUtils.TruncateAt.END
                    })
                }
                row.addView(texts)
                row.addView(ui.pill(if (stream.lastOk) "ok" else "erro", if (stream.lastOk) Tone.Ok else Tone.Error))
                card.addView(row)
            }
            contentBox.addView(card)
        }
        lastStatus?.replicas?.let { r ->
            contentBox.addView(ui.spacer(10))
            contentBox.addView(ui.muted("Réplicas · notes ${r.notes} · events ${r.events} · timers ${r.timers}"))
        }
    }

    // --- settings --------------------------------------------------------

    private fun renderSettings() {
        contentBox.addView(pageHeader("Ajustes", "Conectividade, comportamento e diagnóstico"))
        contentBox.addView(sectionLabel("Conectividade", topDp = 4))
        contentBox.addView(settingsGroup {
            addRow(ui.settingRow(R.drawable.ic_lan, "Transportes", "LAN, rede privada e hub") {
                go(Route.Transports)
            })
            addRow(ui.settingRow(R.drawable.ic_lock, "Rede privada", "Conexão automática hospedada pelo PC") {
                go(Route.PrivateNetwork)
            })
            addRow(ui.settingRow(R.drawable.ic_gauge, "Uso de dados móveis", "Defina quando o hub pode usar o celular") {
                go(Route.Transports)
            })
        })

        contentBox.addView(sectionLabel("Aplicativo"))
        contentBox.addView(settingsGroup {
            addRow(ui.settingRow(R.drawable.ic_clipboard, "Clipboard", "Histórico, limites e sincronização") {
                open(Destination.Clipboard)
            })
            addRow(ui.settingRow(R.drawable.ic_bell, "Notificações", "Espelhamento de notificações") {
                open(Destination.Notifications)
            })
            addRow(ui.settingRow(R.drawable.ic_shield, "Manter vivo", "Permissões para rodar em segundo plano") {
                go(Route.KeepAlive)
            })
            addRow(ui.settingRow(R.drawable.ic_eye, "Aparência", "Tema escuro fixo nesta versão") {
                ui.dialog("Aparência") { _, parent ->
                    parent.addView(ui.muted(
                        "O aplicativo usa o tema escuro do Atena Sync. " +
                            "A escolha entre claro e escuro está disponível no aplicativo do desktop."
                    ))
                }
            })
        })

        contentBox.addView(sectionLabel("Sistema"))
        contentBox.addView(settingsGroup {
            addRow(ui.settingRow(R.drawable.ic_server, "Serviço local", "Daemon, portas e vínculos") {
                go(Route.Diagnostics)
            })
            addRow(ui.settingRow(R.drawable.ic_gauge, "Diagnóstico", "Transportes ativos e erros recentes") {
                go(Route.Diagnostics)
            })
            addRow(ui.settingRow(R.drawable.ic_info, "Sobre o Atena Sync", "Versão e identificador do aparelho") {
                go(Route.About)
            })
        })

        contentBox.addView(ui.spacer(16))
        contentBox.addView(ui.muted("Atena Sync · v${BuildInfo.VERSION}").also { it.gravity = Gravity.CENTER })
    }

    private fun settingsGroup(build: LinearLayout.() -> Unit): View {
        val card = ui.surfaceCard(0)
        card.build()
        return card
    }

    private fun LinearLayout.addRow(row: View) {
        if (childCount > 0) addView(ui.divider(0))
        addView(row)
    }

    private fun renderTransports() {
        val status = lastStatus
        contentBox.addView(
            pageHeader(
                titleText = "Transportes",
                subtitleText = "Rede atual: ${humanNetwork(status?.network.orEmpty())}",
                back = true,
                actions = {
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") { refreshAsync() })
                }
            )
        )
        contentBox.addView(ui.muted(
            "Os transportes aparecem separados por rede (LAN, AP, Internet, Wi-Fi Direct, Bluetooth) " +
                "e, dentro de cada rede, pelo modo (P2P, Cliente/Servidor, HUB). " +
                "Habilitar não significa conectado: o daemon escolhe a melhor rota para cada dispositivo."
        ))
        contentBox.addView(ui.spacer(12))

        val transports = status?.transports.orEmpty()
        if (transports.isEmpty()) {
            contentBox.addView(emptyCard(R.drawable.ic_lan, "Carregando transportes", "Aguardando o daemon responder."))
        } else {
            TransportCatalog.groups.forEach { group ->
                contentBox.addView(transportGroupHeader(group))
                val card = ui.surfaceCard(0)
                group.entries.forEachIndexed { index, entry ->
                    if (index > 0) card.addView(ui.divider(0))
                    card.addView(transportRow(entry))
                }
                contentBox.addView(card)
            }
        }

        contentBox.addView(sectionLabel("Hub (fallback pela internet)"))
        val hubCard = ui.surfaceCard(16)
        hubCard.addView(ui.muted(
            "O hub só é usado quando a rede local não alcança o outro dispositivo. " +
                "Os dois lados precisam do mesmo token."
        ))
        hubCard.addView(ui.spacer(10))
        val urlField = ui.inputField(
            "URL do hub",
            hubUrlDraft,
            InputType.TYPE_TEXT_VARIATION_URI
        ) { hubUrlDraft = it }
        val tokenField = ui.inputField(
            "Token do hub",
            hubTokenDraft,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ) { hubTokenDraft = it }
        hubCard.addView(urlField)
        hubCard.addView(ui.spacer(8))
        hubCard.addView(tokenField)
        hubCard.addView(ui.spacer(10))
        hubCard.addView(ui.primaryButton("Salvar hub") {
            val db = SyncApp.serverOrNull()?.database() ?: run {
                ui.toast("Serviço não está pronto")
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
                SyncApp.serverOrNull()?.onHubConfigChanged()
                ui.toast("Hub salvo")
                refreshAsync()
            }
        }.fillWidth())
        contentBox.addView(hubCard)
    }

    private fun transportGroupHeader(group: TransportGroupSpec): View {
        val box = ui.column().apply { setPadding(0, ui.dp(18), 0, ui.dp(8)) }
        box.addView(ui.label(group.title.uppercase(Locale.getDefault())))
        box.addView(ui.spacer(2))
        box.addView(ui.muted(group.description))
        return box
    }

    private fun transportRow(entry: TransportEntrySpec): View {
        val transport = entry.toggleId?.let { id ->
            lastStatus?.transports.orEmpty().firstOrNull { it.id == id }
        }
        val links = linksForTransport(entry)
        val preferred = lastStatus?.preferredLink
        val linkInUse = preferred != null && links.any { it.available && it.id == preferred }
        val statusCode = transportEntryStatus(
            spec = entry,
            daemonImplemented = transport?.implemented,
            enabled = transport?.enabled,
            available = transport?.available,
            reason = transport?.reason,
            hasAvailableLink = links.any { it.available },
            linkInUse = linkInUse
        )
        val row = ui.row().apply { setPadding(ui.dp(14), ui.dp(12), ui.dp(12), ui.dp(12)) }
        row.addView(ui.avatar(transportIcon(entry.id), 38))
        row.addView(ui.spacer(0, 12))
        val texts = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleRow = ui.row()
        titleRow.addView(ui.body(entry.title).also {
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        titleRow.addView(ui.spacer(0, 8))
        titleRow.addView(ui.pill(TransportStatus.human(statusCode), transportTone(statusCode)))
        texts.addView(titleRow)
        texts.addView(ui.spacer(3))
        texts.addView(ui.subtitle(entry.description))
        row.addView(texts)
        if (entry.toggleId != null) {
            row.addView(android.widget.Switch(this).apply {
                isChecked = transport?.enabled == true
                isEnabled = entry.implemented && (transport?.implemented ?: true)
                setOnCheckedChangeListener { _, checked ->
                    entry.toggleId?.let { id -> setTransport(id, checked) }
                }
            })
        }
        return row
    }

    private fun renderPrivateNetwork() {
        val pair = lastPair
        val apLinks = lastStatus?.links.orEmpty().filter { it.kind == "ap" }
        val apStatus = lastApStatus
        val active = apStatus?.active == true || apLinks.any { it.available }
        contentBox.addView(
            pageHeader(
                titleText = "Rede privada",
                subtitleText = "Conexão automática entre os dispositivos vinculados",
                back = true,
                actions = {
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") { refreshAsync() })
                }
            )
        )
        val card = ui.surfaceCard(16)
        val head = ui.row()
        head.addView(ui.avatar(R.drawable.ic_lock, 44, if (active) ui.color(R.color.ok) else ui.color(R.color.text_muted)))
        head.addView(ui.spacer(0, 12))
        val texts = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val stateTitle = when {
            apStatus?.active == true && apStatus.role == ApManager.ROLE_CLIENT -> "Conectado ao AP do par"
            apStatus?.active == true && apStatus.role == ApManager.ROLE_HOST -> "Hospedando rede privada"
            active -> "Rede privada ativa"
            else -> "Rede privada disponível"
        }
        texts.addView(ui.body(stateTitle).also {
            it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        texts.addView(ui.spacer(4))
        texts.addView(ui.pill(if (active) "Conectado" else "Parada", if (active) Tone.Ok else Tone.Neutral))
        head.addView(texts)
        card.addView(head)
        card.addView(ui.spacer(10))
        card.addView(ui.muted(
            "A rede usa credenciais derivadas do pareamento — você não digita senha. " +
                "Quando o celular entra no AP do PC, o PC faz NAT e o celular usa a internet dele como ponte."
        ))
        card.addView(ui.spacer(8))
        card.addView(ui.divider(0))
        card.addView(ui.spacer(6))
        card.addView(ui.kvRow("Dispositivos conectados", "${apLinks.mapNotNull { it.peerDeviceId }.distinct().size}"))
        card.addView(ui.kvRow("Papel efetivo", apEffectiveRoleLabel(lastApRole)))
        if (apStatus != null && apStatus.reason.isNotBlank()) {
            card.addView(ui.kvRow("Motivo", apStatus.reason))
        }
        card.addView(ui.spacer(12))
        val actions = ui.row().apply { weightSum = 2f }
        actions.addView(ui.primaryButton("Conectar", iconRes = R.drawable.ic_link) { joinPrivateAp() }
            .also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        actions.addView(ui.spacer(0, 8))
        actions.addView(ui.secondaryButton("Esquecer", iconRes = R.drawable.ic_close) { forgetPrivateAp() }
            .also { it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        card.addView(actions)
        contentBox.addView(card)

        contentBox.addView(ui.spacer(10))
        val autoCard = ui.surfaceCard(16)
        autoCard.addView(cardHeader("Conexão automática do AP"))
        autoCard.addView(ui.spacer(8))
        val autoRow = ui.row()
        val autoTexts = ui.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        autoTexts.addView(ui.body("Ligar sozinho"))
        autoTexts.addView(ui.subtitle("O daemon sobe ou entra na rede privada conforme o papel escolhido."))
        autoRow.addView(autoTexts)
        autoRow.addView(ui.spacer(0, 10))
        autoRow.addView(android.widget.Switch(this).apply {
            isChecked = lastApAutoConnect
            setOnCheckedChangeListener { _, checked -> setApAutoConnect(checked) }
        })
        autoCard.addView(autoRow)
        autoCard.addView(ui.spacer(12))
        autoCard.addView(ui.muted("Papel neste aparelho"))
        autoCard.addView(ui.spacer(8))
        val roleRow = ui.row().apply { weightSum = 3f }
        listOf(
            ApAuto.ROLE_AUTO to "Automático",
            ApAuto.ROLE_JOIN to "Só conectar",
            ApAuto.ROLE_HOST to "Só hospedar"
        ).forEachIndexed { index, (role, label) ->
            if (index > 0) roleRow.addView(ui.spacer(0, 6))
            val button = if (lastApRole == role) {
                ui.primaryButton(label) { setApRoleMode(role) }
            } else {
                ui.secondaryButton(label) { setApRoleMode(role) }
            }
            button.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            roleRow.addView(button)
        }
        autoCard.addView(roleRow)
        autoCard.addView(ui.spacer(8))
        autoCard.addView(ui.muted(ApAuto.description(lastApRole)))
        autoCard.addView(ui.spacer(4))
        autoCard.addView(ui.muted(
            "No celular, “Só conectar” entra no AP do PC sem criar AP próprio (internet pelo PC como ponte). " +
                "“Só hospedar” faz o inverso."
        ))
        contentBox.addView(autoCard)

        val targets = pair?.pairedDevices.orEmpty()
        if (targets.isNotEmpty()) {
            contentBox.addView(ui.spacer(10))
            contentBox.addView(ui.muted(
                "Pares disponíveis: " + targets.joinToString {
                    it.deviceName.ifBlank { it.deviceId.take(8) }
                }
            ))
        }

        contentBox.addView(ui.spacer(16))
        val advanced = ui.surfaceCard(0)
        val advancedHeader = ui.row().apply {
            setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                apAdvancedOpen = !apAdvancedOpen
                render(resetScroll = false)
            }
        }
        advancedHeader.addView(ui.body("Configuração avançada").also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        advancedHeader.addView(ui.icon(
            if (apAdvancedOpen) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right,
            16,
            ui.color(R.color.text_muted)
        ))
        advanced.addView(advancedHeader)
        if (apAdvancedOpen) {
            advanced.addView(ui.divider(0))
            val bodyBox = ui.column().apply { setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(14)) }
            bodyBox.addView(ui.muted(
                "No PC, hospedar a rede exige root e o comando abaixo apontando para o id deste celular:"
            ))
            bodyBox.addView(ui.spacer(8))
            bodyBox.addView(ui.mono("atena-sync ap up --peer <id-deste-celular>", 12f))
            bodyBox.addView(ui.spacer(10))
            bodyBox.addView(ui.secondaryButton("Copiar comando", iconRes = R.drawable.ic_copy) {
                ui.copyToClipboard("Atena private AP", "atena-sync ap up --peer ${lastPair?.localDeviceId.orEmpty()}")
            })
            advanced.addView(bodyBox)
        }
        contentBox.addView(advanced)
    }

    /**
     * Rebuilds the local server from the UI. The foreground service keeps
     * running, closes the current Ktor/NSD stack and opens a new one, so a
     * daemon that got frozen or lost mDNS/NSD comes back on its own.
     */
    private fun restartDaemon() {
        if (restartingDaemon) return
        restartingDaemon = true
        serviceError = null
        ui.toast("Reiniciando serviço local…")
        runCatching { SyncForegroundService.restart(this) }
            .onFailure {
                restartingDaemon = false
                serviceError = it.message ?: "Falha ao reiniciar o serviço local"
                ui.toast(serviceError.orEmpty())
                refreshHeader()
            }
        handler.postDelayed({
            restartingDaemon = false
            if (!isFinishing) refreshAsync()
        }, 2_500)
    }

    private fun renderDiagnostics() {
        val status = lastStatus
        contentBox.addView(
            pageHeader(
                titleText = "Serviço local",
                subtitleText = "Diagnóstico da interface e do daemon",
                back = true,
                actions = {
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") { refreshAsync() })
                }
            )
        )
        val envCard = ui.surfaceCard(16)
        envCard.addView(cardHeader("Daemon"))
        envCard.addView(ui.spacer(8))
        envCard.addView(ui.kvRow("Estado", if (status != null && serviceError == null) "Ativo" else "Indisponível"))
        envCard.addView(ui.kvRow("Interface ↔ daemon", if (status != null) "Respondendo" else "Sem resposta"))
        envCard.addView(ui.kvRow("Versão do app", BuildInfo.VERSION))
        envCard.addView(ui.kvRow("Versão do daemon", status?.version ?: "—"))
        envCard.addView(ui.kvRow("Identificador", status?.deviceId?.ifBlank { "—" } ?: "—", mono = true))
        envCard.addView(ui.kvRow("Loopback", "${status?.loopbackPort ?: 0}", mono = true))
        envCard.addView(ui.kvRow("LAN", "${status?.lanPort ?: 0}", mono = true))
        contentBox.addView(envCard)
        contentBox.addView(ui.spacer(8))
        contentBox.addView(ui.secondaryButton("Reiniciar daemon", iconRes = R.drawable.ic_power) {
            restartDaemon()
        }.fillWidth())
        contentBox.addView(ui.spacer(4))
        contentBox.addView(ui.muted(
            "Encerra o servidor atual e sobe de novo sem fechar o app. Use quando o serviço ficar preso " +
                "ou parar de encontrar os outros aparelhos."
        ))

        contentBox.addView(ui.spacer(12))
        val networkCard = ui.surfaceCard(16)
        networkCard.addView(cardHeader("Rede e transportes"))
        networkCard.addView(ui.spacer(8))
        networkCard.addView(ui.kvRow("Rede atual", humanNetwork(status?.network.orEmpty())))
        networkCard.addView(ui.kvRow("Rota preferida", status?.preferredLink?.let { humanLaneName(it) } ?: "—"))
        val available = status?.transports.orEmpty().filter { it.available }
        networkCard.addView(ui.kvRow(
            "Disponíveis",
            available.joinToString { humanTransport(it.id) }.ifBlank { "—" }
        ))
        networkCard.addView(ui.kvRow(
            "Habilitados",
            status?.transports.orEmpty().filter { it.enabled }.joinToString { humanTransport(it.id) }
                .ifBlank { "—" }
        ))
        networkCard.addView(ui.kvRow("Hub", if (status?.hubConfigured == true) "Configurado" else "Não configurado"))
        contentBox.addView(networkCard)

        contentBox.addView(ui.spacer(12))
        val linksCard = ui.surfaceCard(16)
        linksCard.addView(cardHeader("Vínculos", "${lastPair?.pairedDeviceIds?.size ?: 0} dispositivo(s)"))
        linksCard.addView(ui.spacer(8))
        val paired = lastPair?.pairedDevices.orEmpty()
        if (paired.isEmpty()) {
            linksCard.addView(ui.muted("Nenhum dispositivo vinculado."))
        } else {
            paired.forEach { peer ->
                linksCard.addView(ui.kvRow(
                    peer.deviceName.ifBlank { peer.deviceId.take(8) },
                    linkFor(peer.deviceId)?.let { humanLane(it) } ?: "offline"
                ))
            }
        }
        contentBox.addView(linksCard)

        contentBox.addView(ui.spacer(12))
        val errorsCard = ui.surfaceCard(16)
        errorsCard.addView(cardHeader("Erros recentes"))
        errorsCard.addView(ui.spacer(8))
        errorsCard.addView(
            if (serviceError == null) {
                ui.muted("Nenhum erro reportado desde que a interface abriu.")
            } else {
                ui.body(serviceError.orEmpty(), ui.color(R.color.danger))
            }
        )
        errorsCard.addView(ui.spacer(6))
        errorsCard.addView(ui.muted(
            "O daemon não expõe o log pela API. Para ver logs completos use o serviço do sistema."
        ))
        contentBox.addView(errorsCard)

        contentBox.addView(ui.spacer(14))
        contentBox.addView(ui.primaryButton("Copiar diagnóstico", iconRes = R.drawable.ic_copy) {
            ui.copyToClipboard("Atena diagnostics", buildDiagnostics())
        }.fillWidth())
        contentBox.addView(ui.spacer(8))
        contentBox.addView(ui.muted(
            "O texto copiado não inclui tokens, senhas nem o conteúdo do clipboard."
        ))
    }

    private fun buildDiagnostics(): String = buildString {
        val status = lastStatus
        appendLine("Atena Sync — diagnóstico")
        appendLine("app=${BuildInfo.VERSION}")
        appendLine("daemon=${status?.version ?: "sem resposta"}")
        appendLine("daemonOnline=${status != null && serviceError == null}")
        appendLine("device=${status?.deviceName.orEmpty()} (${status?.deviceId.orEmpty()})")
        appendLine("network=${humanNetwork(status?.network.orEmpty())}")
        appendLine("preferredLink=${status?.preferredLink.orEmpty()}")
        appendLine("hubConfigured=${status?.hubConfigured == true}")
        appendLine("paired=${lastPair?.pairedDeviceIds?.size ?: 0}")
        appendLine("links=" + status?.links.orEmpty().joinToString { "${it.kind}:${it.available}" })
        appendLine("transports=" + status?.transports.orEmpty().joinToString {
            "${it.id}:enabled=${it.enabled},available=${it.available}"
        })
        appendLine("clipboardItems=${lastClipboardState.items}")
        appendLine("notificationItems=${lastNotificationState.items}")
        append("recentError=" + (serviceError ?: "nenhum"))
    }

    private fun renderAbout() {
        contentBox.addView(pageHeader("Sobre", "Informações do aplicativo", back = true))
        val card = ui.surfaceCard(16)
        card.addView(ui.row().apply {
            addView(ui.avatar(R.drawable.ic_sync, 48))
            addView(ui.spacer(0, 12))
            val texts = ui.column()
            texts.addView(ui.body("Atena Sync").also {
                it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            texts.addView(ui.subtitle("Sincronização local entre seus dispositivos"))
            addView(texts)
        })
        card.addView(ui.spacer(12))
        card.addView(ui.divider(0))
        card.addView(ui.spacer(6))
        card.addView(ui.kvRow("Versão", BuildInfo.VERSION))
        card.addView(ui.kvRow("Pacote", packageName))
        card.addView(ui.kvRow("Dispositivo", lastStatus?.deviceId?.ifBlank { "—" } ?: "—", mono = true))
        contentBox.addView(card)
        contentBox.addView(ui.spacer(14))
        contentBox.addView(ui.note(
            "A interface e o daemon são processos separados: fechar esta tela não para a sincronização.",
            Tone.Neutral
        ))
    }

    private fun renderKeepAlive() {
        contentBox.addView(
            pageHeader(
                titleText = "Manter vivo",
                subtitleText = "Permissões para o Sync rodar em segundo plano",
                back = true,
                actions = {
                    addView(ui.iconButton(R.drawable.ic_refresh, "Atualizar") {
                        render(resetScroll = false)
                        ui.toast("Status atualizado")
                    })
                }
            )
        )
        contentBox.addView(ui.muted(
            "Sem root e sem reset. Cada item explica o porquê; o botão abre a tela certa. " +
                "Use atualizar depois de mudar uma chave."
        ))
        contentBox.addView(ui.spacer(12))
        val steps = SurvivalGuide.steps(this)
        val card = ui.surfaceCard(0)
        steps.forEachIndexed { index, step ->
            if (index > 0) card.addView(ui.divider(0))
            val tone = when {
                step.ok -> Tone.Ok
                step.unknown -> Tone.Neutral
                else -> Tone.Warning
            }
            val block = ui.column().apply { setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12)) }
            val titleRow = ui.row()
            titleRow.addView(ui.body(step.title).also {
                it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            titleRow.addView(ui.pill(
                when {
                    step.ok -> "OK"
                    step.unknown -> "Manual"
                    else -> "Pendente"
                },
                tone
            ))
            block.addView(titleRow)
            block.addView(ui.spacer(4))
            block.addView(ui.muted("Por quê: ${step.why}"))
            block.addView(ui.spacer(2))
            block.addView(ui.muted("O que fazer: ${step.how}"))
            if (!step.ok) {
                block.addView(ui.spacer(8))
                block.addView(ui.secondaryButton(
                    when (step.id) {
                        "notifications" -> "Abrir notificações"
                        "battery" -> "Abrir bateria"
                        "autostart" -> "Abrir ficha do app"
                        "listener" -> "Abrir acesso a notificações"
                        "recents" -> "Abrir info do app"
                        else -> "Abrir"
                    }
                ) {
                    if (!SurvivalGuide.open(this@MainActivity, step.id)) {
                        ui.toast("Não achei essa tela neste aparelho")
                    }
                })
            }
            card.addView(block)
        }
        contentBox.addView(card)
        contentBox.addView(ui.spacer(12))
        contentBox.addView(ui.muted(
            "Dica Oppo: em Bateria do app escolha Sem restrições; em Inicialização automática " +
                "permita o Atena Sync; nos recentes use o cadeado no cartão do app."
        ))
    }

    // --- pairing ---------------------------------------------------------

    private fun openPairingDialog() {
        val dialog = ui.dialog("Vincular dispositivo") { dialog, parent ->
            parent.addView(ui.muted(
                "Escolha um dispositivo visível na rede ou use o token compartilhado dos dois lados."
            ))
            parent.addView(ui.spacer(14))
            parent.addView(ui.sectionTitle("Descoberta automática"))
            parent.addView(ui.spacer(6))
            val nearby = lastPair?.nearby.orEmpty().filter { !it.paired }
            if (nearby.isEmpty()) {
                parent.addView(ui.muted(
                    "Nenhum dispositivo visível agora. PC e celular precisam estar na mesma rede."
                ))
            } else {
                nearby.take(6).forEach { peer ->
                    val row = ui.row().apply { setPadding(0, ui.dp(8), 0, ui.dp(8)) }
                    row.addView(ui.avatar(deviceIcon(peer), 34))
                    row.addView(ui.spacer(0, 10))
                    val texts = ui.column().apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    texts.addView(ui.body(peer.deviceName.ifBlank { peer.deviceId.take(8) }).also {
                        it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    })
                    texts.addView(ui.subtitle("${peer.host}:${peer.port}"))
                    row.addView(texts)
                    row.addView(ui.secondaryButton("Vincular") {
                        runPairAction("request", peer.deviceId)
                        dialog.dismiss()
                    })
                    parent.addView(row)
                }
            }

            parent.addView(ui.spacer(14))
            parent.addView(ui.sectionTitle("Token deste dispositivo"))
            parent.addView(ui.spacer(6))
            val token = SyncApp.serverOrNull()?.token.orEmpty().ifBlank { "—" }
            parent.addView(ui.mono(if (tokenRevealed) token else maskToken(token), 12f))
            parent.addView(ui.spacer(8))
            val tokenActions = ui.row()
            tokenActions.addView(ui.secondaryButton(if (tokenRevealed) "Ocultar" else "Revelar", iconRes =
                if (tokenRevealed) R.drawable.ic_eye_off else R.drawable.ic_eye) {
                tokenRevealed = !tokenRevealed
                dialog.dismiss()
                openPairingDialog()
            })
            tokenActions.addView(ui.spacer(0, 8))
            tokenActions.addView(ui.secondaryButton("Copiar token", iconRes = R.drawable.ic_copy) {
                ui.copyToClipboard("Atena token", token)
            })
            parent.addView(tokenActions)

            parent.addView(ui.spacer(16))
            parent.addView(ui.sectionTitle("Usar token de outro dispositivo"))
            parent.addView(ui.spacer(6))
            val field = ui.inputField("Token do outro dispositivo", manualTokenDraft) {
                manualTokenDraft = it
            }
            parent.addView(field)
            parent.addView(ui.spacer(10))
            parent.addView(ui.primaryButton("Aplicar token") {
                val value = manualTokenDraft.trim()
                if (value.length < 8) {
                    ui.toast("Token muito curto")
                    return@primaryButton
                }
                val db = SyncApp.serverOrNull()?.database() ?: run {
                    ui.toast("Serviço não está pronto")
                    return@primaryButton
                }
                uiScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching {
                            db.setAuthToken(value)
                            PairingPrefs.saveToken(this@MainActivity, value)
                            true
                        }.getOrDefault(false)
                    }
                    ui.toast(if (ok) "Token atualizado" else "Falha ao salvar token")
                    if (ok) dialog.dismiss()
                    refreshAsync()
                }
            }.fillWidth())
            parent.addView(ui.spacer(6))
            parent.addView(ui.muted(
                "O token é compartilhado: use o mesmo valor nos dois dispositivos. " +
                    "Guardá-lo é o que autoriza o vínculo."
            ))
        }
    }

    private fun maskToken(token: String): String {
        if (token.length <= 8 || token == "—") return token
        return "${token.take(4)}••••••${token.takeLast(4)}"
    }

    // --- daemon snapshot -------------------------------------------------

    private data class Snapshot(
        val status: StatusResponse?,
        val pair: PairStatusResponse?,
        val history: List<SyncHistorySample>,
        val instances: List<InstanceDto>,
        val clipboardItems: List<ClipboardItemDto>,
        val clipboardState: ClipboardStateResponse,
        val notificationItems: List<NotificationItemDto>,
        val notificationState: NotificationStateResponse,
        val apAutoConnect: Boolean,
        val apRole: String,
        val apStatus: ApStatus?
    )

    private fun refreshAsync() {
        if (refreshInFlight) return
        val server = SyncApp.serverOrNull()
        if (server == null) {
            serviceError = "O serviço local ainda não subiu"
            refreshHeader()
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
                            ?: NotificationStateResponse(enabled = false),
                        apAutoConnect = server.database()?.apAutoConnect() == true,
                        apRole = server.database()?.apRoleMode() ?: ApAuto.ROLE_AUTO,
                        apStatus = runCatching { server.apManager()?.status() }.getOrNull()
                    )
                }.getOrNull()
            }
            refreshInFlight = false
            if (snap == null) {
                serviceError = "O daemon não respondeu à última consulta"
                refreshHeader()
                return@launch
            }
            serviceError = null
            lastStatus = snap.status
            lastPair = snap.pair
            lastHistory = snap.history
            lastInstances = snap.instances
            lastClipboardItems = snap.clipboardItems
            lastClipboardState = snap.clipboardState
            lastNotificationItems = snap.notificationItems
            lastNotificationState = snap.notificationState
            lastApAutoConnect = snap.apAutoConnect
            lastApRole = snap.apRole
            lastApStatus = snap.apStatus
            if (hubUrlDraft.isBlank()) hubUrlDraft = snap.status?.hubUrl.orEmpty()
            refreshHeader()
            // Rebuilding while the user types would steal focus and reset the caret.
            if (!anyInputFocused()) render()
        }
    }

    // --- actions ---------------------------------------------------------

    private fun setTransport(id: String, enabled: Boolean) {
        val server = SyncApp.serverOrNull() ?: return
        uiScope.launch {
            withContext(Dispatchers.IO) {
                val policy = server.connections()?.policy() ?: return@withContext
                policy.apply(mapOf(id to enabled))
                server.database()?.let { policy.persist(it) }
            }
            server.onConfigChanged()
            ui.toast("Transportes atualizados")
            refreshAsync()
        }
    }

    private fun runPairAction(kind: String, deviceId: String) {
        val server = SyncApp.serverOrNull()
        val pairing = server?.pairing() ?: run {
            ui.toast("Serviço não está pronto")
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
            server.onConfigChanged()
            ui.toast(result.message)
            refreshAsync()
        }
    }

    /**
     * Share sheet: `ACTION_SEND` from any app publishes straight to the PC.
     * Text goes inline; images and files are stored as a blob first, so the
     * other side never receives a dangling reference.
     */
    private fun handleShare(intent: android.content.Intent?) {
        if (intent?.action != android.content.Intent.ACTION_SEND) return
        val server = SyncApp.serverOrNull() ?: run {
            ui.toast("Servidor ainda subindo; tente de novo")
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
        }.getOrNull() ?: run { ui.toast("Não consegui ler o arquivo"); return }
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
            ui.toast("Falha ao guardar o arquivo")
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
            if (notify) ui.toast("Enviado para o PC")
        } else if (notify) {
            ui.toast("Nada novo para enviar")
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
        handler.post { ui.toast(message) }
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
        ui.toast(result.message)
        destination = Destination.Settings
        route = Route.PrivateNetwork
        render(resetScroll = true)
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
            if (route == Route.KeepAlive) render(resetScroll = false)
            return
        }
        if (requestCode == requestNearby &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        ) {
            pendingJoin?.let { link ->
                pendingJoin = null
                applyJoinLink(link)
            } ?: refreshAsync()
        } else if (requestCode == requestNearby) {
            val db = SyncApp.serverOrNull()?.database()
            uiScope.launch {
                withContext(Dispatchers.IO) {
                    db?.setApAutoConnect(false)
                }
                ui.toast("Permissão de Wi-Fi negada — conexão automática desligada")
                refreshAsync()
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
        destination = Destination.Settings
        route = Route.KeepAlive
        render(resetScroll = true)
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

    private fun setApAutoConnect(enabled: Boolean) {
        if (enabled && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.NEARBY_WIFI_DEVICES), requestNearby)
        }
        val db = SyncApp.serverOrNull()?.database() ?: run {
            ui.toast("Serviço não está pronto")
            return
        }
        uiScope.launch {
            withContext(Dispatchers.IO) { db.setApAutoConnect(enabled) }
            SyncApp.serverOrNull()?.onConfigChanged()
            ui.toast(if (enabled) "Conexão automática do AP ligada" else "Conexão automática do AP desligada")
            refreshAsync()
        }
    }

    private fun setApRoleMode(role: String) {
        val server = SyncApp.serverOrNull() ?: return
        val db = server.database() ?: return
        uiScope.launch {
            withContext(Dispatchers.IO) {
                db.setApRoleMode(role)
                server.policy()?.applyApRoleOverride(role)
            }
            server.onConfigChanged()
            ui.toast("Papel do AP: ${ApAuto.label(role)}")
            refreshAsync()
        }
    }

    private fun apEffectiveRoleLabel(role: String): String {
        if (role != ApAuto.ROLE_AUTO) return ApAuto.label(role)
        val transports = lastStatus?.transports.orEmpty()
        val hostEnabled = transports.firstOrNull { it.id == "ap_host" }?.enabled == true
        val joinEnabled = transports.firstOrNull { it.id == "ap_join" }?.enabled == true
        return when {
            hostEnabled && !joinEnabled -> "Hospedar"
            joinEnabled && !hostEnabled -> "Conectar"
            hostEnabled && joinEnabled -> "Conectar (padrão do celular)"
            else -> "Desligado"
        }
    }

    private fun joinPrivateAp() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.NEARBY_WIFI_DEVICES), requestNearby)
            ui.toast("Autorize 'Wi‑Fi por perto' e toque de novo")
            return
        }
        val server = SyncApp.serverOrNull() ?: run {
            ui.toast("Serviço não está pronto")
            return
        }
        val db = server.database() ?: return
        val ids = (lastPair?.pairedDevices.orEmpty().map { it.deviceId })
            .ifEmpty { db.pairedDeviceIds().toList() }
            .filter { it != db.deviceId() }
        if (ids.isEmpty()) {
            ui.toast("Pareie com o PC primeiro")
            return
        }
        var lastSsid = ""
        val messages = ids.map { peerId ->
            val creds = ApIdentity.derive(db.authToken(), db.deviceId(), peerId)
            lastSsid = creds.ssid
            ApSuggestion.suggest(this, creds).message
        }
        lastApSsid = lastSsid
        ui.toast(messages.lastOrNull() ?: "nada a fazer")
    }

    private fun forgetPrivateAp() {
        val ssid = lastApSsid
        if (ssid.isBlank()) {
            ui.toast("Nenhuma rede privada registrada nesta sessão")
            return
        }
        val result = ApSuggestion.forget(this, ssid)
        ui.toast(result.message)
        if (result.ok) lastApSsid = ""
    }

    // --- lookups and formatting -----------------------------------------

    private fun peerById(deviceId: String): PeerDto? {
        if (deviceId.isBlank()) return null
        return lastPair?.pairedDevices?.firstOrNull { it.deviceId == deviceId }
            ?: lastPair?.nearby?.firstOrNull { it.deviceId == deviceId }
            ?: lastStatus?.peers?.firstOrNull { it.deviceId == deviceId }
    }

    private fun linkFor(deviceId: String): LinkDto? =
        lastStatus?.links?.firstOrNull { it.peerDeviceId == deviceId }

    private fun emptyCard(icon: Int, titleText: String, hint: String): View =
        ui.surfaceCard(0).apply { addView(ui.emptyState(icon, titleText, hint)) }

    private fun deviceIcon(peer: PeerDto?): Int = when {
        peer == null -> R.drawable.ic_devices
        peer.deviceName.contains("pc", ignoreCase = true) ||
            peer.deviceName.contains("desktop", ignoreCase = true) -> R.drawable.ic_laptop
        else -> R.drawable.ic_phone
    }

    private fun transportIcon(id: String): Int = when (id) {
        "lan", "sync_p2p_lan" -> R.drawable.ic_lan
        "ap_host", "ap_join", "sync_p2p_ap" -> R.drawable.ic_lock
        "hub_wifi", "hub_cellular", "internet_client" -> R.drawable.ic_server
        "p2p_remote" -> R.drawable.ic_link
        "wifi_direct", "bluetooth" -> R.drawable.ic_link
        else -> R.drawable.ic_lan
    }

    private fun kindIcon(kind: String): Int = when (kind) {
        ClipboardService.KIND_IMAGE -> R.drawable.ic_image
        ClipboardService.KIND_FILES -> R.drawable.ic_file
        else -> R.drawable.ic_text
    }

    private fun kindLabel(kind: String): String = when (kind) {
        ClipboardService.KIND_IMAGE -> "Imagem"
        ClipboardService.KIND_FILES -> "Arquivo"
        else -> "Texto"
    }

    private fun linksForTransport(entry: TransportEntrySpec): List<LinkDto> =
        lastStatus?.links.orEmpty().filter { entry.matchesLink(it.kind, it.method) }

    private fun transportTone(code: String): Tone = when (code) {
        TransportStatus.IN_USE, TransportStatus.AVAILABLE -> Tone.Accent
        TransportStatus.CONNECTED -> Tone.Ok
        TransportStatus.DISABLED,
        TransportStatus.NOT_IMPLEMENTED,
        TransportStatus.NOT_AVAILABLE -> Tone.Neutral
        else -> Tone.Warning
    }

    private fun humanLane(link: LinkDto): String = when {
        link.method == "p2p_remote" -> "Internet · P2P"
        link.method == "sync_p2p_lan" -> "LAN · P2P (Sync)"
        link.method.startsWith("sync_p2p_ap") -> "AP · P2P (Sync)"
        link.kind == "lan" -> "LAN"
        link.kind == "ap" -> "AP"
        link.kind == "hub_wifi" -> "Internet · HUB (Wi‑Fi)"
        link.kind == "hub_cellular" -> "Internet · HUB (dados móveis)"
        link.kind == "wifi_direct" -> "Wi‑Fi Direct"
        link.kind == "bluetooth" -> "Bluetooth"
        else -> link.method.ifBlank { link.kind }
    }

    private fun humanLaneName(id: String): String = when {
        id.startsWith("sync_p2p_lan") -> "LAN · P2P (Sync)"
        id.startsWith("sync_p2p_ap") -> "AP · P2P (Sync)"
        id.startsWith("lan") -> "LAN · Cliente/Servidor"
        id.startsWith("ap") -> "AP · Cliente/Servidor"
        id.startsWith("hub_wifi") -> "Internet · HUB (Wi‑Fi)"
        id.startsWith("hub_cellular") -> "Internet · HUB (dados móveis)"
        id.startsWith("hub") -> "Internet · HUB"
        id.startsWith("remote") || id.startsWith("p2p") -> "Internet · P2P"
        id.startsWith("wifi_direct") -> "Wi‑Fi Direct · P2P"
        id.startsWith("bluetooth") -> "Bluetooth · P2P"
        else -> id
    }

    private fun humanTransport(id: String): String = TransportCatalog.labelForToggle(id) ?: id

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

    private fun humanNetwork(raw: String): String = when (raw) {
        "wifi_or_ethernet", "wifi", "ethernet" -> "Wi‑Fi / Ethernet"
        "cellular" -> "Celular"
        "unknown", "" -> "—"
        else -> raw
    }

    private fun fmt(epochMs: Long): String {
        if (epochMs <= 0L) return "—"
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))
    }

    private fun toast(message: String) = ui.toast(message)

    private fun dp(value: Int): Int = ui.dp(value)

    private fun color(id: Int): Int = ui.color(id)

    // --- chart -----------------------------------------------------------

    private class HistoryChartView(
        context: android.content.Context,
        private val samples: List<SyncHistorySample>
    ) : View(context) {
        private val colors = mapOf(
            "jotter" to 0xFFF4C44E.toInt(),
            "agenda" to 0xFF80DBAD.toInt(),
            "agenda-timers" to 0xFF7FB2FF.toInt()
        )
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x22FFFFFF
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
                linePaint.color = colors[stream] ?: 0xFF999FAE.toInt()
                canvas.drawPath(path, linePaint)
            }
        }
    }
}

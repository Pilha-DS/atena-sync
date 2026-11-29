/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * Least-destructive persistence: explain each switch, then open the right
 * Settings screen. No root, no factory reset, no OEM system modification.
 *
 * OEM auto-start intents are best-effort: ColorOS/OxygenOS rename activities
 * often, so we try known components and fall back to the app details page.
 */
object SurvivalGuide {

    data class Step(
        val id: String,
        val title: String,
        /** Why this matters for Atena Sync. */
        val why: String,
        /** What the user should tap in the screen we open. */
        val how: String,
        val ok: Boolean,
        /** True when the OS cannot report the state (OEM-only toggles). */
        val unknown: Boolean = false
    )

    fun steps(context: Context): List<Step> = listOf(
        Step(
            id = "notifications",
            title = "Notificações do app",
            why = "Sem isso a barra do serviço some e o Android pode matar o Sync.",
            how = "Na tela que abrir, ative as notificações do Atena Sync.",
            ok = hasPostNotifications(context)
        ),
        Step(
            id = "battery",
            title = "Bateria sem restrição",
            why = "Com otimização ligada, o ColorOS/Android congela o Sync com a tela apagada.",
            how = "Escolha Sem restrições / Não otimizar / Permitir.",
            ok = isIgnoringBatteryOptimizations(context)
        ),
        Step(
            id = "autostart",
            title = "Inicialização automática",
            why = "No Oppo/ColorOS o Sync não sobe sozinho após reiniciar sem esta liberação.",
            how = "O ColorOS 16 esconde a lista: Configurações → Apps → Gerenciamento de apps → " +
                "Atena Sync → Uso da bateria → ative Permitir inicialização automática e " +
                "Permitir atividade em segundo plano (ou “Permitir comportamento completo em 2º plano”). " +
                "O botão abre a ficha do app; de lá toque em Uso da bateria.",
            ok = false,
            unknown = true
        ),
        Step(
            id = "listener",
            title = "Acesso a notificações",
            why = "Sem isso o celular não espelha WhatsApp e outros avisos no PC.",
            how = "Ative Atena Sync — notificações na lista de acesso.",
            ok = notificationListenerEnabled(context)
        ),
        Step(
            id = "recents",
            title = "Não matar nos recentes",
            why = "Deslizar o app para fora dos recentes em alguns Oppo encerra o serviço.",
            how = "Abra os recentes → ícone do Atena Sync → Bloquear / Travar (cadeado).",
            ok = false,
            unknown = true
        )
    )

    fun needsAttention(context: Context): Boolean =
        steps(context).any { !it.ok }

    fun open(activity: Activity, stepId: String): Boolean = when (stepId) {
        "notifications" -> openNotifications(activity)
        "battery" -> openBattery(activity)
        "autostart" -> openAutostart(activity)
        "listener" -> openNotificationListener(activity)
        "recents" -> openAppDetails(activity)
        else -> false
    }

    fun hasPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun notificationListenerEnabled(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        return flat.split(':').any { it.contains(context.packageName) }
    }

    private fun openNotifications(activity: Activity): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPostNotifications(activity)
        ) {
            activity.requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_POST_NOTIFICATIONS
            )
            return true
        }
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        }
        return launch(activity, intent) || openAppDetails(activity)
    }

    @SuppressLint("BatteryLife")
    private fun openBattery(activity: Activity): Boolean {
        if (!isIgnoringBatteryOptimizations(activity)) {
            val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${activity.packageName}")
            }
            if (launch(activity, direct)) return true
        }
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (launch(activity, list)) return true
        // ColorOS battery detail for this package
        for (component in OPPO_BATTERY_COMPONENTS) {
            val intent = Intent().setComponent(component)
                .putExtra("packageName", activity.packageName)
                .putExtra("package_name", activity.packageName)
            if (launch(activity, intent)) return true
        }
        return openAppDetails(activity)
    }

    private fun openAutostart(activity: Activity): Boolean {
        // ColorOS 16 moved the list into com.oplus.battery; many of these
        // screens require an OEM signature, so launch() may fail — we still try.
        for (action in AUTOSTART_ACTIONS) {
            if (launch(activity, Intent(action))) return true
        }
        for (component in AUTOSTART_COMPONENTS) {
            val intent = Intent().setComponent(component)
            if (launch(activity, intent)) return true
        }
        // Fallback: app details → user taps "Uso da bateria" (only openable path).
        return openAppDetails(activity)
    }

    private fun openNotificationListener(activity: Activity): Boolean {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        return launch(activity, intent) || openAppDetails(activity)
    }

    fun openAppDetails(activity: Activity): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${activity.packageName}")
        }
        return launch(activity, intent)
    }

    private fun launch(activity: Activity, intent: Intent): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            if (intent.resolveActivity(activity.packageManager) == null) return false
            activity.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    const val REQUEST_POST_NOTIFICATIONS = 4203

    private val AUTOSTART_ACTIONS = listOf(
        // ColorOS 16 / Oppo Reno14 (lives under Battery, not SafeCenter)
        "com.oplus.battery.permission.startup.StartupAppListActivity",
        "com.oplus.battery.permission.startup.AssociateStartActivity",
        "com.android.settings.action.BACKGROUND_OPTIMIZE"
    )

    private val AUTOSTART_COMPONENTS = listOf(
        // ColorOS 16
        ComponentName(
            "com.oplus.battery",
            "com.oplus.startupapp.view.StartupAppListActivity"
        ),
        ComponentName(
            "com.oplus.battery",
            "com.oplus.startupapp.view.AssociateStartActivity"
        ),
        ComponentName(
            "com.oplus.battery",
            "com.oplus.startupapp.view.OptimizationAutoStartActivity"
        ),
        // Oppo / ColorOS / Realme (older)
        ComponentName(
            "com.coloros.safecenter",
            "com.coloros.safecenter.permission.startup.StartupAppListActivity"
        ),
        ComponentName(
            "com.coloros.safecenter",
            "com.coloros.safecenter.startupapp.StartupAppListActivity"
        ),
        ComponentName(
            "com.oplus.safecenter",
            "com.oplus.safecenter.permission.startup.StartupAppListActivity"
        ),
        ComponentName(
            "com.oplus.safecenter",
            "com.oplus.safecenter.startupapp.StartupAppListActivity"
        ),
        ComponentName(
            "com.oppo.safe",
            "com.oppo.safe.permission.startup.StartupAppListActivity"
        ),
        // OnePlus
        ComponentName(
            "com.oneplus.security",
            "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"
        ),
        // Xiaomi
        ComponentName(
            "com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoStartManagementActivity"
        ),
        // Huawei
        ComponentName(
            "com.huawei.systemmanager",
            "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
        ),
        ComponentName(
            "com.huawei.systemmanager",
            "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"
        ),
        // Vivo
        ComponentName(
            "com.iqoo.secure",
            "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
        ),
        ComponentName(
            "com.vivo.permissionmanager",
            "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
        ),
        // Samsung
        ComponentName(
            "com.samsung.android.lool",
            "com.samsung.android.sm.ui.battery.BatteryActivity"
        ),
        ComponentName(
            "com.samsung.android.sm",
            "com.samsung.android.sm.ui.battery.BatteryActivity"
        )
    )

    private val OPPO_BATTERY_COMPONENTS = listOf(
        ComponentName(
            "com.coloros.oppoguardelf",
            "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"
        ),
        ComponentName(
            "com.oplus.battery",
            "com.oplus.battery.ui.BatteryActivity"
        ),
        ComponentName(
            "com.coloros.safecenter",
            "com.coloros.safecenter.power.PowerConsumptionActivity"
        )
    )
}

package com.daytalk.app.core

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat

/**
 * 100% 应用市场合规的 24h 后台常驻助手（纯 JVM 可测 ROM 识别 + 安全系统设置直达）：
 * - 零黑科技保活（无 1 像素透明 Activity、无双进程拉活、无隐蔽音频），完全过华为/小米/OPPO/vivo/应用宝/荣耀审核；
 * - 提供「防误划隐藏多任务卡片 (`setExcludeFromRecents`)」+ 电池优化状态实时体检 + 国产主流 ROM 精准引导跳转。
 */
enum class OemBrand(
    val displayName: String,
    val batteryPathHint: String,
    val lockCardHint: String,
) {
    REALME_OPPO_ONEPLUS(
        displayName = "真我 / OPPO / 一加 (ColorOS)",
        batteryPathHint = "应用详情 → 耗电管理 → 打开「允许完全后台行为」与「允许自启动」",
        lockCardHint = "或进入多任务界面，点 DayTalk 卡片右上角「⋮ → 锁定🔒」",
    ),
    XIAOMI_REDMI(
        displayName = "小米 / Redmi (HyperOS / MIUI)",
        batteryPathHint = "应用详情 → 省电策略选「无限制」+ 开启「自启动」",
        lockCardHint = "或长按多任务卡片点击「🔒锁定」防一键清理",
    ),
    HUAWEI_HONOR(
        displayName = "华为 / 荣耀 (HarmonyOS / MagicOS)",
        batteryPathHint = "应用详情 → 耗电详情 → 应用启动管理关闭「自动管理」，全开三项手动允许",
        lockCardHint = "或在多任务界面将 DayTalk 卡片向下轻拉加「🔒锁」",
    ),
    VIVO_IQOO(
        displayName = "vivo / iQOO (OriginOS)",
        batteryPathHint = "应用详情 → 耗电 → 后台耗电管理选「允许后台高耗电」+ 开启自启动",
        lockCardHint = "或在多任务界面点击 DayTalk 卡片上方「🔒锁定」",
    ),
    GENERIC_ANDROID(
        displayName = "原生安卓 / 其他机型",
        batteryPathHint = "应用详情 → 电池 → 选择「不受限制」",
        lockCardHint = "开启上方「防误划后台保护」可防止日常清理误触退出",
    ),
}

data class KeepAliveHealthStatus(
    val oem: OemBrand,
    val ignoringBatteryOptimizations: Boolean,
    val notificationsEnabled: Boolean,
    val captureProcessAlive: Boolean,
    val excludeFromRecents: Boolean,
) {
    val fullyProtected: Boolean
        get() = ignoringBatteryOptimizations && notificationsEnabled
}

object KeepAliveHelper {

    fun detectOem(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): OemBrand {
        val m = "$manufacturer $brand".lowercase()
        return when {
            m.contains("realme") || m.contains("oppo") || m.contains("oneplus") -> OemBrand.REALME_OPPO_ONEPLUS
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> OemBrand.XIAOMI_REDMI
            m.contains("huawei") || m.contains("honor") -> OemBrand.HUAWEI_HONOR
            m.contains("vivo") || m.contains("iqoo") -> OemBrand.VIVO_IQOO
            else -> OemBrand.GENERIC_ANDROID
        }
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    fun areNotificationsEnabled(context: Context): Boolean =
        runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrDefault(true)

    fun inspectHealth(
        context: Context,
        captureProcessAlive: Boolean,
        excludeFromRecents: Boolean,
    ): KeepAliveHealthStatus = KeepAliveHealthStatus(
        oem = detectOem(),
        ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(context),
        notificationsEnabled = areNotificationsEnabled(context),
        captureProcessAlive = captureProcessAlive,
        excludeFromRecents = excludeFromRecents,
    )

    /**
     * 标准 Android API：将主界面任务从系统「最近任务」列表隐藏。
     * 开启后，用户习惯性点击「一键清理」或上滑清后台时不会误划到 DayTalk；点通知栏或桌面图标随时秒回。
     */
    fun applyExcludeFromRecents(activity: Activity, exclude: Boolean) {
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        runCatching {
            am.appTasks.forEach { task ->
                task.setExcludeFromRecents(exclude)
            }
        }
    }

    /**
     * 引导放行系统电池优化白名单（优先直达单应用放行弹窗，若 ROM 屏蔽则安全回退电池列表/应用详情）。
     */
    fun requestIgnoreBatteryOptimizations(context: Context) {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val candidates = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
        )
        launchFirstResolvable(context, candidates)
    }

    /**
     * 跳转对应国产 ROM 的自启动 / 后台耗电管理页；所有外部 Component 均经 `resolveActivity` 与 try/catch 护航，
     * 任一不兼容时无缝回退标准「应用详情页」，确保零崩溃。
     */
    fun openOemBackgroundSettings(context: Context) {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val oemIntents = when (detectOem()) {
            OemBrand.REALME_OPPO_ONEPLUS -> listOf(
                componentIntent("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
                componentIntent("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                componentIntent("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
            )
            OemBrand.XIAOMI_REDMI -> listOf(
                componentIntent("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                componentIntent("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
            )
            OemBrand.HUAWEI_HONOR -> listOf(
                componentIntent("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                componentIntent("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
            )
            OemBrand.VIVO_IQOO -> listOf(
                componentIntent("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                componentIntent("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
            )
            OemBrand.GENERIC_ANDROID -> listOf(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
            )
        }
        launchFirstResolvable(context, oemIntents)
    }

    fun openAppDetailsSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        launchFirstResolvable(context, listOf(intent))
    }

    private fun componentIntent(pkg: String, cls: String): Intent =
        Intent().setComponent(ComponentName(pkg, cls))

    private fun launchFirstResolvable(context: Context, intents: List<Intent>) {
        val pm = context.packageManager
        for (raw in intents) {
            val intent = Intent(raw).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = runCatching { pm.resolveActivity(intent, 0) != null }.getOrDefault(false)
            if (!resolved) continue
            val started = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (started) return
        }
        runCatching {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
        }
    }
}

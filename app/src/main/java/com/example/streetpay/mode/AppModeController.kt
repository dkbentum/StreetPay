package com.example.streetpay.mode

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.streetpay.data.AppMode
import com.example.streetpay.receiver.StreetPayDeviceAdminReceiver
import com.example.streetpay.server.StreetPayServerService
import com.example.streetpay.sync.client.StandardSyncService

/** Turns the per-mode behaviour on and off. Called on app start, on mode change and on boot. */
object AppModeController {
    /** Background parts that don't need an Activity: the server service and the home-screen alias. */
    fun applyBackground(context: Context, mode: AppMode) {
        if (mode == AppMode.SERVER) {
            StreetPayServerService.start(context)
        } else {
            StreetPayServerService.stop(context)
        }
        KioskManager.setHomeAliasEnabled(context, mode == AppMode.KIOSK)
        // Standard mode receives from a paired Server phone, but only while paired.
        if (mode == AppMode.STANDARD) StandardSyncService.startIfNeeded(context) else StandardSyncService.stop(context)
    }
}

object KioskManager {
    private const val TAG = "KioskManager"
    private const val HOME_ALIAS = "com.example.streetpay.KioskHomeAlias"

    private fun dpm(context: Context) =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    private fun admin(context: Context) = ComponentName(context, StreetPayDeviceAdminReceiver::class.java)

    fun isDeviceOwner(context: Context): Boolean =
        runCatching { dpm(context).isDeviceOwnerApp(context.packageName) }.getOrDefault(false)

    fun isInLockTask(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    }

    /**
     * TransPay becomes a HOME app only while Kiosk mode is on, so the Home button and a reboot
     * bring it back. Turning the alias off also drops it as the default launcher.
     */
    fun setHomeAliasEnabled(context: Context, enabled: Boolean) {
        val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        runCatching {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context.packageName, HOME_ALIAS),
                state,
                PackageManager.DONT_KILL_APP
            )
        }.onFailure { Log.e(TAG, "Could not toggle home alias", it) }
    }

    /** Pins the app. Silent when TransPay is device owner; otherwise Android asks to confirm screen pinning. */
    fun enter(activity: Activity) {
        val context = activity.applicationContext
        if (isDeviceOwner(context)) {
            runCatching {
                val dpm = dpm(context)
                val admin = admin(context)
                dpm.setLockTaskPackages(admin, arrayOf(context.packageName))
                dpm.setStatusBarDisabled(admin, true)
                dpm.setKeyguardDisabled(admin, true)
                val homeFilter = IntentFilter(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addCategory(Intent.CATEGORY_DEFAULT)
                }
                dpm.addPersistentPreferredActivity(
                    admin,
                    homeFilter,
                    ComponentName(context.packageName, HOME_ALIAS)
                )
            }.onFailure { Log.e(TAG, "Device-owner kiosk setup failed", it) }
        }

        if (!isInLockTask(context)) {
            runCatching { activity.startLockTask() }
                .onFailure { Log.e(TAG, "startLockTask failed", it) }
        }

        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars(activity)
    }

    /** Immersive sticky: bars stay hidden and only peek out briefly after a swipe. */
    fun hideSystemBars(activity: Activity) {
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    /** Undoes everything [enter] did. keepScreenOn restores the user's own "Keep screen on" setting. */
    fun exit(activity: Activity, keepScreenOn: Boolean) {
        val context = activity.applicationContext
        if (isInLockTask(context)) {
            runCatching { activity.stopLockTask() }
                .onFailure { Log.e(TAG, "stopLockTask failed", it) }
        }
        if (isDeviceOwner(context)) {
            runCatching {
                val dpm = dpm(context)
                val admin = admin(context)
                dpm.setStatusBarDisabled(admin, false)
                dpm.setKeyguardDisabled(admin, false)
                dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
                dpm.setLockTaskPackages(admin, emptyArray())
            }.onFailure { Log.e(TAG, "Device-owner kiosk teardown failed", it) }
        }
        if (!keepScreenOn) {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    /** ADB command that makes TransPay the device owner (full, silent kiosk lock). */
    val deviceOwnerCommand: String =
        // App ID (com.transpay.app) / full class name (code package com.example.streetpay).
        "adb shell dpm set-device-owner com.transpay.app/com.example.streetpay.receiver.StreetPayDeviceAdminReceiver"
}

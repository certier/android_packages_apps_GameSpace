/*
 * SPDX-FileCopyrightText: 2025 DerpFest AOSP
 * SPDX-FileCopyrightText: 2026 crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package io.chaldeaprjkt.gamespace.data

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reclaims background application processes only while a GameSpace game session is active.
 *
 * Android owns global page-cache reclamation. This manager targets cached/background app
 * processes and never attempts to kill the game, system-UID processes, persistent/system apps,
 * the launcher, the current input method, or enabled accessibility services.
 */
@Singleton
class GameOptimizationManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs: SharedPreferences = context.getSharedPreferences(
        "game_optimization_settings",
        Context.MODE_PRIVATE
    )
    private val activityManager =
        context.getSystemService(ActivityManager::class.java)
    private val packageManager = context.packageManager

    private val workerThread = HandlerThread("GameSpaceMemoryOptimizer").apply { start() }
    private val worker = Handler(workerThread.looper)

    @Volatile
    private var activeGamePackage: String? = null

    var isMemoryManagementEnabled: Boolean
        get() = prefs.getBoolean(KEY_MEMORY_MANAGEMENT, true)
        set(value) {
            prefs.edit().putBoolean(KEY_MEMORY_MANAGEMENT, value).apply()
            if (!value) stopGameSession()
        }

    var isCacheManagementEnabled: Boolean
        get() = prefs.getBoolean(KEY_CACHE_MANAGEMENT, true)
        set(value) = prefs.edit().putBoolean(KEY_CACHE_MANAGEMENT, value).apply()

    private val periodicSweep = object : Runnable {
        override fun run() {
            val gamePackage = activeGamePackage ?: return
            if (!isMemoryManagementEnabled) return
            reclaimBackgroundProcesses(gamePackage)
            worker.postDelayed(this, SWEEP_INTERVAL_MS)
        }
    }

    /** Starts an immediate sweep and repeats it while the game session remains active. */
    fun startGameSession(packageName: String) {
        stopGameSession()
        if (!isMemoryManagementEnabled || packageName.isBlank()) return

        activeGamePackage = packageName
        worker.post {
            if (activeGamePackage != packageName) return@post
            reclaimBackgroundProcesses(packageName)
            worker.postDelayed(periodicSweep, SWEEP_INTERVAL_MS)
        }
        Log.i(TAG, "Memory optimization started for $packageName")
    }

    /** Stops scheduled cleanup when GameSpace ends the game session. */
    fun stopGameSession() {
        activeGamePackage = null
        worker.removeCallbacks(periodicSweep)
        Log.i(TAG, "Memory optimization stopped")
    }

    /** Manual Boost Memory tile action; runs off the main thread. */
    fun reclaimNow() {
        val gamePackage = activeGamePackage ?: return
        worker.post {
            if (activeGamePackage == gamePackage && isMemoryManagementEnabled) {
                reclaimBackgroundProcesses(gamePackage)
            }
        }
    }

    private fun reclaimBackgroundProcesses(gamePackage: String) {
        val runningProcesses = activityManager.runningAppProcesses ?: return
        val protectedPackages = getProtectedPackages()
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)

        // Reclaim cached processes continuously. Only target background-service processes
        // when Android reports real memory pressure; visible and foreground work is protected.
        val minimumImportance = if (memoryInfo.lowMemory ||
            memoryInfo.availMem < memoryInfo.threshold * 2L
        ) {
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE
        } else {
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        }

        val targets = LinkedHashSet<String>()
        for (processInfo in runningProcesses) {
            if (processInfo.uid < Process.FIRST_APPLICATION_UID ||
                processInfo.uid == Process.myUid() ||
                processInfo.importance < minimumImportance
            ) continue

            for (packageName in processInfo.pkgList.orEmpty()) {
                if (packageName == gamePackage ||
                    packageName == context.packageName ||
                    packageName in protectedPackages
                ) continue

                val appInfo = try {
                    packageManager.getApplicationInfo(packageName, 0)
                } catch (_: Exception) {
                    continue
                }

                if ((appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                    (appInfo.flags and ApplicationInfo.FLAG_PERSISTENT) != 0
                ) continue

                targets.add(packageName)
            }
        }

        var requested = 0
        for (packageName in targets) {
            try {
                activityManager.killBackgroundProcesses(packageName)
                requested++
            } catch (e: SecurityException) {
                Log.w(TAG, "Cannot reclaim $packageName: missing system permission", e)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Unable to reclaim $packageName", e)
            }
        }

        Log.i(
            TAG,
            "Memory sweep for $gamePackage: requested reclaim for $requested apps; " +
                "available=${memoryInfo.availMem / MIB}MiB, lowMemory=${memoryInfo.lowMemory}"
        )
    }

    private fun getProtectedPackages(): Set<String> {
        val protected = LinkedHashSet<String>()

        runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.queryIntentActivities(homeIntent, 0)
                .forEach { protected.add(it.activityInfo.packageName) }
        }
        runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            )?.substringBefore('/')?.takeIf { it.isNotBlank() }?.let(protected::add)
        }
        runCatching {
            val accessibilityManager =
                context.getSystemService(AccessibilityManager::class.java)
            accessibilityManager.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            ).forEach { service ->
                service.resolveInfo?.serviceInfo?.packageName?.let(protected::add)
            }
        }

        return protected
    }

    companion object {
        private const val TAG = "GameSpaceMemory"
        private const val MIB = 1024L * 1024L
        private const val SWEEP_INTERVAL_MS = 30_000L
        private const val KEY_MEMORY_MANAGEMENT = "memory_management"
        private const val KEY_CACHE_MANAGEMENT = "cache_management"
    }
}

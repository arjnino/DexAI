package com.example.dexai.control

import android.content.Context
import android.content.pm.PackageManager
import com.example.dexai.core.security.ControlTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class TierStatusSnapshot(
    val accessibilityBound: Boolean,
    val notificationsBound: Boolean,
    val shizukuInstalled: Boolean,
    val shizukuBinderReady: Boolean,
    val rootBinaryDetected: Boolean,
    val rootEnabledByUser: Boolean,
    val detectedSuPath: String?
)

/**
 * Tier 2 (Shizuku / wireless debugging shell) and Tier 3 (optional root) adapters.
 * NOTE / STUB: Direct Shizuku Binder IPC requires the Shizuku SDK dependency + paired
 * Shizuku/ADB wireless-debugging server running on the user's device. In preview builds,
 * detection is real while elevated command execution clearly reports STUB status.
 */
object PrivilegedTierDetector {

    private val commonSuPaths = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/system/app/Superuser.apk",
        "/data/local/su",
        "/data/local/bin/su",
        "/data/local/xbin/su"
    )

    fun isShizukuInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo("moe.shizuku.privileged.api", PackageManager.GET_META_DATA)
        true
    }.getOrDefault(false)

    fun detectSuPath(): String? = commonSuPaths.firstOrNull { path ->
        runCatching { File(path).exists() }.getOrDefault(false)
    }

    fun snapshot(context: Context, rootEnabledByUser: Boolean): TierStatusSnapshot = runCatching {
        val su = detectSuPath()
        TierStatusSnapshot(
            accessibilityBound = runCatching { DexAIAccessibilityService.connected.value }.getOrDefault(false),
            notificationsBound = runCatching { DexAINotificationListenerService.connected.value }.getOrDefault(false),
            shizukuInstalled = isShizukuInstalled(context),
            shizukuBinderReady = false, // STUB: Requires runtime Shizuku SDK binder handshake
            rootBinaryDetected = su != null,
            rootEnabledByUser = rootEnabledByUser,
            detectedSuPath = su
        )
    }.getOrElse {
        TierStatusSnapshot(
            accessibilityBound = false,
            notificationsBound = false,
            shizukuInstalled = false,
            shizukuBinderReady = false,
            rootBinaryDetected = false,
            rootEnabledByUser = rootEnabledByUser,
            detectedSuPath = null
        )
    }

    /**
     * Resolves the deepest verified execution backend automatically so the user does not
     * need to juggle manual Tier 1 / 2 / 3 switches.
     */
    fun resolveUnifiedBestTier(context: Context, rootEnabledByUser: Boolean = true): ControlTier {
        val status = snapshot(context, rootEnabledByUser)
        return when {
            status.rootEnabledByUser && status.rootBinaryDetected -> ControlTier.TIER_3_ROOT
            status.shizukuBinderReady -> ControlTier.TIER_2_SHIZUKU_SHELL
            else -> ControlTier.TIER_1_ACCESSIBILITY
        }
    }

    /**
     * Resolves the verified effective control tier based on actual runtime checks
     * (Shizuku binder readiness, Root opt-in AND detected su binary).
     */
    fun effectiveTier(requested: ControlTier, status: TierStatusSnapshot): ControlTier = when {
        status.rootEnabledByUser && status.rootBinaryDetected -> ControlTier.TIER_3_ROOT
        requested == ControlTier.TIER_2_SHIZUKU_SHELL && status.shizukuBinderReady -> ControlTier.TIER_2_SHIZUKU_SHELL
        else -> ControlTier.TIER_1_ACCESSIBILITY
    }

    fun formatStatusSummary(requested: ControlTier, status: TierStatusSnapshot): String {
        val effective = effectiveTier(requested, status)
        val rootNote = when {
            status.rootEnabledByUser && status.rootBinaryDetected -> "ACTIVE (${status.detectedSuPath})"
            status.rootBinaryDetected -> "DETECTED (${status.detectedSuPath}, disabled in Control)"
            else -> "Not rooted (no su binary)"
        }
        val shizukuNote = when {
            status.shizukuBinderReady -> "READY (UID 2000)"
            status.shizukuInstalled -> "INSTALLED (binder not connected)"
            else -> "Not installed"
        }
        return buildString {
            appendLine("Access Mode: Unified Full Access (active backend: ${effective.name})")
            appendLine("AccessibilityService: ${if (status.accessibilityBound) "ACTIVE" else "NOT ENABLED"}")
            appendLine("NotificationListener: ${if (status.notificationsBound) "ACTIVE" else "NOT ENABLED"}")
            appendLine("Shizuku: $shizukuNote")
            append("Root (su): $rootNote")
        }
    }
}

data class ShellExecutionResult(
    val exitCode: Int,
    val output: String,
    val executedTierLabel: String,
    val usedStubFallback: Boolean = false
)

object ElevatedShellRunner {
    suspend fun runRootIfPermitted(command: String, rootEnabledByUser: Boolean): ShellExecutionResult =
        withContext(Dispatchers.IO) {
            val suPath = PrivilegedTierDetector.detectSuPath()
            if (!rootEnabledByUser || suPath == null) {
                return@withContext ShellExecutionResult(
                    exitCode = 126,
                    output = "[Tier 3 Root unavailable] Root is either disabled in Settings (default OFF) or no su binary was detected.",
                    executedTierLabel = "Tier 3 (Unavailable)",
                    usedStubFallback = true
                )
            }
            runCatching {
                val proc = ProcessBuilder(suPath, "-c", command)
                    .redirectErrorStream(true)
                    .start()
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                val code = proc.waitFor()
                ShellExecutionResult(code, text, "Tier 3 (Root: $suPath)")
            }.getOrElse { err ->
                ShellExecutionResult(1, "Root execution failed: ${err.message}", "Tier 3 (Error)")
            }
        }

    fun shizukuUnavailableResult(command: String): ShellExecutionResult = ShellExecutionResult(
        exitCode = 127,
        output = "[STUB — Tier 2 Shizuku/ADB Shell not connected]\n" +
            "Command requested: $command\n" +
            "Install & start Shizuku via Wireless Debugging (no PC, no root) and bind the Shizuku SDK provider to run this at shell UID 2000.",
        executedTierLabel = "Tier 2 (STUB)",
        usedStubFallback = true
    )
}

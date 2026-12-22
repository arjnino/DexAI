package com.example.dexai.selfdev

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.example.dexai.core.security.WorkspacePathGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

data class CompanionSpec(
    val key: String,
    val displayName: String,
    val packageName: String,
    val githubRepo: String
)

/**
 * Real companion app discovery, signed GitHub Release APK bootstrap (Termux / Shizuku),
 * and Termux RunCommand intent bridge without silent privileged bypasses.
 */
class CompanionBootstrap(
    private val context: Context,
    private val selfUpdate: SelfUpdateManager?,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun installedVersion(packageName: String): String? = runCatching {
        @Suppress("DEPRECATION")
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            context.packageManager.getPackageInfo(packageName, 0)
        }
        info.versionName ?: "installed"
    }.getOrNull()

    suspend fun installCompanionApp(
        appKey: String,
        workspaceRoot: File,
        reinstall: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val normalized = appKey.trim().lowercase()
            val spec = COMPANIONS[normalized]
                ?: error("Unsupported companion app '$appKey'. Supported: termux, shizuku")

            val currentVer = installedVersion(spec.packageName)
            if (currentVer != null && !reinstall) {
                return@runCatching "${spec.displayName} (${spec.packageName} v$currentVer) is already installed. Use launch_app(packageName=\"${spec.packageName}\") or termux_exec."
            }

            val mgr = selfUpdate ?: error("SelfUpdateManager not initialized")
            val releaseUrl = "https://api.github.com/repos/${spec.githubRepo}/releases/latest"
            val apiReq = Request.Builder()
                .url(releaseUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "DexAI-Android/1.0")
                .get()
                .build()

            val (tagName, assetName, downloadUrl) = httpClient.newCall(apiReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("GitHub Releases API HTTP ${resp.code} for ${spec.githubRepo}")
                }
                val body = resp.body?.string().orEmpty()
                val obj = json.parseToJsonElement(body).jsonObject
                val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull ?: "latest"
                val assets = obj["assets"]?.jsonArray
                    ?: error("No release assets returned for ${spec.githubRepo}")
                val picked = selectBestApkAssetUrl(assets, Build.SUPPORTED_ABIS.toList())
                    ?: error("No compatible .apk asset found in ${spec.githubRepo} release $tag")
                Triple(tag, picked.first, picked.second)
            }

            require(downloadUrl.startsWith("https://")) {
                "Refused non-HTTPS APK URL: $downloadUrl"
            }

            val dest = WorkspacePathGuard.resolveSafe(workspaceRoot, "apks/${spec.key}-latest.apk")
            dest.parentFile?.mkdirs()

            val dlReq = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "DexAI-Android/1.0")
                .get()
                .build()

            httpClient.newCall(dlReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("APK download HTTP ${resp.code} from $assetName")
                }
                val body = resp.body ?: error("Empty APK download body")
                var total = 0L
                dest.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            require(total <= MAX_APK_BYTES) {
                                "Downloaded APK exceeds safety limit (${MAX_APK_BYTES / (1024 * 1024)} MB)"
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
            }

            val inspection = mgr.inspectApk(dest)
            require(inspection.valid) {
                "Downloaded APK failed verification: ${inspection.message}"
            }
            require(inspection.packageName == spec.packageName) {
                "Unexpected packageName '${inspection.packageName}' (expected '${spec.packageName}')"
            }

            val installerMsg = mgr.launchInstaller(dest).getOrThrow()
            "Downloaded ${spec.displayName} $tagName ($assetName, ${dest.length()} bytes) to ${dest.relativeTo(workspaceRoot).path}. $installerMsg"
        }
    }

    fun runTermuxCommand(
        command: String,
        workdir: String? = null,
        background: Boolean = true
    ): Result<String> = runCatching {
        val trimmed = command.trim()
        require(trimmed.isNotBlank()) { "Termux command must not be empty" }

        val termuxVersion = installedVersion(TERMUX_PACKAGE)
            ?: return@runCatching "Termux ($TERMUX_PACKAGE) is NOT installed. Call install_companion_app(app=\"termux\") first."

        val permGranted = context.checkSelfPermission(TERMUX_RUN_COMMAND_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
        if (!permGranted) {
            return@runCatching "Termux is installed (v$termuxVersion), but permission '$TERMUX_RUN_COMMAND_PERMISSION' is not granted to DexAI. Open Android Settings -> Apps -> DexAI -> Permissions -> Additional permissions and enable 'Run commands in Termux environment' (if missing, update/reinstall DexAI after Termux was installed)."
        }

        val intent = Intent(ACTION_TERMUX_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, "/data/data/$TERMUX_PACKAGE/files/usr/bin/bash")
            putExtra(EXTRA_ARGUMENTS, arrayOf("-lc", trimmed))
            if (!workdir.isNullOrBlank()) {
                putExtra(EXTRA_WORKDIR, workdir.trim())
            }
            putExtra(EXTRA_BACKGROUND, background)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && background) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (sec: SecurityException) {
            return@runCatching "SecurityException launching Termux RunCommandService (${sec.message}). Ensure 'allow-external-apps = true' is set in ~/.termux/termux.properties and run 'termux-reload-settings' inside Termux."
        } catch (bg: IllegalStateException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { context.startForegroundService(intent) }.getOrElse {
                    return@runCatching "Termux background service launch blocked (${it.message}). Open Termux once to ensure it is initialized and run: echo \"allow-external-apps = true\" >> ~/.termux/termux.properties"
                }
            } else {
                return@runCatching "Failed to start Termux service: ${bg.message}"
            }
        }

        "Dispatched command to Termux v$termuxVersion (background=$background). Note: Termux requires 'allow-external-apps = true' in ~/.termux/termux.properties (one-time setup inside Termux: echo \"allow-external-apps = true\" >> ~/.termux/termux.properties && termux-reload-settings)."
    }

    companion object {
        const val TERMUX_PACKAGE = "com.termux"
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        const val TERMUX_RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"
        const val ACTION_TERMUX_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
        const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
        const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        private const val MAX_APK_BYTES = 250L * 1024L * 1024L

        val COMPANIONS = mapOf(
            "termux" to CompanionSpec(
                key = "termux",
                displayName = "Termux",
                packageName = TERMUX_PACKAGE,
                githubRepo = "termux/termux-app"
            ),
            "shizuku" to CompanionSpec(
                key = "shizuku",
                displayName = "Shizuku",
                packageName = SHIZUKU_PACKAGE,
                githubRepo = "RikkaApps/Shizuku"
            )
        )

        internal fun selectBestApkAssetUrl(
            assets: JsonArray,
            supportedAbis: List<String>
        ): Pair<String, String>? {
            val candidates = assets.mapNotNull { elem ->
                val obj = runCatching { elem.jsonObject }.getOrNull() ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val url = obj["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (!name.endsWith(".apk", ignoreCase = true) || !url.startsWith("https://")) return@mapNotNull null
                name to url
            }
            if (candidates.isEmpty()) return null
            val preferredPool = candidates.filterNot { (name, _) ->
                name.contains("debug", ignoreCase = true)
            }.ifEmpty { candidates }

            for (abi in supportedAbis) {
                val match = preferredPool.firstOrNull { (name, _) ->
                    name.contains(abi, ignoreCase = true)
                }
                if (match != null) return match
            }
            return preferredPool.firstOrNull { (name, _) ->
                name.contains("universal", ignoreCase = true)
            } ?: preferredPool.firstOrNull()
        }
    }
}

package com.example.dexai.control

import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import com.example.SandboxActivity
import com.example.dexai.core.protocol.LlmImageAttachment
import com.example.dexai.core.protocol.McpClient
import com.example.dexai.core.protocol.McpServerConfig
import com.example.dexai.core.protocol.ToolDefinition
import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.WorkspacePathGuard
import com.example.dexai.diagnostics.DiagnosticsLogger
import com.example.dexai.display.DisplayTargetManager
import com.example.dexai.selfdev.BuildBridgeClient
import com.example.dexai.selfdev.CodeRepoTools
import com.example.dexai.selfdev.CompanionBootstrap
import com.example.dexai.selfdev.LogcatReader
import com.example.dexai.selfdev.SelfUpdateManager
import com.example.dexai.selfdev.WebResearchTools
import com.example.dexai.terminal.WorkspaceShellExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File

data class McpToolBinding(
    val definition: ToolDefinition,
    val server: McpServerConfig,
    val remoteName: String,
    val authToken: String?
)

/**
 * Unified tool layer bridging Android UI control (displayId-aware), clipboard,
 * notifications, intents, persistent workspace files, verified sandbox/elevated shell,
 * read-only diagnostics, isolated DeX sandbox window launching, and MCP tools.
 */
class ToolRegistry(
    private val context: Context,
    private val displayManager: DisplayTargetManager,
    private val workspaceRoot: File,
    private val mcpClient: McpClient = McpClient(),
    private val diagnostics: DiagnosticsLogger? = null,
    private val isSandboxInstance: Boolean = false,
    private val buildBridge: BuildBridgeClient? = null,
    private val buildBridgeConfigProvider: () -> Pair<String, String?> = { BuildBridgeClient.DEFAULT_URL to null },
    private val selfUpdate: SelfUpdateManager? = null,
    private val webResearch: WebResearchTools? = null
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mcpBindings = mutableMapOf<String, McpToolBinding>()

    init {
        workspaceRoot.mkdirs()
    }

    fun registerMcpTools(bindings: List<McpToolBinding>) {
        mcpBindings.clear()
        bindings.forEach { mcpBindings[it.definition.name] = it }
    }

    fun registeredMcpCount(): Int = mcpBindings.size

    fun workspaceSummary(maxEntries: Int = 24): String = runCatching {
        val items = workspaceRoot.listFiles()
            ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            .orEmpty()
        if (items.isEmpty()) "(empty workspace)"
        else {
            val head = items.take(maxEntries).joinToString(", ") {
                if (it.isDirectory) "${it.name}/" else it.name
            }
            if (items.size > maxEntries) "$head, ... (+${items.size - maxEntries} more)" else head
        }
    }.getOrDefault("(workspace unreadable)")

    fun allToolDefinitions(): List<ToolDefinition> =
        definitionsFor(
            effectiveTier = ControlTier.TIER_1_ACCESSIBILITY,
            status = PrivilegedTierDetector.snapshot(context, rootEnabledByUser = false),
            isSandbox = isSandboxInstance
        )

    fun definitionsFor(
        effectiveTier: ControlTier,
        status: TierStatusSnapshot,
        isSandbox: Boolean = isSandboxInstance
    ): List<ToolDefinition> {
        val shellDesc = when {
            isSandbox ->
                "Execute a command strictly inside this isolated temporary sandbox workspace (no Root, no Shizuku, no access to main workspace)."
            effectiveTier == ControlTier.TIER_3_ROOT && status.rootEnabledByUser && status.rootBinaryDetected ->
                "Execute a shell command (Root su verified at ${status.detectedSuPath})."
            effectiveTier == ControlTier.TIER_2_SHIZUKU_SHELL && status.shizukuBinderReady ->
                "Execute a shell command via Shizuku (UID 2000)."
            else ->
                "Execute a non-privileged command inside the isolated DexAI workspace sandbox (Root/Shizuku unavailable; only operates inside workspace)."
        }

        val list = mutableListOf<ToolDefinition>()
        list += ToolDefinition("list_displays", "Enumerate all phone, Samsung DeX, and external displays with displayId and resolution.", objSchema())
        list += ToolDefinition(
            "read_screen",
            if (status.accessibilityBound) "Read the Accessibility UI node tree on the targeted displayId."
            else "Read UI node tree on displayId (currently NOT enabled in Android Accessibility Settings).",
            objSchema("displayId" to "Optional target displayId integer")
        )
        list += ToolDefinition(
            "read_diagnostics",
            "Read recent redacted DexAI diagnostic logs (LLM provider/model/finish_reason/tokens/latency/HTTP status, tool calls/results, and crash stacktraces). Safe read-only tool.",
            objSchema(
                "limit" to "Max events to return (default 20, max 100)",
                "filter" to "One of: all, llm, tool, error, crash, sandbox"
            )
        )
        list += ToolDefinition("file_list", "List files inside the ${if (isSandbox) "isolated sandbox" else "persistent DexAI"} workspace.", objSchema("path" to "Relative directory path"))
        list += ToolDefinition("file_tree", "Show recursive directory tree inside workspace (skips build/.git/.gradle).", objSchema("path" to "Relative directory path", "maxDepth" to "Max depth (default 3)"))
        list += ToolDefinition("file_search", "Search text or regex recursively inside workspace files with line numbers.", objSchema("query" to "Text or regex pattern", "path" to "Relative subdirectory (default '.')", "isRegex" to "true/false"))
        list += ToolDefinition("file_read", "Read a file inside the ${if (isSandbox) "isolated sandbox" else "persistent DexAI"} workspace.", objSchema("path" to "Relative file path"))
        list += ToolDefinition("file_write", "Write/create a file inside the ${if (isSandbox) "isolated sandbox" else "persistent DexAI"} workspace.", objSchema("path" to "Relative file path", "content" to "Text content"))
        list += ToolDefinition("patch_file", "Apply an exact search-and-replace diff edit to an existing workspace file without rewriting the whole file.", objSchema("path" to "Relative file path", "oldText" to "Exact substring to replace", "newText" to "Replacement text", "replaceAll" to "Optional true/false"))
        list += ToolDefinition("file_delete", "Delete a file inside the ${if (isSandbox) "isolated sandbox" else "persistent DexAI"} workspace.", objSchema("path" to "Relative file path"))
        list += ToolDefinition("syntax_check", "Validate syntax of a workspace file (JSON, XML, Kotlin/Java/KTS/Python delimiter & string balance).", objSchema("path" to "Relative file path"))
        list += ToolDefinition("repo_snapshot", "Pure-Kotlin local repo version control inside workspace: init, commit, status, diff, log, rollback (works without system git).", objSchema("action" to "init|commit|status|diff|log|rollback", "message" to "Commit message (optional)", "snapshotId" to "Snapshot ID prefix for diff/rollback (optional)"))
        list += ToolDefinition("read_logcat", "Read this app's own redacted runtime logcat buffer (zero extra permissions).", objSchema("lines" to "Max lines (10-400, default 80)", "filter" to "all|error|warn|crash"))
        list += ToolDefinition("shell", shellDesc, objSchema("command" to "Shell command string"))

        if (!isSandbox) {
            val gitBin = CodeRepoTools.detectGitBinary()
            list += ToolDefinition(
                "git",
                if (gitBin != null) "Run git subcommand inside workspace (detected at $gitBin)."
                else "Run git subcommand (binary NOT found in Android sandbox; prefer repo_snapshot or build_exec).",
                objSchema("args" to "Git subcommand and args, e.g. 'status', 'diff', 'log -n 5'")
            )
            list += ToolDefinition(
                "build_exec",
                "Execute a real shell/Gradle/test command (e.g. ./gradlew test, ./gradlew assembleDebug) on the configured Termux/proot/PC Build Bridge HTTP server. Set build_as_dev=true to build a side-by-side .dev APK ('DexAI Dev') without touching the main copy.",
                objSchema(
                    "command" to "Command to execute on build server",
                    "timeoutSec" to "Timeout seconds (default 240)",
                    "build_as_dev" to "Optional true/false — clone project to .dexai_dev_build with .dev applicationId & DexAI Dev name"
                )
            )
            list += ToolDefinition(
                "download_apk",
                "Download a built APK from the Build Bridge server (/artifact) into workspace/apks/ for verification and install.",
                objSchema(
                    "scope" to "dev or main (default dev)",
                    "file" to "Optional relative APK name from /artifacts (blank picks newest)"
                )
            )
            list += ToolDefinition(
                "web_search",
                "Search the open web over HTTPS via DuckDuckGo (supports optional preferred domain filter).",
                objSchema(
                    "query" to "Search query",
                    "domain" to "Optional preferred domain (e.g. developer.android.com)",
                    "maxResults" to "Max results 1-10 (default 6)"
                )
            )
            list += ToolDefinition(
                "fetch_url",
                "Fetch plain text from any public https:// URL (blocks private LAN/loopback SSRF IPs).",
                objSchema(
                    "url" to "Full https:// URL",
                    "maxChars" to "Max returned characters (default 14000)"
                )
            )
            list += ToolDefinition(
                "sync_to_build_server",
                "Upload a workspace file to the configured Build Bridge server's DEXAI_PROJECT_DIR (path-traversal protected /sync endpoint).",
                objSchema("path" to "Relative file path in workspace")
            )
            list += ToolDefinition(
                "write_build_server_script",
                "Write the zero-dependency Python 3 companion build server script (dexai-build-server.py) into the workspace.",
                objSchema("path" to "Optional relative path (default dexai-build-server.py)")
            )
            list += ToolDefinition("apk_backup", "Back up the currently installed DexAI APK to apk_backups/last_working.apk with SHA-256 and signing certificate metadata.", objSchema())
            list += ToolDefinition("apk_verify", "Verify an APK file inside workspace or apk_backups/ (archive integrity, packageName, version, signing certificate match). Supports aliases 'backup' and 'dev'.", objSchema("path" to "Relative path in workspace, 'backup', or 'dev'"))
            list += ToolDefinition("apk_install", "Open Android Package Installer (user confirmation required) for a verified APK (matches signing cert for same package, or side-by-side .dev APK). Supports alias 'dev'.", objSchema("path" to "Relative path to APK inside workspace, or 'dev'"))
            list += ToolDefinition("apk_rollback", "Open Android Package Installer (user confirmation required) to restore apk_backups/last_working.apk.", objSchema())
            list += ToolDefinition(
                "open_sandbox_window",
                "Open an isolated self-test DexAI window (separate task/workspace/temporary sessionId) on the target displayId (e.g. Samsung DeX displayId=27) without modifying main chat history or files.",
                objSchema(
                    "displayId" to "Optional target displayId integer",
                    "title" to "Optional sandbox window label"
                )
            )
            if (status.accessibilityBound) {
                list += ToolDefinition("screenshot", "Capture screenshot metadata/frame on the targeted displayId (also saves JPEG to cache).", objSchema("displayId" to "Optional target displayId integer"))
                list += ToolDefinition("click_node", "Find and click a UI button, label, switch, or field by visible text, contentDescription, or viewId on displayId (safer and more accurate than guessing tap coordinates).", objSchema("query" to "Visible label, description, or resource ID fragment", "displayId" to "Optional displayId"))
                list += ToolDefinition("scroll", "Scroll the active window on displayId (down, up, left, right).", objSchema("direction" to "down|up|left|right", "displayId" to "Optional displayId"))
                list += ToolDefinition("tap", "Tap screen coordinates (x, y) on target displayId.", objSchema("x" to "X pixel coordinate", "y" to "Y pixel coordinate", "displayId" to "Optional displayId"))
                list += ToolDefinition("swipe", "Swipe from (x1, y1) to (x2, y2) on target displayId.", objSchema("x1" to "Start X", "y1" to "Start Y", "x2" to "End X", "y2" to "End Y", "durationMs" to "Duration in ms", "displayId" to "Optional displayId"))
                list += ToolDefinition("type_text", "Type text into the currently focused editable field on displayId.", objSchema("text" to "Text to insert", "displayId" to "Optional displayId"))
                list += ToolDefinition("press_key", "Perform global navigation key: back, home, recents, notifications, quick_settings, power_dialog.", objSchema("action" to "Global action name"))
            }
            list += ToolDefinition("list_apps", "List installed launchable Android apps (label and packageName) matching an optional search query.", objSchema("query" to "Optional case-insensitive app name or package filter"))
            list += ToolDefinition("launch_app", "Launch an installed Android app by package name.", objSchema("packageName" to "Android package name"))
            list += ToolDefinition(
                "install_companion_app",
                "Download the latest official signed GitHub Release APK for Termux or Shizuku (matching device ABI), verify it, and open the Android installer (user confirmation required).",
                objSchema(
                    "app" to "Companion app key: termux or shizuku",
                    "reinstall" to "Optional true/false (default false)"
                )
            )
            list += ToolDefinition(
                "termux_exec",
                "Dispatch a bash command directly to Termux (com.termux.RUN_COMMAND) once Termux is installed and external apps are allowed.",
                objSchema(
                    "command" to "Bash command to run inside Termux",
                    "workdir" to "Optional working directory inside Termux",
                    "background" to "Optional true/false (default true)"
                )
            )
            list += ToolDefinition("clipboard_read", "Read current text from Android clipboard.", objSchema())
            list += ToolDefinition("clipboard_write", "Write text to Android clipboard.", objSchema("text" to "Text to copy"))
            if (status.notificationsBound) {
                list += ToolDefinition("list_notifications", "Read active notifications.", objSchema("limit" to "Max items"))
            }
            list += ToolDefinition("intent", "Fire an Android VIEW or launcher intent (requires confirmation for sensitive schemes).", objSchema("action" to "Intent action", "uri" to "Target URI", "packageName" to "Optional package"))
        }

        val mcpDefs = if (isSandbox) emptyList() else mcpBindings.values.map { it.definition }
        return list + mcpDefs
    }

    private fun objSchema(vararg props: Pair<String, String>): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            props.forEach { (k, desc) ->
                put(k, buildJsonObject {
                    put("type", "string")
                    put("description", desc)
                })
            }
        })
    }

    suspend fun execute(
        toolName: String,
        argumentsJson: String,
        tier: ControlTier,
        displayId: Int,
        rootEnabledByUser: Boolean
    ): Result<String> = withContext(Dispatchers.IO) {
        val args = runCatching { json.parseToJsonElement(argumentsJson).jsonObject }
            .getOrElse { JsonObject(emptyMap()) }
        val targetId = args["displayId"]?.jsonPrimitive?.intOrNull ?: displayId
        val targetDisplay = displayManager.displays.value.firstOrNull { it.displayId == targetId }
            ?: displayManager.currentTarget()
        val tag = targetDisplay.observationTag()

        // Hard isolation inside self-test sandbox window
        if (isSandboxInstance && toolName in SANDBOX_BLOCKED_TOOLS) {
            return@withContext Result.success(
                "$tag\n[SANDBOX_ISOLATED] Tool '$toolName' is disabled inside the self-test sandbox window to protect system settings and main session state."
            )
        }

        // Dynamic MCP tool dispatch
        mcpBindings[toolName]?.let { binding ->
            return@withContext mcpClient.callTool(
                server = binding.server,
                authToken = binding.authToken,
                remoteToolName = binding.remoteName,
                argumentsJson = argumentsJson
            ).map { "$tag\n$it" }
        }

        val service = DexAIAccessibilityService.instance
        val status = PrivilegedTierDetector.snapshot(context, rootEnabledByUser)
        val effectiveTier = if (isSandboxInstance) ControlTier.TIER_1_ACCESSIBILITY
            else PrivilegedTierDetector.effectiveTier(tier, status)

        runCatching {
            val body = when (toolName) {
                "list_displays" -> displayManager.displays.value.joinToString("\n") { d ->
                    "displayId=${d.displayId} | ${d.name} | ${d.widthPx}x${d.heightPx} | ${d.densityDpi}dpi | ${d.refreshRateHz}Hz | state=${d.stateLabel}"
                }
                "read_screen" -> {
                    if (service == null) "[AccessibilityService not enabled] Enable DexAI Control Service in Android Settings → Accessibility to inspect displayId=$targetId."
                    else service.readScreenTree(targetId)
                }
                "read_diagnostics" -> {
                    val limit = args["limit"]?.jsonPrimitive?.intOrNull ?: 20
                    val filter = args["filter"]?.jsonPrimitive?.contentOrNull ?: "all"
                    diagnostics?.readFormatted(limit, filter) ?: "Diagnostics logger not initialized."
                }
                "open_sandbox_window" -> {
                    val title = args["title"]?.jsonPrimitive?.contentOrNull?.take(40).orEmpty()
                    withContext(Dispatchers.Main) {
                        val intent = Intent(context, SandboxActivity::class.java).apply {
                            putExtra(SandboxActivity.EXTRA_DISPLAY_ID, targetId)
                            if (title.isNotBlank()) putExtra(SandboxActivity.EXTRA_TITLE, title)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                        }
                        val opts = ActivityOptions.makeBasic().setLaunchDisplayId(targetId).toBundle()
                        context.startActivity(intent, opts)
                    }
                    "Opened isolated Sandbox window on displayId=$targetId${if (title.isNotBlank()) " ($title)" else ""}. Temp workspace & session auto-clean on close."
                }
                "screenshot" -> {
                    if (service == null) "[AccessibilityService not enabled] Cannot capture screenshot on displayId=$targetId."
                    else service.captureScreenshotMeta(targetId).getOrElse { "Screenshot error: ${it.message}" }
                }
                "click_node" -> {
                    val query = args["query"]?.jsonPrimitive?.contentOrNull ?: error("Missing query")
                    if (service == null) "[AccessibilityService not enabled] click_node('$query') blocked."
                    else service.clickNode(targetId, query).getOrThrow()
                }
                "scroll" -> {
                    val direction = args["direction"]?.jsonPrimitive?.contentOrNull ?: "down"
                    if (service == null) "[AccessibilityService not enabled] scroll('$direction') blocked."
                    else service.scrollScreen(targetId, direction)
                }
                "tap" -> {
                    val x = args["x"]?.jsonPrimitive?.floatOrNull ?: error("Missing x")
                    val y = args["y"]?.jsonPrimitive?.floatOrNull ?: error("Missing y")
                    if (service == null) "[AccessibilityService not enabled] Tap ($x, $y) blocked."
                    else if (service.tap(targetId, x, y)) "Tapped ($x, $y)" else "Tap cancelled"
                }
                "swipe" -> {
                    val x1 = args["x1"]?.jsonPrimitive?.floatOrNull ?: error("Missing x1")
                    val y1 = args["y1"]?.jsonPrimitive?.floatOrNull ?: error("Missing y1")
                    val x2 = args["x2"]?.jsonPrimitive?.floatOrNull ?: error("Missing x2")
                    val y2 = args["y2"]?.jsonPrimitive?.floatOrNull ?: error("Missing y2")
                    val dur = args["durationMs"]?.jsonPrimitive?.intOrNull?.toLong() ?: 300L
                    if (service == null) "[AccessibilityService not enabled] Swipe blocked."
                    else if (service.swipe(targetId, x1, y1, x2, y2, dur)) "Swiped ($x1,$y1)->($x2,$y2)" else "Swipe cancelled"
                }
                "type_text" -> {
                    val text = args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (service == null) "[AccessibilityService not enabled] Text input blocked."
                    else if (service.typeTextIntoFocused(targetId, text)) "Typed ${text.length} chars"
                    else "No focused editable input found on displayId=$targetId. Call click_node on the target field first, or use clipboard_write."
                }
                "press_key" -> {
                    val action = args["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (service == null) "[AccessibilityService not enabled] Global key '$action' blocked."
                    else if (service.performGlobal(action)) "Performed global action: $action" else "Unsupported action: $action"
                }
                "list_apps" -> {
                    val filter = args["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val pm = context.packageManager
                    val queryIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    val resolved = pm.queryIntentActivities(queryIntent, 0)
                        .mapNotNull { ri ->
                            val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                            val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
                            label to pkg
                        }
                        .distinctBy { it.second }
                        .filter { (label, pkg) ->
                            filter.isEmpty() ||
                                label.contains(filter, ignoreCase = true) ||
                                pkg.contains(filter, ignoreCase = true)
                        }
                        .sortedBy { it.first.lowercase() }
                    if (resolved.isEmpty()) {
                        if (filter.isEmpty()) "No launchable apps visible." else "No installed launchable apps matching '$filter'."
                    } else {
                        val shown = resolved.take(60).joinToString("\n") { (label, pkg) -> "$label | $pkg" }
                        if (resolved.size > 60) "$shown\n... (${resolved.size - 60} more; pass query filter to narrow)" else shown
                    }
                }
                "launch_app" -> {
                    val pkg = args["packageName"]?.jsonPrimitive?.contentOrNull ?: error("Missing packageName")
                    val launch = context.packageManager.getLaunchIntentForPackage(pkg)
                        ?: error("App not found or no launchable activity: $pkg")
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    "Launched $pkg"
                }
                "install_companion_app" -> {
                    val appKey = args["app"]?.jsonPrimitive?.contentOrNull ?: error("Missing app ('termux' or 'shizuku')")
                    val reinstall = args["reinstall"]?.jsonPrimitive?.booleanOrNull
                        ?: args["reinstall"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true)
                        ?: false
                    CompanionBootstrap(context, selfUpdate)
                        .installCompanionApp(appKey, workspaceRoot, reinstall)
                        .getOrThrow()
                }
                "termux_exec" -> {
                    val command = args["command"]?.jsonPrimitive?.contentOrNull ?: error("Missing command")
                    val workdir = args["workdir"]?.jsonPrimitive?.contentOrNull
                    val background = args["background"]?.jsonPrimitive?.booleanOrNull
                        ?: args["background"]?.jsonPrimitive?.contentOrNull?.equals("false", ignoreCase = true)?.not()
                        ?: true
                    CompanionBootstrap(context, selfUpdate)
                        .runTermuxCommand(command, workdir, background)
                        .getOrThrow()
                }
                "clipboard_read" -> withContext(Dispatchers.Main) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip
                    if (clip != null && clip.itemCount > 0) {
                        clip.getItemAt(0)?.coerceToText(context)?.toString() ?: "(clipboard empty)"
                    } else {
                        "(clipboard empty)"
                    }
                }
                "clipboard_write" -> withContext(Dispatchers.Main) {
                    val text = args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("DexAI", text))
                    "Copied ${text.length} chars to clipboard"
                }
                "list_notifications" -> {
                    val limit = args["limit"]?.jsonPrimitive?.intOrNull ?: 15
                    val listener = DexAINotificationListenerService.instance
                    if (listener == null) "[NotificationListener not enabled] Enable in Android Settings → Notification access."
                    else listener.readRecentNotifications(limit).joinToString("\n") {
                        "[${it.packageName}] ${it.title}: ${it.text}"
                    }.ifBlank { "No active notifications." }
                }
                "file_list" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val dir = WorkspacePathGuard.resolveSafe(workspaceRoot, rel.ifBlank { "." })
                    if (!dir.exists()) "Directory does not exist: $rel"
                    else dir.listFiles()?.sortedBy { it.name }?.joinToString("\n") {
                        "${if (it.isDirectory) "d" else "-"} ${it.length().toString().padStart(8)} ${it.name}"
                    }.orEmpty().ifBlank { "(empty directory)" }
                }
                "file_tree" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val depth = args["maxDepth"]?.jsonPrimitive?.intOrNull ?: 3
                    CodeRepoTools.fileTree(workspaceRoot, rel.ifBlank { "." }, depth.coerceIn(1, 6))
                }
                "file_search" -> {
                    val query = args["query"]?.jsonPrimitive?.contentOrNull ?: error("Missing query")
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val isRegex = args["isRegex"]?.jsonPrimitive?.booleanOrNull
                        ?: args["isRegex"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true)
                        ?: false
                    CodeRepoTools.searchFiles(workspaceRoot, query, rel.ifBlank { "." }, isRegex)
                }
                "file_read" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: error("Missing path")
                    val file = WorkspacePathGuard.resolveSafe(workspaceRoot, rel)
                    if (!file.exists() || !file.isFile) error("File not found: $rel")
                    file.readText(Charsets.UTF_8).take(24_000)
                }
                "file_write" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: error("Missing path")
                    val content = args["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val file = WorkspacePathGuard.resolveSafe(workspaceRoot, rel)
                    file.parentFile?.mkdirs()
                    file.writeText(content, Charsets.UTF_8)
                    "Wrote ${content.length} chars to ${file.relativeTo(workspaceRoot).path}"
                }
                "patch_file", "file_patch" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: error("Missing path")
                    val oldText = args["oldText"]?.jsonPrimitive?.contentOrNull ?: error("Missing oldText")
                    val newText = args["newText"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val replaceAll = args["replaceAll"]?.jsonPrimitive?.booleanOrNull
                        ?: args["replaceAll"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true)
                        ?: false
                    CodeRepoTools.patchFile(workspaceRoot, rel, oldText, newText, replaceAll)
                }
                "syntax_check" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: error("Missing path")
                    CodeRepoTools.syntaxCheck(workspaceRoot, rel)
                }
                "repo_snapshot" -> {
                    val action = args["action"]?.jsonPrimitive?.contentOrNull ?: "status"
                    val message = args["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val snapshotId = args["snapshotId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    CodeRepoTools.snapshotAction(workspaceRoot, action, message, snapshotId)
                }
                "git" -> {
                    val gitArgs = args["args"]?.jsonPrimitive?.contentOrNull ?: error("Missing args")
                    CodeRepoTools.runRealGitIfAvailable(workspaceRoot, gitArgs)
                }
                "read_logcat" -> {
                    val lines = args["lines"]?.jsonPrimitive?.intOrNull ?: 80
                    val filter = args["filter"]?.jsonPrimitive?.contentOrNull ?: "all"
                    LogcatReader.read(lines, filter)
                }
                "build_exec" -> {
                    val bridge = buildBridge ?: error("Build Bridge client not initialized")
                    val command = args["command"]?.jsonPrimitive?.contentOrNull ?: error("Missing command")
                    val timeoutSec = args["timeoutSec"]?.jsonPrimitive?.intOrNull ?: 240
                    val buildAsDev = args["build_as_dev"]?.jsonPrimitive?.booleanOrNull
                        ?: args["build_as_dev"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true)
                        ?: false
                    val (url, token) = buildBridgeConfigProvider()
                    bridge.runCommand(url, token, command, timeoutSec, buildAsDev = buildAsDev).getOrElse { err ->
                        "[Build Bridge unavailable] ${err.message}\nConfigure Termux/proot/PC server URL in Control → Self-Dev Toolchain, or run write_build_server_script."
                    }
                }
                "download_apk" -> {
                    val bridge = buildBridge ?: error("Build Bridge client not initialized")
                    val scope = args["scope"]?.jsonPrimitive?.contentOrNull?.lowercase()?.takeIf { it == "main" } ?: "dev"
                    val (url, token) = buildBridgeConfigProvider()
                    val requestedFile = args["file"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val remoteFile = if (requestedFile.isNotBlank()) {
                        requestedFile
                    } else {
                        val listingJson = bridge.listArtifacts(url, token).getOrThrow()
                        val arr = json.parseToJsonElement(listingJson).jsonObject[scope]?.jsonArray
                            ?: error("No '$scope' artifacts found on build server.")
                        val newest = arr.map { it.jsonObject }
                            .maxByOrNull { it["mtime"]?.jsonPrimitive?.intOrNull ?: 0 }
                            ?: error("No APK built under scope='$scope' yet.")
                        newest["name"]?.jsonPrimitive?.contentOrNull ?: error("Missing APK name in /artifacts")
                    }
                    val dest = if (scope == "dev") {
                        File(workspaceRoot, "apks/dexai-dev-latest.apk")
                    } else {
                        val safeName = remoteFile.replace("\\", "/").substringAfterLast("/").replace(Regex("[^A-Za-z0-9._-]"), "_")
                        WorkspacePathGuard.resolveSafe(workspaceRoot, "apks/$safeName")
                    }
                    val saved = bridge.downloadArtifact(url, token, scope, remoteFile, dest).getOrThrow()
                    "Downloaded $scope APK '$remoteFile' to ${saved.relativeTo(workspaceRoot).path} (${saved.length()} bytes). Use apk_verify / apk_install with path='${if (scope == "dev") "dev" else saved.relativeTo(workspaceRoot).path}'."
                }
                "web_search" -> {
                    val research = webResearch ?: error("WebResearchTools not initialized")
                    val query = args["query"]?.jsonPrimitive?.contentOrNull ?: error("Missing query")
                    val domain = args["domain"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val maxResults = args["maxResults"]?.jsonPrimitive?.intOrNull ?: 6
                    val results = research.search(query, maxResults = maxResults, preferredDomain = domain).getOrThrow()
                    if (results.isEmpty()) "No results found for '$query'."
                    else results.joinToString("\n\n") { r ->
                        "${r.title}\n${r.url}\n${r.snippet}"
                    }
                }
                "fetch_url" -> {
                    val research = webResearch ?: error("WebResearchTools not initialized")
                    val targetUrl = args["url"]?.jsonPrimitive?.contentOrNull ?: error("Missing url")
                    val maxChars = args["maxChars"]?.jsonPrimitive?.intOrNull ?: 14_000
                    research.fetchUrl(targetUrl, maxChars = maxChars).getOrThrow()
                }
                "sync_to_build_server" -> {
                    val bridge = buildBridge ?: error("Build Bridge client not initialized")
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: error("Missing path")
                    val file = WorkspacePathGuard.resolveSafe(workspaceRoot, rel)
                    require(file.exists() && file.isFile) { "File not found in workspace: $rel" }
                    val (url, token) = buildBridgeConfigProvider()
                    bridge.syncFile(url, token, file.relativeTo(workspaceRoot).path, file.readText(Charsets.UTF_8)).getOrThrow()
                }
                "write_build_server_script" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull?.ifBlank { "dexai-build-server.py" } ?: "dexai-build-server.py"
                    val file = WorkspacePathGuard.resolveSafe(workspaceRoot, rel)
                    file.parentFile?.mkdirs()
                    file.writeText(BuildBridgeClient.COMPANION_SERVER_SCRIPT, Charsets.UTF_8)
                    file.setExecutable(true)
                    "Wrote ${file.relativeTo(workspaceRoot).path} (${file.length()} bytes). Run in Termux/proot/PC with: DEXAI_PROJECT_DIR=/path/to/DexAI python3 ${file.name}"
                }
                "apk_backup" -> {
                    val mgr = selfUpdate ?: error("SelfUpdateManager not initialized")
                    val meta = mgr.backupCurrentApk().getOrThrow()
                    "Backed up ${meta.packageName} v${meta.versionName} (${meta.versionCode}) to apk_backups/${meta.fileName} (${meta.sizeBytes} B, sha256=${meta.sha256}, cert=${meta.certSha256})."
                }
                "apk_verify" -> {
                    val mgr = selfUpdate ?: error("SelfUpdateManager not initialized")
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: "backup"
                    val target = resolveApkAlias(mgr, rel)
                    val info = mgr.inspectApk(target)
                    "valid=${info.valid} | ${info.message} | sha256=${info.sha256} | cert=${info.certSha256}"
                }
                "apk_install" -> {
                    val mgr = selfUpdate ?: error("SelfUpdateManager not initialized")
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: error("Missing path")
                    val apk = resolveApkAlias(mgr, rel)
                    mgr.launchInstaller(apk).getOrThrow()
                }
                "apk_rollback" -> {
                    val mgr = selfUpdate ?: error("SelfUpdateManager not initialized")
                    mgr.rollbackToBackup().getOrThrow()
                }
                "file_delete" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: error("Missing path")
                    val file = WorkspacePathGuard.resolveSafe(workspaceRoot, rel)
                    if (!file.exists()) "Not found: $rel"
                    else if (file.deleteRecursively()) "Deleted $rel" else "Failed to delete $rel"
                }
                "intent" -> {
                    val action = args["action"]?.jsonPrimitive?.contentOrNull ?: Intent.ACTION_VIEW
                    val uriStr = args["uri"]?.jsonPrimitive?.contentOrNull
                    val pkg = args["packageName"]?.jsonPrimitive?.contentOrNull
                    val intent = Intent(action).apply {
                        if (!uriStr.isNullOrBlank()) {
                            val parsed = Uri.parse(uriStr)
                            require(parsed.scheme?.lowercase() !in setOf("file", "content", "javascript")) {
                                "Disallowed URI scheme: ${parsed.scheme}"
                            }
                            data = parsed
                        }
                        if (!pkg.isNullOrBlank()) setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    "Dispatched intent $action ${uriStr.orEmpty()}"
                }
                "shell" -> {
                    val command = args["command"]?.jsonPrimitive?.contentOrNull ?: error("Missing command")
                    val fallbackNote = if (!isSandboxInstance && effectiveTier != tier) {
                        " (fallback from requested Tier ${tier.level}: unavailable)"
                    } else ""
                    val res = when (effectiveTier) {
                        ControlTier.TIER_3_ROOT -> ElevatedShellRunner.runRootIfPermitted(command, rootEnabledByUser)
                        ControlTier.TIER_2_SHIZUKU_SHELL -> ElevatedShellRunner.shizukuUnavailableResult(command)
                        ControlTier.TIER_1_ACCESSIBILITY -> WorkspaceShellExecutor.execute(workspaceRoot, workspaceRoot, command).let {
                            ShellExecutionResult(
                                it.exitCode,
                                it.output,
                                if (isSandboxInstance) "Self-Test Sandbox" else "Sandbox$fallbackNote"
                            )
                        }
                    }
                    "[${res.executedTierLabel} exit=${res.exitCode}]\n${res.output.take(16_000)}"
                }
                else -> error("Unknown tool: $toolName")
            }
            "$tag\n$body"
        }
    }

    private fun resolveApkAlias(mgr: SelfUpdateManager, rel: String): File = when {
        rel.equals("backup", ignoreCase = true) -> mgr.backupFile()
        rel.equals("dev", ignoreCase = true) -> File(workspaceRoot, DEV_APK_REL_PATH)
        else -> WorkspacePathGuard.resolveSafe(workspaceRoot, rel)
    }

    /**
     * Reads the latest saved Accessibility screenshot for [displayId] as a bounded
     * JPEG Base64 attachment safe for multimodal LLM requests.
     */
    fun getLatestScreenshotAttachment(displayId: Int): LlmImageAttachment? = runCatching {
        val shot = File(context.cacheDir, "screenshots/display_${displayId}_latest.jpg")
        if (!shot.exists() || !shot.isFile) return null
        val ageMs = System.currentTimeMillis() - shot.lastModified()
        if (ageMs > SCREENSHOT_MAX_AGE_MS) return null
        val rawBytes = readBoundedJpegBytes(shot, MAX_RAW_JPEG_BYTES) ?: return null
        val b64 = Base64.encodeToString(rawBytes, Base64.NO_WRAP)
        if (b64.length > LlmImageAttachment.MAX_BASE64_CHARS) return null
        LlmImageAttachment(
            mimeType = "image/jpeg",
            base64Data = b64,
            label = "display_$displayId"
        )
    }.getOrNull()

    private fun readBoundedJpegBytes(file: File, maxBytes: Int): ByteArray? {
        val direct = file.readBytes()
        if (direct.size <= maxBytes && direct.isNotEmpty()) return direct
        val decoded = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        var working = decoded
        try {
            val maxSide = maxOf(working.width, working.height)
            if (maxSide > 1280) {
                val scale = 1280f / maxSide.toFloat()
                working = Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            }
            for (quality in listOf(80, 65, 50, 35)) {
                val out = ByteArrayOutputStream()
                working.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val bytes = out.toByteArray()
                if (bytes.size <= maxBytes) return bytes
            }
            return null
        } finally {
            if (working !== decoded) working.recycle()
            decoded.recycle()
        }
    }

    companion object {
        const val DEV_APK_REL_PATH = "apks/dexai-dev-latest.apk"
        private const val SCREENSHOT_MAX_AGE_MS = 30_000L
        private const val MAX_RAW_JPEG_BYTES = 1_450_000

        private val SANDBOX_BLOCKED_TOOLS = setOf(
            "list_apps", "launch_app", "intent", "clipboard_write", "clipboard_read",
            "click_node", "scroll", "tap", "swipe", "type_text", "press_key", "screenshot",
            "list_notifications", "open_sandbox_window",
            "install_companion_app", "termux_exec",
            "git", "build_exec", "download_apk", "sync_to_build_server", "write_build_server_script",
            "web_search", "fetch_url",
            "apk_backup", "apk_install", "apk_rollback"
        )
    }
}

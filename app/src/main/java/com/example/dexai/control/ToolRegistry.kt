package com.example.dexai.control

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.example.dexai.core.protocol.McpClient
import com.example.dexai.core.protocol.McpServerConfig
import com.example.dexai.core.protocol.ToolDefinition
import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.WorkspacePathGuard
import com.example.dexai.display.DisplayTargetManager
import com.example.dexai.terminal.WorkspaceShellExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

data class McpToolBinding(
    val definition: ToolDefinition,
    val server: McpServerConfig,
    val remoteName: String,
    val authToken: String?
)

/**
 * Unified tool layer bridging Android UI control (displayId-aware), clipboard,
 * notifications, intents, persistent workspace files, sandbox/elevated shell,
 * and dynamically registered MCP tools.
 */
class ToolRegistry(
    private val context: Context,
    private val displayManager: DisplayTargetManager,
    private val workspaceRoot: File,
    private val mcpClient: McpClient = McpClient()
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

    fun allToolDefinitions(): List<ToolDefinition> = builtInTools() + mcpBindings.values.map { it.definition }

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

    private fun builtInTools(): List<ToolDefinition> = listOf(
        ToolDefinition("list_displays", "Enumerate all phone, Samsung DeX, and external displays with displayId and resolution.", objSchema()),
        ToolDefinition("read_screen", "Read the Accessibility UI node tree on the targeted displayId.", objSchema("displayId" to "Optional target displayId integer")),
        ToolDefinition("screenshot", "Capture a screenshot metadata/frame on the targeted displayId (requires AccessibilityService API 30+).", objSchema("displayId" to "Optional target displayId integer")),
        ToolDefinition("tap", "Tap screen coordinates (x, y) on target displayId.", objSchema("x" to "X pixel coordinate", "y" to "Y pixel coordinate", "displayId" to "Optional displayId")),
        ToolDefinition("swipe", "Swipe from (x1, y1) to (x2, y2) on target displayId.", objSchema("x1" to "Start X", "y1" to "Start Y", "x2" to "End X", "y2" to "End Y", "durationMs" to "Duration in ms", "displayId" to "Optional displayId")),
        ToolDefinition("type_text", "Type text into the currently focused editable field on displayId.", objSchema("text" to "Text to insert", "displayId" to "Optional displayId")),
        ToolDefinition("press_key", "Perform global navigation key: back, home, recents, notifications, quick_settings, power_dialog.", objSchema("action" to "Global action name")),
        ToolDefinition("launch_app", "Launch an installed Android app by package name.", objSchema("packageName" to "Android package name")),
        ToolDefinition("clipboard_read", "Read current text from Android clipboard.", objSchema()),
        ToolDefinition("clipboard_write", "Write text to Android clipboard.", objSchema("text" to "Text to copy")),
        ToolDefinition("list_notifications", "Read active notifications (requires Notification Listener permission).", objSchema("limit" to "Max items")),
        ToolDefinition("file_list", "List files inside the persistent DexAI workspace.", objSchema("path" to "Relative directory path")),
        ToolDefinition("file_read", "Read a file inside the persistent DexAI workspace.", objSchema("path" to "Relative file path")),
        ToolDefinition("file_write", "Write/create a file inside the persistent DexAI workspace.", objSchema("path" to "Relative file path", "content" to "Text content")),
        ToolDefinition("file_delete", "Delete a file inside the persistent DexAI workspace.", objSchema("path" to "Relative file path")),
        ToolDefinition("intent", "Fire an Android VIEW or launcher intent (requires confirmation for sensitive schemes).", objSchema("action" to "Intent action", "uri" to "Target URI", "packageName" to "Optional package")),
        ToolDefinition("shell", "Execute a shell command in the sandboxed workspace (or Tier 2/3 if enabled and available).", objSchema("command" to "Shell command string"))
    )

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

        runCatching {
            val body = when (toolName) {
                "list_displays" -> displayManager.displays.value.joinToString("\n") { d ->
                    "displayId=${d.displayId} | ${d.name} | ${d.widthPx}x${d.heightPx} | ${d.densityDpi}dpi | ${d.refreshRateHz}Hz | state=${d.stateLabel}"
                }
                "read_screen" -> {
                    if (service == null) "[AccessibilityService not enabled] Enable DexAI Control Service in Android Settings → Accessibility to inspect displayId=$targetId."
                    else service.readScreenTree(targetId)
                }
                "screenshot" -> {
                    if (service == null) "[AccessibilityService not enabled] Cannot capture screenshot on displayId=$targetId."
                    else service.captureScreenshotMeta(targetId).getOrElse { "Screenshot error: ${it.message}" }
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
                    else if (service.typeTextIntoFocused(targetId, text)) "Typed ${text.length} chars" else "No focused editable input found"
                }
                "press_key" -> {
                    val action = args["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (service == null) "[AccessibilityService not enabled] Global key '$action' blocked."
                    else if (service.performGlobal(action)) "Performed global action: $action" else "Unsupported action: $action"
                }
                "launch_app" -> {
                    val pkg = args["packageName"]?.jsonPrimitive?.contentOrNull ?: error("Missing packageName")
                    val launch = context.packageManager.getLaunchIntentForPackage(pkg)
                        ?: error("App not found or no launchable activity: $pkg")
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    "Launched $pkg"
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
                "file_read" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: error("Missing path")
                    val file = WorkspacePathGuard.resolveSafe(workspaceRoot, rel)
                    if (!file.exists() || !file.isFile) error("File not found: $rel")
                    file.readText().take(24_000)
                }
                "file_write" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: error("Missing path")
                    val content = args["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val file = WorkspacePathGuard.resolveSafe(workspaceRoot, rel)
                    file.parentFile?.mkdirs()
                    file.writeText(content)
                    "Wrote ${content.length} chars to ${file.relativeTo(workspaceRoot).path}"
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
                    val res = when (tier) {
                        ControlTier.TIER_3_ROOT -> ElevatedShellRunner.runRootIfPermitted(command, rootEnabledByUser)
                        ControlTier.TIER_2_SHIZUKU_SHELL -> ElevatedShellRunner.shizukuUnavailableResult(command)
                        ControlTier.TIER_1_ACCESSIBILITY -> WorkspaceShellExecutor.execute(workspaceRoot, workspaceRoot, command).let {
                            ShellExecutionResult(it.exitCode, it.output, "Sandbox")
                        }
                    }
                    "[${res.executedTierLabel} exit=${res.exitCode}]\n${res.output.take(16_000)}"
                }
                else -> error("Unknown tool: $toolName")
            }
            "$tag\n$body"
        }
    }
}

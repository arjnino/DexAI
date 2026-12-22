package com.example.dexai.core.security

import kotlinx.serialization.Serializable

@Serializable
enum class ControlTier(val level: Int) {
    TIER_1_ACCESSIBILITY(1),
    TIER_2_SHIZUKU_SHELL(2),
    TIER_3_ROOT(3)
}

@Serializable
enum class RiskCategory {
    LOW_OBSERVE,
    SHELL_EXEC,
    FILE_WRITE,
    SEND_MESSAGE,
    DELETE_DATA,
    PAYMENTS,
    INSTALL_APP,
    PERMISSION_CHANGE,
    NETWORK_INTENT
}

@Serializable
enum class PolicyAction {
    ALLOW,
    CONFIRM,
    DENY
}

@Serializable
data class TierPolicyMatrix(
    val rules: Map<String, PolicyAction> = defaultRules()
) {
    fun actionFor(tier: ControlTier, category: RiskCategory): PolicyAction {
        return rules[key(tier, category)] ?: defaultFor(tier, category)
    }

    fun withRule(tier: ControlTier, category: RiskCategory, action: PolicyAction): TierPolicyMatrix {
        return copy(rules = rules.toMutableMap().apply { put(key(tier, category), action) })
    }

    companion object {
        fun key(tier: ControlTier, category: RiskCategory): String = "${tier.name}:${category.name}"

        fun defaultFor(tier: ControlTier, category: RiskCategory): PolicyAction = when (category) {
            RiskCategory.LOW_OBSERVE -> PolicyAction.ALLOW
            RiskCategory.PAYMENTS,
            RiskCategory.DELETE_DATA,
            RiskCategory.SEND_MESSAGE,
            RiskCategory.INSTALL_APP,
            RiskCategory.PERMISSION_CHANGE -> PolicyAction.CONFIRM
            RiskCategory.FILE_WRITE -> if (tier == ControlTier.TIER_3_ROOT) PolicyAction.CONFIRM else PolicyAction.ALLOW
            RiskCategory.SHELL_EXEC -> if (tier == ControlTier.TIER_1_ACCESSIBILITY) PolicyAction.ALLOW else PolicyAction.CONFIRM
            RiskCategory.NETWORK_INTENT -> PolicyAction.CONFIRM
        }

        fun defaultRules(): Map<String, PolicyAction> = buildMap {
            ControlTier.entries.forEach { tier ->
                RiskCategory.entries.forEach { category ->
                    put(key(tier, category), defaultFor(tier, category))
                }
            }
        }

        fun unrestricted(): TierPolicyMatrix = TierPolicyMatrix(
            rules = buildMap {
                ControlTier.entries.forEach { tier ->
                    RiskCategory.entries.forEach { category ->
                        put(key(tier, category), PolicyAction.ALLOW)
                    }
                }
            }
        )
    }
}

object RiskClassifier {
    private val deleteRegex = Regex("""\b(rm\s+-|rmdir|unlink|shred|format|wipe|factory\s*reset|delete|pm\s+clear)\b""", RegexOption.IGNORE_CASE)
    private val installRegex = Regex("""\b(pm\s+install|adb\s+install|install\s+apk|package-installer)\b""", RegexOption.IGNORE_CASE)
    private val permRegex = Regex("""\b(pm\s+grant|pm\s+revoke|appops\s+set|settings\s+put|chmod\s+777|chown)\b""", RegexOption.IGNORE_CASE)
    private val paymentRegex = Regex("""\b(pay|purchase|checkout|buy\s+now|transfer\s+money|send\s+\$|billing|wallet)\b""", RegexOption.IGNORE_CASE)
    private val messageRegex = Regex("""\b(send\s+message|send\s+sms|send\s+email|mailto:|smsto:|whatsapp|telegram)\b""", RegexOption.IGNORE_CASE)

    fun classify(toolName: String, argsJson: String): RiskCategory {
        val combined = "$toolName $argsJson"
        return when (toolName.lowercase()) {
            "read_screen", "screenshot", "list_displays", "clipboard_read", "list_notifications",
            "list_apps", "file_read", "file_list", "file_search", "file_tree", "syntax_check",
            "read_diagnostics", "read_logcat", "apk_verify", "open_sandbox_window" ->
                RiskCategory.LOW_OBSERVE
            "file_delete" -> RiskCategory.DELETE_DATA
            "file_write", "file_patch", "patch_file", "sync_to_build_server", "download_apk", "write_build_server_script", "apk_backup" ->
                if (deleteRegex.containsMatchIn(argsJson)) RiskCategory.DELETE_DATA else RiskCategory.FILE_WRITE
            "web_search", "fetch_url" -> RiskCategory.NETWORK_INTENT
            "apk_install", "apk_rollback", "install_companion_app" -> RiskCategory.INSTALL_APP
            "repo_snapshot", "git" -> when {
                Regex("""\b(rollback|reset|revert|clean)\b""", RegexOption.IGNORE_CASE).containsMatchIn(argsJson) ->
                    RiskCategory.DELETE_DATA
                Regex("""\b(commit|init|checkout|branch\s+-|add)\b""", RegexOption.IGNORE_CASE).containsMatchIn(argsJson) ->
                    RiskCategory.FILE_WRITE
                else -> RiskCategory.LOW_OBSERVE
            }
            "shell", "build_exec", "termux_exec" -> when {
                deleteRegex.containsMatchIn(argsJson) -> RiskCategory.DELETE_DATA
                installRegex.containsMatchIn(argsJson) -> RiskCategory.INSTALL_APP
                permRegex.containsMatchIn(argsJson) -> RiskCategory.PERMISSION_CHANGE
                else -> RiskCategory.SHELL_EXEC
            }
            "intent" -> when {
                paymentRegex.containsMatchIn(combined) -> RiskCategory.PAYMENTS
                messageRegex.containsMatchIn(combined) -> RiskCategory.SEND_MESSAGE
                installRegex.containsMatchIn(combined) -> RiskCategory.INSTALL_APP
                else -> RiskCategory.NETWORK_INTENT
            }
            "tap", "swipe", "click_node", "scroll", "type_text", "press_key", "launch_app", "clipboard_write" -> when {
                paymentRegex.containsMatchIn(combined) -> RiskCategory.PAYMENTS
                deleteRegex.containsMatchIn(combined) -> RiskCategory.DELETE_DATA
                messageRegex.containsMatchIn(combined) -> RiskCategory.SEND_MESSAGE
                installRegex.containsMatchIn(combined) -> RiskCategory.INSTALL_APP
                permRegex.containsMatchIn(combined) -> RiskCategory.PERMISSION_CHANGE
                else -> RiskCategory.LOW_OBSERVE
            }
            else -> RiskCategory.SHELL_EXEC
        }
    }
}

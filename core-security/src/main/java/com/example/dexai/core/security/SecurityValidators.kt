package com.example.dexai.core.security

import java.io.File
import java.net.URI

/**
 * Confines file operations strictly inside the app's persistent workspace directory.
 */
object WorkspacePathGuard {
    fun resolveSafe(workspaceRoot: File, relativeOrAbsolutePath: String): File {
        val canonicalRoot = workspaceRoot.canonicalFile
        val candidate = if (relativeOrAbsolutePath.startsWith("/")) {
            File(relativeOrAbsolutePath)
        } else {
            File(canonicalRoot, relativeOrAbsolutePath)
        }
        val canonicalTarget = candidate.canonicalFile
        val rootPrefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separator
        require(canonicalTarget.path == canonicalRoot.path || canonicalTarget.path.startsWith(rootPrefix)) {
            "Path escapes workspace boundary: $relativeOrAbsolutePath"
        }
        return canonicalTarget
    }
}

sealed interface UrlValidationResult {
    data class Valid(val normalizedUrl: String, val isCleartextNonLoopback: Boolean) : UrlValidationResult
    data class Invalid(val reason: String) : UrlValidationResult
}

/**
 * Validates user-configured provider and MCP endpoint URLs.
 * Allows http/https only; explicitly warns when using non-loopback cleartext HTTP.
 */
object UrlPolicyValidator {
    private val loopbackHosts = setOf("localhost", "127.0.0.1", "::1", "10.0.2.2")

    fun validateEndpoint(rawUrl: String): UrlValidationResult {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return UrlValidationResult.Invalid("URL cannot be empty")
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return UrlValidationResult.Invalid("Malformed URL")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return UrlValidationResult.Invalid("Only http:// and https:// endpoints are allowed")
        }
        val host = uri.host?.lowercase()
            ?: return UrlValidationResult.Invalid("URL must include a valid host")
        val isCleartextNonLoopback = scheme == "http" && host !in loopbackHosts
        return UrlValidationResult.Valid(trimmed, isCleartextNonLoopback)
    }
}

/**
 * Masks API keys, bearer tokens, and common credential patterns before writing to audit logs or UI.
 */
object SecretRedactor {
    private val patterns = listOf(
        Regex("""(Bearer\s+)[A-Za-z0-9\-._~+/]+=*""", RegexOption.IGNORE_CASE) to "$1[REDACTED]",
        Regex("""\bnvapi-[A-Za-z0-9\-_]{16,}\b""") to "nvapi-[REDACTED]",
        Regex("""\bsk-[A-Za-z0-9\-_]{12,}\b""") to "sk-[REDACTED]",
        Regex("""\bAIza[A-Za-z0-9\-_]{20,}\b""") to "AIza[REDACTED]",
        Regex("""\bgocsp[A-Za-z0-9\-_]{12,}\b""") to "[REDACTED]",
        Regex("""(["']?(?:api[_-]?key|x-api-key|access[_-]?token|refresh[_-]?token|authorization|client[_-]?secret)["']?\s*[:=]\s*["']?)[^"',\s}]+""", RegexOption.IGNORE_CASE) to "$1[REDACTED]"
    )

    fun redact(input: String): String {
        var result = input
        for ((regex, replacement) in patterns) {
            result = regex.replace(result, replacement)
        }
        return result
    }
}

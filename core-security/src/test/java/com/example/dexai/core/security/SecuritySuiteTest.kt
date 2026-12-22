package com.example.dexai.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SecuritySuiteTest {

    @Test
    fun `url policy validator handles https, loopback http, cleartext warning, and invalid schemes`() {
        val https = UrlPolicyValidator.validateEndpoint("https://integrate.api.nvidia.com/v1/")
        assertTrue(https is UrlValidationResult.Valid)
        https as UrlValidationResult.Valid
        assertEquals("https://integrate.api.nvidia.com/v1", https.normalizedUrl)
        assertFalse(https.isCleartextNonLoopback)

        val local = UrlPolicyValidator.validateEndpoint("http://127.0.0.1:11434/v1")
        assertTrue(local is UrlValidationResult.Valid)
        assertFalse((local as UrlValidationResult.Valid).isCleartextNonLoopback)

        val remoteHttp = UrlPolicyValidator.validateEndpoint("http://example.com/v1")
        assertTrue(remoteHttp is UrlValidationResult.Valid)
        assertTrue((remoteHttp as UrlValidationResult.Valid).isCleartextNonLoopback)

        assertTrue(UrlPolicyValidator.validateEndpoint("") is UrlValidationResult.Invalid)
        assertTrue(UrlPolicyValidator.validateEndpoint("file:///etc/passwd") is UrlValidationResult.Invalid)
        assertTrue(UrlPolicyValidator.validateEndpoint("javascript:alert(1)") is UrlValidationResult.Invalid)
        assertTrue(UrlPolicyValidator.validateEndpoint("not a url") is UrlValidationResult.Invalid)
    }

    @Test
    fun `workspace path guard allows inside files and blocks traversal escape`() {
        val root = Files.createTempDirectory("dexai_ws_test").toFile()
        try {
            val inside = WorkspacePathGuard.resolveSafe(root, "notes/todo.txt")
            assertTrue(inside.path.startsWith(root.canonicalPath))

            var escapedBlocked = false
            try {
                WorkspacePathGuard.resolveSafe(root, "../../etc/passwd")
            } catch (_: IllegalArgumentException) {
                escapedBlocked = true
            }
            assertTrue("Expected directory traversal to be rejected", escapedBlocked)

            var absBlocked = false
            try {
                WorkspacePathGuard.resolveSafe(root, "/etc/hosts")
            } catch (_: IllegalArgumentException) {
                absBlocked = true
            }
            assertTrue("Expected absolute escape path to be rejected", absBlocked)

            assertEquals(root.canonicalFile, WorkspacePathGuard.resolveSafe(root, "."))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `secret redactor masks nvidia, openai, gemini, bearer, and json api keys`() {
        val fakeNv = "nvapi-" + "ABCDEFGHIJ1234567890"
        val fakeSk = "sk-" + "abcdefghijkl12345678"
        val fakeGem = "AIza" + "SyFakeTestKey123456789012"
        val input = "Authorization: Bearer my.secret.token | $fakeNv | $fakeSk | $fakeGem | {\"api_key\":\"supersecret\"}"
        val redacted = SecretRedactor.redact(input)
        assertFalse(redacted.contains("my.secret.token"))
        assertFalse(redacted.contains(fakeNv))
        assertFalse(redacted.contains(fakeSk))
        assertFalse(redacted.contains(fakeGem))
        assertFalse(redacted.contains("supersecret"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun `risk classifier and tier policy matrix enforce safe defaults`() {
        assertEquals(RiskCategory.LOW_OBSERVE, RiskClassifier.classify("read_screen", "{}"))
        assertEquals(RiskCategory.LOW_OBSERVE, RiskClassifier.classify("file_read", """{"path":"README.md"}"""))
        assertEquals(RiskCategory.FILE_WRITE, RiskClassifier.classify("file_write", """{"path":"a.txt","content":"hi"}"""))
        assertEquals(RiskCategory.DELETE_DATA, RiskClassifier.classify("file_delete", """{"path":"a.txt"}"""))
        assertEquals(RiskCategory.DELETE_DATA, RiskClassifier.classify("shell", """{"command":"rm -rf tmp"}"""))
        assertEquals(RiskCategory.INSTALL_APP, RiskClassifier.classify("shell", """{"command":"pm install app.apk"}"""))
        assertEquals(RiskCategory.PERMISSION_CHANGE, RiskClassifier.classify("shell", """{"command":"pm grant pkg perm"}"""))
        assertEquals(RiskCategory.PAYMENTS, RiskClassifier.classify("intent", """{"uri":"https://shop/checkout"}"""))
        assertEquals(RiskCategory.SEND_MESSAGE, RiskClassifier.classify("intent", """{"uri":"smsto:12345"}"""))

        val matrix = TierPolicyMatrix()
        assertEquals(PolicyAction.ALLOW, matrix.actionFor(ControlTier.TIER_1_ACCESSIBILITY, RiskCategory.LOW_OBSERVE))
        assertEquals(PolicyAction.ALLOW, matrix.actionFor(ControlTier.TIER_1_ACCESSIBILITY, RiskCategory.SHELL_EXEC))
        assertEquals(PolicyAction.CONFIRM, matrix.actionFor(ControlTier.TIER_2_SHIZUKU_SHELL, RiskCategory.SHELL_EXEC))
        assertEquals(PolicyAction.CONFIRM, matrix.actionFor(ControlTier.TIER_3_ROOT, RiskCategory.FILE_WRITE))
        assertEquals(PolicyAction.CONFIRM, matrix.actionFor(ControlTier.TIER_1_ACCESSIBILITY, RiskCategory.DELETE_DATA))

        val updated = matrix.withRule(ControlTier.TIER_1_ACCESSIBILITY, RiskCategory.DELETE_DATA, PolicyAction.DENY)
        assertEquals(PolicyAction.DENY, updated.actionFor(ControlTier.TIER_1_ACCESSIBILITY, RiskCategory.DELETE_DATA))

        val open = TierPolicyMatrix.unrestricted()
        ControlTier.entries.forEach { tier ->
            RiskCategory.entries.forEach { cat ->
                assertEquals(PolicyAction.ALLOW, open.actionFor(tier, cat))
            }
        }
    }
}

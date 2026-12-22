package com.example.dexai

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.PolicyAction
import com.example.dexai.core.security.RiskCategory
import com.example.dexai.core.security.RiskClassifier
import com.example.dexai.core.security.TierPolicyMatrix
import com.example.dexai.diagnostics.DiagnosticEvent
import com.example.dexai.selfdev.AutoAuditSummary
import com.example.dexai.selfdev.BuildBridgeState
import com.example.dexai.selfdev.CodeRepoTools
import com.example.dexai.selfdev.EvolutionManager
import com.example.dexai.selfdev.EvolutionProposal
import com.example.dexai.selfdev.ProposalStatus
import com.example.dexai.selfdev.WebResearchTools
import com.example.dexai.ui.screens.EvolutionScreen
import com.example.ui.theme.DexAITheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SelfEvolutionRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `web research allows any public https site while blocking http, localhost, and private SSRF IPs`() = runBlocking {
        val publicDns: (String) -> List<InetAddress> = { listOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte()))) }
        val research = WebResearchTools(dnsResolver = publicDns)

        assertTrue(research.validateUrl("https://developer.android.com/jetpack/compose").isSuccess)
        assertTrue(research.validateUrl("https://kotlinlang.org/docs/home.html").isSuccess)
        assertTrue(research.validateUrl("https://termux.dev/en/").isSuccess)
        assertTrue(research.validateUrl("https://f-droid.org/packages/").isSuccess)

        val httpRes = research.validateUrl("http://developer.android.com/guide")
        assertTrue(httpRes.isFailure)
        assertTrue(httpRes.exceptionOrNull()?.message.orEmpty().contains("https://", ignoreCase = true))

        val strictResearch = WebResearchTools(restrictToAllowlist = true, dnsResolver = publicDns)
        val badDomain = strictResearch.validateUrl("https://evil.example/payload")
        assertTrue(badDomain.isFailure)
        assertTrue(badDomain.exceptionOrNull()?.message.orEmpty().contains("allowlist", ignoreCase = true))

        val localhost = research.validateUrl("https://localhost/admin")
        assertTrue(localhost.isFailure)

        val ssrfLoopback = WebResearchTools(dnsResolver = { listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) })
        assertTrue(ssrfLoopback.validateUrl("https://developer.android.com/").isFailure)

        val ssrfPrivate = WebResearchTools(dnsResolver = { listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5))) })
        assertTrue(ssrfPrivate.validateUrl("https://github.com/").isFailure)

        val ssrfLan = WebResearchTools(dnsResolver = { listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 10))) })
        assertTrue(ssrfLan.validateUrl("https://kotlinlang.org/").isFailure)
    }

    @Test
    fun `web research strips html scripts and parses duckduckgo results cleanly`() {
        val research = WebResearchTools()
        val html = """
            <html><head><style>.a{color:red}</style><script>alert(1)</script></head>
            <body>
              <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fdeveloper.android.com%2Fcompose">Compose &amp; DeX</a>
              <div class="result__snippet">Adaptive <b>layouts</b> for large screens</div>
            </body></html>
        """.trimIndent()
        val results = research.parseDuckDuckGoHtml(html, 5)
        assertEquals(1, results.size)
        assertEquals("Compose & DeX", results[0].title)
        assertEquals("https://developer.android.com/compose", results[0].url)
        assertEquals("Adaptive layouts for large screens", results[0].snippet)
        assertFalse(research.stripHtml(html).contains("alert(1)"))
        assertFalse(research.stripHtml(html).contains("color:red"))
    }

    @Test
    fun `evolution manager runs real audit from events, persists queue, and deduplicates`() {
        val tmp = Files.createTempDirectory("evo_test").toFile()
        try {
            val mgr = EvolutionManager(tmp)
            val events = listOf(
                DiagnosticEvent(kind = "CRASH", error = "NullPointerException at AgentScreen"),
                DiagnosticEvent(kind = "LLM", model = "nemotron", finishReason = "length", latencyMs = 25_000L),
                DiagnosticEvent(kind = "LLM", model = "nemotron", finishReason = "stop", latencyMs = 22_000L)
            )
            val summary = mgr.runAutoAudit(events, BuildBridgeState(isConnected = false), hasBackup = false)
            assertEquals(3, summary.totalEvents)
            assertEquals(1, summary.crashCount)
            assertEquals(1, summary.truncatedCount)
            assertEquals(2, summary.slowLlmCount)
            assertTrue(summary.createdProposals >= 4)

            val countBefore = mgr.proposals.value.size
            val second = mgr.runAutoAudit(events, BuildBridgeState(isConnected = false), hasBackup = false)
            assertEquals(0, second.createdProposals)
            assertEquals(countBefore, mgr.proposals.value.size)

            // Reload from disk proposals.json
            val reloaded = EvolutionManager(tmp)
            assertEquals(countBefore, reloaded.proposals.value.size)
            val firstId = reloaded.proposals.value.first().id
            reloaded.updateStatus(firstId, ProposalStatus.BUILT_DEV, "Ready: dexai-dev-latest.apk")
            assertEquals(ProposalStatus.BUILT_DEV, EvolutionManager(tmp).proposals.value.first { it.id == firstId }.status)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `risk policy classifies web research as NETWORK_INTENT confirm and download_apk as FILE_WRITE`() {
        val matrix = TierPolicyMatrix()
        assertEquals(RiskCategory.NETWORK_INTENT, RiskClassifier.classify("web_search", "{}"))
        assertEquals(RiskCategory.NETWORK_INTENT, RiskClassifier.classify("fetch_url", "{}"))
        assertEquals(RiskCategory.FILE_WRITE, RiskClassifier.classify("download_apk", "{}"))
        assertEquals(PolicyAction.CONFIRM, matrix.actionFor(ControlTier.TIER_1_ACCESSIBILITY, RiskCategory.NETWORK_INTENT))
    }

    @Test
    fun `syntax check catches invalid kotlin and json files cleanly`() {
        val ws = Files.createTempDirectory("syntax_ws").toFile()
        try {
            File(ws, "broken.kt").writeText("fun broken() { val x = listOf(1, 2\n")
            val badKt = CodeRepoTools.syntaxCheck(ws, "broken.kt")
            assertTrue("Expected Kotlin delimiter error: $badKt", badKt.contains("ISSUE", ignoreCase = true) || badKt.contains("unclosed", ignoreCase = true) || badKt.contains("mismatch", ignoreCase = true))

            File(ws, "ok.kt").writeText("fun ok(): Int { return listOf(1, 2).sum() }\n")
            val okKt = CodeRepoTools.syntaxCheck(ws, "ok.kt")
            assertTrue("Expected OK: $okKt", okKt.contains("OK", ignoreCase = true))

            File(ws, "bad.json").writeText("{\"a\": [1, 2}")
            val badJson = CodeRepoTools.syntaxCheck(ws, "bad.json")
            assertTrue("Expected JSON error: $badJson", badJson.contains("ERROR", ignoreCase = true) || badJson.contains("ISSUE", ignoreCase = true) || badJson.contains("Expected", ignoreCase = true))
        } finally {
            ws.deleteRecursively()
        }
    }

    @Test
    fun `evolution screen renders audit, research, and triggers approve callback`() {
        val prop = EvolutionProposal(
            id = "p12345",
            title = "Fix sample crash",
            rationale = "Observed in events.jsonl",
            suggestedPrompt = "Patch crash",
            severity = "HIGH"
        )
        var audited = false
        var approvedId = ""
        composeRule.setContent {
            DexAITheme(darkTheme = true) {
                EvolutionScreen(
                    auditSummary = AutoAuditSummary(totalEvents = 3, crashCount = 1),
                    proposals = listOf(prop),
                    bridgeState = BuildBridgeState(isConnected = true),
                    researchResults = emptyList(),
                    isResearching = false,
                    onRunAutoAudit = { audited = true },
                    onSearchWeb = {},
                    onAddProposalFromResult = {},
                    onApproveAndBuildDev = { approvedId = it.id },
                    onBuildDevOnly = {},
                    onInstallDevApk = {},
                    onRejectProposal = {}
                )
            }
        }
        composeRule.onNodeWithTag("evo_run_audit_btn").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("evo_research_input").assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("evo_install_dev_btn"))
        composeRule.onNodeWithTag("evo_install_dev_btn").assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("evo_approve_p12345"))
        composeRule.onNodeWithTag("evo_approve_p12345").performClick()
        assertTrue(audited)
        assertEquals("p12345", approvedId)
    }

    @Test
    fun `force vision chip toggles override per provider and persists in settings store`() = runBlocking {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = com.example.dexai.data.SettingsStore(ctx)
        store.setProviderForceVision("prov_custom_1", true)
        assertTrue(com.example.dexai.data.SettingsStore(ctx).preferences.first().forceVisionProviderIds.contains("prov_custom_1"))

        store.setProviderForceVision("prov_custom_1", false)
        assertFalse(store.preferences.first().forceVisionProviderIds.contains("prov_custom_1"))
    }
}

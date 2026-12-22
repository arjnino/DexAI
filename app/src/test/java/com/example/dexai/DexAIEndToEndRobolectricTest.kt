package com.example.dexai

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.dexai.agent.AgentEngine
import com.example.dexai.control.ToolRegistry
import com.example.dexai.core.protocol.AuthMode
import com.example.dexai.core.protocol.ConnectionTestResult
import com.example.dexai.core.protocol.LlmMessage
import com.example.dexai.core.protocol.LlmProviderClient
import com.example.dexai.core.protocol.LlmRequest
import com.example.dexai.core.protocol.LlmRole
import com.example.dexai.core.protocol.LlmStreamEvent
import com.example.dexai.core.protocol.ModelInfo
import com.example.dexai.core.protocol.ProviderKind
import com.example.dexai.core.protocol.ProviderProfile
import com.example.dexai.core.protocol.TokenUsage
import com.example.dexai.core.protocol.ToolCallRequest
import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.KeystoreVault
import com.example.dexai.core.security.OAuthPkce
import com.example.dexai.core.security.PolicyAction
import com.example.dexai.core.security.RiskCategory
import com.example.dexai.core.security.SecretStore
import com.example.dexai.core.security.TierPolicyMatrix
import com.example.dexai.data.DexAIDatabase
import com.example.dexai.data.DexAIRepository
import com.example.dexai.control.PrivilegedTierDetector
import com.example.dexai.control.TierStatusSnapshot
import com.example.dexai.diagnostics.DiagnosticsLogger
import com.example.dexai.display.DisplayTargetManager
import com.example.dexai.core.security.RiskClassifier
import com.example.dexai.selfdev.BuildBridgeClient
import com.example.dexai.selfdev.CodeRepoTools
import com.example.dexai.terminal.TerminalSessionManager
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

private class InMemorySecretStore : SecretStore {
    private val map = linkedMapOf<String, String>()
    override fun putSecret(slotKey: String, plaintext: String) {
        if (plaintext.isBlank()) map.remove(slotKey) else map[slotKey] = plaintext
    }
    override fun getSecret(slotKey: String): String? = map[slotKey]
    override fun hasSecret(slotKey: String): Boolean = map.containsKey(slotKey)
    override fun removeSecret(slotKey: String) { map.remove(slotKey) }
    override fun clearAll() { map.clear() }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DexAIEndToEndRobolectricTest {

    private lateinit var context: Context
    private lateinit var db: DexAIDatabase
    private lateinit var vault: InMemorySecretStore
    private lateinit var repo: DexAIRepository
    private lateinit var displayManager: DisplayTargetManager
    private lateinit var workspace: File
    private lateinit var toolRegistry: ToolRegistry

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, DexAIDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vault = InMemorySecretStore()
        repo = DexAIRepository(db, vault)
        displayManager = DisplayTargetManager(context)
        workspace = Files.createTempDirectory("dexai_e2e_ws").toFile()
        toolRegistry = ToolRegistry(context, displayManager, workspace)
    }

    @After
    fun tearDown() {
        displayManager.release()
        db.close()
        workspace.deleteRecursively()
    }

    private suspend fun waitUntilIdle(engine: AgentEngine, timeoutMs: Long = 5000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (engine.state.value.isRunning && System.currentTimeMillis() < deadline) {
            delay(20L)
        }
        // Small settle for final Room writes
        delay(60L)
    }

    @Test
    fun `repository seeds default nvidia nim without keys and manages multi-key lifecycle`() = runBlocking {
        repo.ensureDefaultNvidiaProvider()
        val seeded = repo.getProvidersOnce()
        assertEquals(1, seeded.size)
        val nim = seeded.first()
        assertEquals(ProviderKind.NVIDIA_NIM, nim.kind)
        assertEquals("nvidia/nemotron-3-ultra-550b-a55b", nim.defaultModel)
        assertEquals(0, repo.getProviderKeyCount(nim))
        assertFalse(repo.hasProviderCredential(nim))

        // Append + dedupe multiple keys
        repo.saveProvider(nim, apiKeys = listOf("k1", "k2", "k1", "  "), replaceKeys = false)
        assertEquals(listOf("k1", "k2"), repo.getProviderKeys(nim))
        assertEquals(2, repo.getProviderKeyCount(nim))
        assertTrue(repo.hasProviderCredential(nim))

        // Keep & add more keys
        repo.saveProvider(nim, apiKeys = listOf("k2", "k3"), replaceKeys = false)
        assertEquals(listOf("k1", "k2", "k3"), repo.getProviderKeys(nim))

        // Replace all keys
        repo.saveProvider(nim, apiKeys = listOf("fresh_only"), replaceKeys = true)
        assertEquals(listOf("fresh_only"), repo.getProviderKeys(nim))

        // Legacy single-key slot fallback
        vault.removeSecret(KeystoreVault.providerApiKeysSlot(nim.id))
        vault.putSecret(KeystoreVault.providerApiKeySlot(nim.id), "legacy_key")
        assertEquals(listOf("legacy_key"), repo.getProviderKeys(nim))

        // Delete removes provider and all credential slots
        repo.deleteProvider(nim.id)
        assertTrue(repo.getProvidersOnce().isEmpty())
        assertFalse(vault.hasSecret(KeystoreVault.providerApiKeysSlot(nim.id)))
        assertFalse(vault.hasSecret(KeystoreVault.providerApiKeySlot(nim.id)))
    }

    @Test
    fun `repository auto-seeds preloaded keys from BuildConfig and ignores placeholders`() = runBlocking {
        // First call with blanks/placeholders seeds metadata only
        val seededEmpty = repo.ensureDefaultNvidiaProvider(listOf("", "YOUR_KEY_HERE", "KEY_DEFAULT_VALUE"))
        assertFalse(seededEmpty)
        val nim = repo.getProvidersOnce().single()
        assertEquals(0, repo.getProviderKeyCount(nim))

        // Subsequent launch once AI Studio Secrets are set automatically backfills all keys
        val backfilled = repo.ensureDefaultNvidiaProvider(listOf("secret_1", "secret_2", "secret_3"))
        assertTrue(backfilled)
        assertEquals(listOf("secret_1", "secret_2", "secret_3"), repo.getProviderKeys(nim))
        assertEquals(3, repo.getProviderKeyCount(nim))
        assertTrue(repo.hasProviderCredential(nim))
    }

    @Test
    fun `agent posts clear guidance when default provider has no api key saved`() = runBlocking {
        repo.ensureDefaultNvidiaProvider()
        val session = repo.createSession("NoKey", ControlTier.TIER_1_ACCESSIBILITY, 0)
        val engine = AgentEngine(context, repo, displayManager, toolRegistry)

        engine.runTask(
            sessionId = session.id,
            userPrompt = "hello",
            tier = ControlTier.TIER_1_ACCESSIBILITY,
            displayId = 0,
            preferredProviderId = null,
            modelOverride = null,
            policyMatrix = TierPolicyMatrix(),
            rootEnabledByUser = false
        )
        waitUntilIdle(engine)

        val msgs = repo.getMessages(session.id)
        assertEquals(2, msgs.size)
        assertEquals("USER", msgs[0].role)
        assertEquals("ASSISTANT", msgs[1].role)
        assertEquals("NO_PROVIDER", msgs[1].statusTag)
        assertTrue(msgs[1].content.contains("no API key", ignoreCase = true))
        assertEquals("IDLE", engine.state.value.phaseLabel)
    }

    @Test
    fun `agent rotates automatically through multiple api keys on 401 and 429 until success`() = runBlocking {
        val p = ProviderProfile("p_nim", "NVIDIA NIM", ProviderKind.NVIDIA_NIM, AuthMode.API_KEY, "https://example.invalid/v1", "nim-model")
        repo.saveProvider(p, apiKeys = listOf("key-401", "key-429", "key-ok"))
        val session = repo.createSession("Failover", ControlTier.TIER_1_ACCESSIBILITY, 0)

        val triedKeys = mutableListOf<String?>()
        val engine = AgentEngine(context, repo, displayManager, toolRegistry) { profile, cred ->
            triedKeys.add(cred)
            object : LlmProviderClient {
                override val profile: ProviderProfile = profile
                override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
                    when (cred) {
                        "key-401" -> emit(LlmStreamEvent.Error("HTTP 401 Unauthorized", 401))
                        "key-429" -> emit(LlmStreamEvent.Error("HTTP 429 Rate limited", 429))
                        "key-ok" -> {
                            emit(LlmStreamEvent.TextDelta("Hello "))
                            emit(LlmStreamEvent.TextDelta("from key 3!"))
                            emit(LlmStreamEvent.UsageUpdate(TokenUsage(25, 10, 0.0001)))
                            emit(LlmStreamEvent.Completed("stop"))
                        }
                    }
                }
                override suspend fun fetchModels() = emptyList<ModelInfo>()
                override suspend fun testConnection() = ConnectionTestResult(true, 1L, "OK")
            }
        }

        engine.runTask(session.id, "hi", ControlTier.TIER_1_ACCESSIBILITY, 0, p.id, null, TierPolicyMatrix(), false)
        waitUntilIdle(engine)

        assertEquals(listOf("key-401", "key-429", "key-ok"), triedKeys)
        val msgs = repo.getMessages(session.id)
        assertEquals("Hello from key 3!", msgs.last().content)
        assertEquals("DONE", msgs.last().statusTag)
        val updatedSession = repo.getSession(session.id)!!
        assertEquals("COMPLETED", updatedSession.status)
        assertEquals(25, updatedSession.inputTokens)
        assertEquals(10, updatedSession.outputTokens)
    }

    @Test
    fun `agent stops key rotation on HTTP 410 retired model and falls back to second provider with its own default model`() = runBlocking {
        val p1 = ProviderProfile("p1", "Primary", ProviderKind.NVIDIA_NIM, AuthMode.API_KEY, "https://a.invalid/v1", "primary-eol", fallbackPriority = 0)
        val p2 = ProviderProfile("p2", "Backup", ProviderKind.OPENAI, AuthMode.API_KEY, "https://b.invalid/v1", "gpt-4o-mini", fallbackPriority = 1)
        repo.saveProvider(p1, apiKeys = listOf("p1-k1", "p1-k2"))
        repo.saveProvider(p2, apiKeys = listOf("p2-k1"))
        val session = repo.createSession("Fallback", ControlTier.TIER_1_ACCESSIBILITY, 0)

        val calls = mutableListOf<Triple<String, String?, String>>()
        val engine = AgentEngine(context, repo, displayManager, toolRegistry) { profile, cred ->
            object : LlmProviderClient {
                override val profile: ProviderProfile = profile
                override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
                    calls.add(Triple(profile.id, cred, request.model))
                    if (profile.id == "p1") {
                        emit(LlmStreamEvent.Error("HTTP 410 deprecated", 410))
                    } else {
                        emit(LlmStreamEvent.TextDelta("Backup succeeded"))
                        emit(LlmStreamEvent.Completed("stop"))
                    }
                }
                override suspend fun fetchModels() = emptyList<ModelInfo>()
                override suspend fun testConnection() = ConnectionTestResult(true, 1L, "OK")
            }
        }

        // Request p1 with custom modelOverride; p2 must use its OWN defaultModel (gpt-4o-mini)
        engine.runTask(session.id, "hi", ControlTier.TIER_1_ACCESSIBILITY, 0, p1.id, "custom-p1-model", TierPolicyMatrix(), false)
        waitUntilIdle(engine)

        assertEquals(
            listOf(
                Triple("p1", "p1-k1", "custom-p1-model"),
                Triple("p2", "p2-k1", "gpt-4o-mini")
            ),
            calls
        )
        assertEquals("Backup succeeded", repo.getMessages(session.id).last().content)
    }

    @Test
    fun `agent executes real workspace tool calls, pairs history on turn 2, and respects risk confirmation gate`() = runBlocking {
        val p = ProviderProfile("p_tool", "MockTool", ProviderKind.OPENAI, AuthMode.API_KEY, "https://x.invalid/v1", "m")
        repo.saveProvider(p, apiKeys = listOf("ok"))
        val session = repo.createSession("Tools", ControlTier.TIER_1_ACCESSIBILITY, 0)

        var turn = 0
        var sawPairedToolOnTurn2 = false
        val engine = AgentEngine(context, repo, displayManager, toolRegistry) { profile, _ ->
            object : LlmProviderClient {
                override val profile: ProviderProfile = profile
                override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
                    turn++
                    when (turn) {
                        1 -> {
                            emit(LlmStreamEvent.ToolCallReady(ToolCallRequest("tc_write", "file_write", """{"path":"hello.txt","content":"DexAI works"}""")))
                            emit(LlmStreamEvent.Completed("tool_calls"))
                        }
                        2 -> {
                            val hasAssistantCall = request.messages.any { it.role == LlmRole.ASSISTANT && it.toolCalls.any { tc -> tc.id == "tc_write" } }
                            val hasToolResult = request.messages.any { it.role == LlmRole.TOOL && it.toolCallId == "tc_write" }
                            sawPairedToolOnTurn2 = hasAssistantCall && hasToolResult
                            emit(LlmStreamEvent.ToolCallReady(ToolCallRequest("tc_del", "file_delete", """{"path":"hello.txt"}""")))
                            emit(LlmStreamEvent.Completed("tool_calls"))
                        }
                        else -> {
                            val toolOut = request.messages.lastOrNull { it.role == LlmRole.TOOL }?.content.orEmpty()
                            emit(LlmStreamEvent.TextDelta("Final: $toolOut"))
                            emit(LlmStreamEvent.Completed("stop"))
                        }
                    }
                }
                override suspend fun fetchModels() = emptyList<ModelInfo>()
                override suspend fun testConnection() = ConnectionTestResult(true, 1L, "OK")
            }
        }

        engine.runTask(session.id, "write then delete hello.txt", ControlTier.TIER_1_ACCESSIBILITY, 0, p.id, null, TierPolicyMatrix(), false)

        // Wait for confirmation gate on file_delete
        val confirmDeadline = System.currentTimeMillis() + 5000L
        while (engine.state.value.pendingConfirmation == null && System.currentTimeMillis() < confirmDeadline) {
            delay(20L)
        }
        val pending = engine.state.value.pendingConfirmation
        assertNotNull("Expected confirmation dialog for file_delete", pending)
        assertEquals("file_delete", pending?.toolName)
        assertEquals(RiskCategory.DELETE_DATA, pending?.riskCategory)
        assertTrue("hello.txt must have been created before delete confirmation", File(workspace, "hello.txt").exists())

        // Deny deletion — file must remain on disk!
        engine.resolveConfirmation(false)
        waitUntilIdle(engine)

        assertTrue("File write -> tool result must be paired cleanly", sawPairedToolOnTurn2)
        assertTrue("Denied file_delete must keep file intact", File(workspace, "hello.txt").exists())
        assertTrue(repo.getMessages(session.id).last().content.contains("denied", ignoreCase = true))

        val logs = repo.auditLogs.first()
        assertTrue(logs.any { it.toolName == "file_write" && it.outcome == "OK" })
        assertTrue(logs.any { it.toolName == "file_delete" && it.outcome == "DENIED" })
    }

    @Test
    fun `emergency stop cancels in-flight streaming request cleanly`() = runBlocking {
        val p = ProviderProfile("p_slow", "Slow", ProviderKind.OPENAI, AuthMode.API_KEY, "https://s.invalid/v1", "m")
        repo.saveProvider(p, apiKeys = listOf("ok"))
        val session = repo.createSession("StopTest", ControlTier.TIER_1_ACCESSIBILITY, 0)

        val streamStarted = CompletableDeferred<Unit>()
        val engine = AgentEngine(context, repo, displayManager, toolRegistry) { profile, _ ->
            object : LlmProviderClient {
                override val profile: ProviderProfile = profile
                override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
                    emit(LlmStreamEvent.TextDelta("Starting..."))
                    streamStarted.complete(Unit)
                    delay(10_000L)
                    emit(LlmStreamEvent.Completed("stop"))
                }
                override suspend fun fetchModels() = emptyList<ModelInfo>()
                override suspend fun testConnection() = ConnectionTestResult(true, 1L, "OK")
            }
        }

        engine.runTask(session.id, "slow task", ControlTier.TIER_1_ACCESSIBILITY, 0, p.id, null, TierPolicyMatrix(), false)
        withTimeout(5_000L) { streamStarted.await() }
        assertTrue(engine.state.value.isRunning)

        engine.emergencyStop()
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && repo.getSession(session.id)?.status != "STOPPED") {
            delay(25L)
        }
        assertFalse(engine.state.value.isRunning)
        assertEquals("STOPPED", engine.state.value.phaseLabel)
        assertNull(engine.state.value.pendingConfirmation)
        assertEquals("STOPPED", repo.getSession(session.id)?.status)
    }

    @Test
    fun `terminal session manager runs sandbox commands, blocks escape, handles multi-tabs and tier gates`() = runBlocking {
        val term = TerminalSessionManager(workspace)
        val tab1 = term.tabs.value.single()
        assertTrue(File(workspace, "README.md").exists())

        term.runCommand(tab1.id, "echo dex_ok > note.txt", ControlTier.TIER_1_ACCESSIBILITY, false)
        term.runCommand(tab1.id, "cat note.txt", ControlTier.TIER_1_ACCESSIBILITY, false)
        assertTrue(term.tabs.value.first { it.id == tab1.id }.lines.any { it.text == "dex_ok" })

        term.runCommand(tab1.id, "cd ../..", ControlTier.TIER_1_ACCESSIBILITY, false)
        assertTrue(term.tabs.value.first { it.id == tab1.id }.lines.any { it.isError })

        val tab2 = term.createTab()
        assertEquals(2, term.tabs.value.size)
        assertEquals(tab2.id, term.activeTabId.value)

        // Elevated Tier 2 (Shizuku stub) & Tier 3 (Root disabled)
        term.toggleElevatedForActive(true)
        term.runCommand(tab2.id, "id", ControlTier.TIER_2_SHIZUKU_SHELL, false)
        assertTrue(term.tabs.value.first { it.id == tab2.id }.lines.any { it.text.contains("Shizuku", ignoreCase = true) })

        term.runCommand(tab2.id, "id", ControlTier.TIER_3_ROOT, false)
        assertTrue(term.tabs.value.first { it.id == tab2.id }.lines.any { it.text.contains("disabled", ignoreCase = true) || it.text.contains("Root", ignoreCase = true) })

        term.runCommand(tab2.id, "clear", ControlTier.TIER_1_ACCESSIBILITY, false)
        assertTrue(term.tabs.value.first { it.id == tab2.id }.lines.isEmpty())

        term.closeTab(tab2.id)
        assertEquals(1, term.tabs.value.size)
        assertEquals(tab1.id, term.activeTabId.value)
    }

    @Test
    fun `oauth pkce generates distinct verifier challenge and constant-time state check`() {
        val s1 = OAuthPkce.createSession()
        val s2 = OAuthPkce.createSession()
        assertTrue(s1.codeVerifier.length >= 43)
        assertTrue(s1.codeChallenge.isNotBlank())
        assertTrue(s1.state != s2.state)
        assertTrue(OAuthPkce.verifyState(s1.state, s1.state))
        assertFalse(OAuthPkce.verifyState(s1.state, s2.state))
        assertFalse(OAuthPkce.verifyState(s1.state, null))
    }

    @Test
    fun `agent recovers from empty turn after tool call and logs full diagnostics`() = runBlocking {
        val diagDir = Files.createTempDirectory("dexai_diag").toFile()
        val diagnostics = DiagnosticsLogger(diagDir)
        val tr = ToolRegistry(context, displayManager, workspace, diagnostics = diagnostics)
        val p = ProviderProfile("p_rec", "Recover", ProviderKind.NVIDIA_NIM, AuthMode.API_KEY, "https://r.invalid/v1", "nemotron-test")
        repo.saveProvider(p, apiKeys = listOf("ok"))
        val session = repo.createSession("RecoverTest", ControlTier.TIER_1_ACCESSIBILITY, 0)

        var turn = 0
        val engine = AgentEngine(context, repo, displayManager, tr, diagnostics = diagnostics) { profile, _ ->
            object : LlmProviderClient {
                override val profile: ProviderProfile = profile
                override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
                    turn++
                    when (turn) {
                        1 -> {
                            emit(LlmStreamEvent.HttpResponse(200))
                            emit(LlmStreamEvent.ToolCallReady(ToolCallRequest("tc_ls", "file_list", "{}")))
                            emit(LlmStreamEvent.Completed("tool_calls"))
                        }
                        2 -> {
                            // Simulate silent empty response after tool call
                            emit(LlmStreamEvent.HttpResponse(200))
                            emit(LlmStreamEvent.Completed("stop"))
                        }
                        else -> {
                            emit(LlmStreamEvent.HttpResponse(200))
                            emit(LlmStreamEvent.TextDelta("Summary of workspace files completed."))
                            emit(LlmStreamEvent.UsageUpdate(TokenUsage(40, 12, 0.0001)))
                            emit(LlmStreamEvent.Completed("stop"))
                        }
                    }
                }
                override suspend fun fetchModels() = emptyList<ModelInfo>()
                override suspend fun testConnection() = ConnectionTestResult(true, 1L, "OK")
            }
        }

        engine.runTask(session.id, "list workspace", ControlTier.TIER_1_ACCESSIBILITY, 0, p.id, null, TierPolicyMatrix(), false)
        waitUntilIdle(engine)

        assertEquals(3, turn)
        val last = repo.getMessages(session.id).last()
        assertEquals("DONE", last.statusTag)
        assertTrue(last.content.contains("Summary of workspace files"))

        val diagText = diagnostics.readFormatted(limit = 20, filter = "all")
        assertTrue(diagText.contains("nemotron-test"))
        assertTrue(diagText.contains("finish=tool_calls"))
        assertTrue(diagText.contains("file_list"))

        val readDiag = tr.execute("read_diagnostics", """{"filter":"llm","limit":"5"}""", ControlTier.TIER_1_ACCESSIBILITY, 0, false)
        assertTrue(readDiag.isSuccess)
        assertTrue(readDiag.getOrThrow().contains("http=200"))
        diagDir.deleteRecursively()
        Unit
    }

    @Test
    fun `agent marks long truncated Georgian response as TRUNCATED and blocks duplicate runTask`() = runBlocking {
        val p = ProviderProfile("p_ka", "NIM", ProviderKind.NVIDIA_NIM, AuthMode.API_KEY, "https://k.invalid/v1", "nim-ka")
        repo.saveProvider(p, apiKeys = listOf("ok"))
        val session = repo.createSession("Georgian", ControlTier.TIER_1_ACCESSIBILITY, 27)
        val georgianText = "ეს არის გრძელი ქართული ტექსტი. ".repeat(40)

        var llmCalls = 0
        val engine = AgentEngine(context, repo, displayManager, toolRegistry) { profile, _ ->
            object : LlmProviderClient {
                override val profile: ProviderProfile = profile
                override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
                    llmCalls++
                    emit(LlmStreamEvent.TextDelta(georgianText))
                    delay(80L)
                    emit(LlmStreamEvent.Completed("length"))
                }
                override suspend fun fetchModels() = emptyList<ModelInfo>()
                override suspend fun testConnection() = ConnectionTestResult(true, 1L, "OK")
            }
        }

        val first = engine.runTask(session.id, "მოყევი ვრცლად", ControlTier.TIER_1_ACCESSIBILITY, 27, p.id, null, TierPolicyMatrix(), false)
        val second = engine.runTask(session.id, "მოყევი ვრცლად", ControlTier.TIER_1_ACCESSIBILITY, 27, p.id, null, TierPolicyMatrix(), false)
        val third = engine.runTask(session.id, "მოყევი ვრცლად", ControlTier.TIER_1_ACCESSIBILITY, 27, p.id, null, TierPolicyMatrix(), false)
        waitUntilIdle(engine)

        assertTrue(first)
        assertFalse(second)
        assertFalse(third)
        assertEquals(1, llmCalls)
        assertEquals(1, repo.getMessages(session.id).count { it.role == "USER" })
        val last = repo.getMessages(session.id).last()
        assertEquals("TRUNCATED", last.statusTag)
        assertTrue(last.content.startsWith("ეს არის გრძელი ქართული ტექსტი."))
    }

    @Test
    fun `disabled root tier never claims TIER_3_ROOT in prompt and sandbox isolates system tools`() = runBlocking {
        val unavailableRootStatus = TierStatusSnapshot(
            accessibilityBound = false,
            notificationsBound = false,
            shizukuInstalled = false,
            shizukuBinderReady = false,
            rootBinaryDetected = false,
            rootEnabledByUser = false,
            detectedSuPath = null
        )
        assertEquals(
            ControlTier.TIER_1_ACCESSIBILITY,
            PrivilegedTierDetector.effectiveTier(ControlTier.TIER_3_ROOT, unavailableRootStatus)
        )
        assertEquals(
            ControlTier.TIER_1_ACCESSIBILITY,
            PrivilegedTierDetector.effectiveTier(ControlTier.TIER_2_SHIZUKU_SHELL, unavailableRootStatus)
        )

        val p = ProviderProfile("p_tier", "TierTest", ProviderKind.OPENAI, AuthMode.API_KEY, "https://t.invalid/v1", "m")
        repo.saveProvider(p, apiKeys = listOf("ok"))
        val session = repo.createSession("TierCheck", ControlTier.TIER_3_ROOT, 0)
        var capturedPrompt = ""
        var shellDesc = ""

        val engine = AgentEngine(
            context, repo, displayManager, toolRegistry,
            tierStatusProvider = { unavailableRootStatus }
        ) { profile, _ ->
            object : LlmProviderClient {
                override val profile: ProviderProfile = profile
                override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
                    capturedPrompt = request.systemPrompt
                    shellDesc = request.tools.firstOrNull { it.name == "shell" }?.description.orEmpty()
                    emit(LlmStreamEvent.TextDelta("Verified"))
                    emit(LlmStreamEvent.Completed("stop"))
                }
                override suspend fun fetchModels() = emptyList<ModelInfo>()
                override suspend fun testConnection() = ConnectionTestResult(true, 1L, "OK")
            }
        }

        engine.runTask(session.id, "?", ControlTier.TIER_3_ROOT, 0, p.id, null, TierPolicyMatrix(), false)
        waitUntilIdle(engine)

        assertTrue(capturedPrompt.contains("Unified Full Access"))
        assertTrue(capturedPrompt.contains("TIER_1_ACCESSIBILITY"))
        assertFalse(capturedPrompt.contains("active backend: TIER_3_ROOT"))
        assertTrue(capturedPrompt.contains("Not rooted"))
        assertTrue(shellDesc.contains("Root/Shizuku unavailable"))

        // ToolRegistry shell falls back cleanly to real sandbox instead of exit=126 stub
        val shellOut = toolRegistry.execute("shell", """{"command":"echo fallback_ok"}""", ControlTier.TIER_3_ROOT, 0, false).getOrThrow()
        assertTrue(shellOut.contains("fallback_ok"))
        assertFalse(shellOut.contains("exit=126"))

        // Sandbox ToolRegistry hides & blocks system-mutating tools
        val sbxTools = ToolRegistry(context, displayManager, workspace, isSandboxInstance = true)
        val sbxDefs = sbxTools.definitionsFor(ControlTier.TIER_1_ACCESSIBILITY, unavailableRootStatus, isSandbox = true)
        assertFalse(sbxDefs.any { it.name == "launch_app" || it.name == "open_sandbox_window" || it.name == "intent" })
        val blocked = sbxTools.execute("launch_app", """{"packageName":"com.android.settings"}""", ControlTier.TIER_1_ACCESSIBILITY, 0, false).getOrThrow()
        assertTrue(blocked.contains("SANDBOX_ISOLATED"))
    }

    @Test
    fun `code repo tools patch search tree syntax check and snapshot rollback work accurately`() {
        val sample = File(workspace, "app/Sample.kt").apply {
            parentFile?.mkdirs()
            writeText("fun greet(): String {\n    val msg = \"hello\"\n    return msg\n}\n")
        }
        val cfg = File(workspace, "config.json").apply {
            writeText("""{"name":"DexAI","ok":true}""")
        }
        val badXml = File(workspace, "broken.xml").apply {
            writeText("<root><child></root>")
        }

        // Exact patch succeeds; missing & duplicate fail
        val patched = CodeRepoTools.patchFile(workspace, "app/Sample.kt", "\"hello\"", "\"gamarjoba\"")
        assertTrue(patched.contains("Patched app/Sample.kt"))
        assertTrue(sample.readText().contains("gamarjoba"))
        assertTrue(runCatching { CodeRepoTools.patchFile(workspace, "app/Sample.kt", "DOES_NOT_EXIST", "x") }.isFailure)
        File(workspace, "dup.txt").writeText("abc abc")
        assertTrue(runCatching { CodeRepoTools.patchFile(workspace, "dup.txt", "abc", "z") }.isFailure)

        // Search (plain + regex) and tree
        val searchHit = CodeRepoTools.searchFiles(workspace, "gamarjoba")
        assertTrue(searchHit.contains("app/Sample.kt:2:"))
        val regexHit = CodeRepoTools.searchFiles(workspace, """fun\s+greet""", isRegex = true)
        assertTrue(regexHit.contains("Sample.kt"))
        val tree = CodeRepoTools.fileTree(workspace, ".", maxDepth = 3)
        assertTrue(tree.contains("app/") && tree.contains("Sample.kt"))

        // Syntax validation
        assertTrue(CodeRepoTools.syntaxCheck(workspace, "config.json").startsWith("OK"))
        assertTrue(CodeRepoTools.syntaxCheck(workspace, "app/Sample.kt").startsWith("OK"))
        assertTrue(CodeRepoTools.syntaxCheck(workspace, "broken.xml").contains("SYNTAX ERROR"))
        cfg.writeText("""{"broken":""")
        assertTrue(CodeRepoTools.syntaxCheck(workspace, "config.json").contains("SYNTAX ERROR"))
        sample.writeText("fun broken( {")
        assertTrue(CodeRepoTools.syntaxCheck(workspace, "app/Sample.kt").contains("SYNTAX ERROR"))
        badXml.delete()

        // Snapshot commit -> mutate + add file -> diff -> rollback
        val commitMsg = CodeRepoTools.snapshotAction(workspace, "commit", "baseline")
        assertTrue(commitMsg.contains("Snapshot committed"))
        sample.writeText("mutated")
        val extra = File(workspace, "extra.tmp").apply { writeText("temp") }
        val diff = CodeRepoTools.snapshotAction(workspace, "diff")
        assertTrue(diff.contains("~ M  app/Sample.kt"))
        assertTrue(diff.contains("+ A  extra.tmp"))

        val rollback = CodeRepoTools.snapshotAction(workspace, "rollback")
        assertTrue(rollback.contains("Rolled back workspace"))
        assertEquals("fun broken( {", sample.readText())
        assertFalse("Added file must be removed on rollback", extra.exists())
    }

    @Test
    fun `risk classifier classifies self-dev tools accurately`() {
        assertEquals(RiskCategory.LOW_OBSERVE, RiskClassifier.classify("file_search", """{"query":"foo"}"""))
        assertEquals(RiskCategory.LOW_OBSERVE, RiskClassifier.classify("file_tree", "{}"))
        assertEquals(RiskCategory.LOW_OBSERVE, RiskClassifier.classify("syntax_check", """{"path":"a.kt"}"""))
        assertEquals(RiskCategory.LOW_OBSERVE, RiskClassifier.classify("read_logcat", """{"filter":"error"}"""))
        assertEquals(RiskCategory.LOW_OBSERVE, RiskClassifier.classify("apk_verify", """{"path":"backup"}"""))
        assertEquals(RiskCategory.FILE_WRITE, RiskClassifier.classify("patch_file", """{"path":"a.kt","oldText":"1","newText":"2"}"""))
        assertEquals(RiskCategory.FILE_WRITE, RiskClassifier.classify("repo_snapshot", """{"action":"commit"}"""))
        assertEquals(RiskCategory.DELETE_DATA, RiskClassifier.classify("repo_snapshot", """{"action":"rollback"}"""))
        assertEquals(RiskCategory.INSTALL_APP, RiskClassifier.classify("apk_install", """{"path":"out.apk"}"""))
        assertEquals(RiskCategory.INSTALL_APP, RiskClassifier.classify("apk_rollback", "{}"))
        assertEquals(RiskCategory.SHELL_EXEC, RiskClassifier.classify("build_exec", """{"command":"./gradlew test"}"""))
        assertEquals(RiskCategory.DELETE_DATA, RiskClassifier.classify("build_exec", """{"command":"rm -rf build"}"""))
    }

    @Test
    fun `build bridge streams real HTTP health and exec output and handles offline errors`() = runBlocking {
        val bridge = BuildBridgeClient()
        val offlineMsg = bridge.checkHealth("http://127.0.0.1:1", null)
        assertTrue(offlineMsg.contains("Offline"))

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val token = "test-secret-token"
        server.createContext("/health") { exchange ->
            val auth = exchange.requestHeaders.getFirst("Authorization")
            if (auth != "Bearer $token") {
                val err = """{"error":"unauthorized"}""".toByteArray()
                exchange.sendResponseHeaders(401, err.size.toLong())
                exchange.responseBody.use { it.write(err) }
            } else {
                val body = """{"ok":true,"cwd":"/repo","java":"openjdk 17","gradle":"gradlew"}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        server.createContext("/exec") { exchange ->
            val auth = exchange.requestHeaders.getFirst("Authorization")
            if (auth != "Bearer $token") {
                exchange.sendResponseHeaders(401, 0)
                exchange.responseBody.close()
            } else {
                val out = "> Task :app:testDebugUnitTest\ne: Sample.kt:12: Unresolved reference\nBUILD FAILED\n__DEXAI_EXIT__:1\n".toByteArray()
                exchange.sendResponseHeaders(200, out.size.toLong())
                exchange.responseBody.use { it.write(out) }
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:$port"
            val health = bridge.checkHealth(baseUrl, token)
            assertTrue(health.contains("Connected"))
            assertTrue(health.contains("openjdk 17"))
            assertTrue(bridge.state.value.isConnected)

            val execRes = bridge.runCommand(baseUrl, token, "./gradlew test").getOrThrow()
            assertTrue(execRes.contains("exit=1"))
            assertTrue(execRes.contains("BUILD FAILED"))
            assertEquals(1, bridge.state.value.lastExitCode)
            assertTrue(bridge.state.value.lastErrorSummary.contains("BUILD FAILED"))

            val unauth = bridge.checkHealth(baseUrl, "wrong")
            assertTrue(unauth.contains("401"))
        } finally {
            server.stop(0)
        }
        Unit
    }

    @Test
    fun `sandbox blocks mutating self-dev tools while allowing local workspace inspection and snapshots`() = runBlocking {
        val status = TierStatusSnapshot(
            accessibilityBound = false,
            notificationsBound = false,
            shizukuInstalled = false,
            shizukuBinderReady = false,
            rootBinaryDetected = false,
            rootEnabledByUser = false,
            detectedSuPath = null
        )
        val sbx = ToolRegistry(context, displayManager, workspace, isSandboxInstance = true)
        val defs = sbx.definitionsFor(ControlTier.TIER_1_ACCESSIBILITY, status, isSandbox = true).map { it.name }.toSet()
        assertTrue("patch_file" in defs && "file_search" in defs && "syntax_check" in defs && "repo_snapshot" in defs && "read_logcat" in defs)
        assertFalse("apk_install" in defs || "apk_rollback" in defs || "build_exec" in defs || "git" in defs)

        listOf("apk_install", "apk_rollback", "apk_backup", "build_exec", "git", "write_build_server_script").forEach { tool ->
            val out = sbx.execute(tool, "{}", ControlTier.TIER_1_ACCESSIBILITY, 0, false).getOrThrow()
            assertTrue("Expected $tool to be isolated in sandbox", out.contains("SANDBOX_ISOLATED"))
        }
        Unit
    }
}

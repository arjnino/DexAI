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
import com.example.dexai.display.DisplayTargetManager
import com.example.dexai.terminal.TerminalSessionManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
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

        val engine = AgentEngine(context, repo, displayManager, toolRegistry) { profile, _ ->
            object : LlmProviderClient {
                override val profile: ProviderProfile = profile
                override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
                    emit(LlmStreamEvent.TextDelta("Starting..."))
                    delay(10_000L)
                    emit(LlmStreamEvent.Completed("stop"))
                }
                override suspend fun fetchModels() = emptyList<ModelInfo>()
                override suspend fun testConnection() = ConnectionTestResult(true, 1L, "OK")
            }
        }

        engine.runTask(session.id, "slow task", ControlTier.TIER_1_ACCESSIBILITY, 0, p.id, null, TierPolicyMatrix(), false)
        delay(120L)
        assertTrue(engine.state.value.isRunning)

        engine.emergencyStop()
        delay(100L)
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
}

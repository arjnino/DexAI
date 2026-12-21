# DexAI Architecture

DexAI is a local-first Android agent application (Kotlin, Jetpack Compose, Material 3, `minSdk = 30`, `targetSdk = 36`) designed for phone and **Samsung DeX / multi-display desktop mode**.

## Module Structure

```
DexAI/
├── core-security/      Hardware-backed encryption, PKCE, URL/path guards, risk policy engine
├── core-protocol/      Provider-agnostic LLM SSE clients, OAuth2 engine, MCP JSON-RPC client
└── app/                Android services, Room/DataStore, multi-display, terminal, agent loop, UI
```

### 1. `:core-security` (`com.example.dexai.core.security`)
- **`KeystoreVault`** — AES-256-GCM encryption backed by `AndroidKeyStore`. Stores encrypted API keys, OAuth access/refresh tokens, and MCP bearer tokens in `MODE_PRIVATE` preferences (`android:allowBackup="false"`).
- **`OAuthPkce`** — RFC 7636 PKCE (`S256`) generator for `code_verifier`, `code_challenge`, and constant-time CSRF `state` verification.
- **`WorkspacePathGuard`** — Canonical path boundary enforcement preventing directory traversal outside `filesDir/workspace`.
- **`UrlPolicyValidator`** — Allows only `http://` / `https://` user-configured endpoints; flags non-loopback cleartext HTTP with a warning.
- **`SecretRedactor`** — Masks `Bearer`, `sk-`, `AIza`, and credential key-value pairs before persisting audit logs or displaying error traces.
- **`RiskPolicy`** — Defines `ControlTier` (T1/T2/T3), `RiskCategory`, `PolicyAction` (`ALLOW`/`CONFIRM`/`DENY`), `TierPolicyMatrix`, and `RiskClassifier`.

### 2. `:core-protocol` (`com.example.dexai.core.protocol`)
- **`LlmProviderClient`** — Provider-agnostic interface exposing streaming chat (`Flow<LlmStreamEvent>`), model listing, and connection testing.
- **`OpenAiCompatibleClient`** — Works with OpenAI, OpenRouter, Ollama (`/v1`), LM Studio (`/v1`), and custom OpenAI-compatible base URLs with streaming tool calls.
- **`AnthropicClient`** — Anthropic Messages API (`/v1/messages`) with `x-api-key` + `anthropic-version: 2023-06-01` and streaming `tool_use`.
- **`GeminiRestClient`** — Gemini REST SSE (`streamGenerateContent?alt=sse`) using the user's API key in `x-goog-api-key` (or Bearer token for OAuth2).
- **`OAuthEngine`** — Generic OAuth2 PKCE + Device Code polling engine, plus OpenRouter's PKCE key exchange (`https://openrouter.ai/api/v1/auth/keys`).
- **`McpClient`** — MCP JSON-RPC 2.0 HTTP POST client (`initialize`, `tools/list`, `tools/call`).
- **`TokenCostEstimator`** — Local per-model cost lookup (`$0` for Ollama/LM Studio).

### 3. `:app` (`com.example.dexai.*`)
- **`data/`** — Local-only Room database (`DexAIDatabase`: `providers`, `sessions`, `messages`, `audit_logs`, `mcp_servers`) + `SettingsStore` (DataStore Preferences for language, theme, tier defaults, root opt-in, kill-switch toggle, policy matrix). No secrets are stored in Room.
- **`display/DisplayTargetManager`** — Live `DisplayManager` listener enumerating Phone vs Samsung DeX / external displays (`displayId`, resolution, DPI, Hz, rotation, state). Every agent observation includes `[displayId=X • Name • WxH @Hz]`.
- **`control/`**
  - `DexAIAccessibilityService` — DisplayId-aware UI tree (`windowsOnAllDisplays`), gestures (`GestureDescription.Builder().setDisplayId(displayId)`), `ACTION_SET_TEXT`, global actions, `takeScreenshot(displayId)` (API 30+), and triple-Volume-Down kill switch.
  - `DexAINotificationListenerService` — Optional active notification reader.
  - `PrivilegedTiers` — Tier 2 Shizuku/ADB detection + **STUB** execution placeholder (awaits runtime Shizuku SDK + paired daemon); Tier 3 optional root `su` auto-detector (default OFF).
  - `ToolRegistry` — Unified 17 built-in tools (`list_displays`, `read_screen`, `screenshot`, `tap`, `swipe`, `type_text`, `press_key`, `launch_app`, `clipboard_read/write`, `list_notifications`, `file_list/read/write/delete`, `intent`, `shell`) + dynamically registered MCP tools.
- **`terminal/TerminalManager`** — Multi-tab sandboxed `ProcessBuilder("/system/bin/sh", ...)` sharing `filesDir/workspace` with the agent, tracking `cwd`, ANSI stripping, scrollback, command history, and Tier 2/3 upgrade toggle.
- **`agent/`**
  - `AgentEngine` — `Plan → Act → Observe` loop, streaming persistence, automatic fallback chain, parallel execution of read-only tool batches, `CompletableDeferred` confirmation gate, redacted audit logging, immediate kill switch.
  - `AgentForegroundService` — Keeps long-running tasks alive with a persistent `STOP` action notification.
  - `DexAIKillTileService` — Quick Settings Tile emergency kill switch.
- **`ui/`** — Adaptive Material 3 Compose shell (`Compact` bottom bar, `Medium` rail, `Expanded/DeX` rail + docked split Terminal pane), hardware keyboard shortcuts (`Ctrl+1..4`, `Ctrl+T`, `Ctrl+Enter`, `Ctrl+Shift+X`/`Esc`), secondary-button right-click menus, Georgian (`values-ka`) & English (`values`) live locale switching.

## Security Boundaries
1. **No embedded secrets** — Zero hardcoded API keys or OAuth client secrets.
2. **Outbound-only networking** — No inbound sockets, no remote-control server, no analytics or telemetry. Network traffic targets only user-configured provider and MCP URLs.
3. **Cleartext note** — `android:usesCleartextTraffic="true"` is enabled solely for local Ollama/LM Studio (`http://127.0.0.1:...`); non-loopback HTTP triggers an explicit UI warning.
4. **Triple Kill Switch** — Always-visible top `STOP` button, `Stop DexAI` Quick Settings tile, and triple-Volume-Down shortcut (in-app fallback + global inside AccessibilityService).

## Extension Points
- **New LLM Provider** — Add a `ProviderKind`, implement `LlmProviderClient` in `:core-protocol`, and register it in `createLlmClient()`.
- **Real Shizuku Tier 2 Binder** — Add `dev.rikka.shizuku:api` & `provider`, bind `IUserService` in `PrivilegedTierDetector`, and replace `ElevatedShellRunner.shizukuUnavailableResult()`.
- **New Built-in Tool** — Add a `ToolDefinition` and handler branch in `ToolRegistry`, and map its risk rules in `RiskClassifier`.
- **MCP Transport Extensions** — Extend `McpClient` with SSE/streamable HTTP or stdio-over-shell transports.
- **Vision Frame Forwarding** — Attach base64 JPEG frames captured by `DexAIAccessibilityService.takeScreenshot(displayId)` into multimodal provider payloads inside `ProviderCodecs`.
- **Additional Locales** — Add `res/values-<lang>/strings.xml` and a selector chip in `SecurityScreen`.

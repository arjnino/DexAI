package com.example.dexai.selfdev

import com.example.dexai.core.security.SecretRedactor
import com.example.dexai.core.security.UrlPolicyValidator
import com.example.dexai.core.security.UrlValidationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class BuildBridgeState(
    val isConnected: Boolean = false,
    val isRunning: Boolean = false,
    val activeCommand: String = "",
    val healthSummary: String = "Offline — configure Termux/proot/PC build server URL",
    val lastExitCode: Int? = null,
    val lastErrorSummary: String = "",
    val outputLines: List<String> = emptyList()
)

/**
 * Real HTTP streaming bridge to a local Linux / Termux / proot / PC build server.
 * Zero fake Gradle stubs: when unreachable, clearly reports offline status.
 */
class BuildBridgeClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(300, TimeUnit.SECONDS)
        .build()
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val _state = MutableStateFlow(BuildBridgeState())
    val state: StateFlow<BuildBridgeState> = _state.asStateFlow()

    @Volatile
    private var activeCall: Call? = null

    suspend fun checkHealth(baseUrl: String, token: String?): String = withContext(Dispatchers.IO) {
        val clean = validate(baseUrl) ?: return@withContext "Invalid Build Bridge URL: $baseUrl"
        runCatching {
            val req = Request.Builder()
                .url("$clean/health")
                .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = "Offline (HTTP ${resp.code}): ${body.take(120)}"
                    _state.value = _state.value.copy(isConnected = false, healthSummary = msg)
                    return@withContext msg
                }
                val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                val cwd = obj?.get("cwd")?.jsonPrimitive?.contentOrNull ?: "?"
                val javaVer = obj?.get("java")?.jsonPrimitive?.contentOrNull ?: "unknown"
                val gradle = obj?.get("gradle")?.jsonPrimitive?.contentOrNull ?: "unknown"
                val summary = "Connected • java=$javaVer • gradle=$gradle • cwd=$cwd"
                _state.value = _state.value.copy(isConnected = true, healthSummary = summary)
                summary
            }
        }.getOrElse { err ->
            val msg = "Offline (${err.message ?: "unreachable"}) — run dexai-build-server.py in Termux/proot/PC"
            _state.value = _state.value.copy(isConnected = false, healthSummary = msg)
            msg
        }
    }

    suspend fun runCommand(
        baseUrl: String,
        token: String?,
        command: String,
        timeoutSec: Int = 240,
        buildAsDev: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        val clean = validate(baseUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Build Bridge URL not configured or invalid."))
        val trimmed = command.trim()
        require(trimmed.isNotBlank()) { "Command must not be empty" }

        val label = if (buildAsDev) "[DEV] $trimmed" else trimmed
        _state.value = _state.value.copy(
            isRunning = true,
            activeCommand = label,
            lastExitCode = null,
            lastErrorSummary = "",
            outputLines = listOf("$ $label")
        )

        val payload = buildJsonObject {
            put("command", trimmed)
            put("timeoutSec", timeoutSec.coerceIn(10, 600))
            put("build_as_dev", buildAsDev)
        }.toString().toRequestBody(jsonMedia)

        val req = Request.Builder()
            .url("$clean/exec")
            .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
            .post(payload)
            .build()

        val call = httpClient.newCall(req)
        activeCall = call

        runCatching {
            val collected = mutableListOf<String>()
            var exitCode = -1
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    error("Build bridge HTTP ${resp.code}: ${err.take(240)}")
                }
                val body = resp.body ?: error("Empty response from build bridge")
                BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).useLines { lines ->
                    for (raw in lines) {
                        val safe = SecretRedactor.redact(raw)
                        if (safe.startsWith("__DEXAI_EXIT__:")) {
                            exitCode = safe.removePrefix("__DEXAI_EXIT__:").trim().toIntOrNull() ?: exitCode
                            continue
                        }
                        if (collected.size < 400) collected.add(safe)
                        _state.value = _state.value.copy(
                            isConnected = true,
                            outputLines = (_state.value.outputLines + safe).takeLast(160)
                        )
                    }
                }
            }
            val errSummary = extractLastError(collected)
            _state.value = _state.value.copy(
                isRunning = false,
                activeCommand = "",
                lastExitCode = exitCode,
                lastErrorSummary = errSummary
            )
            buildString {
                appendLine("[Build Bridge exit=$exitCode] $trimmed")
                if (errSummary.isNotBlank()) appendLine("Last error: $errSummary")
                append(collected.joinToString("\n").takeLast(14_000))
            }
        }.onFailure { err ->
            val msg = SecretRedactor.redact(err.message ?: "Build bridge failed")
            _state.value = _state.value.copy(
                isRunning = false,
                activeCommand = "",
                isConnected = false,
                lastErrorSummary = msg,
                outputLines = (_state.value.outputLines + "[error] $msg").takeLast(160)
            )
        }.also {
            activeCall = null
        }
    }

    suspend fun cancel(baseUrl: String, token: String?) = withContext(Dispatchers.IO) {
        activeCall?.cancel()
        activeCall = null
        val clean = validate(baseUrl)
        if (clean != null) {
            runCatching {
                val req = Request.Builder()
                    .url("$clean/cancel")
                    .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                    .post("{}".toRequestBody(jsonMedia))
                    .build()
                httpClient.newCall(req).execute().close()
            }
        }
        _state.value = _state.value.copy(
            isRunning = false,
            activeCommand = "",
            outputLines = (_state.value.outputLines + "[cancelled]").takeLast(160)
        )
    }

    suspend fun syncFile(
        baseUrl: String,
        token: String?,
        relPath: String,
        content: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val clean = validate(baseUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Build Bridge URL not configured or invalid."))
        val payload = buildJsonObject {
            put("path", relPath)
            put("content", content)
        }.toString().toRequestBody(jsonMedia)
        val req = Request.Builder()
            .url("$clean/sync")
            .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
            .post(payload)
            .build()
        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Sync HTTP ${resp.code}: ${body.take(240)}")
                "Synced $relPath to build server (${content.length} chars)."
            }
        }
    }

    suspend fun listArtifacts(baseUrl: String, token: String?): Result<String> = withContext(Dispatchers.IO) {
        val clean = validate(baseUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Build Bridge URL not configured or invalid."))
        val req = Request.Builder()
            .url("$clean/artifacts")
            .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
            .get()
            .build()
        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Artifacts HTTP ${resp.code}: ${body.take(240)}")
                body
            }
        }
    }

    suspend fun downloadArtifact(
        baseUrl: String,
        token: String?,
        scope: String,
        fileName: String,
        destFile: java.io.File
    ): Result<java.io.File> = withContext(Dispatchers.IO) {
        val clean = validate(baseUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Build Bridge URL not configured or invalid."))
        val safeScope = if (scope.lowercase() == "dev") "dev" else "main"
        val encFile = java.net.URLEncoder.encode(fileName, "UTF-8")
        val req = Request.Builder()
            .url("$clean/artifact?scope=$safeScope&file=$encFile")
            .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
            .get()
            .build()
        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    error("Download HTTP ${resp.code}: ${err.take(240)}")
                }
                val body = resp.body ?: error("Empty artifact response")
                destFile.parentFile?.mkdirs()
                destFile.outputStream().use { out ->
                    body.byteStream().copyTo(out)
                }
                destFile
            }
        }
    }

    private fun extractLastError(lines: List<String>): String {
        val startHints = listOf("e: ", "FAILURE:", "BUILD FAILED", "AssertionError", "Exception:", "Caused by:", "SyntaxError:")
        val idx = lines.indexOfLast { line -> startHints.any { h -> line.contains(h) } }
        if (idx < 0) return ""
        val from = (idx - 2).coerceAtLeast(0)
        val to = (idx + 18).coerceAtMost(lines.size)
        return lines.subList(from, to).joinToString("\n").take(2000)
    }

    private fun validate(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val res = UrlPolicyValidator.validateEndpoint(trimmed)
        return (res as? UrlValidationResult.Valid)?.normalizedUrl?.trimEnd('/')
    }

    companion object {
        const val DEFAULT_URL = "http://127.0.0.1:8787"

        /**
         * Zero-dependency Python 3 companion build server users can launch in Termux/proot/PC:
         *   DEXAI_BUILD_TOKEN=optional_token python3 dexai-build-server.py
         */
        val COMPANION_SERVER_SCRIPT = """
            #!/usr/bin/env python3
            import hmac, http.server, json, os, re, shutil, signal, ssl, subprocess, threading, urllib.parse

            PORT = int(os.environ.get("DEXAI_BUILD_PORT", "8787"))
            HOST = os.environ.get("DEXAI_BUILD_HOST", "127.0.0.1")
            TOKEN = os.environ.get("DEXAI_BUILD_TOKEN", "")
            CWD = os.path.realpath(os.environ.get("DEXAI_PROJECT_DIR", os.getcwd()))
            DEV_DIR = os.path.realpath(os.path.join(CWD, ".dexai_dev_build"))
            TLS_CERT = os.environ.get("DEXAI_TLS_CERT", "")
            TLS_KEY = os.environ.get("DEXAI_TLS_KEY", "")
            MAX_SYNC_BYTES = 2 * 1024 * 1024
            COPY_IGNORE = shutil.ignore_patterns(".git", ".gradle", "build", ".kotlin", ".dexai_dev_build", "node_modules")
            active_proc = None
            lock = threading.Lock()

            def version_of(cmd):
                if not shutil.which(cmd[0]):
                    return "missing"
                try:
                    lines = [ln.strip() for ln in subprocess.check_output(cmd, stderr=subprocess.STDOUT, timeout=5).decode("utf-8", "replace").splitlines() if ln.strip() and not set(ln.strip()) <= set("-=")]
                    return lines[0][:60] if lines else "unknown"
                except Exception:
                    return "error"

            def safe_target_path(rel_path, base=CWD):
                norm = os.path.normpath((rel_path or "").lstrip("/\\"))
                full = os.path.realpath(os.path.join(base, norm))
                if full == base or not full.startswith(base + os.sep):
                    raise ValueError("Path escapes project directory")
                return full

            def patch_dev_copy(target_root):
                gradle_path = os.path.join(target_root, "app", "build.gradle.kts")
                patched_id = None
                if os.path.exists(gradle_path):
                    text = open(gradle_path, "r", encoding="utf-8").read()
                    def repl(m):
                        nonlocal patched_id
                        val = m.group(1)
                        patched_id = val if val.endswith(".dev") else f"{val}.dev"
                        return f'applicationId = "{patched_id}"'
                    new_text, count = re.subn(r'applicationId\s*=\s*"([^"]+)"', repl, text, count=1)
                    if count > 0:
                        open(gradle_path, "w", encoding="utf-8").write(new_text)
                for res_rel in ("app/src/main/res/values/strings.xml", "app/src/main/res/values-ka/strings.xml"):
                    sp = os.path.join(target_root, res_rel)
                    if os.path.exists(sp):
                        st = open(sp, "r", encoding="utf-8").read()
                        st = re.sub(
                            r'(<string\s+name="app_name">)(.*?)(</string>)',
                            r'\1DexAI Dev\3',
                            st,
                            count=1,
                        )
                        open(sp, "w", encoding="utf-8").write(st)
                return patched_id

            def prepare_dev_copy():
                if os.path.exists(DEV_DIR):
                    shutil.rmtree(DEV_DIR)
                shutil.copytree(CWD, DEV_DIR, ignore=COPY_IGNORE, symlinks=True)
                patched_id = patch_dev_copy(DEV_DIR)
                return DEV_DIR, patched_id

            def list_apks(root):
                out = []
                apk_root = os.path.join(root, "app", "build", "outputs", "apk")
                if not os.path.isdir(apk_root):
                    return out
                for dp, _, files in os.walk(apk_root):
                    for fn in sorted(files):
                        if fn.endswith(".apk"):
                            full = os.path.join(dp, fn)
                            rel = os.path.relpath(full, apk_root)
                            out.append({"name": rel, "sizeBytes": os.path.getsize(full), "mtime": int(os.path.getmtime(full))})
                return out

            def kill_process_group(proc):
                if proc is None or proc.poll() is not None:
                    return
                try:
                    pgid = os.getpgid(proc.pid)
                    os.killpg(pgid, signal.SIGTERM)
                    try:
                        proc.wait(timeout=3)
                    except subprocess.TimeoutExpired:
                        os.killpg(pgid, signal.SIGKILL)
                except Exception:
                    try:
                        proc.kill()
                    except Exception:
                        pass

            class Handler(http.server.BaseHTTPRequestHandler):
                def _auth_ok(self):
                    if not TOKEN:
                        return True
                    got = self.headers.get("Authorization", "")
                    expected = f"Bearer {TOKEN}"
                    return hmac.compare_digest(got.encode("utf-8"), expected.encode("utf-8"))

                def _json(self, code, payload):
                    data = json.dumps(payload).encode("utf-8")
                    self.send_response(code)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)

                def do_GET(self):
                    parsed = urllib.parse.urlparse(self.path)
                    if not self._auth_ok():
                        return self._json(401, {"error": "unauthorized"})
                    if parsed.path == "/health":
                        return self._json(200, {
                            "ok": True,
                            "cwd": CWD,
                            "tls": bool(TLS_CERT and TLS_KEY),
                            "tokenRequired": bool(TOKEN),
                            "devCopyReady": os.path.isdir(DEV_DIR),
                            "java": version_of(["java", "-version"]),
                            "gradle": version_of(["gradle", "--version"]) if shutil.which("gradle") else ("gradlew" if os.path.exists(os.path.join(CWD, "gradlew")) else "missing")
                        })
                    if parsed.path == "/artifacts":
                        return self._json(200, {"main": list_apks(CWD), "dev": list_apks(DEV_DIR)})
                    if parsed.path == "/artifact":
                        qs = urllib.parse.parse_qs(parsed.query)
                        scope = (qs.get("scope", ["dev"])[0] or "dev").lower()
                        rel_name = qs.get("file", [""])[0]
                        if not rel_name or not rel_name.endswith(".apk"):
                            return self._json(400, {"error": "invalid apk filename"})
                        base_root = DEV_DIR if scope == "dev" else CWD
                        apk_base = os.path.realpath(os.path.join(base_root, "app", "build", "outputs", "apk"))
                        try:
                            target = safe_target_path(rel_name, base=apk_base)
                        except ValueError as exc:
                            return self._json(400, {"error": str(exc)})
                        if not os.path.isfile(target):
                            return self._json(404, {"error": "artifact not found"})
                        size = os.path.getsize(target)
                        self.send_response(200)
                        self.send_header("Content-Type", "application/vnd.android.package-archive")
                        self.send_header("Content-Length", str(size))
                        self.end_headers()
                        with open(target, "rb") as fh:
                            shutil.copyfileobj(fh, self.wfile)
                        return
                    return self._json(404, {"error": "not found"})

                def do_POST(self):
                    global active_proc
                    if not self._auth_ok():
                        return self._json(401, {"error": "unauthorized"})
                    length = int(self.headers.get("Content-Length", "0"))
                    if length > MAX_SYNC_BYTES:
                        return self._json(413, {"error": "payload too large"})
                    body = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
                    if self.path == "/cancel":
                        with lock:
                            proc = active_proc
                        kill_process_group(proc)
                        return self._json(200, {"cancelled": True})
                    if self.path == "/sync":
                        rel = body.get("path", "")
                        content = body.get("content", "")
                        try:
                            target = safe_target_path(rel)
                        except ValueError as exc:
                            return self._json(400, {"error": str(exc)})
                        os.makedirs(os.path.dirname(target), exist_ok=True)
                        with open(target, "w", encoding="utf-8") as fh:
                            fh.write(content)
                        return self._json(200, {"synced": rel, "bytes": len(content.encode("utf-8"))})
                    if self.path == "/exec":
                        cmd = body.get("command", "").strip()
                        if not cmd:
                            return self._json(400, {"error": "missing command"})
                        build_as_dev = bool(body.get("build_as_dev", False))
                        timeout_sec = max(10, min(int(body.get("timeoutSec", 240)), 600))
                        self.send_response(200)
                        self.send_header("Content-Type", "text/plain; charset=utf-8")
                        self.end_headers()
                        run_cwd = CWD
                        if build_as_dev:
                            try:
                                run_cwd, patched_id = prepare_dev_copy()
                                self.wfile.write(f"[dev-build] staged copy ready: applicationId={patched_id or 'unchanged'}, app_name=DexAI Dev\n".encode("utf-8"))
                                self.wfile.flush()
                            except Exception as exc:
                                self.wfile.write(f"[dev-build error] {exc}\n__DEXAI_EXIT__:1\n".encode("utf-8"))
                                self.wfile.flush()
                                return
                        proc = subprocess.Popen(
                            cmd, shell=True, cwd=run_cwd,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, errors="replace", start_new_session=True
                        )
                        with lock:
                            active_proc = proc
                        timer = threading.Timer(timeout_sec, kill_process_group, args=[proc])
                        timer.start()
                        try:
                            for line in proc.stdout:
                                self.wfile.write(line.encode("utf-8", "replace"))
                                self.wfile.flush()
                            code = proc.wait()
                        except Exception as exc:
                            self.wfile.write(f"[server error] {exc}\n".encode("utf-8"))
                            kill_process_group(proc)
                            code = 1
                        finally:
                            timer.cancel()
                            with lock:
                                if active_proc is proc:
                                    active_proc = None
                        self.wfile.write(f"__DEXAI_EXIT__:{code}\n".encode("utf-8"))
                        self.wfile.flush()
                        return
                    return self._json(404, {"error": "not found"})

            if __name__ == "__main__":
                if HOST not in ("127.0.0.1", "localhost", "::1") and not TOKEN:
                    print("WARNING: Non-loopback bind without DEXAI_BUILD_TOKEN is unsafe!")
                scheme = "https" if (TLS_CERT and TLS_KEY) else "http"
                httpd = http.server.ThreadingHTTPServer((HOST, PORT), Handler)
                if TLS_CERT and TLS_KEY:
                    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                    ctx.load_cert_chain(certfile=TLS_CERT, keyfile=TLS_KEY)
                    httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)
                print(f"DexAI Build Bridge listening on {scheme}://{HOST}:{PORT} (cwd={CWD}, token={'ON' if TOKEN else 'OFF'})")
                httpd.serve_forever()
        """.trimIndent() + "\n"
    }
}

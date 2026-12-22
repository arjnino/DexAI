package com.example.dexai.selfdev

import com.example.dexai.core.security.WorkspacePathGuard
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

@Serializable
data class SnapshotMeta(
    val id: String,
    val message: String,
    val timestamp: Long,
    val files: Map<String, String> // relPath -> sha256
)

/**
 * Pure-Kotlin real code & repository toolchain operating strictly inside workspaceRoot:
 * - patch_file: exact search-and-replace diff editing
 * - file_search: recursive text/regex grep with line numbers
 * - file_tree: bounded directory structure viewer
 * - syntax_check: real JSON, XML, and Kotlin/Java/KTS lexical bracket/string/comment validation
 * - LocalSnapshotRepo: content-addressed local snapshots, diffs, and rollback (works without system git)
 */
object CodeRepoTools {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; prettyPrint = true }
    private val skipDirs = setOf(".git", "build", ".gradle", ".kotlin", ".dexai_snapshots", "node_modules")
    private const val SNAPSHOT_DIR = ".dexai_snapshots"
    private const val MAX_SNAPSHOTS = 15
    private const val MAX_TOTAL_BYTES = 25L * 1024L * 1024L

    fun patchFile(
        workspaceRoot: File,
        relPath: String,
        oldText: String,
        newText: String,
        replaceAll: Boolean = false
    ): String {
        val file = WorkspacePathGuard.resolveSafe(workspaceRoot, relPath)
        require(file.exists() && file.isFile) { "File not found: $relPath" }
        require(oldText.isNotEmpty()) { "oldText must not be empty" }

        val original = file.readText(Charsets.UTF_8)
        val occurrences = countOccurrences(original, oldText)
        if (occurrences == 0) {
            error("oldText not found in $relPath. Read the file first and match exact whitespace/lines.")
        }
        if (occurrences > 1 && !replaceAll) {
            error("oldText matched $occurrences times in $relPath. Provide more surrounding context or set replaceAll=true.")
        }

        val updated = if (replaceAll) original.replace(oldText, newText) else original.replaceFirst(oldText, newText)
        file.writeText(updated, Charsets.UTF_8)

        val deltaChars = updated.length - original.length
        return buildString {
            appendLine("Patched ${file.relativeTo(workspaceRoot).path} ($occurrences replacement${if (occurrences == 1) "" else "s"}, delta=${if (deltaChars >= 0) "+$deltaChars" else deltaChars} chars)")
            appendLine("--- old")
            oldText.lines().take(8).forEach { appendLine("- $it") }
            appendLine("+++ new")
            newText.lines().take(8).forEach { appendLine("+ $it") }
        }.trimEnd()
    }

    fun searchFiles(
        workspaceRoot: File,
        query: String,
        relDir: String = ".",
        isRegex: Boolean = false,
        maxMatches: Int = 60
    ): String {
        require(query.isNotBlank()) { "Search query must not be empty" }
        val startDir = WorkspacePathGuard.resolveSafe(workspaceRoot, relDir.ifBlank { "." })
        if (!startDir.exists()) return "Directory not found: $relDir"
        val matcher: (String) -> Boolean = if (isRegex) {
            val rx = Regex(query)
            val fn: (String) -> Boolean = { line -> rx.containsMatchIn(line) }
            fn
        } else {
            val lower = query.lowercase()
            val fn: (String) -> Boolean = { line -> line.lowercase().contains(lower) }
            fn
        }

        val results = mutableListOf<String>()
        fun walk(dir: File) {
            if (results.size >= maxMatches) return
            dir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                if (results.size >= maxMatches) return
                if (f.isDirectory) {
                    if (f.name !in skipDirs) walk(f)
                } else if (f.length() <= 1_000_000L) {
                    runCatching {
                        f.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                            if (results.size >= maxMatches) return@forEachIndexed
                            if (matcher(line)) {
                                val rel = f.relativeTo(workspaceRoot).path
                                results.add("$rel:${idx + 1}: ${line.take(160)}")
                            }
                        }
                    }
                }
            }
        }
        if (startDir.isFile) {
            startDir.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                if (results.size < maxMatches && matcher(line)) {
                    results.add("${startDir.relativeTo(workspaceRoot).path}:${idx + 1}: ${line.take(160)}")
                }
            }
        } else {
            walk(startDir)
        }
        return if (results.isEmpty()) "No matches for '$query'."
        else results.joinToString("\n") + if (results.size >= maxMatches) "\n... (capped at $maxMatches matches)" else ""
    }

    fun fileTree(workspaceRoot: File, relDir: String = ".", maxDepth: Int = 3, maxEntries: Int = 150): String {
        val root = WorkspacePathGuard.resolveSafe(workspaceRoot, relDir.ifBlank { "." })
        if (!root.exists()) return "Directory not found: $relDir"
        val out = mutableListOf<String>()
        fun walk(dir: File, depth: Int) {
            if (depth > maxDepth || out.size >= maxEntries) return
            val children = dir.listFiles()
                ?.filter { !(it.isDirectory && it.name in skipDirs) }
                ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                .orEmpty()
            for (child in children) {
                if (out.size >= maxEntries) return
                val indent = "  ".repeat(depth)
                if (child.isDirectory) {
                    out.add("$indent${child.name}/")
                    walk(child, depth + 1)
                } else {
                    out.add("$indent${child.name} (${child.length()} B)")
                }
            }
        }
        out.add("${root.relativeToOrNull(workspaceRoot)?.path?.ifBlank { "." } ?: "."}/")
        walk(root, 1)
        return out.joinToString("\n") + if (out.size >= maxEntries) "\n... (capped at $maxEntries entries)" else ""
    }

    fun syntaxCheck(workspaceRoot: File, relPath: String): String {
        val file = WorkspacePathGuard.resolveSafe(workspaceRoot, relPath)
        require(file.exists() && file.isFile) { "File not found: $relPath" }
        val ext = file.extension.lowercase()
        val text = file.readText(Charsets.UTF_8)
        return when (ext) {
            "json" -> runCatching {
                json.parseToJsonElement(text)
                "OK (JSON valid): $relPath"
            }.getOrElse { "SYNTAX ERROR (JSON) in $relPath: ${it.message}" }
            "xml" -> runCatching {
                val factory = DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = false
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                }
                factory.newDocumentBuilder().parse(text.byteInputStream(Charsets.UTF_8))
                "OK (XML well-formed): $relPath"
            }.getOrElse { "SYNTAX ERROR (XML) in $relPath: ${it.message}" }
            "kt", "kts", "java", "py", "js", "ts", "gradle" -> checkDelimiters(relPath, text)
            else -> "No syntax checker for .$ext ($relPath, ${text.length} chars, UTF-8 readable)."
        }
    }

    private fun checkDelimiters(relPath: String, text: String): String {
        data class Open(val ch: Char, val line: Int, val col: Int)
        val stack = ArrayDeque<Open>()
        var line = 1
        var col = 0
        var i = 0
        var inLineComment = false
        var inBlockComment = false
        var inString = false
        var inChar = false
        var inTripleQuote = false

        while (i < text.length) {
            val c = text[i]
            val next = if (i + 1 < text.length) text[i + 1] else '\u0000'
            val next2 = if (i + 2 < text.length) text[i + 2] else '\u0000'
            if (c == '\n') {
                line++; col = 0; inLineComment = false; i++; continue
            }
            col++
            when {
                inLineComment -> Unit
                inBlockComment -> if (c == '*' && next == '/') { inBlockComment = false; i++; col++ }
                inTripleQuote -> if (c == '"' && next == '"' && next2 == '"') { inTripleQuote = false; i += 2; col += 2 }
                inString -> {
                    if (c == '\\') { i++; col++ }
                    else if (c == '"') inString = false
                }
                inChar -> {
                    if (c == '\\') { i++; col++ }
                    else if (c == '\'') inChar = false
                }
                c == '/' && next == '/' -> { inLineComment = true; i++; col++ }
                c == '/' && next == '*' -> { inBlockComment = true; i++; col++ }
                c == '"' && next == '"' && next2 == '"' -> { inTripleQuote = true; i += 2; col += 2 }
                c == '"' -> inString = true
                c == '\'' -> inChar = true
                c == '{' || c == '(' || c == '[' -> stack.addLast(Open(c, line, col))
                c == '}' || c == ')' || c == ']' -> {
                    val expected = when (c) { '}' -> '{'; ')' -> '('; else -> '[' }
                    if (stack.isEmpty()) {
                        return "SYNTAX ERROR in $relPath:$line:$col: unexpected '$c'"
                    }
                    val top = stack.removeLast()
                    if (top.ch != expected) {
                        return "SYNTAX ERROR in $relPath:$line:$col: expected closing for '${top.ch}' (opened at ${top.line}:${top.col}), got '$c'"
                    }
                }
            }
            i++
        }
        return when {
            inBlockComment -> "SYNTAX ERROR in $relPath: unclosed block comment /*"
            inTripleQuote -> "SYNTAX ERROR in $relPath: unclosed triple-quoted string \"\"\""
            inString -> "SYNTAX ERROR in $relPath: unclosed string literal \""
            inChar -> "SYNTAX ERROR in $relPath: unclosed char literal '"
            stack.isNotEmpty() -> {
                val top = stack.last()
                "SYNTAX ERROR in $relPath:${top.line}:${top.col}: unclosed '${top.ch}'"
            }
            else -> "OK (delimiters & strings balanced): $relPath ($line lines)"
        }
    }

    fun snapshotAction(
        workspaceRoot: File,
        action: String,
        message: String = "",
        snapshotId: String = ""
    ): String {
        val snapRoot = File(workspaceRoot, SNAPSHOT_DIR).apply { mkdirs() }
        val act = action.trim().lowercase().ifBlank { "status" }

        return when (act) {
            "init", "commit" -> {
                val files = collectWorkspaceFiles(workspaceRoot)
                val id = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
                val dir = File(snapRoot, id).apply { mkdirs() }
                val map = linkedMapOf<String, String>()
                files.forEach { f ->
                    val rel = f.relativeTo(workspaceRoot).path
                    val dst = File(dir, "files/$rel")
                    dst.parentFile?.mkdirs()
                    f.copyTo(dst, overwrite = true)
                    map[rel] = sha256(f)
                }
                val meta = SnapshotMeta(
                    id = id,
                    message = message.ifBlank { if (act == "init") "Initial snapshot" else "Snapshot" },
                    timestamp = System.currentTimeMillis(),
                    files = map
                )
                File(dir, "meta.json").writeText(json.encodeToString(meta), Charsets.UTF_8)
                val pruned = pruneSnapshots(snapRoot)
                val pruneNote = if (pruned > 0) " (pruned $pruned old snapshot(s))" else ""
                "Snapshot committed: $id (${map.size} file(s)) — ${meta.message}$pruneNote"
            }
            "log" -> {
                val metas = loadMetas(snapRoot)
                if (metas.isEmpty()) "No snapshots yet. Run repo_snapshot with action=commit first."
                else metas.takeLast(20).reversed().joinToString("\n") {
                    "${it.id} | ${it.files.size} files | ${it.message}"
                }
            }
            "status", "diff" -> {
                val target = resolveMeta(snapRoot, snapshotId)
                    ?: return "No baseline snapshot yet. Run repo_snapshot with action=commit first."
                val current = collectWorkspaceFiles(workspaceRoot).associate {
                    it.relativeTo(workspaceRoot).path to sha256(it)
                }
                val added = current.keys - target.files.keys
                val deleted = target.files.keys - current.keys
                val modified = current.keys.intersect(target.files.keys).filter { current[it] != target.files[it] }
                if (added.isEmpty() && deleted.isEmpty() && modified.isEmpty()) {
                    "Clean relative to snapshot ${target.id} (${target.message})."
                } else {
                    buildString {
                        appendLine("Changes vs snapshot ${target.id} (${target.message}):")
                        added.sorted().forEach { appendLine("  + A  $it") }
                        modified.sorted().forEach { appendLine("  ~ M  $it") }
                        deleted.sorted().forEach { appendLine("  - D  $it") }
                    }.trimEnd()
                }
            }
            "rollback", "restore" -> {
                val target = resolveMeta(snapRoot, snapshotId)
                    ?: error("No snapshot found to roll back to.")
                val backupDir = File(File(snapRoot, target.id), "files")
                require(backupDir.exists()) { "Snapshot payload missing for ${target.id}" }
                val currentFiles = collectWorkspaceFiles(workspaceRoot)
                currentFiles.forEach { f ->
                    val rel = f.relativeTo(workspaceRoot).path
                    if (rel !in target.files) f.delete()
                }
                target.files.keys.forEach { rel ->
                    val src = File(backupDir, rel)
                    val dst = WorkspacePathGuard.resolveSafe(workspaceRoot, rel)
                    if (src.exists()) {
                        dst.parentFile?.mkdirs()
                        src.copyTo(dst, overwrite = true)
                    }
                }
                "Rolled back workspace to snapshot ${target.id} (${target.files.size} file(s)) — ${target.message}."
            }
            else -> error("Unknown repo_snapshot action '$action'. Use: init, status, diff, log, commit, rollback.")
        }
    }

    fun detectGitBinary(): String? = listOf(
        "/system/bin/git",
        "/usr/bin/git",
        "/data/data/com.termux/files/usr/bin/git"
    ).firstOrNull { runCatching { File(it).canExecute() }.getOrDefault(false) }

    suspend fun runRealGitIfAvailable(workspaceRoot: File, args: String): String {
        val gitBin = detectGitBinary()
            ?: return "[git binary not found in Android sandbox] Use `repo_snapshot` (works natively with diff & rollback) or configure Termux/PC Build Bridge (`build_exec`)."
        val tokens = args.trim().split(Regex("""\s+""")).filter { it.isNotBlank() }
        require(tokens.isNotEmpty()) { "Missing git arguments (e.g. status, diff, log -n 5)" }
        val allowed = setOf("status", "diff", "log", "branch", "checkout", "init", "add", "commit", "revert", "reset", "show")
        require(tokens.first() in allowed) { "Disallowed git subcommand: ${tokens.first()}" }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val proc = ProcessBuilder(listOf(gitBin) + tokens)
                    .directory(workspaceRoot)
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val exit = proc.waitFor()
                "[git exit=$exit]\n${out.take(16_000)}"
            }.getOrElse { "git error: ${it.message}" }
        }
    }

    private fun collectWorkspaceFiles(workspaceRoot: File): List<File> {
        val out = mutableListOf<File>()
        fun walk(dir: File) {
            dir.listFiles()?.forEach { f ->
                if (f.isDirectory) {
                    if (f.name !in skipDirs) walk(f)
                } else {
                    out.add(f)
                }
            }
        }
        walk(workspaceRoot)
        return out.sortedBy { it.path }
    }

    private fun loadMetas(snapRoot: File): List<SnapshotMeta> = snapRoot.listFiles()
        ?.filter { it.isDirectory }
        ?.mapNotNull { dir ->
            val mf = File(dir, "meta.json")
            if (!mf.exists()) null
            else runCatching { json.decodeFromString<SnapshotMeta>(mf.readText(Charsets.UTF_8)) }.getOrNull()
        }
        ?.sortedBy { it.timestamp }
        .orEmpty()

    private fun pruneSnapshots(snapRoot: File): Int {
        val dirs = loadMetas(snapRoot).map { File(snapRoot, it.id) }.toMutableList()
        var removed = 0
        while (dirs.size > MAX_SNAPSHOTS) {
            dirs.removeAt(0).deleteRecursively()
            removed++
        }
        fun totalSize(): Long = dirs.sumOf { d -> d.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
        while (dirs.size > 1 && totalSize() > MAX_TOTAL_BYTES) {
            dirs.removeAt(0).deleteRecursively()
            removed++
        }
        return removed
    }

    private fun resolveMeta(snapRoot: File, snapshotId: String): SnapshotMeta? {
        val metas = loadMetas(snapRoot)
        return if (snapshotId.isBlank()) metas.lastOrNull()
        else metas.firstOrNull { it.id == snapshotId || it.id.startsWith(snapshotId) }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun countOccurrences(haystack: String, needle: String): Int {
        var count = 0
        var idx = 0
        while (true) {
            val found = haystack.indexOf(needle, idx)
            if (found < 0) break
            count++
            idx = found + needle.length
        }
        return count
    }
}

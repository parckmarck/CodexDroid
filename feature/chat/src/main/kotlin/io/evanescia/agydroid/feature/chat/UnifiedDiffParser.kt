package io.evanescia.agydroid.feature.chat

enum class DiffLineKind { FILE_HEADER, HUNK_HEADER, ADDED, REMOVED, CONTEXT }

data class DiffLine(val kind: DiffLineKind, val text: String)

data class DiffDocument(
    val lines: List<DiffLine>,
    val files: List<String>,
    val addedCount: Int,
    val removedCount: Int,
    val truncatedLineCount: Int,
)

object UnifiedDiffParser {
    private val hunk = Regex("""^@@ -\d+(?:,(\d+))? \+\d+(?:,(\d+))? @@""")
    private val patchFile = Regex("""^\*\*\* (?:Update File|Add File|Delete File|Move to):\s*(.+)""")

    fun parse(rawDiff: String, maxLines: Int = 400): DiffDocument {
        if (rawDiff.isBlank()) return DiffDocument(emptyList(), emptyList(), 0, 0, 0)
        val lines = mutableListOf<DiffLine>()
        val files = linkedSetOf<String>()
        var added = 0
        var removed = 0
        var omitted = 0
        var hunkRemaining = 0
        var inPatchFile = false

        fun recordPath(raw: String, gitPrefixes: Boolean) {
            val path = raw.substringBefore('\t').trim().removeSurrounding("\"")
            if (path.isBlank() || path == "/dev/null") return
            files += if (gitPrefixes && (path.startsWith("a/") || path.startsWith("b/"))) path.drop(2) else path
        }

        val input = rawDiff.lineSequence().iterator()
        while (input.hasNext()) {
            val line = input.next()
            if (line.isEmpty() && !input.hasNext()) break
            val kind = when {
                line.startsWith("diff --git ") -> {
                    hunkRemaining = 0
                    inPatchFile = false
                    val pair = line.removePrefix("diff --git ")
                    val target = pair.substringAfterLast(" \"b/", "").ifEmpty { pair.substringAfterLast(" b/", "") }
                    if (target.isNotEmpty()) recordPath(target.removeSuffix("\""), gitPrefixes = false)
                    DiffLineKind.FILE_HEADER
                }
                line.startsWith("*** ") -> {
                    val path = patchFile.matchEntire(line)?.groupValues?.get(1)
                    inPatchFile = path != null
                    hunkRemaining = 0
                    if (path != null) recordPath(path, gitPrefixes = false)
                    DiffLineKind.FILE_HEADER
                }
                line.startsWith("@@") -> {
                    // A context line consumes one line on each side. Within a hunk,
                    // even "--- text" and "+++ text" are edits, not file names.
                    hunkRemaining = hunk.find(line)?.groupValues?.let {
                        (it[1].toIntOrNull() ?: 1) + (it[2].toIntOrNull() ?: 1)
                    } ?: 0
                    DiffLineKind.HUNK_HEADER
                }
                !inPatchFile && hunkRemaining <= 0 && (line.startsWith("--- ") || line.startsWith("+++ ")) -> {
                    recordPath(line.drop(4), gitPrefixes = true)
                    DiffLineKind.FILE_HEADER
                }
                line.startsWith("+") -> {
                    added++
                    hunkRemaining--
                    DiffLineKind.ADDED
                }
                line.startsWith("-") -> {
                    removed++
                    hunkRemaining--
                    DiffLineKind.REMOVED
                }
                else -> {
                    if (line.startsWith(" ")) hunkRemaining -= 2
                    DiffLineKind.CONTEXT
                }
            }
            if (lines.size < maxLines) lines += DiffLine(kind, line) else omitted++
        }
        return DiffDocument(lines, files.toList(), added, removed, omitted)
    }
}

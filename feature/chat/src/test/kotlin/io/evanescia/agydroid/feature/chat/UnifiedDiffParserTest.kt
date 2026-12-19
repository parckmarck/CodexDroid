package io.evanescia.agydroid.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class UnifiedDiffParserTest {
    @Test
    fun gitHeadersAreNotEditsAndHunkContentsKeepTheirPrefixes() {
        val diff = """
            diff --git a/my file.kt b/my file.kt
            --- a/my file.kt
            +++ b/my file.kt
            @@ -1,2 +1,3 @@
             context
            -old
            +new
            +more
        """.trimIndent()
        val doc = UnifiedDiffParser.parse(diff.replace("\n", "\r\n") + "\r\n")
        assertEquals(listOf("my file.kt"), doc.files)
        assertEquals(
            listOf(
                DiffLineKind.FILE_HEADER, DiffLineKind.FILE_HEADER, DiffLineKind.FILE_HEADER,
                DiffLineKind.HUNK_HEADER, DiffLineKind.CONTEXT, DiffLineKind.REMOVED,
                DiffLineKind.ADDED, DiffLineKind.ADDED,
            ),
            doc.lines.map { it.kind },
        )
        assertEquals(diff.lines(), doc.lines.map { it.text })
        assertEquals(2, doc.addedCount)
        assertEquals(1, doc.removedCount)
        assertEquals(0, doc.truncatedLineCount)
    }

    @Test
    fun unifiedDiffHandlesDevNullAndHeaderLikeEditsInMultipleHunks() {
        val doc = UnifiedDiffParser.parse(
            "--- /dev/null\n+++ b/new\n@@ -0,0 +1 @@\n+++ edit\n--- a/gone\n+++ /dev/null\n@@ -1 +0,0 @@\n--- edit",
        )
        assertEquals(listOf("new", "gone"), doc.files)
        assertEquals(DiffLineKind.ADDED, doc.lines[3].kind)
        assertEquals(DiffLineKind.REMOVED, doc.lines.last().kind)
    }

    @Test
    fun pairedHeaderLikeEditsInsideAHunkNeverBecomeFilePaths() {
        val doc = UnifiedDiffParser.parse(
            """
            --- a/real.kt
            +++ b/real.kt
            @@ -1,2 +1,2 @@
             unchanged
            --- old text
            +++ new text
            """.trimIndent(),
        )
        assertEquals(listOf("real.kt"), doc.files)
        assertEquals(DiffLine(DiffLineKind.REMOVED, "--- old text"), doc.lines[4])
        assertEquals(DiffLine(DiffLineKind.ADDED, "+++ new text"), doc.lines[5])
        assertEquals(1, doc.removedCount)
        assertEquals(1, doc.addedCount)
    }

    @Test
    fun applyPatchKeepsLiteralPathsAndRecognizesEveryOperation() {
        val doc = UnifiedDiffParser.parse(
            "*** Begin Patch\n*** Update File: a/file\n@@\n-old\n+new\n*** Add File: other\n+text\n" +
                "*** Delete File: gone\n*** End Patch",
        )
        assertEquals(listOf("a/file", "other", "gone"), doc.files)
        assertEquals(DiffLineKind.FILE_HEADER, doc.lines[1].kind)
        assertEquals(DiffLineKind.HUNK_HEADER, doc.lines[2].kind)
        assertEquals(2, doc.addedCount)
        assertEquals(1, doc.removedCount)
    }

    @Test
    fun applyPatchRecordsBothSidesOfAMoveAlongsideAddsAndDeletes() {
        val doc = UnifiedDiffParser.parse(
            """
            *** Begin Patch
            *** Add File: src/new.kt
            +added
            *** Update File: a/old name.kt
            *** Move to: b/new name.kt
            @@
            -before
            +after
            *** Delete File: src/gone.kt
            *** End Patch
            """.trimIndent(),
        )
        assertEquals(listOf("src/new.kt", "a/old name.kt", "b/new name.kt", "src/gone.kt"), doc.files)
        assertEquals(DiffLineKind.FILE_HEADER, doc.lines[4].kind)
    }

    @Test
    fun blankInputIsEmpty() {
        val empty = DiffDocument(emptyList(), emptyList(), 0, 0, 0)
        assertEquals(empty, UnifiedDiffParser.parse(""))
        assertEquals(empty, UnifiedDiffParser.parse(" \r\n\t"))
    }

    @Test
    fun truncatingPreviewDoesNotTruncateCountsOrPaths() {
        val diff = "+one\n-two\n*** Update File: later.kt\n-three\n+four\n+five\n"
        val doc = UnifiedDiffParser.parse(diff, maxLines = 2)
        assertEquals(listOf("+one", "-two"), doc.lines.map { it.text })
        assertEquals(listOf("later.kt"), doc.files)
        assertEquals(4, doc.truncatedLineCount)
        assertEquals(3, doc.addedCount)
        assertEquals(2, doc.removedCount)
        assertEquals(doc.copy(lines = emptyList(), truncatedLineCount = 6), UnifiedDiffParser.parse(diff, 0))
    }

    @Test
    fun oneLinePreviewCountsAllEditsButNotAnOptionalFinalLineBreak() {
        val lines = listOf("--- a/file", "+++ b/file", "@@ -1 +1,2 @@", "-old", "+new", "+extra")
        val expected = DiffDocument(
            lines = listOf(DiffLine(DiffLineKind.FILE_HEADER, "--- a/file")),
            files = listOf("file"),
            addedCount = 2,
            removedCount = 1,
            truncatedLineCount = 5,
        )
        for (separator in listOf("\n", "\r\n")) {
            val diff = lines.joinToString(separator)
            for (input in listOf(diff, diff + separator)) {
                assertEquals(lines, UnifiedDiffParser.parse(input).lines.map { it.text })
                assertEquals(expected, UnifiedDiffParser.parse(input, maxLines = 1))
            }
        }
    }
}

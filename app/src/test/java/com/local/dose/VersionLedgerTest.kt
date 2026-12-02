package com.local.dose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * The version ledger in [README] ("## Versions") is the only place that says what is on the phone and what
 * bytes those words refer to. Until now it was kept by hand, and hand-kept lists in this repo drift — that
 * is the lesson already written down twice.
 *
 * What actually happened on 2026-12-01 is the reason this test exists: a build was installed onto the
 * owner's phone at 22:34 carrying a fix that `0.1.8-alpha`'s note does not mention, under the *same*
 * versionName and versionCode as the bytes the ledger names by sha256 (`b2c44259…`). So the ledger said one
 * thing and the handset held another, and nothing — compiler, lint, test — noticed. He asked, in other
 * words, for the thing this enforces: "so we know based on versioning what was included and changed in each
 * version".
 *
 * The rules, all mechanical, all checkable from this source tree:
 *  1. the version `build.gradle.kts` is about to produce is a row in the ledger, with the same versionCode;
 *  2. it is higher than every code already in the ledger — the renumber rule that forced 0.1.5 → 0.1.6,
 *     so a rebuilt APK never goes out under a number somebody may already have installed;
 *  3. it has a `RELEASE-<version>.md` note, and that note's first line records the same versionCode.
 *
 * Scope, stated rather than hidden: byte-hash and note requirements apply to rows from versionCode 8
 * (0.1.7-alpha) upwards, which is when the ledger started carrying sha256 and when writing notes became the
 * practice. 0.1.2 to 0.1.4 predate it; `RELEASE-0.1.7.md` is deliberately absent and README says so in
 * prose, so rule 3 is only required of the version being built, not of every historical row.
 */
class VersionLedgerTest {

    private data class Row(val version: String, val code: Int, val status: String)

    private val versionInText = Regex("""\| *`?(\d+\.\d+\.\d+-alpha)`? *\| *(\d+) *\|(.*)""")

    private val root: File by lazy {
        var dir: File? = File(".").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        checkNotNull(dir) { "no settings.gradle.kts above ${File(".").absolutePath} — is the test running from inside the module?" }
    }

    private val gradleVersionName: String by lazy {
        val text = File(root, "app/build.gradle.kts").readText()
        Regex("""versionName *= *"([^"]+)"""").find(text)?.groupValues?.get(1)
            ?: error("versionName not found in app/build.gradle.kts")
    }

    private val gradleVersionCode: Int by lazy {
        val text = File(root, "app/build.gradle.kts").readText()
        Regex("""versionCode *= *(\d+)""").find(text)?.groupValues?.get(1)?.toInt()
            ?: error("versionCode not found in app/build.gradle.kts")
    }

    /** The `## Versions` table, and only that table — README has other four-column tables. */
    private val ledger: List<Row> by lazy {
        val lines = File(root, "README.md").readLines()
        val from = lines.indexOfFirst { it.trim() == "## Versions" }
        check(from >= 0) { "README.md has no '## Versions' section" }
        val to = lines.drop(from + 1).indexOfFirst { it.startsWith("## ") }.let { if (it < 0) lines.size else it }
        lines.drop(from + 1).take(to)
            .mapNotNull { versionInText.matchEntire(it.trim()) }
            .filter { it.groupValues[2].toIntOrNull() != null }
            .map { Row(it.groupValues[1], it.groupValues[2].toInt(), it.groupValues[3]) }
    }

    /** `0.1.9-alpha` and `0.1.9 test` both mean the note called `RELEASE-0.1.9.md`. */
    private val noteBase: String
        get() = gradleVersionName.removeSuffix("-alpha").removeSuffix(" test")

    /**
     * The published copy holds the ledger and every `RELEASE-*.md` back on purpose, so in that copy these
     * rules have nothing to check — and it failed four of its six tests until 2026-12-01, because nothing
     * distinguishes "the author forgot the ledger" from "this is the copy that was never given one".
     *
     * The distinction is a sentence, not a flag: `This is a snapshot of one commit` appears in the page that
     * is written for a stranger and nowhere in the author's README. That is deliberately a *positive*
     * statement about being a snapshot rather than the absence of a `## Versions` heading — if the heading
     * were renamed or deleted in the working copy, the rules above must still fail, loudly, instead of
     * quietly disabling themselves.
     */
    private val publishedSnapshot: Boolean
        get() = File(root, "README.md").takeIf { it.isFile }
            ?.readText()
            ?.contains("This is a snapshot of one commit") == true

    @Before
    fun workingRecordIsNotInAPublishedSnapshot() {
        Assume.assumeFalse(
            "this copy is the published snapshot: README.md is the one-page version, and " +
                "tools/github-snapshot.sh holds the '## Versions' ledger and the release notes back by " +
                "design. The rules below are checked in the author's repository, where that record lives.",
            publishedSnapshot,
        )
    }

    /** The page that is published to GitHub, present only in the author's copy. */
    private val publicPage: File?
        get() = File(root, "README.public.md").takeIf { it.isFile }

    @Test
    fun thePublishedPageNamesTheVersionThisTreeBuilds() {
        Assume.assumeTrue(
            "the published snapshot renames README.public.md to README.md, so this check belongs to the " +
                "author's copy, where both the page and the source sit side by side",
            publicPage != null,
        )
        val text = publicPage!!.readText()
        assertTrue(
            "README.public.md does not name $gradleVersionName, the version build.gradle.kts is about to " +
                "build. The page a stranger reads would be describing an older build — which is what happened " +
                "on 2026-12-01: the published page said versionCode 9 and 0.1.8-alpha while this tree was " +
                "building 10 and 0.1.9-alpha.",
            text.contains("`$gradleVersionName`"),
        )
        assertTrue(
            "README.public.md does not name versionCode $gradleVersionCode, which is what build.gradle.kts " +
                "sets. A stranger comparing an APK to this page has to be told the truth by both.",
            text.contains("versionCode $gradleVersionCode"),
        )
    }

    @Test
    fun theVersionBeingBuiltIsRowInTheLedger() {
        val row = ledger.find { it.version == gradleVersionName }
        checkNotNull(row) {
            "build.gradle.kts is about to produce $gradleVersionName, which is not a row in README's " +
                "'## Versions' ledger. Nobody can look that version up. Ledger holds: " +
                ledger.joinToString(", ") { "${it.version} (${it.code})" }
        }
        assertEquals(
            "README's ledger row for $gradleVersionName says versionCode ${row.code} but " +
                "build.gradle.kts says $gradleVersionCode — one of them is wrong about the bytes on a phone.",
            gradleVersionCode, row.code,
        )
    }

    @Test
    fun theVersionBeingBuiltIsTheHighestInTheLedger() {
        val lower = ledger.filter { it.code >= gradleVersionCode && it.version != gradleVersionName }
        assertTrue(
            "build.gradle.kts is building versionCode $gradleVersionCode, but the ledger already has " +
                "${lower.joinToString(", ") { "${it.version} (${it.code})" }} at that code or above. A " +
                "rebuilt APK never goes out under a number somebody may already have installed.",
            lower.isEmpty(),
        )
    }

    @Test
    fun theVersionBeingBuiltHasAReleaseNote() {
        val note = File(root, "RELEASE-$noteBase.md")
        assertTrue(
            "Building $gradleVersionName with no RELEASE-$noteBase.md beside it. Whatever is installed from " +
                "this source cannot be described later — say what it changed, what was proven on the phone "
            + "and what was not.",
            note.isFile,
        )
        val firstLine = note.readLines().firstOrNull().orEmpty()
        assertTrue(
            "RELEASE-$noteBase.md's first line must record the versionCode it is the bytes of " +
                "(\"versionCode $gradleVersionCode\") — otherwise a note and an APK disagree about which is "
            + "which: $firstLine",
            firstLine.contains("versionCode $gradleVersionCode"),
        )
    }

    @Test
    fun recentLedgerRowsRecordTheirBytes() {
        val hashed = File(root, "README.md").readLines()
            .let { lines ->
                val from = lines.indexOfFirst { it.trim() == "## Versions" }
                val to = lines.drop(from + 1).indexOfFirst { it.startsWith("## ") }.let { if (it < 0) lines.size else it }
                lines.drop(from + 1).take(to)
            }
        val bad = hashed
            .mapNotNull { versionInText.matchEntire(it.trim()) }
            .filter { (it.groupValues[2].toIntOrNull() ?: 0) >= 8 }
            .filterNot { Regex("""`[0-9a-f]{64}`""").containsMatchIn(it.value) }
            .map { it.groupValues[1] }
        assertTrue(
            "Ledger rows for $bad claim to be released builds but do not carry a 64-character sha256 of the "
                + "APK. Without the hash, 'version 0.1.x' does not identify any particular bytes.",
            bad.isEmpty(),
        )
    }

    @Test
    fun releaseNoteFileNamesMatchTheirOwnFirstLines() {
        val offenders = root.listFiles { f -> f.name.startsWith("RELEASE-") && f.name.endsWith(".md") }
            .orEmpty()
            .sortedBy { it.name }
            .filter { !it.readLines().firstOrNull().orEmpty().contains(it.name.removePrefix("RELEASE-").removeSuffix(".md")) }
            .map { it.name }
        assertTrue(
            "Release notes whose file name is not the version inside them: ${offenders.joinToString(", ")}. "
                + "A file named for one version that describes another is worse than no note at all.",
            offenders.isEmpty(),
        )
    }

    @Test
    fun versionOrderAndCodeOrderAgree() {
        // Zero-padded rather than a Triple: kotlin.Triple is not Comparable, so sortedBy cannot use one.
        fun key(v: String): String {
            val parts = v.removeSuffix("-alpha").removeSuffix(" test").split(".").map { it.toIntOrNull() ?: 0 }
            return "%3d-%3d-%3d".format(parts.getOrElse(0) { 0 }, parts.getOrElse(1) { 0 }, parts.getOrElse(2) { 0 })
        }
        val byVersion = ledger.sortedBy { key(it.version) }.map { it.code }
        val sorted = byVersion.sorted()
        assertEquals(
            "The ledger's version names and its versionCodes disagree about the order of the releases. " +
                "Sorted by version name the codes run $byVersion; the ledger has rows: " +
                ledger.joinToString(", ") { "${it.version} (${it.code})" },
            sorted, byVersion,
        )
        assertEquals(
            "Two ledger rows share one versionCode — that is the renumber accident in writing. Rows: " +
                ledger.joinToString(", ") { "${it.version} (${it.code})" },
            byVersion.toSet().size, byVersion.size,
        )
    }
}

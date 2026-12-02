package com.local.dose

/**
 * The release half of `DebugPill`. A test reminder with a hand-drawn tablet in it belongs to debug
 * builds, so the picture is in the debug source set and this build simply has none; `null` is how the
 * probe is told, in words, that it is being run against a build that never carried a test picture
 * rather than that the picture failed to read.
 *
 * The debug build compiles a different file with the same name, at `src/debug/java`, which is how a
 * debug-only resource stays out of a release without the probe needing to know which build it is in.
 */
internal object DebugPill {
    val raw: Int? = null

    /**
     * The release half of the stand-in camera file `--es test shot` asks for. A release carries no drawn
     * test picture and no invented camera frame either, and answers `null` - which the probe reports as
     * what it is, a build that never had the thing to test with, rather than a photograph that failed.
     */
    fun cameraFile(dest: java.io.File): java.io.File? = null

    /**
     * The release half of measuring a picture. Nothing in this build invents a camera file, so nothing
     * asks this to be read back; it answers in words that it was not able to look, rather than staying
     * silent and leaving a log line that reads like a clean result.
     */
    fun describeStored(bytes: ByteArray?): String =
        if (bytes == null) "nothing stored" else "this build has no way to look inside a picture"
}

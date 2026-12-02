// Lint asks for androidx.exifinterface instead of the framework's android.media.ExifInterface. The app
// proper carries the same exception at Photos.kt, for the same reason, and this file needs the tag for the
// same job: writing two notes into a file this code made a moment earlier.
@file:Suppress("ExifInterface")

package com.local.dose

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The picture `--es test pill` puts into a reminder: a tablet drawn by hand, in this build only, so
 * that a screenshot of a test reminder can never be mistaken for somebody's real medication. It lives
 * in the debug source set, which is also why the probe reaches the image through this object instead of
 * naming `R.raw.pill_test` itself - the release build has no such resource, and a release that compiles
 * is the only kind of release worth building.
 */
internal object DebugPill {
    val raw: Int = R.raw.pill_test

    /** What [cameraFile] draws. Deliberately not square, so a quarter turn shows up in the numbers. */
    const val SHOT_WIDTH = 320
    const val SHOT_HEIGHT = 120

    /**
     * A file that behaves like one a phone camera has just written, for `--es test shot`: a JPEG of
     * [SHOT_WIDTH] x [SHOT_HEIGHT] pixels that carries a note saying it must be shown turned by 90
     * degrees, and a pair of coordinates - the two things this app promises a person in advance that it
     * throws away.
     *
     * Drawn here rather than taken with a camera, on purpose. Its size, its turn and its coordinates are
     * known before the test is run, so the test can state whether the stored picture still has them
     * instead of depending on what whatever camera app is installed on this phone happened to write that
     * day. Written to [dest], which the caller deletes.
     */
    fun cameraFile(dest: File): File? {
        val bitmap = Bitmap.createBitmap(SHOT_WIDTH, SHOT_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        // A dark band along the top, so the picture is not a flat field of white: something to be seen
        // in it, if a decoder ever hands back a blank image and passes a size check anyway.
        val paint = Paint().apply { color = Color.BLACK }
        canvas.drawRect(0f, 0f, SHOT_WIDTH.toFloat(), SHOT_HEIGHT / 6f, paint)
        val out = ByteArrayOutputStream()
        val compressed = bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        bitmap.recycle()
        if (!compressed) return null
        if (runCatching { dest.writeBytes(out.toByteArray()) }.isFailure) return null
        return runCatching {
            val exif = ExifInterface(dest.absolutePath)
            exif.setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_ROTATE_90.toString(),
            )
            // Coordinates, because the promise being tested is about the camera's notes and not only
            // about its size - and reading any of them back out of a stored picture is a failure nobody
            // has to interpret, since nothing else in this file could have put them there.
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, "42/1,0/1,0/1")
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            exif.saveAttributes()
            dest
        }.getOrNull()
    }

    /**
     * What a batch of picture bytes amounts to, in words where a broken promise reads as one: how many
     * bytes, how many pixels across, whether coordinates can still be read out of it, and whether being
     * turned the right way round is still only a note attached to it. `--es test shot` runs the camera's
     * own bytes and the bytes this app stores through here one after the other, so the two answers can be
     * read against each other and against what was written before the app was installed.
     */
    fun describeStored(bytes: ByteArray?): String {
        if (bytes == null) return "nothing stored"
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val notes = runCatching {
            val exif = ExifInterface(bytes.inputStream())
            val coords = exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE)
            val turn = exif.getAttribute(ExifInterface.TAG_ORIENTATION) ?: "none"
            if (coords == null) "no coordinates, turn note: $turn"
            else "COORDINATES STILL IN IT ($coords), turn note: $turn"
        }.getOrDefault("notes unreadable")
        return "${bytes.size} bytes, ${bounds.outWidth}x${bounds.outHeight}, $notes"
    }
}

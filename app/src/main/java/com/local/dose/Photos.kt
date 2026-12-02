// Lint asks for androidx.exifinterface instead of the framework's android.media.ExifInterface, and this
// app deliberately uses the framework one: it has been part of Android since API 24, this phone is on 35,
// and every new library is one more thing to download and to audit. The only thing read out of a picture
// here is a single number - how far to turn it - from a file this app wrote itself a moment ago.
@file:Suppress("ExifInterface")

package com.local.dose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * Photographs of pills: taking one, shrinking it, keeping it, and putting it where it will help.
 *
 * There are three things worth knowing about how this works, and all three are written here so the
 * next person to read this does not undo them by accident.
 *
 * **The camera's file is never kept.** A phone camera writes several megabytes, plus a block of
 * metadata holding the coordinates the shot was taken at, the moment, and the model of phone. This app
 * decodes the pixels and writes them out again as a plain JPEG, which drops that whole block - the
 * picture in the database knows nothing about where it was taken beyond what is visible in it.
 * Re-encoding is also the only safe way to handle rotation: a camera stores a landscape frame and
 * *notes* in the metadata that it should be displayed turned 90 degrees, so a viewer that ignores the
 * note shows someone's pills sideways. Here the turn is baked into the pixels instead.
 *
 * **The picture lives in active.db**, the store that opens with no fingerprint, because that is the
 * only store a reminder can read. [Active] documents why that is not a new concession; briefly, this
 * store already names the drug and the time, and a photograph is the same fact in another medium. It
 * sits inside the same encrypted file, on a phone that is itself encrypted, in an app with no network
 * permission and with backups turned off. A person who would rather not keep even that can decline to
 * take one, and every other part of the app is exactly as it was.
 *
 * **One picture, and only one, is read by an alarm.** A reminder about a single dose asks this store
 * for that dose's picture so it can be shown next to the ask - see [com.local.dose.Engine.postPrompt],
 * which keeps it to one dose and passes nothing when there is no picture. Notifier then shows it only
 * where a person can see it in private, and the lock screen gets the same words with no image. A
 * reminder that finds no picture is the ordinary case, never an error.
 */
internal object PillPhotos {

    /** The medication's own picture: the one every time of day falls back to. See [Schema.PHOTO]. */
    const val MED_SLOT = 0

    /** The slot for the picture of the dose at that minute of the day. */
    fun slotOf(minuteOfDay: Int): Int = minuteOfDay.coerceIn(0, 24 * 60 - 1) + 1

    /** How big a picture of a pill is allowed to be. Detail below this is the edge of a tablet. */
    private const val MAX_EDGE = 1024
    private const val QUALITY = 82

    /** A camera file bigger than this is not a photo of a pill; refuse it instead of dying on it. */
    private const val MAX_INPUT_BYTES = 64L * 1024 * 1024

    /**
     * Decoded pictures currently on screen, by what they are pictures of. Twelve megabytes of bitmap is
     * a handful of thumbnails; the files themselves are tens of kilobytes and stay in the database, so
     * this only ever saves a decode - it is never the only copy of anything.
     */
    private val shown = object : LruCache<String, ImageBitmap>(12 * 1024 * 1024) {
        // Four bytes a pixel: a decoded picture is ARGB_8888, and a budget needs a real number of
        // bytes in it rather than a count of entries - 1024x1024 is four megabytes, and a thumbnail is
        // a sixteenth of that, which is the difference between this cache holding three pictures and
        // holding thirty.
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.width * value.height * 4
    }

    /**
     * Bumped whenever a picture changes, so every thumbnail on screen looks again. Compose has no other
     * way to know that a row it already drew now points at different bytes, and threading a version
     * number through four call sites would be one more thing to forget.
     */
    val revision = mutableIntStateOf(0)

    /** Where a picture being taken but not yet saved sits: the app's private cache directory. */
    private fun drafts(context: Context): File = File(context.cacheDir, "shots").apply { mkdirs() }

    /** A picture taken but not saved, and where the camera was told to put it. */
    class Draft(val file: File, val uri: Uri) {
        val path: String get() = file.absolutePath

        /** A draft that came back with nothing in it is not a photograph, and is not kept as one. */
        fun isEmpty(): Boolean = !file.isFile || file.length() <= 0L

        fun discard() {
            runCatching { file.delete() }
            PillPhotos.forgetDraft(path)
        }
    }

    /**
     * Somewhere for the camera to write, and the content:// address to hand it. The camera is a
     * different app - on GrapheneOS a deliberately sandboxed one - so it cannot be given a file path;
     * it gets this address, which the system lets it write to for the length of one result.
     *
     * Old drafts are cleared on the way past: an unedited camera frame is the largest single thing
     * this app can write, and the one thing least worth leaving behind.
     */
    fun newDraft(context: Context): Draft {
        val dir = drafts(context)
        val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        runCatching {
            dir.listFiles()?.forEach {
                if (it.lastModified() < cutoff) {
                    it.delete()
                    prepared.remove(it.absolutePath)
                }
            }
        }
        val file = File(dir, "shot-${System.currentTimeMillis()}.jpg")
        runCatching { file.createNewFile() }
        return Draft(file, uri(context, file))
    }

    fun uri(context: Context, file: File): Uri = FileProvider.getUriForFile(
        context, "${context.packageName}.fileprovider", file,
    )

    /**
     * Turn the camera's file into the picture this app keeps: upright, at most [MAX_EDGE] pixels along
     * the long edge, re-encoded as JPEG so none of the camera's metadata survives. Null when the file
     * cannot be read as an image, which the caller reports rather than saves. Call off the main thread
     * - a camera's full frame is not a small piece of work.
     */
    fun prepare(file: File): ByteArray? {
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_INPUT_BYTES) return null
        val path = file.absolutePath
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var step = BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply { inSampleSize = sampleFor(bounds.outWidth, bounds.outHeight) },
        ) ?: return null

        val longest = maxOf(step.width, step.height)
        if (longest > MAX_EDGE) {
            val ratio = MAX_EDGE.toFloat() / longest
            step = replace(step, Matrix().apply { postScale(ratio, ratio) })
        }
        val degrees = degrees(file)
        if (degrees != 0) step = replace(step, Matrix().apply { postRotate(degrees.toFloat()) })

        return try {
            val out = ByteArrayOutputStream()
            if (!step.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)) null else out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            step.recycle()
        }
    }

    /**
     * Draft files that hold a picture this app made, by path - as opposed to draft files that still
     * hold the camera's own frame. Nothing about a draft can be inferred from the file: until
     * [writePrepared] has run, those bytes are bigger, they carry the camera's metadata, and they are
     * not upright. The one button that commits a picture can be pressed at any moment, so which of the
     * two states a draft is in has to be recorded rather than assumed.
     */
    private val prepared = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Whether the draft at [path] holds bytes this app would be willing to keep. */
    fun isReady(path: String): Boolean = prepared.contains(path)

    /**
     * [prepare], and leave the picture it made in the draft's place. After this the only bytes under
     * that path are bytes this app would be willing to store, which is what lets the preview, the
     * reminder and Save itself all read the same file without any of them having to know what the
     * camera wrote there.
     *
     * The new bytes go to a second file and are then moved over the first, because a move is one step:
     * somebody reading the draft while this happens sees the camera's frame whole or this app's picture
     * whole, and never half a JPEG. Null if the file is not a picture, or if the picture could not be
     * written - in both cases leaving the draft for the caller to throw away, so nothing half-made is
     * ever offered as a photograph. Call off the main thread.
     */
    fun writePrepared(file: File): ByteArray? {
        val bytes = prepare(file) ?: return null
        // A name of its own each time, and not a fixed `.ready` beside the file. The work is started from
        // the screen, and the screen can start it twice on the way through a rotation; two runs sharing
        // one temporary file can leave half of one picture and half of the other in it, whereas two runs
        // each with their own can only disagree about which finished picture wins the rename - and both of
        // those are whole pictures. Anything a crash leaves behind here is swept by the same 24-hour
        // clear that takes the drafts themselves.
        val out = File(file.parentFile, "${file.name}.ready-${System.nanoTime()}")
        // android.system.Os rather than File.renameTo because the question here is precisely whether the
        // replacement is a single step, and this is the rename that is documented as one - and that one
        // takes paths.
        val moved = runCatching {
            out.writeBytes(bytes)
            android.system.Os.rename(out.absolutePath, file.absolutePath)
        }.isSuccess
        if (!moved) {
            runCatching { out.delete() }
            return null
        }
        // Both the mark and the bump: every card on screen showing this draft has to look again, because
        // what is behind it has just changed from the camera's frame to this app's picture of it.
        prepared.add(file.absolutePath)
        revision.intValue = revision.intValue + 1
        return bytes
    }

    /**
     * The bytes to keep for a draft, and never anything else. In the ordinary case the camera's frame was
     * turned into a picture the moment it arrived and this is a lookup. It is not safe to assume that:
     * a phone that put this app away in the middle of that work comes back holding the camera's file,
     * with the mark of what has been done to it gone along with the process. So the work is done here if
     * it has not been done - a second or so on a full-size frame, once, and the editor holds the button
     * that would need it until it is over. The alternative, believing the file had already been dealt
     * with, is a several-megabyte picture in the reminder store with the camera's coordinates still
     * written into it, which is the one thing this feature promises somebody reading about it in advance.
     */
    fun pictureForDraft(path: String): ByteArray? =
        if (isReady(path)) draftBytes(path) else prepare(File(path))

    /**
     * How much smaller the decoder may make the picture before handing it over, in powers of two,
     * which is what it does cheaply: it skips whole blocks of the JPEG instead of reading them. Chosen
     * so the result is still at least [MAX_EDGE] across, because shrinking further here would throw
     * away exactly the detail this feature exists to keep.
     */
    private fun sampleFor(width: Int, height: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= MAX_EDGE && height / (sample * 2) >= MAX_EDGE) sample *= 2
        return sample
    }

    /** A transformed copy of [src], with [src] released the moment the copy exists. */
    private fun replace(src: Bitmap, matrix: Matrix): Bitmap {
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        if (out !== src) src.recycle()
        return out
    }

    /**
     * How far the camera says the picture must be turned to be seen upright. Pictures of pills held
     * over a counter are mostly portrait, and a camera rotates nothing: it writes a landscape frame
     * plus this number.
     */
    private fun degrees(file: File): Int = runCatching {
        when (ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL,
        )) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }.getOrDefault(0)

    /**
     * The bytes in a draft file, whatever they are. Both callers check [isReady] first: only ever ask
     * this about a draft this app has already written a picture into.
     */
    fun draftBytes(path: String): ByteArray? = runCatching {
        val f = File(path)
        if (f.isFile && f.length() in 1L..MAX_INPUT_BYTES) f.readBytes() else null
    }.getOrNull()

    /** A picture this app stored, decoded and cached - or null when there is none. Off the UI thread. */
    suspend fun image(medId: Long, slot: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        val key = "p$medId:$slot"
        shown.get(key) ?: run {
            val bytes = App.active.photo(medId, slot) ?: return@withContext null
            decode(bytes)?.also { shown.put(key, it) }
        }
    }

    /** As [image], for a dose: that time's own picture if there is one, otherwise the medication's. */
    suspend fun imageForDose(medId: Long, minuteOfDay: Int): ImageBitmap? =
        image(medId, slotOf(minuteOfDay)) ?: image(medId, MED_SLOT)

    /**
     * A draft taken but not saved, so the editor can show precisely what is waiting for Save - and
     * nothing at all while the camera's frame is still being turned into that picture. Showing the
     * camera's frame would be a lie about what Save keeps, and an editor drawing a full-size frame from
     * a modern phone camera is asking for a picture far bigger than this screen has room for.
     */
    suspend fun imageOfDraft(path: String): ImageBitmap? = withContext(Dispatchers.IO) {
        if (!isReady(path)) return@withContext null
        val key = "d$path"
        shown.get(key) ?: run {
            val bytes = draftBytes(path) ?: return@withContext null
            decode(bytes)?.also { shown.put(key, it) }
        }
    }

    /**
     * Drop a cached picture so the next look goes back to the database. Only the decoded copy is
     * dropped; the picture itself is untouched, and removing one goes through [Active.deletePhoto].
     * A thumbnail still showing a pill the person has just replaced is worse than no thumbnail.
     */
    fun forget(medId: Long, slot: Int) {
        shown.remove("p$medId:$slot")
        revision.intValue = revision.intValue + 1
    }

    /**
     * Drop every cached picture of one medication, its own and each time's. The rows have gone from
     * the store, so the decoded copies must not outlive them: a phone whose process happened to stay
     * alive would otherwise go on drawing a stranger's pills beside a medication that no longer
     * exists, and on the delete screen of all places. [Active.deletePhotos] calls this; no screen has
     * to remember to.
     */
    fun forgetMed(medId: Long) {
        // The colon is what makes this safe: the key is "p<id>:<slot>", so evicting medication 12
        // cannot catch medication 123.
        val prefix = "p$medId:"
        shown.snapshot().keys.filter { it.startsWith(prefix) }.forEach { shown.remove(it) }
        revision.intValue = revision.intValue + 1
    }

    fun forgetDraft(path: String) {
        shown.remove("d$path")
        // A path this app will never write a picture to again. Both this and the sweep in [newDraft] are
        // what keep that record the size of the drafts actually on the phone.
        prepared.remove(path)
        revision.intValue = revision.intValue + 1
    }

    /**
     * Delete a draft for good: the person pressed Save, or pressed Cancel, or closed the sheet. The
     * unedited camera frame is the one picture this app holds that is worth several megabytes, so it is
     * thrown away as soon as it has been read - even though the folder it sits in is one Android may
     * empty by itself.
     */
    fun discardDraft(path: String?) {
        if (path == null) return
        runCatching { File(path).delete() }
        forgetDraft(path)
    }

    private fun decode(bytes: ByteArray): ImageBitmap? = runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()

    /** The minute of the day a dose is due at, on the same clock the person is reading. */
    fun minuteOf(instantMillis: Long): Int = with(
        Instant.ofEpochMilli(instantMillis).atZone(ZoneId.systemDefault()).toLocalTime()
    ) {
        hour * 60 + minute
    }
}

/**
 * What was decided about photographs in the medication editor, carried to the same tap as Save and not
 * applied a moment earlier.
 *
 * Pictures follow the rule that sheet already keeps - *nothing has changed on the phone until you
 * press Save* - which is why taking or removing one sits as a draft until the button is pressed. It
 * would be easy to write a picture the instant the camera hands it back, and it would be wrong: Cancel
 * means Cancel, and the picture of wrong pills left sitting on the reminder that asks someone to take
 * their medicine is not a harmless leftover.
 */
internal class PhotoEdit(
    private val slot: Int,
    private val draftPath: String?,
    private val cleared: List<Int>,
    private val moved: List<Pair<Int, Int>> = emptyList(),
) {
    /**
     * Write those decisions to the store. Only ever called from Save, in the same breath as the name
     * and the times are written, so the one button does everything the sheet promised.
     *
     * Nothing in here goes anywhere near the schedule tables. A picture is a separate thing, in its own
     * table, and can be taken away or replaced on its own - a person correcting a photograph of a pill
     * should not have to go anywhere near the times, and does not.
     */
    fun apply(medId: Long) {
        // A picture is filed under a time of day, so a time that has been moved has to have its picture
        // carried across, or the reminder for the new hour would show nothing and an old drawer would
        // keep a picture nothing points at any more.
        //
        // Every move is read out of the store before any of them is written. Doing them one at a time,
        // in the order the times happen to be listed, loses a photograph in the one case that matters:
        // somebody putting a whole afternoon later presses Save once with two moves in it, 8 -> 9 and
        // 9 -> 10, and the first of those would otherwise copy the eight o'clock picture over the nine
        // o'clock one a moment before that one is needed. Reading first and writing afterwards means
        // each picture follows the time it belongs to, however many times were moved together.
        val moves = moved.filter { (from, to) ->
            from != to && from !in cleared && to !in cleared && !(to == slot && draftPath != null)
        }
        val carried = moves.mapNotNull { (from, to) -> App.active.photo(medId, from)?.let { to to it } }
        moves.forEach { (from, _) -> App.active.deletePhoto(medId, from) }
        carried.forEach { (to, bytes) -> App.active.setPhoto(medId, to, bytes) }
        (moves.map { it.first } + moves.map { it.second }).forEach { PillPhotos.forget(medId, it) }
        cleared.filterNot { it == slot && draftPath != null }.forEach {
            App.active.deletePhoto(medId, it)
            PillPhotos.forget(medId, it)
        }
        val path = draftPath ?: return
        // Always a picture this app made, never the camera's file, whatever stage that file has got to.
        // See PillPhotos.pictureForDraft for why this is asked for rather than trusted.
        val bytes = PillPhotos.pictureForDraft(path)
        // Whatever happened, the draft is finished with: a picture this app did not keep should not be
        // lying around in a folder under its name. A draft with nothing readable in it writes nothing
        // at all - the editor has already said so at the moment it happened, where a person can act
        // on it, rather than here.
        PillPhotos.discardDraft(path)
        if (bytes == null) return
        App.active.setPhoto(medId, slot, bytes)
        PillPhotos.forget(medId, slot)
    }
}

/**
 * The picture of one medication, or of one time of day, at whatever size the card can spare.
 *
 * Loads itself rather than being handed bytes: the caller is a card in a list, and a list that blocks
 * on decoding a JPEG is a list that stutters. It draws *nothing* while it has nothing - including when
 * the answer turns out to be that no picture was ever taken - so a medication with no photo looks
 * exactly as it did before this feature existed.
 */
@Composable
internal fun PillPhoto(
    medId: Long,
    slot: Int,
    size: Dp,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    val revision = PillPhotos.revision.intValue
    var picture by remember(medId, slot) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(medId, slot, revision) { picture = PillPhotos.image(medId, slot) }
    val bitmap = picture ?: return
    Image(
        bitmap = bitmap,
        contentDescription = contentDescription,
        modifier = modifier.size(size).clip(RoundedCornerShape(10.dp)),
    )
}

/**
 * The picture belonging to a dose. A dose with a clock time wears the picture taken for that time,
 * falling back to the medication's own. The after-wake bundle has no clock time of its own in any
 * meaningful sense - it happens an hour after the phone was first picked up, so its minute is an
 * accident - and so it always wears the medication's picture.
 */
@Composable
internal fun PillPhotoForDose(row: DueRow, size: Dp, modifier: Modifier = Modifier) {
    val revision = PillPhotos.revision.intValue
    val minute = PillPhotos.minuteOf(row.dueAt)
    val wake = row.kind == Kind.WAKE
    var picture by remember(row.medId, minute, wake) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(row.medId, minute, wake, revision) {
        picture = if (wake) PillPhotos.image(row.medId, PillPhotos.MED_SLOT)
        else PillPhotos.imageForDose(row.medId, minute)
    }
    val bitmap = picture ?: return
    Image(
        bitmap = bitmap,
        // Naming the time and not just the medication, because on a list of doses the same medication
        // can appear twice with two different pictures - "a photo of metformin" said into a phone
        // against an 8am row tells a person nothing about whether they are hearing about the 8am pill
        // or the 9pm one. The list reads the doses in the same order, so this matches what is in front
        // of them.
        contentDescription = if (wake) {
            "a photo of ${row.medName}"
        } else {
            "the photo of ${row.medName} for ${fmtHourMinute(minute / 60, minute % 60)}"
        },
        modifier = modifier.size(size).clip(RoundedCornerShape(10.dp)),
    )
}

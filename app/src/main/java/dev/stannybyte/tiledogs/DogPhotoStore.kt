package dev.stannybyte.tiledogs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import kotlin.math.roundToInt

/** UUIDs determine private file paths; picker URI/display name never does. */
internal object ProfileId {
    private val canonical = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    fun isValid(value: String): Boolean = canonical.matches(value)
    fun requireValid(value: String): String = value.also {
        require(isValid(it)) { "Invalid profile identifier" }
    }
    fun create(): String = UUID.randomUUID().toString()
}

/** Header-only limits before attempting image decode. */
internal object PhotoGeometry {
    const val MAX_EDGE = 768
    const val MAX_SOURCE_EDGE = 30_000
    // Include normal 200 MP phone photos while bounding pathological headers.
    const val MAX_SOURCE_PIXELS = 250_000_000L
    data class Size(val width: Int, val height: Int)
    fun fit(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Size {
        require(width in 1..MAX_SOURCE_EDGE && height in 1..MAX_SOURCE_EDGE &&
            width.toLong() * height <= MAX_SOURCE_PIXELS && maxEdge in 1..MAX_EDGE) {
            "Unsupported photo dimensions"
        }
        val scale = (maxEdge.toDouble() / maxOf(width, height)).coerceAtMost(1.0)
        return Size((width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1))
    }
}

/**
 * Local no-backup photo storage. The encrypted collar vault is the only source
 * of truth for the current revision. Write a new revision first, atomically
 * commit its vault pointer, then remove obsolete revisions. An interrupted
 * write cannot destroy a previously committed photo. Orphans are cleaned on a
 * later repository read. No original URI, metadata, account or grant is stored.
 */
internal class DogPhotoStore(context: Context) {
    private val context = context.applicationContext
    private val directory = File(context.noBackupFilesDir, "dog-photos")

    /** Resolve the system Photo Picker's temporary content URI exactly once. */
    fun prepare(uri: Uri): ByteArray {
        if (uri.scheme != "content") throw OperationFailure("Choose a photo with the system photo picker", "PHOTO_UNSUPPORTED")
        var bitmap: Bitmap? = null
        try {
            val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                val size = PhotoGeometry.fit(info.size.width, info.size.height)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSize(size.width, size.height)
                decoder.setOnPartialImageListener { false }
            }
            bitmap = decoded
            return encodeBitmap(decoded)
        } catch (_: IOException) {
            throw OperationFailure("Couldn't open that photo. Choose another.", "PHOTO_UNREADABLE")
        } catch (_: SecurityException) {
            throw OperationFailure("Photo access expired. Select it again.", "PHOTO_ACCESS")
        } catch (_: IllegalArgumentException) {
            throw OperationFailure("This photo isn't supported. Choose another.", "PHOTO_UNSUPPORTED")
        } catch (_: OutOfMemoryError) {
            throw OperationFailure("That photo is too large. Choose a smaller one.", "PHOTO_TOO_LARGE")
        } finally {
            bitmap?.recycle()
        }
    }

    /** Also used by synthetic instrumentation fixtures. No source metadata survives JPEG encoding. */
    internal fun encodeBitmap(source: Bitmap): ByteArray {
        val size = PhotoGeometry.fit(source.width, source.height)
        val scaled = if (size.width == source.width && size.height == source.height) source
            else Bitmap.createScaledBitmap(source, size.width, size.height, true)
        try {
            for (quality in listOf(87, 76, 64, 48)) {
                val output = BoundedOutput(MAX_ENCODED_BYTES)
                val success = try { scaled.compress(Bitmap.CompressFormat.JPEG, quality, output) }
                    catch (_: IOException) { false }
                if (success && !output.overflowed && output.size > 0) return output.bytes()
            }
            throw OperationFailure("Couldn't reduce that photo. Choose another.", "PHOTO_TOO_LARGE")
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }

    /** Write to a fresh revision under the selected stable dog UUID. */
    @Synchronized
    fun write(dogId: String, revision: String, encoded: ByteArray) {
        require(encoded.size in 4..MAX_ENCODED_BYTES)
        val file = target(dogId, revision, create = true)
        check(!file.exists() && !File(file.path + ".bak").exists() && !File(file.path + ".new").exists()) {
            "Photo revision already exists"
        }
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(encoded)
            // AtomicFile.finishWrite fsyncs and atomically renames the new file.
            atomic.finishWrite(stream)
            check(file.isFile && file.length() == encoded.size.toLong() &&
                atomic.openRead().use { it.readNBytes(MAX_ENCODED_BYTES + 1).contentEquals(encoded) }) {
                "Photo commit failed"
            }
        } catch (_: Exception) {
            runCatching { atomic.failWrite(stream) }
            // A failed, unreferenced revision may safely be discarded.
            runCatching { atomic.delete() }
            throw OperationFailure("Couldn't save that photo.", "PHOTO_WRITE_FAILED")
        }
    }

    /** Return decoded bounded bitmap or absent/corrupt placeholder. Never expose a raw local path. */
    @Synchronized
    fun load(dogId: String, revision: String): Bitmap? {
        return try {
            val file = target(dogId, revision, create = false)
            if (!file.exists() && !File(file.path + ".bak").exists()) return null
            val encoded = AtomicFile(file).openRead().use { it.readNBytes(MAX_ENCODED_BYTES + 1) }
            if (encoded.size !in 4..MAX_ENCODED_BYTES) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
            if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..PhotoGeometry.MAX_EDGE ||
                bounds.outHeight !in 1..PhotoGeometry.MAX_EDGE) return null
            BitmapFactory.decodeByteArray(encoded, 0, encoded.size)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    @Synchronized
    fun discard(dogId: String, revision: String) {
        // Known revision only. Do not follow links or touch other app files.
        runCatching { AtomicFile(target(dogId, revision, create = false)).delete() }
    }

    /**
     * Called while the vault's mutation monitor is held. Only canonical,
     * app-owned UUID directories and revision JPEGs are eligible for cleanup.
     * An interrupted commit leaves harmless private orphans to retry here.
     */
    @Synchronized
    fun prune(referenced: Map<String, String?>) {
        if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) return
        directory.listFiles()?.forEach dogLoop@ { dogDir ->
            if (!ProfileId.isValid(dogDir.name) || !dogDir.isDirectory ||
                Files.isSymbolicLink(dogDir.toPath())) return@dogLoop
            val keep = referenced[dogDir.name]?.takeIf(ProfileId::isValid)
            dogDir.listFiles()?.forEach fileLoop@ { file ->
                // AtomicFile companion suffixes belong to the same revision.
                val base = file.name.removeSuffix(".bak").removeSuffix(".new")
                val revision = base.removeSuffix(".jpg")
                if (base != revision + ".jpg" || !ProfileId.isValid(revision) ||
                    revision == keep || file.isDirectory || Files.isSymbolicLink(file.toPath())) return@fileLoop
                runCatching { file.delete() }
            }
            if (dogDir.list()?.isEmpty() == true) runCatching { dogDir.delete() }
        }
    }

    private fun target(dogId: String, revision: String, create: Boolean): File {
        ProfileId.requireValid(dogId)
        ProfileId.requireValid(revision)
        if (create && !directory.isDirectory) check(directory.mkdir()) { "Photo storage unavailable" }
        check(!Files.isSymbolicLink(directory.toPath())) { "Invalid photo storage" }
        val dogDirectory = File(directory, dogId)
        if (create && !dogDirectory.isDirectory) check(dogDirectory.mkdir()) { "Photo storage unavailable" }
        check(!Files.isSymbolicLink(dogDirectory.toPath())) { "Invalid photo storage" }
        val file = File(dogDirectory, "$revision.jpg")
        check(listOf(file, File(file.path + ".new"), File(file.path + ".bak")).none {
            Files.isSymbolicLink(it.toPath())
        }) { "Invalid photo storage" }
        return file
    }

    private class BoundedOutput(private val limit: Int) : OutputStream() {
        private val bytes = ByteArrayOutputStream()
        var overflowed = false
            private set
        val size: Int get() = bytes.size()
        override fun write(value: Int) {
            reserve(1)
            bytes.write(value)
        }
        override fun write(source: ByteArray, offset: Int, length: Int) {
            reserve(length)
            bytes.write(source, offset, length)
        }
        private fun reserve(length: Int) {
            if (length < 0 || length > limit - bytes.size()) {
                overflowed = true
                throw IOException("Photo exceeds private storage limit")
            }
        }
        fun bytes(): ByteArray = bytes.toByteArray()
    }

    companion object {
        const val MAX_ENCODED_BYTES = 512 * 1024
    }
}

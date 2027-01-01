package dev.stannybyte.tiledogs

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Optional owner-authored "If found" contact note and its local-only QR.
 * The QR payload is exactly the cleaned owner note: no tracker ID, transport
 * ID, key, account email, location, name or other vault data is added.
 * Nothing here uses the network or shares anything.
 */
internal object OwnerCard {
    const val LABEL = "Tag Finder owner note — not Tile Lost & Found registry"
    const val MAX_NOTE_LENGTH = 200
    const val DISCLAIMER = "Optional note stored only on this phone. The QR contains only your note. " +
        "It does not notify you if found, upload location, or replace any official Tile QR or Tile Lost & Found registry."

    private val MARGIN = 4

    /** Clean display/storage text. Blank input (or null) clears the note. */
    fun normalizeNote(raw: String?): String? {
        if (raw == null) return null
        val cleaned = buildString {
            raw.replace("\r\n", "\n").replace('\r', '\n').forEach { c ->
                when {
                    c == '\n' || c == '\u2028' || c == '\u2029' -> append('\n')
                    c == '\t' -> append(' ')
                    c == '\uFEFF' -> Unit
                    Character.isISOControl(c) -> Unit
                    else -> append(c)
                }
            }
        }.lines().joinToString("\n") { it.trim() }.trim()
        return cleaned.ifEmpty { null }
    }

    /** Bounded Unicode code-point count so emoji are never split or double-counted. */
    fun lengthOf(text: String): Int = text.codePointCount(0, text.length)

    fun limitInput(raw: String): String {
        if (lengthOf(raw) <= MAX_NOTE_LENGTH) return raw
        val end = raw.offsetByCodePoints(0, MAX_NOTE_LENGTH)
        return raw.substring(0, end)
    }

    /** Returns null for an empty note, or cleaned text within the limit. */
    fun validatedNote(raw: String?): String? {
        val cleaned = normalizeNote(raw) ?: return null
        if (lengthOf(cleaned) > MAX_NOTE_LENGTH)
            throw OperationFailure("Keep the note to $MAX_NOTE_LENGTH characters.", "OWNER_NOTE_INVALID")
        return cleaned
    }

    fun isStoredNoteValid(note: String): Boolean =
        note.isNotBlank() && lengthOf(note) <= MAX_NOTE_LENGTH && normalizeNote(note) == note

    /** Exact QR text: only the owner-chosen contact note. */
    fun qrPayload(note: String): String =
        validatedNote(note) ?: throw OperationFailure("Write a contact note first.", "OWNER_NOTE_INVALID")

    /** Local, offline QR matrix generation (ZXing core, pure JVM). */
    fun matrix(note: String): BitMatrix {
        val payload = qrPayload(note)
        val hints: Map<EncodeHintType, Any> = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to MARGIN,
        )
        return QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 0, 0, hints)
    }

    fun shareText(note: String): String {
        val payload = qrPayload(note)
        return "If found\n\n$payload\n\n$LABEL\nThis card does not notify you if found, upload location, or replace any official Tile QR or Tile Lost & Found registry."
    }
}

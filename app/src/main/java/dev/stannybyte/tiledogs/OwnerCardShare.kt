package dev.stannybyte.tiledogs

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.core.content.FileProvider
import com.google.zxing.common.BitMatrix
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.max

/**
 * Renders the owner-only "If found" card as a PNG in private cache and builds
 * an Android share-sheet chooser. Nothing is shared until the owner explicitly
 * taps the share action. No tracker ID, key, location or account data is drawn.
 */
internal object OwnerCardShare {
    private const val DIR = "tag-finder-owner-card"
    private const val FILE = "if-found-card.png"
    private const val WIDTH = 900
    private const val PADDING = 56f
    private const val QR_MAX = 560
    private const val HEADING_LINE = 68f
    private const val LABEL_LINE = 36f
    private const val NOTE_LINE = 46f
    private const val FOOTER_LINE = 30f

    fun chooser(context: Context, note: String): Intent {
        val payload = OwnerCard.qrPayload(note)
        val bitmap = render(OwnerCard.matrix(payload), payload)
        try {
            val dir = File(context.cacheDir, DIR)
            check(dir.isDirectory || dir.mkdirs()) { "Owner card cache unavailable" }
            val file = File(dir, FILE)
            FileOutputStream(file).use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "Couldn't encode owner card" }
            }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".ownercard", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, OwnerCard.shareText(payload))
                putExtra(Intent.EXTRA_SUBJECT, "If found")
                clipData = ClipData.newUri(context.contentResolver, "If found card", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            return Intent.createChooser(send, "Share or save If found card")
        } finally {
            bitmap.recycle()
        }
    }

    internal fun render(matrix: BitMatrix, note: String): Bitmap {
        val headingPaint = paint(54f, Color.BLACK, Typeface.DEFAULT_BOLD)
        val labelPaint = paint(27f, Color.rgb(45, 45, 45), Typeface.DEFAULT_BOLD)
        val notePaint = paint(34f, Color.BLACK, Typeface.DEFAULT)
        val footerPaint = paint(22f, Color.rgb(90, 90, 90), Typeface.DEFAULT)
        val qrPaint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
        val contentWidth = WIDTH - PADDING * 2
        val labelLines = wrap(OwnerCard.LABEL, labelPaint, contentWidth)
        val noteLines = wrap(note, notePaint, contentWidth)
        val footerLines = wrap("Scan the QR code to read this note.", footerPaint, contentWidth)
        val module = max(1, QR_MAX / matrix.width)
        val qrPixels = module * matrix.width
        val height = ceil(
            PADDING * 2 + HEADING_LINE + labelLines.size * LABEL_LINE + 28f +
                qrPixels + 36f + noteLines.size * NOTE_LINE + 30f + footerLines.size * FOOTER_LINE
        ).toInt()
        val bitmap = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        var y = PADDING
        canvas.drawText("If found", PADDING, y + headingPaint.textSize, headingPaint)
        y += HEADING_LINE
        for (line in labelLines) {
            canvas.drawText(line, PADDING, y + labelPaint.textSize, labelPaint)
            y += LABEL_LINE
        }
        y += 28f
        val qrX = (WIDTH - qrPixels) / 2f
        for (row in 0 until matrix.height) {
            for (col in 0 until matrix.width) {
                if (matrix.get(col, row)) {
                    val left = qrX + col * module
                    val top = y + row * module
                    canvas.drawRect(left, top, left + module, top + module, qrPaint)
                }
            }
        }
        y += qrPixels + 36f
        for (line in noteLines) {
            canvas.drawText(line, PADDING, y + notePaint.textSize, notePaint)
            y += NOTE_LINE
        }
        y += 30f
        for (line in footerLines) {
            canvas.drawText(line, PADDING, y + footerPaint.textSize, footerPaint)
            y += FOOTER_LINE
        }
        return bitmap
    }

    private fun paint(size: Float, color: Int, typeface: Typeface) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        this.typeface = typeface
    }

    private fun wrap(text: String, paint: Paint, maxWidth: Float): List<String> {
        val lines = ArrayList<String>()
        for (paragraph in text.split('\n')) {
            if (paragraph.isEmpty()) {
                lines.add("")
                continue
            }
            val current = StringBuilder()
            for (word in paragraph.split(' ')) {
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (paint.measureText(candidate) <= maxWidth) {
                    current.setLength(0)
                    current.append(candidate)
                } else {
                    if (current.isNotEmpty()) {
                        lines.add(current.toString())
                        current.setLength(0)
                    }
                    var rest = word
                    while (rest.isNotEmpty() && paint.measureText(rest) > maxWidth) {
                        var count = paint.breakText(rest, true, maxWidth, null).coerceAtLeast(1)
                        if (count < rest.length && count > 0 && Character.isHighSurrogate(rest[count - 1])) count -= 1
                        if (count == 0) count = 1
                        lines.add(rest.substring(0, count))
                        rest = rest.substring(count)
                    }
                    current.append(rest)
                }
            }
            if (current.isNotEmpty() || lines.isEmpty()) lines.add(current.toString())
        }
        return lines
    }
}

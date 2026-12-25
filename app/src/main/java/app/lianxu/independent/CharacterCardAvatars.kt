package app.lianxu.independent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** Android bitmap utilities for safe metadata-free 512px avatar re-encoding and placeholder cards. */
internal object CharacterCardAvatars {
    const val MAX_SIDE = 512

    fun sanitizePng(rawBytes: ByteArray): ByteArray? {
        if (rawBytes.isEmpty() || rawBytes.size > CharacterCardCodec.MAX_PNG_BYTES) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w !in 1..CharacterCardCodec.MAX_DIMENSION || h !in 1..CharacterCardCodec.MAX_DIMENSION) return null
        if (w.toLong() * h.toLong() > CharacterCardCodec.MAX_PIXELS) return null
        var sample = 1
        while (max(w / sample, h / sample) > MAX_SIDE * 2) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(
            rawBytes,
            0,
            rawBytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: return null
        return try {
            val scale = minOf(1f, MAX_SIDE.toFloat() / max(decoded.width, decoded.height).toFloat())
            val outW = max(1, (decoded.width * scale).roundToInt())
            val outH = max(1, (decoded.height * scale).roundToInt())
            val resized = if (outW == decoded.width && outH == decoded.height) decoded
            else decoded.scale(outW, outH)
            try {
                ByteArrayOutputStream().use { out ->
                    resized.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                }
            } finally {
                if (resized !== decoded) resized.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }

    fun placeholderPng(name: String): ByteArray {
        val size = 512
        val bmp = createBitmap(size, size)
        return try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.rgb(0xF5, 0xEF, 0xE4))
            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(0xDF, 0xD4, 0xC1)
                style = Paint.Style.STROKE
                strokeWidth = 6f
            }
            canvas.drawRoundRect(24f, 24f, size - 24f, size - 24f, 64f, 64f, border)
            val initial = name.trim().firstOrNull()?.toString() ?: "角"
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(0x3B, 0x33, 0x2B)
                textSize = 210f
                typeface = Typeface.SERIF
                textAlign = Paint.Align.CENTER
            }
            val textBounds = Rect()
            textPaint.getTextBounds(initial, 0, initial.length, textBounds)
            val y = size / 2f - textBounds.exactCenterY()
            canvas.drawText(initial, size / 2f, y, textPaint)
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }
}

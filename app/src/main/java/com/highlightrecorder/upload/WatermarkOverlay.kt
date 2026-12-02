package com.highlightrecorder.upload

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint

/**
 * 生成用户名水印位图(白字+半透明+轻阴影),供 EglVideoBridge 以 2D 纹理叠加烧录。
 * 只生成一张小位图,逐帧叠加在 GL 里完成,不做 CPU 逐帧合成。
 */
object WatermarkOverlay {
    fun create(username: String, textPx: Float = 48f): Bitmap {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            alpha = 140
            textSize = textPx
            setShadowLayer(textPx * 0.12f, 0f, textPx * 0.04f, Color.argb(160, 0, 0, 0))
        }
        val text = username.ifBlank { "highlight" }
        val width = Math.ceil(paint.measureText(text).toDouble()).toInt() + (textPx * 0.6f).toInt()
        val height = (textPx * 1.6f).toInt()
        val bmp = Bitmap.createBitmap(maxOf(2, width), maxOf(2, height), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val baseline = height - (textPx * 0.45f)
        canvas.drawText(text, (textPx * 0.3f), baseline, paint)
        return bmp
    }
}

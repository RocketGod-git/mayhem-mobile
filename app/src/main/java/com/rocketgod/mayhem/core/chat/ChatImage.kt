package com.rocketgod.mayhem.core.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream

/** A picked photo made ready for Chat: upright, alpha flattened onto white, ≤800 px and ≤110 KB as JPEG. */
object ChatImage {
    /** (JPEG bytes, width, height), or null when the picture can't be read or won't shrink enough. */
    fun prepare(ctx: Context, uri: Uri): Triple<ByteArray, Int, Int>? {
        val src = decode(ctx, uri) ?: return null
        val flat = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(src, 0f, 0f, null) }
        if (src !== flat) src.recycle()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        return try {
            ChatLogic.shrink(flat.width, flat.height) { w, h, q ->
                val scaled = if (w == flat.width && h == flat.height) flat else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                    Canvas(b).drawBitmap(flat, null, android.graphics.Rect(0, 0, w, h), paint)
                }
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
                if (scaled !== flat) scaled.recycle()
                out.toByteArray()
            }
        } finally { flat.recycle() }
    }

    /** An avatar photo: the centered square, 160 px, flattened onto white, JPEG 80 down to 40 until it fits 60,000 base64 chars. */
    fun avatar(ctx: Context, uri: Uri): ByteArray? {
        val src = decode(ctx, uri) ?: return null
        val (x, y, side) = ChatLogic.centerSquare(src.width, src.height)
        val px = ChatLogic.AVATAR_PX
        val flat = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply {
            drawColor(Color.WHITE)
            drawBitmap(src, android.graphics.Rect(x, y, x + side, y + side), android.graphics.Rect(0, 0, px, px), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        src.recycle()
        return try {
            ChatLogic.avatarJpeg { q -> ByteArrayOutputStream().also { flat.compress(Bitmap.CompressFormat.JPEG, q, it) }.toByteArray() }?.second
        } finally { flat.recycle() }
    }

    /** Decoded about twice the target size (cheap on memory), turned upright. */
    private fun decode(ctx: Context, uri: Uri): Bitmap? = runCatching {
        val cr = ctx.contentResolver
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(cr, uri)) { dec, info, _ ->
                val long = maxOf(info.size.width, info.size.height)
                if (long > ChatLogic.PHOTO_MAX_SIDE * 2) {
                    val s = ChatLogic.PHOTO_MAX_SIDE * 2.0 / long
                    dec.setTargetSize(maxOf(1, (info.size.width * s).toInt()), maxOf(1, (info.size.height * s).toInt()))
                }
                dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= ChatLogic.PHOTO_MAX_SIDE * 2) sample *= 2
            val bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: return@runCatching null
            val deg = cr.openInputStream(uri)?.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f; ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f
                }
            } ?: 0f
            if (deg == 0f) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
        }
    }.getOrNull()
}

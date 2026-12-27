package com.mdmesh.core.kiosk

import android.graphics.BitmapFactory
import java.io.File
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import okio.buffer
import okio.source

private val PNG = "89504e470d0a1a0a".decodeHex()
private val JPEG = "ffd8ff".decodeHex()
private val RIFF = "RIFF".encodeUtf8()
private val WEBP = "WEBP".encodeUtf8()
private const val WEBP_OFFSET = 8L

/** Match the server's kiosk formats before asking Android for dimensions. Cache names have no image extension. */
fun readKioskImageBounds(file: File): BitmapFactory.Options? {
    if (!file.isFile) return null
    return file.source().buffer().use { source ->
        // rangeEquals peeks without consuming the bytes needed by BitmapFactory.
        val supported = source.rangeEquals(0, PNG) || source.rangeEquals(0, JPEG) ||
            (source.rangeEquals(0, RIFF) && source.rangeEquals(WEBP_OFFSET, WEBP))
        if (!supported) return@use null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(source.inputStream(), null, bounds)
        bounds.takeIf { it.outWidth > 0 && it.outHeight > 0 }
    }
}

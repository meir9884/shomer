package com.shomer.core.ota

import java.io.File
import java.io.InputStream

/**
 * Direct APK upload from the phone browser. Bytes go straight to disk in 64 KB chunks
 * so a 60–120 MB file never lands in the core heap.
 */
object OtaUpload {
    const val MAX_BYTES = 120L * 1024 * 1024
    const val CHUNK = 64 * 1024

    fun sizeOk(bytes: Long) = bytes in 1L..MAX_BYTES

    fun streamTo(input: InputStream, dest: File, length: Long, maxBytes: Long = MAX_BYTES): Long {
        if (!sizeOk(length) || length > maxBytes) throw IllegalArgumentException("גודל קובץ לא תקין")
        dest.parentFile?.mkdirs()
        val tmp = File(dest.path + ".part")
        tmp.delete()
        var got = 0L
        try {
            tmp.outputStream().use { out ->
                val buf = ByteArray(CHUNK)
                var left = length
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw IllegalStateException("ההעברה נקטעה")
                    got += n
                    left -= n
                    if (got > maxBytes) throw IllegalStateException("הקובץ גדול מדי")
                    out.write(buf, 0, n)
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            return got
        } catch (t: Throwable) {
            tmp.delete()
            dest.delete()
            throw t
        }
    }
}

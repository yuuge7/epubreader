package com.ebookreader.data.library

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * Copies [input] into [dest], reporting progress as a fraction of [totalBytes] when that
 * is known. Progress is reported once per whole percent, not per buffer, so a screen
 * showing it redraws a hundred times at most. Stops if the caller is cancelled.
 */
internal suspend fun copyWithProgress(
    input: InputStream,
    dest: File,
    totalBytes: Long,
    onProgress: (Float) -> Unit,
    /** Fed every byte copied, to know the file by its content. */
    digest: MessageDigest? = null,
) {
    dest.outputStream().use { output ->
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        var lastPercent = -1
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            digest?.update(buffer, 0, read)
            copied += read
            if (totalBytes > 0) {
                val percent = (copied * 100 / totalBytes).toInt().coerceIn(0, 100)
                if (percent != lastPercent) {
                    lastPercent = percent
                    onProgress(percent / 100f)
                }
            }
        }
    }
}

/** SHA-256 as lower-case hex. */
internal fun MessageDigest.hex(): String = digest().joinToString("") { "%02x".format(it) }

/** The SHA-256 of a file already on the device, for books imported before hashes were kept. */
internal fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.hex()
}

/**
 * All of the stream, refused past [limit]: what a zip entry unpacks to is anything its
 * author likes, whatever the archive itself weighs.
 */
internal fun InputStream.readAtMost(limit: Long): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = read(buffer)
        if (read < 0) return out.toByteArray()
        if (out.size() + read > limit) throw IllegalArgumentException("This file unpacks to more than ${limit shr 20} MB")
        out.write(buffer, 0, read)
    }
}

/**
 * [name] in at most [maxBytes] of UTF-8, its extension kept. A file name may take 255
 * bytes, which is 85 Chinese or 127 Cyrillic letters: titles get there.
 */
internal fun capFileName(name: String, maxBytes: Int = 200): String {
    if (name.toByteArray().size <= maxBytes) return name
    val ext = name.substringAfterLast('.', "").takeIf { it.length in 1..10 }?.let { ".$it" }.orEmpty()
    var end = name.length - ext.length
    val room = maxBytes - ext.toByteArray().size
    while (end > 0 && name.substring(0, end).toByteArray().size > room) end--
    if (end > 0 && name[end - 1].isHighSurrogate()) end--
    return name.substring(0, end).trimEnd() + ext
}

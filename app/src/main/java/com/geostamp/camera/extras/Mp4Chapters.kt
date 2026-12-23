package com.geostamp.camera.extras

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Adds chapter marks to a finished MP4 as a Nero `chpl` box in `moov/udta`, which VLC, mpv,
 * MPC and many other players show as chapters. Android's MediaMuxer can't write chapters.
 *
 * Only the `moov` box changes, so sample offsets stay valid: either `moov` is the last box in
 * the file and simply grows, or a `free` box right after it gives up the space. Otherwise the
 * file is left unchanged (the .tags.json file still has the tags).
 */
object Mp4Chapters {
    private const val TAG = "Mp4Chapters"

    private class Box(val type: String, val offset: Long, val size: Long, val headerSize: Int)

    /** [chapters] are (start in ms, title) pairs. Runs on the caller's (background) thread. */
    fun addTo(context: Context, uri: Uri, chapters: List<Pair<Long, String>>) {
        if (chapters.isEmpty()) return
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).channel.use { input ->
                    FileOutputStream(pfd.fileDescriptor).channel.use { output ->
                        val done = insert(input, output, buildChpl(chapters))
                        Log.i(TAG, if (done) "Added ${chapters.size} chapters" else "No room for chapters; left unchanged")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not add chapters", e)
        }
    }

    internal fun buildChpl(chapters: List<Pair<Long, String>>): ByteArray {
        val entries = chapters.take(255).map { (ms, title) ->
            val bytes = title.toByteArray(Charsets.UTF_8).let { if (it.size > 255) it.copyOf(255) else it }
            ms to bytes
        }
        val size = 8 + 4 + 4 + 1 + entries.sumOf { 8 + 1 + it.second.size }
        return ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(size)
            put("chpl".toByteArray(Charsets.US_ASCII))
            putInt(0x01000000) // version 1, flags 0
            putInt(0)
            put(entries.size.toByte())
            entries.forEach { (ms, bytes) ->
                putLong(ms * 10_000L) // 100 ns units
                put(bytes.size.toByte())
                put(bytes)
            }
        }.array()
    }

    private fun readBoxes(channel: FileChannel, start: Long, end: Long): List<Box> {
        val boxes = mutableListOf<Box>()
        var pos = start
        val header = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        while (pos + 8 <= end) {
            header.clear().limit(8)
            if (channel.read(header, pos) < 8) break
            header.flip()
            var size = header.int.toLong() and 0xFFFFFFFFL
            val type = String(ByteArray(4).also { header.get(it) }, Charsets.US_ASCII)
            var headerSize = 8
            if (size == 1L) {
                header.clear().limit(8)
                if (channel.read(header, pos + 8) < 8) break
                header.flip()
                size = header.long
                headerSize = 16
            } else if (size == 0L) {
                size = end - pos
            }
            if (size < headerSize || pos + size > end) break
            boxes += Box(type, pos, size, headerSize)
            pos += size
        }
        return boxes
    }

    private fun insert(input: FileChannel, output: FileChannel, chpl: ByteArray): Boolean {
        val fileSize = input.size()
        val top = readBoxes(input, 0, fileSize)
        val moovIndex = top.indexOfFirst { it.type == "moov" }
        if (moovIndex < 0) return false
        val moov = top[moovIndex]
        if (moov.headerSize != 8) return false
        val children = readBoxes(input, moov.offset + 8, moov.offset + moov.size)
        if (children.any { it.type == "udta" && readBoxes(input, it.offset + 8, it.offset + it.size).any { c -> c.type == "chpl" } }) {
            return true // already has chapters
        }
        val udta = children.firstOrNull { it.type == "udta" }?.takeIf { it.headerSize == 8 }

        // Bytes to add: the chpl box, inside a new udta box when there is none.
        val added = if (udta != null) chpl else {
            ByteBuffer.allocate(8 + chpl.size).order(ByteOrder.BIG_ENDIAN)
                .putInt(8 + chpl.size).put("udta".toByteArray(Charsets.US_ASCII)).put(chpl).array()
        }
        val n = added.size.toLong()
        val insertAt = udta?.let { it.offset + it.size } ?: (moov.offset + moov.size)
        val moovEnd = moov.offset + moov.size
        val next = top.getOrNull(moovIndex + 1)

        val freeAfter = when {
            next == null -> null
            next.type == "free" && next.headerSize == 8 && next.size - n >= 8 -> next
            else -> return false
        }

        // The rest of moov after the insertion point moves forward by n.
        val tail = ByteBuffer.allocate((moovEnd - insertAt).toInt())
        input.read(tail, insertAt)
        tail.flip()
        output.write(ByteBuffer.wrap(added), insertAt)
        output.write(tail, insertAt + n)
        if (freeAfter != null) {
            val freeHeader = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                .putInt((freeAfter.size - n).toInt()).put("free".toByteArray(Charsets.US_ASCII))
            freeHeader.flip()
            output.write(freeHeader, freeAfter.offset + n)
        }
        writeSize(output, moov.offset, moov.size + n)
        if (udta != null) writeSize(output, udta.offset, udta.size + n)
        output.force(true)
        return true
    }

    private fun writeSize(channel: FileChannel, offset: Long, size: Long) {
        val buffer = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(size.toInt())
        buffer.flip()
        channel.write(buffer, offset)
    }
}

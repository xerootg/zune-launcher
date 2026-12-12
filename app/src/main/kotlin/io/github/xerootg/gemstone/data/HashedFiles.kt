package io.github.xerootg.gemstone.data

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Small files kept in [dir] under a hash of what they stand for, so no file name says what was
 * browsed and nothing secret a key might hold reaches a name. Held to [limitBytes], the least
 * recently read going first. What cannot be read or written is simply not kept: these only save
 * asking again. Read and written off the main thread only.
 */
class HashedFiles(private val dir: File, private val limitBytes: Long) {
    private var trimmedAt = 0L
    private var written = 0L

    /** The bytes kept under [key], or null. */
    fun read(key: String): ByteArray? {
        val file = fileOf(key)
        return try {
            file.readBytes().also { file.setLastModified(System.currentTimeMillis()) }
        } catch (e: IOException) {
            null
        }
    }

    /** Keeps [bytes] under [key], whole or not at all. */
    fun write(key: String, bytes: ByteArray) {
        try {
            dir.mkdirs()
            val file = fileOf(key)
            // A file of its own for each write, so two writes of one key at once never mix.
            val part = File.createTempFile(file.name, PART, dir)
            try {
                part.writeBytes(bytes)
                if (!part.renameTo(file)) part.delete()
            } catch (e: IOException) {
                part.delete()
                throw e
            }
        } catch (e: IOException) {
            return
        }
        synchronized(this) {
            written += bytes.size
            if (written - trimmedAt < limitBytes / TRIM_EVERY) return
            trimmedAt = written
        }
        trim()
    }

    /** Lets what is kept under [key] go. */
    fun remove(key: String) {
        fileOf(key).delete()
    }

    /** Lets everything kept go. */
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    // Drops the least recently read until what is kept fits.
    internal fun trim() {
        // A file still being written is left alone; one left behind by a write cut short goes in time.
        val now = System.currentTimeMillis()
        val files = dir.listFiles()?.filter { it.isFile && !(it.name.endsWith(PART) && now - it.lastModified() < WRITING_MS) } ?: return
        var total = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= limitBytes) break
            total -= file.length()
            file.delete()
        }
    }

    private fun fileOf(key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return File(dir, hash.joinToString("") { "%02x".format(it) })
    }

    private companion object {
        const val PART = ".part"

        // Longer than any one write takes.
        const val WRITING_MS = 60_000L

        // Trimmed after each tenth of the limit written, not after every file.
        const val TRIM_EVERY = 10
    }
}

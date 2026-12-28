package com.backrecorderapp.testing

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import kotlin.concurrent.thread

/**
 * A named pipe in place of [file]: whoever reads it waits until [release] provides the content.
 */
internal class BlockedFile(val file: File) : AutoCloseable {
    private var writeEnd: FileDescriptor? = null

    var isReleased = false
        @Synchronized get
        private set

    init {
        file.parentFile?.mkdirs()
        file.delete()
        Os.mkfifo(file.absolutePath, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
    }

    /** Opening the write end without blocking succeeds only once a reader has the pipe open. */
    @Synchronized
    fun isBeingRead(): Boolean {
        if (writeEnd != null || isReleased) return true
        writeEnd = try {
            Os.open(file.absolutePath, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK, 0)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENXIO) throw e
            return false
        }
        return true
    }

    @Synchronized
    fun release(content: ByteArray) {
        if (isReleased) return
        isReleased = true
        val end = writeEnd ?: openWithoutReader()
        // An ordinary file from here on, or the next reader would wait on a pipe nobody feeds.
        // One the app has deleted meanwhile stays deleted.
        if (file.exists()) {
            val readable = File(file.path + ".released").apply { writeBytes(content) }
            check(readable.renameTo(file)) { "Could not replace the pipe" }
        }
        if (end != null) {
            Os.write(end, content, 0, content.size)
            Os.close(end)
        }
        writeEnd = null
    }

    /** Read-write never blocks. Null once the app has deleted the pipe, when nobody can open it. */
    private fun openWithoutReader(): FileDescriptor? =
        if (file.exists()) Os.open(file.absolutePath, OsConstants.O_RDWR, 0) else null

    /**
     * A screen that reads the file on the main thread would otherwise hang the whole test run
     * instead of failing this test.
     */
    fun releaseAfter(delayMs: Long, content: ByteArray) {
        thread(isDaemon = true) {
            Thread.sleep(delayMs)
            release(content)
        }
    }

    override fun close() = release(ByteArray(0))
}

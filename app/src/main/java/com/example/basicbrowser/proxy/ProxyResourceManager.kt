package com.example.basicbrowser.proxy

import android.util.Log
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates lifecycle-wide proxy resources for Stage 8 reliability:
 * - Tracks active upstream sockets (including TLS sockets) so [ProxyServer.stop]
 *   immediately unblocks all stalled upstream reads/handshakes.
 * - Routes temp-file creation to a configurable cache/temp directory.
 * - Sweeps orphaned `abs_*.tmp` files left behind by prior crashes or restarts.
 */
object ProxyResourceManager {

    private const val TAG = "ProxyResourceManager"

    @Volatile
    var tempDir: File? = null

    private val activeUpstreamSockets =
        Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

    fun trackUpstreamSocket(socket: Socket?) {
        if (socket != null) {
            activeUpstreamSockets.add(socket)
        }
    }

    fun untrackUpstreamSocket(socket: Socket?) {
        if (socket != null) {
            activeUpstreamSockets.remove(socket)
        }
    }

    fun getTrackedUpstreamSocketCount(): Int = activeUpstreamSockets.size

    fun closeAllUpstreamSockets() {
        val snapshot = activeUpstreamSockets.toList()
        activeUpstreamSockets.clear()
        for (sock in snapshot) {
            try {
                sock.close()
            } catch (_: IOException) {
            }
        }
    }

    /**
     * Creates a proxy temporary spool file in [tempDir] (when valid), or falls back
     * to the system default temp directory (`java.io.tmpdir`).
     */
    fun createTempFile(prefix: String): File {
        val dir = tempDir?.takeIf { it.exists() && it.isDirectory }
        return if (dir != null) {
            File.createTempFile(prefix, ".tmp", dir)
        } else {
            File.createTempFile(prefix, ".tmp")
        }
    }

    /**
     * Deletes orphaned `abs_*.tmp` spool files from [tempDir], `java.io.tmpdir`, and [extraDirs].
     * Safe to invoke during startup and after all workers have drained on shutdown.
     */
    fun cleanupOrphanedTempFiles(extraDirs: List<File> = emptyList()): Int {
        val dirs = LinkedHashSet<File>()
        tempDir?.let { dirs.add(it) }
        System.getProperty("java.io.tmpdir")?.let { dirs.add(File(it)) }
        dirs.addAll(extraDirs)

        var deletedCount = 0
        for (dir in dirs) {
            try {
                if (!dir.exists() || !dir.isDirectory) continue
                val files = dir.listFiles() ?: continue
                for (file in files) {
                    if (file.isFile && file.name.startsWith("abs_") && file.name.endsWith(".tmp")) {
                        if (file.delete()) {
                            deletedCount++
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error sweeping orphaned temp files in ${dir.absolutePath}: ${e.message}")
            }
        }
        if (deletedCount > 0) {
            Log.i(TAG, "Cleaned up $deletedCount orphaned proxy temp file(s)")
        }
        return deletedCount
    }
}

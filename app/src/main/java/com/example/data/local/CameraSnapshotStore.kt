package com.example.data.local

import java.io.File

/**
 * Keeps the most recent frame from each camera as a small JPEG, so a tile can show where the
 * camera was looking while its live stream connects.
 */
open class CameraSnapshotStore(private val directory: File) {

    open fun save(cameraId: String, jpeg: ByteArray) {
        directory.mkdirs()
        val target = fileFor(cameraId)
        // Write then rename, so a crash mid-write never leaves a truncated image behind.
        val temp = File(directory, "${target.name}.tmp")
        temp.writeBytes(jpeg)
        if (!temp.renameTo(target)) {
            temp.delete()
        }
    }

    open fun load(cameraId: String): ByteArray? = fileFor(cameraId).takeIf { it.isFile }?.readBytes()

    open fun clear() {
        directory.deleteRecursively()
    }

    private fun fileFor(cameraId: String): File {
        val safeName = cameraId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(directory, "$safeName.jpg")
    }
}

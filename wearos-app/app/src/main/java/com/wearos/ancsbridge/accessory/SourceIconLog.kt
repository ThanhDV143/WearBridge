package com.wearos.ancsbridge.accessory

import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal object SourceIconLog {
    private const val TAG = "WearBridgeIcon"
    private const val MAX_FILE_BYTES = 1024 * 1024

    // Serialize writes and let queued entries finish when the notification service stops.
    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    fun record(context: Context, source: String, status: String) {
        val message = "status=$status bundle=$source"
        val line = "${Instant.now()} $message\n"
        Log.i(TAG, message)
        val application = context.applicationContext
        writer.launch {
            try {
                val documents = application.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                    ?: throw IOException("App documents directory unavailable")
                append(File(documents, "WearBridgeLogs"), line)
            } catch (error: IOException) {
                Log.w(TAG, "Unable to save source icon log", error)
            }
        }
    }

    internal fun append(directory: File, line: String) {
        directory.mkdirs()
        val current = File(directory, "source-icons.log")
        val bytes = line.toByteArray(Charsets.UTF_8)
        if (current.length() + bytes.size > MAX_FILE_BYTES) {
            val previous = File(directory, "source-icons.previous.log")
            Files.move(current.toPath(), previous.toPath(), REPLACE_EXISTING)
        }
        current.appendBytes(bytes)
    }
}

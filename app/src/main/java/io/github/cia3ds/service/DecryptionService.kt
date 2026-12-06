package io.github.cia3ds.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.R
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.ui.MainActivity
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.NCSD_SPACE_HEADROOM_MULTIPLIER
import io.github.cia3ds.util.SPACE_HEADROOM_MULTIPLIER
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.checkFreeSpace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class DecryptionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var batchJob: Job? = null
    private val pendingTempFiles = mutableListOf<java.io.File>()

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    inner class LocalBinder : android.os.Binder() {
        val service: DecryptionService get() = this@DecryptionService
    }

    private val _state = MutableStateFlow<BatchState>(BatchState.Idle)
    val state: StateFlow<BatchState> = _state.asStateFlow()

    fun startBatch(items: List<BatchItem>, format: OutputFormat) {
        if (batchJob?.isActive == true) return
        startForegroundCompat(items.size, 0, 0)
        _state.value = BatchState.Running(0, items.size, "", emptyList(), emptyList())
        synchronized(pendingTempFiles) { pendingTempFiles.clear() }
        batchJob = scope.launch {
            val engine = Cia3ds.get(this@DecryptionService)
            val tmpRoot = cacheDir.resolve("cia3ds-zip-tmp").apply { mkdirs() }
            val results = mutableListOf<BatchResult>()
            var failed = 0
            LogStream.start(this@DecryptionService, append = false)
            LogStream.append("== batch start: ${items.size} item(s) ==")
            items.forEachIndexed { index, item ->
                LogStream.append("")
                LogStream.append("== batch item ${index + 1}/${items.size}: ${item.displayName} ==")
                val currentLog = mutableListOf<String>()
                var currentPercent = 0
                fun publish() {
                    _state.value = BatchState.Running(
                        index = index,
                        total = items.size,
                        currentName = item.displayName,
                        finishedSoFar = results.toList(),
                        currentLog = currentLog.toList(),
                        currentPercent = currentPercent,
                    )
                }
                publish()
                updateNotification(items.size, index, failed)

                var tempFile: java.io.File? = null
                val r = try {
                    val inputUri: Uri = when (val src = item.source) {
                        is BatchSource.Direct -> src.uri
                        is BatchSource.ZipEntry -> {
                            currentLog += "extracting ${src.entryName} from zip…"
                            LogStream.append("extracting ${src.entryName} from zip…")
                            publish()
                            val tmp = extractEntryToTemp(src.zipUri, src.entryName, tmpRoot)
                            if (tmp == null) {
                                results += BatchResult(
                                    item.displayName,
                                    DecryptResult.Failure("zip extract failed"),
                                    currentLog.toList(),
                                )
                                failed += 1
                                return@forEachIndexed
                            }
                            tempFile = tmp
                            synchronized(pendingTempFiles) { pendingTempFiles.add(tmp) }
                            Uri.fromFile(tmp)
                        }
                    }
                    fun logLine(line: String) {
                        currentLog += line
                        LogStream.append(line)
                        publish()
                    }

                    // Folder items: a header-only check lets us skip files that are
                    // already decrypted without creating (or copying into) an output.
                    val alreadyDecrypted = item.skipIfAlreadyDecrypted &&
                        engine.isAlreadyDecrypted(inputUri) == true
                    // An earlier run's output with this name, already decrypted:
                    // nothing to redo.
                    val doneOutput = if (alreadyDecrypted) null
                        else existingDecryptedOutput(engine, item.output, inputUri)
                    if (alreadyDecrypted) {
                        logLine("already decrypted; skipped (no output written)")
                        DecryptResult.AlreadyDecrypted
                    } else if (doneOutput != null) {
                        logLine("output \"$doneOutput\" already exists and is decrypted; skipped")
                        DecryptResult.AlreadyDecrypted
                    } else when (val space = checkFreeSpace(
                        this@DecryptionService,
                        item.inputSizeBytes,
                        item.output.spaceCheckUri,
                        spaceHeadroomMultiplier(item.displayName, format),
                    )) {
                        is SpaceCheckResult.Low -> {
                            val err = lowSpaceLogLine(item.inputSizeBytes, space.needed, space.available)
                            android.util.Log.e(TAG, err)
                            logLine("ERR: $err")
                            DecryptResult.Failure(
                                getString(
                                    R.string.space_low_error,
                                    io.github.cia3ds.util.formatBytes(item.inputSizeBytes),
                                    io.github.cia3ds.util.formatBytes(space.needed),
                                    io.github.cia3ds.util.formatBytes(space.available),
                                )
                            )
                        }
                        else -> {
                            if (space is SpaceCheckResult.Ok) {
                                val msg = lowSpaceLogLine(item.inputSizeBytes, space.needed, space.available).replace("failed", "ok")
                                android.util.Log.i(TAG, msg)
                                LogStream.append(msg)
                            } else {
                                val msg = "space preflight unknown: inputBytes=${item.inputSizeBytes}"
                                android.util.Log.w(TAG, msg)
                                LogStream.append(msg)
                            }
                            when (val out = resolveOutput(item.output, inputUri)) {
                                is OutputResolution.Error -> {
                                    logLine("ERR: ${out.message}")
                                    DecryptResult.Failure(out.message)
                                }
                                is OutputResolution.Ready -> {
                                    val result = runCatching {
                                        engine.decrypt(
                                            input = inputUri,
                                            output = out.uri,
                                            format = format,
                                            originalName = item.displayName,
                                            progressEmit = { pct, _ ->
                                                currentPercent = pct
                                                publish()
                                            },
                                            logEmit = { line ->
                                                currentLog += line
                                                if (currentLog.size > MAX_PER_FILE_LOG) currentLog.removeAt(0)
                                                publish()
                                            },
                                        )
                                    }.getOrElse { DecryptResult.Failure(it.message ?: "crash") }
                                    // Don't leave a partial output behind for outputs
                                    // this batch created on demand.
                                    if (result is DecryptResult.Failure && out.createdHere) {
                                        runCatching {
                                            DocumentsContract.deleteDocument(contentResolver, out.uri)
                                        }
                                    }
                                    result
                                }
                            }
                        }
                    }
                } finally {
                    tempFile?.let { tf ->
                        runCatching { tf.delete() }
                        synchronized(pendingTempFiles) { pendingTempFiles.remove(tf) }
                    }
                }
                if (r is DecryptResult.Failure) failed += 1
                results += BatchResult(item.displayName, r, currentLog.toList())
                LogStream.append("== batch item ${index + 1} result: $r ==")
            }
            LogStream.append("")
            LogStream.append("== batch done: ${results.size - failed} succeeded, $failed failed ==")
            LogStream.stop()
            _state.value = BatchState.Done(results.toList(), format)
            stopForegroundCompat()
            postDoneNotification(results)
        }
    }

    private sealed interface OutputResolution {
        data class Ready(val uri: Uri, val createdHere: Boolean) : OutputResolution
        data class Error(val message: String) : OutputResolution
    }

    /**
     * For on-demand outputs: the file name, if a file with that name is already
     * in the output folder and its header says it's decrypted. A file there
     * that isn't decrypted (e.g. left over from a crash) is replaced as usual.
     */
    private suspend fun existingDecryptedOutput(
        engine: Cia3ds,
        output: BatchOutput,
        inputUri: Uri,
    ): String? {
        if (output !is BatchOutput.CreateInTree) return null
        val existing = runCatching {
            DocumentFile.fromTreeUri(this, output.treeUri)?.findFile(output.fileName)
        }.getOrNull() ?: return null
        if (isSameDocument(existing.uri, inputUri)) return null
        return output.fileName.takeIf { engine.isAlreadyDecrypted(existing.uri) == true }
    }

    private fun resolveOutput(output: BatchOutput, inputUri: Uri): OutputResolution =
        when (output) {
            is BatchOutput.Existing -> OutputResolution.Ready(output.uri, createdHere = false)
            is BatchOutput.CreateInTree -> runCatching {
                val dir = DocumentFile.fromTreeUri(this, output.treeUri)
                    ?: return@runCatching OutputResolution.Error("Could not open the output folder")
                val existing = dir.findFile(output.fileName)
                if (existing != null) {
                    if (isSameDocument(existing.uri, inputUri)) {
                        return@runCatching OutputResolution.Error(
                            "Output name \"${output.fileName}\" is the input file itself; " +
                                "change the naming template or pick a different output folder"
                        )
                    }
                    existing.delete()
                }
                val created = dir.createFile("application/octet-stream", output.fileName)
                    ?: return@runCatching OutputResolution.Error(
                        "Could not create \"${output.fileName}\" in the output folder"
                    )
                OutputResolution.Ready(created.uri, createdHere = true)
            }.getOrElse {
                OutputResolution.Error("Could not create output: ${it.message}")
            }
        }

    private fun extractEntryToTemp(
        zipUri: Uri,
        entryName: String,
        tmpRoot: java.io.File,
    ): java.io.File? {
        val safeName = entryName.substringAfterLast('/').ifBlank { "entry.bin" }
        val tmp = java.io.File(tmpRoot, java.util.UUID.randomUUID().toString() + "_" + safeName)
        return runCatching {
            contentResolver.openInputStream(zipUri)?.use { input ->
                java.util.zip.ZipInputStream(input).use { zin ->
                    var entry = zin.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name == entryName) {
                            tmp.outputStream().use { os -> zin.copyTo(os) }
                            zin.closeEntry()
                            return@runCatching tmp
                        }
                        zin.closeEntry()
                        entry = zin.nextEntry
                    }
                }
            }
            null
        }.getOrElse {
            runCatching { tmp.delete() }
            null
        }
    }

    fun cancel() {
        runCatching { Cia3ds.get(this).cancel() }
        batchJob?.cancel()
        batchJob = null
        _state.value = BatchState.Idle
        stopForegroundCompat()
        synchronized(pendingTempFiles) {
            pendingTempFiles.forEach { runCatching { it.delete() } }
            pendingTempFiles.clear()
        }
    }

    private fun startForegroundCompat(total: Int, done: Int, failed: Int) {
        startForeground(NOTIF_ID, buildNotification(total, done, failed), serviceTypeData())
    }

    private fun updateNotification(total: Int, done: Int, failed: Int) {
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (nm.areNotificationsEnabled()) {
            try {
                nm.notify(NOTIF_ID, buildNotification(total, done, failed))
            } catch (_: SecurityException) {
            }
        }
    }

    private fun buildNotification(total: Int, done: Int, failed: Int): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val text = if (failed > 0) {
            getString(R.string.notif_text_with_failures, done, total, failed)
        } else {
            getString(R.string.notif_text, done, total)
        }
        return NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setProgress(total, done, false)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun postDoneNotification(results: List<BatchResult>) {
        val ok = results.count { it.result is DecryptResult.Success }
        val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
        val failed = results.size - ok - skipped
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled()) return
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notif_done_title))
            .setContentText(getString(R.string.notif_done_text, ok, skipped, failed))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try {
            nm.notify(NOTIF_DONE_ID, notif)
        } catch (_: SecurityException) {
        }
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            stopForeground(true)
        }
    }

    private fun serviceTypeData(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 0xC1A
        private const val NOTIF_DONE_ID = 0xC1B
        fun bindIntent(ctx: Context) = Intent(ctx, DecryptionService::class.java)
    }
}

data class BatchItem(
    val source: BatchSource,
    val output: BatchOutput,
    val displayName: String,
    val inputSizeBytes: Long = 0L,
    /** Check the header first and skip (without writing output) if already decrypted. */
    val skipIfAlreadyDecrypted: Boolean = false,
)

sealed interface BatchOutput {
    /** Used by the free-space preflight to find the destination volume. */
    val spaceCheckUri: Uri

    /** Output document created up front by the caller. */
    data class Existing(val uri: Uri) : BatchOutput {
        override val spaceCheckUri: Uri get() = uri
    }

    /**
     * Created by the service when the item is processed, so skipped items
     * never leave an output file behind. If a file of the same name already
     * exists and is decrypted, the item is skipped. Otherwise replaces an existing file of the same
     * name unless that file is the input itself.
     */
    data class CreateInTree(val treeUri: Uri, val fileName: String) : BatchOutput {
        override val spaceCheckUri: Uri get() = treeUri
    }
}

/** True when both URIs name the same document of the same provider. */
internal fun isSameDocument(a: Uri, b: Uri): Boolean {
    if (a.authority != b.authority) return false
    val idA = runCatching { DocumentsContract.getDocumentId(a) }.getOrNull() ?: return false
    val idB = runCatching { DocumentsContract.getDocumentId(b) }.getOrNull() ?: return false
    return idA == idB
}

sealed interface BatchSource {
    data class Direct(val uri: Uri) : BatchSource
    data class ZipEntry(val zipUri: Uri, val entryName: String) : BatchSource
}

data class BatchResult(
    val name: String,
    val result: DecryptResult,
    val log: List<String> = emptyList(),
)

sealed interface BatchState {
    data object Idle : BatchState
    data class Running(
        val index: Int,
        val total: Int,
        val currentName: String,
        val finishedSoFar: List<BatchResult>,
        val currentLog: List<String>,
        val currentPercent: Int = 0,
    ) : BatchState
    data class Done(
        val results: List<BatchResult>,
        val requestedFormat: OutputFormat,
    ) : BatchState
}

private fun spaceHeadroomMultiplier(name: String, format: OutputFormat): Double {
    val lower = name.lowercase()
    return if (lower.endsWith(".3ds") && format.useNcsdRebuild) {
        NCSD_SPACE_HEADROOM_MULTIPLIER
    } else {
        SPACE_HEADROOM_MULTIPLIER
    }
}


private fun lowSpaceLogLine(inputBytes: Long, neededBytes: Long, availableBytes: Long): String =
    "space preflight failed: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

private const val MAX_PER_FILE_LOG = 50000
private const val TAG = "cia3ds-service"

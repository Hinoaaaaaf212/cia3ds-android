package io.github.cia3ds.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import android.provider.DocumentsContract
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.R
import io.github.cia3ds.jni.ActualFormat
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.DecryptMetadata
import io.github.cia3ds.jni.GamePreview
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.DecryptUpdate
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.TitleKind
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.service.BatchItem
import io.github.cia3ds.service.BatchOutput
import io.github.cia3ds.service.BatchResult
import io.github.cia3ds.service.BatchSource
import io.github.cia3ds.service.BatchState
import io.github.cia3ds.service.DecryptionService
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.NCSD_SPACE_HEADROOM_MULTIPLIER
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.SPACE_HEADROOM_MULTIPLIER
import io.github.cia3ds.util.checkFreeSpace
import io.github.cia3ds.util.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream

enum class InputMode { None, SingleFile, Zip, Folder }

/** A .cia/.3ds file found at the top level of a picked folder. */
data class FolderEntry(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    /** From a header-only check: true/false, or null if the header wasn't recognised. */
    val alreadyDecrypted: Boolean?,
)

class DecryptUiState {
    var inputMode by mutableStateOf(InputMode.None)
    var singleFileUri by mutableStateOf<Uri?>(null)
    var singleFileName by mutableStateOf<String?>(null)
    var pickedZipUri by mutableStateOf<Uri?>(null)
    var pickedZipName by mutableStateOf<String?>(null)
    var zipEntryNames by mutableStateOf<List<String>>(emptyList())
    var zipScanning by mutableStateOf(false)
    var pickedFolderUri by mutableStateOf<Uri?>(null)
    var pickedFolderName by mutableStateOf<String?>(null)
    var folderEntries by mutableStateOf<List<FolderEntry>>(emptyList())
    var folderScanning by mutableStateOf(false)
    var output by mutableStateOf<Uri?>(null)
    var format by mutableStateOf(OutputFormat.Cia)
    var zipGrouped by mutableStateOf(false)
    var isRunning by mutableStateOf(false)
    var runningJob by mutableStateOf<Job?>(null)
    var percent by mutableStateOf(0)
    var status by mutableStateOf("")
    var lastResult by mutableStateOf<DecryptResult?>(null)
    var metadata by mutableStateOf(DecryptMetadata())
    var gamePreview by mutableStateOf<GamePreview?>(null)
    var previewLoading by mutableStateOf(false)
    var pendingTempFile by mutableStateOf<File?>(null)
    var pendingLowSpace by mutableStateOf<PendingSpaceWarning?>(null)
    var singleFileError by mutableStateOf<String?>(null)
    val logLines = mutableStateListOf<String>()

    fun resetRuntime() {
        isRunning = false
        runningJob = null
        percent = 0
        status = ""
        lastResult = null
        metadata = DecryptMetadata()
        logLines.clear()
        output = null
        pendingTempFile?.let { runCatching { it.delete() } }
        pendingTempFile = null
    }

    fun resetForNewInput() {
        singleFileUri = null
        singleFileName = null
        pickedZipUri = null
        pickedZipName = null
        zipEntryNames = emptyList()
        zipScanning = false
        pickedFolderUri = null
        pickedFolderName = null
        folderEntries = emptyList()
        folderScanning = false
        gamePreview = null
        previewLoading = false
        resetRuntime()
    }

    fun startSingleDecrypt(
        ctx: Context,
        appScope: CoroutineScope,
        inUri: Uri,
        outUri: Uri,
        displayName: String,
        tempFile: File?,
        freshLog: Boolean = true,
    ) {
        Log.i(TAG, "decrypt: input=$inUri output=$outUri format=$format")
        isRunning = true
        percent = 0
        status = ""
        lastResult = null
        metadata = DecryptMetadata()
        if (freshLog) {
            logLines.clear()
            LogStream.start(ctx)
        }
        val firstLine = "tap Decrypt: input=$displayName format=${format.extension}"
        logLines += firstLine
        LogStream.append(firstLine)
        pendingTempFile = tempFile
        runningJob = appScope.launch {
            val engine = runCatching { Cia3ds.get(ctx) }
                .onFailure { t ->
                    Log.e(TAG, "Cia3ds.get failed", t)
                    val err = "ERR: failed to load native engine: ${t.message}"
                    logLines += err
                    LogStream.append(err)
                    LogStream.stop()
                    isRunning = false
                    lastResult = DecryptResult.Failure(t.message ?: "load failed")
                    status = ctx.getString(R.string.error_generic, lastResult.toString())
                    runningJob = null
                    pendingTempFile?.let { runCatching { it.delete() } }
                    pendingTempFile = null
                }
                .getOrNull() ?: return@launch
            val inputBytes = inputSizeForUri(ctx, inUri)
            when (val space = checkFreeSpace(ctx, inputBytes, outUri, spaceHeadroomMultiplier(displayName, format))) {
                is SpaceCheckResult.Low -> {
                    val err = lowSpaceLogLine(inputBytes, space.needed, space.available)
                    Log.e(TAG, err)
                    logLines += "ERR: $err"
                    LogStream.append("ERR: $err")
                    LogStream.stop()
                    isRunning = false
                    runningJob = null
                    lastResult = DecryptResult.Failure(
                        ctx.getString(
                            R.string.space_low_error,
                            formatBytes(inputBytes),
                            formatBytes(space.needed),
                            formatBytes(space.available),
                        )
                    )
                    status = (lastResult as DecryptResult.Failure).message
                    pendingTempFile?.let { runCatching { it.delete() } }
                    pendingTempFile = null
                    return@launch
                }
                is SpaceCheckResult.Ok -> {
                    val msg = lowSpaceLogLine(inputBytes, space.needed, space.available).replace("failed", "ok")
                    Log.i(TAG, msg)
                    LogStream.append(msg)
                }
                SpaceCheckResult.Unknown -> {
                    val msg = "space preflight unknown: inputBytes=$inputBytes"
                    Log.w(TAG, msg)
                    LogStream.append(msg)
                }
            }
            try {
                engine.decryptAsFlow(
                    input = inUri,
                    output = outUri,
                    format = format,
                    originalName = displayName,
                ).collectLatest { upd ->
                    when (upd) {
                        is DecryptUpdate.Progress -> {
                            percent = upd.percent
                            status = upd.message
                        }
                        is DecryptUpdate.Log -> {
                            logLines += upd.line
                            if (logLines.size > MAX_LOG_LINES) logLines.removeAt(0)
                        }
                        is DecryptUpdate.Metadata -> { metadata = upd.metadata }
                        is DecryptUpdate.Finished -> {
                            isRunning = false
                            lastResult = upd.result
                            runningJob = null
                            status = when (val r = upd.result) {
                                is DecryptResult.Success -> ctx.getString(R.string.single_done)
                                is DecryptResult.AlreadyDecrypted -> ctx.getString(R.string.error_already_decrypted)
                                is DecryptResult.Failure -> ctx.getString(R.string.error_generic, r.message)
                            }
                            pendingTempFile?.let { runCatching { it.delete() } }
                            pendingTempFile = null
                            LogStream.stop()
                        }
                    }
                }
            } catch (_: CancellationException) {
                logLines += "Cancelled by user."
                LogStream.append("Cancelled by user.")
                LogStream.stop()
                isRunning = false
                runningJob = null
                lastResult = DecryptResult.Failure(ctx.getString(R.string.single_cancelled))
                status = ctx.getString(R.string.single_cancelled)
                pendingTempFile?.let { runCatching { it.delete() } }
                pendingTempFile = null
            } catch (t: Throwable) {
                Log.e(TAG, "decrypt flow threw", t)
                val err = "ERR: ${t.javaClass.simpleName}: ${t.message}"
                logLines += err
                LogStream.append(err)
                LogStream.stop()
                isRunning = false
                runningJob = null
                lastResult = DecryptResult.Failure(t.message ?: t.javaClass.simpleName)
                status = ctx.getString(R.string.error_generic, lastResult.toString())
                pendingTempFile?.let { runCatching { it.delete() } }
                pendingTempFile = null
            }
        }
    }

    fun startSingleAfterOutputPicked(ctx: Context, appScope: CoroutineScope, outUri: Uri) {
        when (inputMode) {
            InputMode.SingleFile -> {
                val inUri = singleFileUri ?: return
                startSingleDecrypt(ctx, appScope, inUri, outUri, singleFileName ?: "input", null)
            }
            InputMode.Zip -> {
                val zipUri = pickedZipUri ?: return
                val firstEntry = zipEntryNames.firstOrNull() ?: return
                isRunning = true
                status = "Extracting from zip…"
                percent = 0
                logLines.clear()
                LogStream.start(ctx)
                val extractMsg = "extracting $firstEntry…"
                logLines += extractMsg
                LogStream.append(extractMsg)
                runningJob = appScope.launch {
                    val pair = withContext(Dispatchers.IO) {
                        extractZipEntryToTemp(ctx, zipUri, firstEntry)
                    }
                    if (pair == null) {
                        val err = "ERR: could not extract entry from zip"
                        logLines += err
                        LogStream.append(err)
                        LogStream.stop()
                        isRunning = false
                        runningJob = null
                        lastResult = DecryptResult.Failure("zip extract failed")
                        status = ctx.getString(R.string.error_generic, "zip extract failed")
                        return@launch
                    }
                    val (extracted, displayName) = pair
                    startSingleDecrypt(
                        ctx,
                        appScope,
                        Uri.fromFile(extracted),
                        outUri,
                        "${pickedZipName ?: "zip"} / $displayName",
                        extracted,
                        freshLog = false,
                    )
                }
            }
            else -> {}
        }
    }

    fun startBatch(
        ctx: Context,
        appScope: CoroutineScope,
        service: DecryptionService?,
        template: String,
        treeUri: Uri,
    ) {
        if (inputMode == InputMode.Folder) {
            startFolderBatch(ctx, appScope, service, template, treeUri)
            return
        }
        val zipUri = pickedZipUri ?: return
        val zipName = pickedZipName ?: "archive.zip"
        val entryNamesSnapshot = zipEntryNames.toList()
        val capturedFormat = format
        val capturedGrouped = zipGrouped
        appScope.launch {
            val items = withContext(Dispatchers.IO) {
                val outDir = DocumentFile.fromTreeUri(ctx, treeUri) ?: return@withContext null
                buildBatchItemsForZip(
                    ctx = ctx,
                    zipUri = zipUri,
                    zipName = zipName,
                    entryNames = entryNamesSnapshot,
                    outDir = outDir,
                    format = capturedFormat,
                    zipGrouped = capturedGrouped,
                    template = template,
                )
            } ?: emptyList()
            if (items.isEmpty()) return@launch
            val intent = Intent(ctx, DecryptionService::class.java)
            ctx.startForegroundService(intent)
            service?.startBatch(items, capturedFormat)
        }
    }

    private fun startFolderBatch(
        ctx: Context,
        appScope: CoroutineScope,
        service: DecryptionService?,
        template: String,
        outputTree: Uri,
    ) {
        val items = buildBatchItemsForFolder(folderEntries, pickedFolderUri, outputTree, format, template)
        if (items.isEmpty()) return
        val capturedFormat = format
        appScope.launch {
            ctx.startForegroundService(Intent(ctx, DecryptionService::class.java))
            service?.startBatch(items, capturedFormat)
        }
    }

    fun pickFolder(ctx: Context, appScope: CoroutineScope, treeUri: Uri) {
        resetForNewInput()
        singleFileError = null
        inputMode = InputMode.Folder
        pickedFolderUri = treeUri
        pickedFolderName = DocumentFile.fromTreeUri(ctx, treeUri)?.name
        folderScanning = true
        appScope.launch {
            val entries = scanFolder(ctx, treeUri)
            // Ignore the result if the user picked something else meanwhile.
            if (pickedFolderUri == treeUri) {
                folderEntries = entries
                folderScanning = false
            }
        }
    }
}

@Composable
fun DecryptScreen(state: DecryptUiState, appScope: CoroutineScope) {
    val ctx = LocalContext.current
    val service = rememberBoundService(ctx)
    val outputTemplateState = LocalOutputTemplate.current
    val incomingUriState = LocalIncomingUri.current

    var inputMode by state::inputMode
    var singleFileUri by state::singleFileUri
    var singleFileName by state::singleFileName
    var pickedZipUri by state::pickedZipUri
    var pickedZipName by state::pickedZipName
    var zipEntryNames by state::zipEntryNames
    var zipScanning by state::zipScanning
    val zipEntryCount = zipEntryNames.size
    val pickedFolderName = state.pickedFolderName
    val folderEntries = state.folderEntries
    val folderScanning = state.folderScanning
    var output by state::output

    var format by state::format
    var zipGrouped by state::zipGrouped

    var isRunning by state::isRunning
    var runningJob by state::runningJob
    var percent by state::percent
    var status by state::status
    var lastResult by state::lastResult
    var metadata by state::metadata
    var gamePreview by state::gamePreview
    var previewLoading by state::previewLoading
    val logLines = state.logLines
    var pendingTempFile by state::pendingTempFile

    val batchState = service?.state?.collectAsState()

    var pendingLowSpace by state::pendingLowSpace

    val saveLogLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            appScope.launch(Dispatchers.IO) {
                runCatching {
                    val src = LogStream.file(ctx)
                    if (src.exists()) {
                        ctx.contentResolver.openOutputStream(uri, "wt")?.use { os ->
                            src.inputStream().use { it.copyTo(os) }
                        }
                    }
                }
            }
        }
    }
    fun launchSaveLog() {
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        saveLogLauncher.launch("cia3ds-log-$ts.txt")
    }

    val isBatch = when (inputMode) {
        InputMode.Zip -> zipEntryCount > 1
        InputMode.Folder -> true
        else -> false
    }

    fun resetForNewInput() = state.resetForNewInput()

    var singleFileError by state::singleFileError

    val pickSingleFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val name = DocumentFile.fromSingleUri(ctx, uri)?.name
            val lower = name?.lowercase() ?: ""
            if (lower.endsWith(".zip")) {
                singleFileError = ctx.getString(R.string.single_pick_rejected_zip)
                return@rememberLauncherForActivityResult
            }
            if (!lower.endsWith(".cia") && !lower.endsWith(".3ds")) {
                singleFileError = ctx.getString(R.string.single_pick_rejected_other)
                return@rememberLauncherForActivityResult
            }
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            resetForNewInput()
            singleFileError = null
            inputMode = InputMode.SingleFile
            singleFileUri = uri
            singleFileName = name
        }
    }

    val pickZipFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            resetForNewInput()
            inputMode = InputMode.Zip
            pickedZipUri = uri
            pickedZipName = DocumentFile.fromSingleUri(ctx, uri)?.name
            zipScanning = true
            appScope.launch {
                val names = withContext(Dispatchers.IO) { listZipEntries(ctx, uri) }
                zipEntryNames = names
                zipScanning = false
            }
        }
    }

    val pickSourceFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            // Ask for write too (needed later to delete originals); fall back to read.
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }.onFailure {
                runCatching {
                    ctx.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            state.pickFolder(ctx, appScope, uri)
        }
    }

    fun startSingleAfterOutputPicked(outUri: Uri) =
        state.startSingleAfterOutputPicked(ctx, appScope, outUri)

    val pickOutputFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            output = uri
            val inputBytes = singleInputSizeBytes(
                ctx,
                inputMode,
                singleFileUri,
                pickedZipUri,
                zipEntryNames.firstOrNull(),
            )
            val check = checkFreeSpace(ctx, inputBytes, uri, spaceHeadroomMultiplier(singleFileName ?: zipEntryNames.firstOrNull() ?: "input", format))
            if (check is SpaceCheckResult.Low) {
                Log.e(TAG, lowSpaceLogLine(inputBytes, check.needed, check.available))
                pendingLowSpace = PendingSpaceWarning.Single(uri, check.available, check.needed)
            } else {
                startSingleAfterOutputPicked(uri)
            }
        }
    }

    fun startBatchAfterTreePicked(uri: Uri) =
        state.startBatch(ctx, appScope, service, outputTemplateState.value, uri)

    val pickOutputTree = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            val totalBytes: Long
            val check = if (inputMode == InputMode.Folder) {
                // Files run one at a time: outputs accumulate (~1x each), but the
                // engine's scratch space is only needed for one file at a time.
                totalBytes = folderSpaceEstimateBytes(folderEntries, format)
                checkFreeSpace(ctx, totalBytes, uri, 1.0)
            } else {
                val zipUri = pickedZipUri ?: return@rememberLauncherForActivityResult
                totalBytes = batchInputSizeBytes(ctx, zipUri, zipEntryNames)
                checkFreeSpace(ctx, totalBytes, uri)
            }
            if (check is SpaceCheckResult.Low) {
                Log.e(TAG, lowSpaceLogLine(totalBytes, check.needed, check.available))
                pendingLowSpace = PendingSpaceWarning.Batch(uri, check.available, check.needed)
            } else {
                startBatchAfterTreePicked(uri)
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(top = 8.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (inputMode == InputMode.None || inputMode == InputMode.SingleFile) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Button(
                            onClick = { pickSingleFile.launch(arrayOf("application/octet-stream", "*/*")) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = if (inputMode == InputMode.SingleFile)
                                    singleFileName ?: stringResource(R.string.single_pick)
                                else stringResource(R.string.single_pick),
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                        if (inputMode == InputMode.SingleFile) {
                            IconButton(onClick = { resetForNewInput(); inputMode = InputMode.None }) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.action_clear),
                                )
                            }
                        }
                    }
                    Text(
                        stringResource(R.string.single_pick_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    singleFileError?.let { msg ->
                        Text(
                            msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (inputMode == InputMode.None || inputMode == InputMode.Zip) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                pickZipFile.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = when {
                                    inputMode != InputMode.Zip -> stringResource(R.string.batch_pick_zip)
                                    zipScanning -> "${pickedZipName ?: "?"}  (scanning…)"
                                    else -> "${pickedZipName ?: "?"}  ($zipEntryCount inside)"
                                },
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                        if (inputMode == InputMode.Zip) {
                            IconButton(onClick = { resetForNewInput(); inputMode = InputMode.None }) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.action_clear),
                                )
                            }
                        }
                    }
                    if (zipScanning) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                        )
                    }
                    Text(
                        stringResource(R.string.batch_pick_zip_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (inputMode == InputMode.None || inputMode == InputMode.Folder) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OutlinedButton(
                            onClick = { pickSourceFolder.launch(null) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = when {
                                    inputMode != InputMode.Folder -> stringResource(R.string.batch_pick_folder)
                                    folderScanning -> "${pickedFolderName ?: "?"}  (scanning…)"
                                    else -> "${pickedFolderName ?: "?"}  (${folderEntries.size} files)"
                                },
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                        if (inputMode == InputMode.Folder) {
                            IconButton(onClick = { resetForNewInput(); inputMode = InputMode.None }) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.action_clear),
                                )
                            }
                        }
                    }
                    if (folderScanning) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                        )
                    }
                    Text(
                        stringResource(R.string.batch_pick_folder_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (inputMode == InputMode.Folder && !folderScanning) {
                        val skipCount = folderEntries.count { it.alreadyDecrypted == true }
                        val todoCount = folderEntries.size - skipCount
                        Text(
                            text = if (folderEntries.isEmpty())
                                stringResource(R.string.batch_no_files)
                            else stringResource(R.string.batch_folder_summary, todoCount, skipCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (folderEntries.isEmpty()) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                if (inputMode == InputMode.SingleFile) {
                    GamePreviewCard(gamePreview, previewLoading)
                } else {
                    MetadataLine(metadata)
                }

                if (inputMode != InputMode.None) {
                    Text(
                        stringResource(R.string.format_label),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutputFormat.entries.forEach { f ->
                            FilterChip(
                                selected = format == f,
                                onClick = { format = f },
                                label = { Text(".${f.extension}") },
                            )
                        }
                    }

                    if (isBatch && format != OutputFormat.Cia) {
                        Text(
                            stringResource(R.string.batch_format_fallback_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (isBatch && inputMode == InputMode.Zip) {
                        Text(stringResource(R.string.batch_zip_output_label))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = !zipGrouped,
                                onClick = { zipGrouped = false },
                                label = { Text(stringResource(R.string.batch_zip_flat)) },
                            )
                            FilterChip(
                                selected = zipGrouped,
                                onClick = { zipGrouped = true },
                                label = { Text(stringResource(R.string.batch_zip_grouped)) },
                            )
                        }
                        Text(
                            text = if (zipGrouped)
                                stringResource(R.string.batch_zip_grouped_help)
                            else stringResource(R.string.batch_zip_flat_help),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    val canStart = !isRunning &&
                        (batchState?.value !is BatchState.Running) &&
                        !zipScanning &&
                        !folderScanning &&
                        when (inputMode) {
                            InputMode.SingleFile -> singleFileUri != null
                            InputMode.Zip -> pickedZipUri != null && zipEntryCount > 0
                            InputMode.Folder -> folderEntries.any { it.alreadyDecrypted != true }
                            else -> false
                        }
                    Button(
                        enabled = canStart,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (isBatch) {
                                pickOutputTree.launch(null)
                            } else {
                                val baseName = when (inputMode) {
                                    InputMode.SingleFile -> singleFileName?.substringBeforeLast('.')
                                    InputMode.Zip -> pickedZipName?.substringBeforeLast('.')
                                    else -> null
                                } ?: "decrypted"
                                pickOutputFile.launch(
                                    applyTemplate(outputTemplateState.value, baseName, format)
                                )
                            }
                        },
                    ) {
                        Text(
                            if (isBatch) stringResource(R.string.batch_decrypt_all)
                            else stringResource(R.string.single_save_as)
                        )
                    }

                    if (isRunning || batchState?.value is BatchState.Running) {
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                runCatching { Cia3ds.get(ctx).cancel() }
                                runningJob?.cancel()
                                service?.cancel()
                            },
                        ) { Text(stringResource(R.string.single_cancel)) }
                    }

                    FormatFallbackWarning(requested = format, metadata = metadata)

                    if (!isBatch && lastResult is DecryptResult.Success && output != null) {
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/octet-stream"
                                    putExtra(Intent.EXTRA_STREAM, output)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                ctx.startActivity(Intent.createChooser(send, "Share decrypted file"))
                            },
                        ) { Text(stringResource(R.string.single_share)) }
                    }
                }

                Box(modifier = Modifier.fillMaxWidth())
            }
        }

        Column(
            modifier = Modifier
                .weight(1.4f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val doneBatch = batchState?.value as? BatchState.Done
            if (isBatch && doneBatch != null) {
                // Summary and buttons stay put; only the results list scrolls.
                BatchResultsPanel(
                    state = doneBatch,
                    modifier = Modifier.weight(1f),
                    onSave = { launchSaveLog() },
                    onCopy = {
                        val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText(
                                "cia3ds batch results",
                                batchResultsText(doneBatch),
                            )
                        )
                    },
                )
            } else if (isBatch) {
                BatchStateBlock(
                    state = batchState?.value,
                    onCancel = {
                        runCatching { Cia3ds.get(ctx).cancel() }
                        service?.cancel()
                    },
                )
                LogPanel(
                    lines = (batchState?.value as? BatchState.Running)?.currentLog ?: emptyList(),
                    modifier = Modifier.weight(1f),
                    onCopy = {
                        val running = batchState?.value as? BatchState.Running ?: return@LogPanel
                        val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText(
                                "cia3ds log",
                                running.currentLog.joinToString("\n"),
                            )
                        )
                    },
                    onSave = { launchSaveLog() },
                )
            } else {
                if (isRunning || lastResult != null) {
                    ProgressCard(
                        percent = percent,
                        statusMessage = status.ifEmpty { "Working…" },
                        isRunning = isRunning,
                        lastResult = lastResult,
                    )
                }
                LogPanel(
                    lines = logLines,
                    modifier = Modifier.weight(1f),
                    onCopy = {
                        val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText("cia3ds log", logLines.joinToString("\n"))
                        )
                    },
                    onSave = { launchSaveLog() },
                )
            }
        }
    }

    pendingLowSpace?.let { warn ->
        AlertDialog(
            onDismissRequest = { pendingLowSpace = null },
            title = { Text(stringResource(R.string.space_low_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.space_low_message,
                        formatBytes(warn.available),
                        formatBytes(warn.needed),
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = { pendingLowSpace = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }

    LaunchedEffect(singleFileUri) {
        val uri = singleFileUri
        if (uri == null || inputMode != InputMode.SingleFile) {
            gamePreview = null
            previewLoading = false
            return@LaunchedEffect
        }
        if (gamePreview != null) return@LaunchedEffect
        gamePreview = null
        previewLoading = true
        gamePreview = runCatching { Cia3ds.get(ctx).preview(uri) }.getOrNull()
        previewLoading = false
    }

    LaunchedEffect(incomingUriState.value) {
        val uri = incomingUriState.value ?: return@LaunchedEffect
        val name = DocumentFile.fromSingleUri(ctx, uri)?.name
        val lower = name?.lowercase() ?: ""
        when {
            lower.endsWith(".zip") -> {
                runCatching {
                    ctx.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                resetForNewInput()
                singleFileError = null
                inputMode = InputMode.Zip
                pickedZipUri = uri
                pickedZipName = name
                zipScanning = true
                appScope.launch {
                    val names = withContext(Dispatchers.IO) { listZipEntries(ctx, uri) }
                    zipEntryNames = names
                    zipScanning = false
                }
            }
            lower.endsWith(".cia") || lower.endsWith(".3ds") -> {
                runCatching {
                    ctx.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                resetForNewInput()
                singleFileError = null
                inputMode = InputMode.SingleFile
                singleFileUri = uri
                singleFileName = name
            }
            else -> {
                singleFileError = ctx.getString(R.string.incoming_unsupported)
            }
        }
        incomingUriState.value = null
    }
}

@Composable
private fun MetadataLine(metadata: DecryptMetadata) {
    val parts = buildList {
        metadata.kind?.takeIf { it != TitleKind.Unknown }?.let { add(it.display) }
        metadata.version?.takeIf { it.isNotBlank() && it != "0" }?.let { add("v$it") }
        metadata.titleId?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
    if (parts.isEmpty()) return
    Text(
        text = parts.joinToString("  ·  "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun GamePreviewCard(preview: GamePreview?, loading: Boolean) {
    if (preview == null && !loading) return
    val sub = buildList {
        preview?.kind?.takeIf { it != TitleKind.Unknown }?.let { add(it.display) }
        preview?.version?.takeIf { it.isNotBlank() && it != "0" }?.let { add("v$it") }
        preview?.titleId?.takeIf { it.isNotBlank() }?.let { add(it) }
    }.joinToString("  ·  ")
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                val icon = preview?.icon
                if (icon != null) {
                    Image(
                        bitmap = icon.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (loading) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column {
                val title = preview?.name
                    ?: preview?.titleId?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.preview_reading)
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (sub.isNotEmpty()) {
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun FormatFallbackWarning(requested: OutputFormat, metadata: DecryptMetadata) {
    val actual = metadata.actualFormat ?: return
    val mismatch = requested.useNcsdRebuild && actual == ActualFormat.Cia
    if (!mismatch) return
    Text(
        text = stringResource(R.string.single_format_fallback, requested.extension),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.tertiary,
    )
}

@Composable
private fun BatchStateBlock(state: BatchState?, onCancel: () -> Unit) {
    val ctx = LocalContext.current
    when (state) {
        null, BatchState.Idle -> {}
        is BatchState.Running -> {
            Text(
                stringResource(R.string.batch_overall_progress) + ": " +
                    stringResource(R.string.batch_progress, state.index + 1, state.total),
                fontWeight = FontWeight.Medium,
            )
            LinearProgressIndicator(
                progress = { (state.index.toFloat() / state.total.coerceAtLeast(1)) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.batch_file_progress) + ": ${state.currentName}",
                style = MaterialTheme.typography.bodySmall,
            )
            val runningMeta = parseMetadata(state.currentLog)
            val runningSubtitle = formatSubtitle(runningMeta)
            if (runningSubtitle.isNotEmpty()) {
                Text(
                    runningSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LinearProgressIndicator(
                progress = { (state.currentPercent.coerceIn(0, 100)) / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.batch_cancel)) }
        }
        // Shown by BatchResultsPanel instead.
        is BatchState.Done -> {}
    }
}

@Composable
private fun BatchResultsPanel(
    state: BatchState.Done,
    onSave: () -> Unit,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ok = state.results.count { it.result is DecryptResult.Success }
    val skipped = state.results.count { it.result is DecryptResult.AlreadyDecrypted }
    val failed = state.results.size - ok - skipped
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.batch_done_summary, ok, skipped, failed),
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onSave) { Text(stringResource(R.string.batch_save_log)) }
            TextButton(onClick = onCopy) { Text(stringResource(R.string.batch_copy_results)) }
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = true)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(8.dp),
        ) {
            items(state.results) { r -> BatchResultRow(r, state.requestedFormat) }
        }
    }
}

@Composable
private fun BatchResultRow(r: BatchResult, requestedFormat: OutputFormat) {
    val color = when (r.result) {
        is DecryptResult.Success -> MaterialTheme.colorScheme.onSurface
        is DecryptResult.AlreadyDecrypted -> MaterialTheme.colorScheme.tertiary
        is DecryptResult.Failure -> MaterialTheme.colorScheme.error
    }
    Column(modifier = Modifier.padding(vertical = 2.dp)) {
        Text(
            "• ${r.name}: ${resultTag(r.result)}",
            color = color,
            style = MaterialTheme.typography.bodySmall,
        )
        val meta = parseMetadata(r.log)
        val subtitle = formatSubtitle(meta)
        if (subtitle.isNotEmpty()) {
            Text(
                "    $subtitle",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        val mismatch = requestedFormat.useNcsdRebuild &&
            meta.actualFormat == ActualFormat.Cia &&
            r.result is DecryptResult.Success
        if (mismatch) {
            Text(
                "    " + stringResource(R.string.single_format_fallback, requestedFormat.extension),
                color = MaterialTheme.colorScheme.tertiary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun resultTag(result: DecryptResult): String = when (result) {
    is DecryptResult.Success -> "ok"
    is DecryptResult.AlreadyDecrypted -> "skipped"
    is DecryptResult.Failure -> result.message
}

private fun batchResultsText(state: BatchState.Done): String =
    state.results.joinToString("\n") { "${it.name}: ${resultTag(it.result)}" }

@Composable
private fun rememberBoundService(ctx: Context): DecryptionService? {
    var service by remember { mutableStateOf<DecryptionService?>(null) }
    DisposableEffect(ctx) {
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = (binder as? DecryptionService.LocalBinder)?.service
            }
            override fun onServiceDisconnected(name: ComponentName?) { service = null }
        }
        ctx.bindService(
            Intent(ctx, DecryptionService::class.java),
            conn, Context.BIND_AUTO_CREATE,
        )
        onDispose { runCatching { ctx.unbindService(conn) } }
    }
    return service
}

private fun parseMetadata(log: List<String>): DecryptMetadata {
    var meta = DecryptMetadata()
    for (line in log) {
        if (line.trim().startsWith("META:")) meta = meta.mergedWith(line)
    }
    return meta
}

private fun formatSubtitle(meta: DecryptMetadata): String {
    val parts = buildList {
        meta.kind?.takeIf { it != TitleKind.Unknown }?.let { add(it.display) }
        meta.version?.takeIf { it.isNotBlank() && it != "0" }?.let { add("v$it") }
        meta.titleId?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
    return parts.joinToString("  ·  ")
}

private fun listZipEntries(ctx: Context, uri: Uri): List<String> {
    val out = mutableListOf<String>()
    runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    val n = entry.name.lowercase()
                    if (!entry.isDirectory && (n.endsWith(".cia") || n.endsWith(".3ds"))) {
                        out.add(entry.name)
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }
    }
    return out
}

private fun extractZipEntryToTemp(
    ctx: Context,
    zipUri: Uri,
    entryName: String,
): Pair<File, String>? {
    val tmpRoot = ctx.cacheDir.resolve("cia3ds-zip-tmp").apply { mkdirs() }
    val safeName = entryName.substringAfterLast('/').ifBlank { "entry.bin" }
    val tmp = File(tmpRoot, UUID.randomUUID().toString() + "_" + safeName)
    return runCatching {
        ctx.contentResolver.openInputStream(zipUri)?.use { input ->
            ZipInputStream(input).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name == entryName) {
                        tmp.outputStream().use { os -> zin.copyTo(os) }
                        zin.closeEntry()
                        return@runCatching tmp to safeName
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

private fun buildBatchItemsForZip(
    ctx: Context,
    zipUri: Uri,
    zipName: String,
    entryNames: List<String>,
    outDir: DocumentFile,
    format: OutputFormat,
    zipGrouped: Boolean,
    template: String,
): List<BatchItem> {
    val zipBaseName = zipName.substringBeforeLast('.').ifBlank { "archive" }
    val targetDir: DocumentFile = if (zipGrouped) {
        outDir.findFile(zipBaseName)?.takeIf { it.isDirectory }
            ?: outDir.createDirectory(zipBaseName)
            ?: return emptyList()
    } else {
        outDir
    }
    val out = mutableListOf<BatchItem>()
    for (entryName in entryNames) {
        val entryFileName = entryName.substringAfterLast('/')
        val baseName = entryFileName.substringBeforeLast('.')
        val outName = applyTemplate(template, baseName, format)
        val outFile = targetDir.findFile(outName)?.also { it.delete() }
            .let { targetDir.createFile("application/octet-stream", outName) }
            ?: continue
        out.add(
            BatchItem(
                source = BatchSource.ZipEntry(zipUri, entryName),
                output = BatchOutput.Existing(outFile.uri),
                displayName = "$zipName / $entryFileName",
                inputSizeBytes = zipEntrySize(ctx, zipUri, entryName),
            )
        )
    }
    return out
}

/**
 * Lists the .cia/.3ds files at the top level of [treeUri] (no subfolders) and
 * reads each one's header to see whether it's already decrypted. One query for
 * the listing; one small header read per file.
 */
private suspend fun scanFolder(ctx: Context, treeUri: Uri): List<FolderEntry> =
    withContext(Dispatchers.IO) {
        val found = mutableListOf<Triple<Uri, String, Long>>()
        runCatching {
            val parentId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            ctx.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (c.getString(3) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    val lower = name.lowercase()
                    if (!lower.endsWith(".cia") && !lower.endsWith(".3ds")) continue
                    val size = if (c.isNull(2)) 0L else c.getLong(2)
                    found += Triple(DocumentsContract.buildDocumentUriUsingTree(treeUri, id), name, size)
                }
            }
        }.onFailure { Log.w(TAG, "folder scan failed", it) }
        val engine = runCatching { Cia3ds.get(ctx) }.getOrNull()
        found.sortedBy { it.second.lowercase() }.map { (uri, name, size) ->
            FolderEntry(uri, name, size, engine?.isAlreadyDecrypted(uri))
        }
    }

/**
 * One item per file, outputs created by the service only when a file is
 * actually decrypted. Every item re-checks its header in the service, so a file
 * that's already decrypted is reported as skipped and gets no output.
 */
private fun buildBatchItemsForFolder(
    entries: List<FolderEntry>,
    sourceTree: Uri?,
    outputTree: Uri,
    format: OutputFormat,
    template: String,
): List<BatchItem> {
    val planned = entries.map { applyTemplate(template, it.name.substringBeforeLast('.'), format) }
    val usedNames = HashSet<String>()
    if (sourceTree != null && isSameTree(sourceTree, outputTree)) {
        // Writing into the source folder: never let an output replace an input.
        // The one exception is an already-decrypted file that carries a planned
        // output name, i.e. the result of an earlier run: keeping that name lets
        // the service see the output exists and skip the input.
        val plannedLower = planned.mapTo(HashSet()) { it.lowercase() }
        entries.forEach { e ->
            val previousOutput = e.alreadyDecrypted == true && e.name.lowercase() in plannedLower
            if (!previousOutput) usedNames += e.name.lowercase()
        }
    }
    return entries.mapIndexed { i, e ->
        // Skipped files never write their output, so they don't claim a name.
        val outName = if (e.alreadyDecrypted == true) planned[i] else uniqueName(planned[i], usedNames)
        BatchItem(
            source = BatchSource.Direct(e.uri),
            output = BatchOutput.CreateInTree(outputTree, outName),
            displayName = e.name,
            inputSizeBytes = e.sizeBytes,
            skipIfAlreadyDecrypted = true,
        )
    }
}

private fun isSameTree(a: Uri, b: Uri): Boolean {
    if (a.authority != b.authority) return false
    val idA = runCatching { DocumentsContract.getTreeDocumentId(a) }.getOrNull() ?: return false
    val idB = runCatching { DocumentsContract.getTreeDocumentId(b) }.getOrNull() ?: return false
    return idA == idB
}

/** Two inputs like Game.cia and Game.3ds would map to one output name; number the later one. */
private fun uniqueName(name: String, used: MutableSet<String>): String {
    if (used.add(name.lowercase())) return name
    val stem = name.substringBeforeLast('.')
    val ext = name.substringAfterLast('.', "")
    var n = 2
    while (true) {
        val candidate = if (ext.isEmpty()) "$stem ($n)" else "$stem ($n).$ext"
        if (used.add(candidate.lowercase())) return candidate
        n++
    }
}

/**
 * Space for a folder batch: every output stays (~1x input each), plus scratch
 * space for the largest single file, since files are processed one at a time.
 * Files whose header says they're already decrypted produce no output.
 */
private fun folderSpaceEstimateBytes(entries: List<FolderEntry>, format: OutputFormat): Long {
    val todo = entries.filter { it.alreadyDecrypted != true }
    val outputs = todo.sumOf { it.sizeBytes }
    val scratch = todo.maxOfOrNull { e ->
        ((spaceHeadroomMultiplier(e.name, format) - 1.0) * e.sizeBytes).toLong()
    } ?: 0L
    return outputs + scratch
}

sealed interface PendingSpaceWarning {
    val available: Long
    val needed: Long

    data class Single(val output: Uri, override val available: Long, override val needed: Long) : PendingSpaceWarning
    data class Batch(val tree: Uri, override val available: Long, override val needed: Long) : PendingSpaceWarning
}

private fun singleInputSizeBytes(
    ctx: Context,
    inputMode: InputMode,
    singleFileUri: Uri?,
    pickedZipUri: Uri?,
    firstZipEntry: String?,
): Long {
    return when (inputMode) {
        InputMode.SingleFile -> {
            val u = singleFileUri ?: return 0L
            DocumentFile.fromSingleUri(ctx, u)?.length()?.takeIf { it > 0 } ?: 0L
        }
        InputMode.Zip -> {
            val u = pickedZipUri ?: return 0L
            val entry = firstZipEntry ?: return 0L
            zipEntrySize(ctx, u, entry)
        }
        else -> 0L
    }
}

private fun batchInputSizeBytes(ctx: Context, zipUri: Uri, entryNames: List<String>): Long {
    if (entryNames.isEmpty()) return 0L
    val wanted = entryNames.toHashSet()
    var total = 0L
    runCatching {
        ctx.contentResolver.openInputStream(zipUri)?.use { input ->
            ZipInputStream(input).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name in wanted) {
                        if (entry.size > 0) total += entry.size
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }
    }
    return total
}

private fun zipEntrySize(ctx: Context, zipUri: Uri, entryName: String): Long {
    var size = 0L
    runCatching {
        ctx.contentResolver.openInputStream(zipUri)?.use { input ->
            ZipInputStream(input).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name == entryName) {
                        if (entry.size > 0) size = entry.size
                        zin.closeEntry()
                        return@runCatching
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }
    }
    return size
}

private fun inputSizeForUri(ctx: Context, uri: Uri): Long = when (uri.scheme) {
    "file" -> uri.path?.let { File(it).length() } ?: 0L
    else -> DocumentFile.fromSingleUri(ctx, uri)?.length()?.takeIf { it > 0 } ?: 0L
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

private const val MAX_LOG_LINES = 50000
private const val TAG = "cia3ds-ui"

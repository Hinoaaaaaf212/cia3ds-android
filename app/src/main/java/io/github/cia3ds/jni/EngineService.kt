package io.github.cia3ds.jni

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import io.github.cia3ds.util.LogStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/*
 * The native engine (ctrtool + makerom, run in-process as functions) can hit a
 * memory fault on a malformed or unusual file. In-process, that kills the whole
 * app. So decryption runs in this service, declared in its own `:engine`
 * process in the manifest: if it dies mid-file, the app sees the binder die and
 * fails just that file.
 *
 * The engine process opens the input/output URIs itself. It shares the app's
 * UID, so URI grants the app holds apply to it too.
 */

private const val MSG_DECRYPT = 1
private const val MSG_CANCEL = 2
private const val MSG_PROGRESS = 10
private const val MSG_LOG = 11
private const val MSG_RESULT = 12

private const val KEY_INPUT = "input"
private const val KEY_OUTPUT = "output"
private const val KEY_FORMAT = "format"
private const val KEY_ORIGINAL_NAME = "originalName"
private const val KEY_TEXT = "text"
private const val KEY_RESULT = "result"

private const val RESULT_SUCCESS = "success"
private const val RESULT_ALREADY = "already"
private const val RESULT_FAILURE = "failure"

private const val TAG = "cia3ds-engine"

class EngineService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ipcThread = HandlerThread("cia3ds-engine-ipc").apply { start() }
    private val messenger = Messenger(Handler(ipcThread.looper) { msg -> handle(msg); true })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handle(msg: Message) {
        when (msg.what) {
            MSG_DECRYPT -> {
                val reply = msg.replyTo ?: return
                val args = msg.data
                val input = Uri.parse(args.getString(KEY_INPUT) ?: return)
                val output = Uri.parse(args.getString(KEY_OUTPUT) ?: return)
                val format = runCatching { OutputFormat.valueOf(args.getString(KEY_FORMAT)!!) }
                    .getOrDefault(OutputFormat.Cia)
                val originalName = args.getString(KEY_ORIGINAL_NAME) ?: "input"
                scope.launch {
                    val result = runCatching {
                        Cia3ds.get(this@EngineService).decryptInProcess(
                            input = input,
                            output = output,
                            format = format,
                            originalName = originalName,
                            progressEmit = { pct, text ->
                                send(reply, MSG_PROGRESS, pct, text)
                            },
                            logEmit = { line -> send(reply, MSG_LOG, 0, line) },
                        )
                    }.getOrElse { DecryptResult.Failure("Engine error: ${it.message}") }
                    val (kind, text) = when (result) {
                        DecryptResult.Success -> RESULT_SUCCESS to ""
                        DecryptResult.AlreadyDecrypted -> RESULT_ALREADY to ""
                        is DecryptResult.Failure -> RESULT_FAILURE to result.message
                    }
                    val m = Message.obtain(null, MSG_RESULT).apply {
                        data = Bundle().apply {
                            putString(KEY_RESULT, kind)
                            putString(KEY_TEXT, text)
                        }
                    }
                    runCatching { reply.send(m) }
                }
            }
            MSG_CANCEL -> Cia3ds.get(this).cancelInProcess()
        }
    }

    private fun send(to: Messenger, what: Int, arg: Int, text: String) {
        val m = Message.obtain(null, what, arg, 0).apply {
            data = Bundle().apply { putString(KEY_TEXT, text) }
        }
        // The app side may be gone (cancelled); nothing to do then.
        try { to.send(m) } catch (_: RemoteException) {}
    }

    override fun onDestroy() {
        scope.cancel()
        ipcThread.quitSafely()
        super.onDestroy()
    }
}

/** App-side client for [EngineService]. One decrypt at a time. */
internal object EngineClient {

    @Volatile private var activeEngine: Messenger? = null

    fun cancel() {
        val engine = activeEngine ?: return
        try { engine.send(Message.obtain(null, MSG_CANCEL)) } catch (_: RemoteException) {}
    }

    suspend fun decrypt(
        ctx: Context,
        input: Uri,
        output: Uri,
        format: OutputFormat,
        originalName: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit,
    ): DecryptResult = suspendCancellableCoroutine { cont ->
        val replyThread = HandlerThread("cia3ds-engine-client").apply { start() }
        val finished = AtomicBoolean(false)
        var conn: ServiceConnection? = null

        fun log(line: String) {
            LogStream.append(line)
            logEmit(line)
        }

        // Callers claim `finished` first, so exactly one of them completes.
        fun complete(result: DecryptResult) {
            activeEngine = null
            conn?.let { c -> runCatching { ctx.unbindService(c) } }
            replyThread.quitSafely()
            if (cont.isActive) cont.resume(result)
        }

        fun finish(result: DecryptResult) {
            if (finished.compareAndSet(false, true)) complete(result)
        }

        // Process death is reported twice (binder death + service disconnect),
        // on different threads; only the first one logs.
        fun crashed() {
            if (!finished.compareAndSet(false, true)) return
            Log.e(TAG, "engine process died while decrypting $originalName")
            log("ERR: the decryption engine crashed on this file.")
            log("This is usually a native crash in ctrtool/makerom caused by an")
            log("unusual or damaged file. The file was skipped; the lines above")
            log("show the last step reached.")
            complete(DecryptResult.Failure("The decryption engine crashed on this file (skipped)"))
        }

        val replies = Messenger(Handler(replyThread.looper) { msg ->
            val text = msg.data?.getString(KEY_TEXT) ?: ""
            when (msg.what) {
                MSG_PROGRESS -> progressEmit(msg.arg1, text)
                MSG_LOG -> log(text)
                MSG_RESULT -> finish(
                    when (msg.data?.getString(KEY_RESULT)) {
                        RESULT_SUCCESS -> DecryptResult.Success
                        RESULT_ALREADY -> DecryptResult.AlreadyDecrypted
                        else -> DecryptResult.Failure(text.ifEmpty { "Engine error" })
                    }
                )
            }
            true
        })

        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null || finished.get()) return
                val engine = Messenger(binder)
                activeEngine = engine
                try {
                    binder.linkToDeath({ crashed() }, 0)
                } catch (_: RemoteException) {
                    crashed()
                    return
                }
                val m = Message.obtain(null, MSG_DECRYPT).apply {
                    replyTo = replies
                    data = Bundle().apply {
                        putString(KEY_INPUT, input.toString())
                        putString(KEY_OUTPUT, output.toString())
                        putString(KEY_FORMAT, format.name)
                        putString(KEY_ORIGINAL_NAME, originalName)
                    }
                }
                try { engine.send(m) } catch (_: RemoteException) { crashed() }
            }

            override fun onServiceDisconnected(name: ComponentName?) = crashed()
            override fun onBindingDied(name: ComponentName?) = crashed()
            override fun onNullBinding(name: ComponentName?) =
                finish(DecryptResult.Failure("Could not start the decryption engine"))
        }
        conn = c

        cont.invokeOnCancellation {
            cancel()
            finish(DecryptResult.Failure("Cancelled by user"))
        }

        val bound = runCatching {
            ctx.bindService(
                Intent(ctx, EngineService::class.java),
                c,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
            )
        }.getOrDefault(false)
        if (!bound) finish(DecryptResult.Failure("Could not start the decryption engine"))
    }
}

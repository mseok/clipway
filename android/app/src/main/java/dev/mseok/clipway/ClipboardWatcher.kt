package dev.mseok.clipway

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import dev.mseok.clipway.WatcherMonitor.State
import dev.mseok.clipway.protocol.Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

/** App-side handle on the Shizuku clipboard watcher. */
class ClipboardWatcher(
    private val context: Context,
    private val onCopy: (text: String, sensitive: Boolean) -> Unit,
    private val onImage: (mime: String, bytes: ByteArray, sensitive: Boolean) -> Unit,
) {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    internal val state get() = monitor.state

    private val serviceArgs = Shizuku.UserServiceArgs(
        ComponentName(context.packageName, ClipboardWatcherService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("clipwatch")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val callback = object : IClipboardCallback.Stub() {
        override fun onClipboardChanged(text: String?, sensitive: Boolean) {
            if (text != null) onCopy(text, sensitive)
        }

        override fun onImageCopied(data: ParcelFileDescriptor?, mime: String?, size: Int, sensitive: Boolean) {
            if (data == null) return
            val bytes = runCatching {
                ParcelFileDescriptor.AutoCloseInputStream(data).use { it.readNBytes(size.coerceIn(0, Wire.MAX_IMAGE_BYTES)) }
            }.getOrNull() ?: return
            if (mime != null && mime in Wire.IMAGE_TYPES && size in 1..Wire.MAX_IMAGE_BYTES && bytes.size == size) {
                onImage(mime, bytes, sensitive)
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            worker.launch {
                monitor.connected {
                    IClipboardWatcher.Stub.asInterface(checkNotNull(binder)).watch(callback)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            worker.launch { monitor.disconnected() }
        }
    }

    private val monitor: WatcherMonitor = WatcherMonitor(
        now = SystemClock::elapsedRealtime,
        access = {
            when {
                !Shizuku.pingBinder() -> State.NOT_RUNNING
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> State.NO_PERMISSION
                else -> null
            }
        },
        bind = { Shizuku.bindUserService(serviceArgs, connection) },
        reset = { Shizuku.unbindUserService(serviceArgs, connection, true) },
    )

    private var started = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        Shizuku.addBinderReceivedListenerSticky { refresh() }
        Shizuku.addBinderDeadListener { worker.launch { monitor.disconnected() } }
        Shizuku.addRequestPermissionResultListener { _, _ -> refresh() }
    }

    fun refresh(renew: Boolean = false) {
        worker.launch { monitor.check(renew) }
    }

    fun requestPermission() {
        if (Shizuku.pingBinder()) Shizuku.requestPermission(1)
    }
}

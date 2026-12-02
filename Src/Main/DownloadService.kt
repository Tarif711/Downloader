package com.freedm.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HttpException(val code: Int) : IOException("HTTP $code")

class DownloadService : Service() {

    companion object {
        const val ACTION_ADD = "com.freedm.app.ADD"
        const val ACTION_CANCEL = "com.freedm.app.CANCEL"
        const val ACTION_STOP_ALL = "com.freedm.app.STOP_ALL"
        const val EXTRA_URL = "url"
        const val EXTRA_ID = "id"
        private const val CHANNEL = "downloads"
        private const val NOTIF_ID = 1
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        private val nextId = AtomicInteger(1)

        fun add(ctx: Context, url: String) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, DownloadService::class.java).setAction(ACTION_ADD).putExtra(EXTRA_URL, url)
        )

        fun cancel(ctx: Context, id: Int) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, DownloadService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, id)
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<Int, Job>()
    private val calls = ConcurrentHashMap<Int, Call>()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val ch = NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must call startForeground quickly after startForegroundService().
        startFg()
        when (intent?.action) {
            ACTION_ADD -> intent.getStringExtra(EXTRA_URL)?.let { addDownload(it) }
            ACTION_CANCEL -> cancelDownload(intent.getIntExtra(EXTRA_ID, -1))
            ACTION_STOP_ALL -> DownloadStore.items.value.filter { it.active }.forEach { cancelDownload(it.id) }
        }
        if (jobs.isEmpty()) shutdown()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        releaseLocks()
        super.onDestroy()
    }

    // ---------- foreground + locks ----------

    private fun startFg() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            ServiceCompat.startForeground(this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    @Suppress("DEPRECATION")
    @Synchronized
    private fun acquireLocks() {
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FreeDM::cpu").apply {
                    setReferenceCounted(false)
                    acquire(12 * 60 * 60 * 1000L)
                }
        }
        if (wifiLock == null) {
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FreeDM::wifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
    }

    @Synchronized
    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun shutdown() {
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------- notification ----------

    private fun buildNotification(): Notification {
        val active = DownloadStore.items.value.filter { it.active }
        val speed = active.sumOf { it.speed }
        val known = active.filter { it.total > 0 }
        val totalB = known.sumOf { it.total }
        val doneB = known.sumOf { it.downloaded }
        val pct = if (totalB > 0) (doneB * 100 / totalB).toInt() else 0
        val text = when {
            active.isEmpty() -> "Idle"
            active.any { it.status == Status.RETRYING } && speed == 0L -> "Reconnecting…"
            else -> "${fmtSpeed(speed)}" + if (totalB > 0) " • $pct%" else ""
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading ${active.size} file(s)")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, pct, totalB <= 0)
            .addAction(0, "Stop all", stop)
            .build()
    }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun notifyDone(id: Int, name: String, ok: Boolean, msg: String = "") {
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(if (ok) "Download complete" else "Download failed")
            .setContentText(if (ok) "$name (saved in Downloads/FreeDM)" else "$name: $msg")
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(1000 + id, n)
    }

    // ---------- job management ----------

    private fun addDownload(url: String) {
        val id = nextId.getAndIncrement()
        DownloadStore.add(DlItem(id, url, guessName(url)))
        acquireLocks()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                download(id, url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "Error"
                DownloadStore.update(id) { it.copy(status = Status.FAILED, speed = 0, message = msg) }
                notifyDone(id, DownloadStore.get(id)?.name ?: "file", false, msg)
            }
        }
        jobs[id] = job
        job.invokeOnCompletion {
            jobs.remove(id)
            calls.remove(id)
            if (jobs.isEmpty()) shutdown() else refreshNotification()
        }
        job.start()
    }

    private fun cancelDownload(id: Int) {
        val item = DownloadStore.get(id) ?: return
        val job = jobs[id]
        if (job == null) { DownloadStore.remove(id); return }   // finished item: just remove from list
        DownloadStore.update(id) { it.copy(status = Status.CANCELLED, speed = 0) }
        calls[id]?.cancel()
        job.cancel()
        File(partDir(), "${item.url.hashCode()}.part").delete()
    }

    private fun partDir() = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)!!.apply { mkdirs() }

    // ---------- the actual downloader (resume + retry) ----------

    private suspend fun download(id: Int, url: String) {
        val part = File(partDir(), "${url.hashCode()}.part")   // same URL => resumes even after app restart
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val before = if (part.exists()) part.length() else 0L
            try {
                attemptDownload(id, url, part)
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (e is HttpException && e.code in 400..499 && e.code != 408 && e.code != 429) throw e
                if (part.exists() && part.length() > before) attempt = 0
                val waitMs = minOf(2000L * (1 shl minOf(attempt, 4)), 20000L)
                attempt++
                DownloadStore.update(id) {
                    it.copy(status = Status.RETRYING, speed = 0, message = "Connection lost, retrying…")
                }
                refreshNotification()
                delay(waitMs)
            }
        }
        val item = DownloadStore.get(id)!!
        val size = part.length()
        saveToDownloads(part, item.name)
        DownloadStore.update(id) { it.copy(status = Status.DONE, speed = 0, downloaded = size, total = size) }
        notifyDone(id, item.name, true)
    }

    private suspend fun attemptDownload(id: Int, url: String, part: File) {
        val existing = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(url).header("User-Agent", UA)
            .apply { if (existing > 0) header("Range", "bytes=$existing-") }
            .build()
        val call = client.newCall(req)
        calls[id] = call
        call.execute().use { resp ->
            if (resp.code == 416 && existing > 0) return          // already fully downloaded
            if (!resp.isSuccessful) throw HttpException(resp.code)

            val resumed = resp.code == 206 && existing > 0         // server honoured Range
            val start = if (resumed) existing else 0L
            val body = resp.body ?: throw IOException("Empty response")
            val len = body.contentLength()
            val total = if (len > 0) len + start else -1L
            nameFromDisposition(resp.header("Content-Disposition"))?.let { n ->
                DownloadStore.update(id) { it.copy(name = n) }
            }
            var done = start
            DownloadStore.update(id) {
                it.copy(status = Status.DOWNLOADING, total = total, downloaded = done, message = "")
            }

            FileOutputStream(part, resumed).use { out ->
                val buf = ByteArray(128 * 1024)
                val src = body.byteStream()
                var lastT = SystemClock.elapsedRealtime()
                var lastB = done
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastT >= 700) {
                        val speed = (done - lastB) * 1000 / (now - lastT)
                        lastT = now; lastB = done
                        DownloadStore.update(id) {
                            it.copy(downloaded = done, speed = speed, status = Status.DOWNLOADING, message = "")
                        }
                        refreshNotification()
                    }
                    currentCoroutineContext().ensureActive()
                }
            }
            if (total > 0 && done < total) throw IOException("Connection closed early")
        }
    }

    private fun saveToDownloads(src: File, name: String) {
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FreeDM")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Cannot create file in Downloads")
        contentResolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
        src.delete()
    }
}

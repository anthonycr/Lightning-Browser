package acr.browser.lightning.browser.tab

import android.app.AlertDialog
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.ExoPlayerAssetLoader
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

data class CapturedMedia(
    val url: String,
    val headers: Map<String, String>,
    val isHls: Boolean
)

object VideoGrabberHelper {
    private val capturedMap = ConcurrentHashMap<String, CapturedMedia>()
    private val capturedList = Collections.synchronizedList(mutableListOf<CapturedMedia>())
    private var lastDialogTime = 0L
    private const val CHANNEL_ID = "lightning_video_grabber_channel"

    fun clear() {
        capturedMap.clear()
        capturedList.clear()
        lastDialogTime = 0L
    }

    fun getCapturedList(): List<CapturedMedia> {
        return synchronized(capturedList) { capturedList.toList() }
    }

    fun checkAndNotify(view: WebView, request: WebResourceRequest) {
        val url = request.url.toString()
        val lower = url.lowercase()

        val isVideo = (lower.contains(".mp4") || lower.contains(".m3u8")) &&
            !lower.contains("init.mp4") &&
            !lower.endsWith(".ts") &&
            !lower.endsWith(".m4s")

        if (isVideo && !capturedMap.containsKey(url)) {
            val isHls = lower.contains(".m3u8")
            val headers = request.requestHeaders ?: emptyMap()
            val item = CapturedMedia(url = url, headers = headers, isHls = isHls)

            capturedMap[url] = item
            capturedList.add(item)

            view.post {
                val now = System.currentTimeMillis()
                if (now - lastDialogTime > 4000) {
                    lastDialogTime = now
                    showDownloadDialog(view)
                }
            }
        }
    }

    fun showDownloadDialog(view: WebView) {
        val context = view.context ?: return
        val snapshot = getCapturedList()
        if (snapshot.isEmpty()) return

        val items = snapshot.mapIndexed { index, media ->
            val tag = if (media.isHls) "[M3U8 -> MP4]" else "[MP4]"
            "${index + 1}. $tag ${media.url}"
        }.toTypedArray()

        val rawTitle = view.title?.replace(Regex("[^a-zA-Z0-9._-]"), "_")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: "Lightning_Video"

        AlertDialog.Builder(context)
            .setTitle("Video Terdeteksi (${items.size})")
            .setItems(items) { _, which ->
                val chosen = snapshot[which]
                startDownload(context.applicationContext, chosen, rawTitle, which + 1)
            }
            .setNeutralButton("Hapus Daftar") { _, _ -> clear() }
            .setNegativeButton("Tutup", null)
            .show()
    }

    fun startDownload(context: Context, media: CapturedMedia, title: String, index: Int) {
        val fileName = "${title}_$index.mp4"
        if (media.isHls) {
            downloadAndMergeHls(context, media, fileName)
        } else {
            downloadDirectMp4(context, media, fileName)
        }
    }

    private fun downloadDirectMp4(context: Context, media: CapturedMedia, fileName: String) {
        try {
            val req = DownloadManager.Request(Uri.parse(media.url))
            media.headers.forEach { (key, value) -> req.addRequestHeader(key, value) }
            val cookie = CookieManager.getInstance().getCookie(media.url)
            if (!cookie.isNullOrEmpty()) req.addRequestHeader("Cookie", cookie)

            req.setTitle(fileName)
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)

            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            dm?.enqueue(req)
            Toast.makeText(context, "Mengunduh MP4: $fileName", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(context, "Gagal unduh: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    @OptIn(UnstableApi::class)
    private fun downloadAndMergeHls(context: Context, media: CapturedMedia, fileName: String) {
        Handler(Looper.getMainLooper()).post {
            try {
                createNotificationChannel(context)
                val notifId = (System.currentTimeMillis() % 10000).toInt()
                val notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

                val notifBuilder = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("Menggabungkan Video HLS")
                    .setContentText("Memproses: $fileName")
                    .setOngoing(true)
                    .setProgress(0, 0, true)

                notifManager.notify(notifId, notifBuilder.build())
                Toast.makeText(context, "Mulai mengunduh & menggabungkan: $fileName", Toast.LENGTH_SHORT).show()

                val requestProperties = mutableMapOf<String, String>()
                media.headers.forEach { (k, v) ->
                    if (!k.equals("User-Agent", ignoreCase = true)) {
                        requestProperties[k] = v
                    }
                }
                val cookie = CookieManager.getInstance().getCookie(media.url)
                if (!cookie.isNullOrEmpty()) {
                    requestProperties["Cookie"] = cookie
                }
                val userAgent = media.headers.entries
                    .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                    ?: "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

                val httpDataSourceFactory = DefaultHttpDataSource.Factory()
                    .setUserAgent(userAgent)
                    .setDefaultRequestProperties(requestProperties)
                    .setAllowCrossProtocolRedirects(true)

                val hlsMediaSourceFactory = HlsMediaSource.Factory(httpDataSourceFactory)
                val assetLoaderFactory = ExoPlayerAssetLoader.Factory(
                    context,
                    DefaultDecoderFactory.Builder(context).build(),
                    Clock.DEFAULT,
                    hlsMediaSourceFactory
                )

                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                val outputFile = File(downloadsDir, fileName)
                if (outputFile.exists()) outputFile.delete()

                val mediaItem = MediaItem.Builder()
                    .setUri(Uri.parse(media.url))
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build()

                val transformer = Transformer.Builder(context)
                    .setAssetLoaderFactory(assetLoaderFactory)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            notifBuilder
                                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                                .setContentTitle("Selesai: $fileName")
                                .setContentText("Tersimpan di folder Download")
                                .setOngoing(false)
                                .setProgress(0, 0, false)
                            notifManager.notify(notifId, notifBuilder.build())
                            Toast.makeText(context, "Selesai disimpan: $fileName", Toast.LENGTH_LONG).show()
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            notifBuilder
                                .setSmallIcon(android.R.drawable.stat_notify_error)
                                .setContentTitle("Gagal Menggabungkan")
                                .setContentText(exportException.localizedMessage ?: "Error tidak diketahui")
                                .setOngoing(false)
                                .setProgress(0, 0, false)
                            notifManager.notify(notifId, notifBuilder.build())
                            Toast.makeText(context, "Gagal M3U8: ${exportException.message}", Toast.LENGTH_LONG).show()
                        }
                    })
                    .build()

                transformer.start(mediaItem, outputFile.absolutePath)
            } catch (e: Exception) {
                Toast.makeText(context, "Error Transformer: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Video Grabber Downloader",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.createNotificationChannel(channel)
        }
    }
}

package acr.browser.lightning.browser.tab

import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.io.File
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class CapturedMedia(
    val url: String,
    val headers: Map<String, String>,
    val isHls: Boolean,
    val timestamp: Long = System.currentTimeMillis()
)

object VideoGrabberHelper {
    private val capturedMap = ConcurrentHashMap<String, CapturedMedia>()
    private val capturedList = Collections.synchronizedList(mutableListOf<CapturedMedia>())
    private var currentFabRef: WeakReference<TextView>? = null
    private const val CHANNEL_ID = "lightning_video_grabber_channel"
    private const val FAB_TAG = "LIGHTNING_VIDEO_GRABBER_FAB"

    fun clear() {
        capturedMap.clear()
        capturedList.clear()
        Handler(Looper.getMainLooper()).post {
            currentFabRef?.get()?.visibility = View.GONE
        }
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
                updateFloatingButton(view)
            }
        }
    }

    private fun updateFloatingButton(webView: WebView) {
        val count = capturedList.size
        val rootContent = webView.rootView?.findViewById<ViewGroup>(android.R.id.content) ?: return

        var fab = rootContent.findViewWithTag<TextView>(FAB_TAG)
        if (count == 0) {
            fab?.visibility = View.GONE
            return
        }

        if (fab == null) {
            fab = createDraggableFab(webView, rootContent)
            rootContent.addView(fab)
        }

        currentFabRef = WeakReference(fab)
        fab.text = "⬇ Video ($count)"
        fab.visibility = View.VISIBLE
    }

    private fun createDraggableFab(webView: WebView, parent: ViewGroup): TextView {
        val context = webView.context
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val fab = TextView(context).apply {
            tag = FAB_TAG
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(10), dp(16), dp(10))
            elevation = dp(8).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#E53935"))
                setStroke(dp(1), Color.parseColor("#40FFFFFF"))
            }
        }

        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            rightMargin = dp(16)
            bottomMargin = dp(76)
        }
        fab.layoutParams = params

        // Mendukung geser (drag) & klik (tap)
        var dX = 0f
        var dY = 0f
        var startRawX = 0f
        var startRawY = 0f
        var isDragging = false

        fab.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dX = v.x - event.rawX
                    dY = v.y - event.rawY
                    startRawX = event.rawX
                    startRawY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val moveX = abs(event.rawX - startRawX)
                    val moveY = abs(event.rawY - startRawY)
                    if (moveX > dp(6) || moveY > dp(6)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val maxX = (parent.width - v.width).coerceAtLeast(0).toFloat()
                        val maxY = (parent.height - v.height).coerceAtLeast(0).toFloat()
                        v.x = (event.rawX + dX).coerceIn(0f, maxX)
                        v.y = (event.rawY + dY).coerceIn(0f, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        showBottomSheet(webView)
                    }
                    true
                }
                else -> false
            }
        }

        return fab
    }

    fun showBottomSheet(webView: WebView) {
        val context = webView.context ?: return
        val snapshot = getCapturedList()
        if (snapshot.isEmpty()) return

        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val sheetDialog = BottomSheetDialog(context)

        val rootLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(20))
            setBackgroundColor(Color.parseColor("#1E1E1E"))
        }

        // Header Bar
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }

        val titleText = TextView(context).apply {
            text = "Video Terdeteksi (${snapshot.size})"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val clearBtn = TextView(context).apply {
            text = "Hapus Semua"
            setTextColor(Color.parseColor("#FF8A80"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                clear()
                sheetDialog.dismiss()
                Toast.makeText(context, "Daftar video dibersihkan", Toast.LENGTH_SHORT).show()
            }
        }

        headerRow.addView(titleText)
        headerRow.addView(clearBtn)
        rootLayout.addView(headerRow)

        val scrollView = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val rawTitle = webView.title?.replace(Regex("[^a-zA-Z0-9._-]"), "_")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: "Lightning_Video"

        snapshot.forEachIndexed { index, media ->
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    setColor(Color.parseColor("#2C2C2C"))
                }
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = dp(8)
                layoutParams = lp
            }

            val infoCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(10)
                }
            }

            val badgeText = TextView(context).apply {
                text = if (media.isHls) "#${index + 1} • M3U8 (Gabung MP4)" else "#${index + 1} • MP4 Langsung"
                setTextColor(if (media.isHls) Color.parseColor("#81C784") else Color.parseColor("#64B5F6"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
            }

            val urlText = TextView(context).apply {
                text = media.url
                setTextColor(Color.parseColor("#CCCCCC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, dp(2), 0, 0)
            }

            infoCol.addView(badgeText)
            infoCol.addView(urlText)

            val downloadBtn = Button(context).apply {
                text = "Unduh"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                isAllCaps = false
                setPadding(dp(14), dp(4), dp(14), dp(4))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#1E88E5"))
                }
                setOnClickListener {
                    sheetDialog.dismiss()
                    startDownload(context.applicationContext, media, rawTitle, index + 1)
                }
            }

            card.addView(infoCol)
            card.addView(downloadBtn)
            listContainer.addView(card)
        }

        scrollView.addView(listContainer)
        rootLayout.addView(scrollView)

        sheetDialog.setContentView(rootLayout)
        sheetDialog.show()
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

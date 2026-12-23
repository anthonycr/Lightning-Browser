package acr.browser.lightning.browser.tab

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.app.Dialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayout
import com.permissionx.guolindev.PermissionX
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class CapturedMedia(
    val url: String,
    val headers: Map<String, String>,
    val isHls: Boolean,
    val isDash: Boolean = false,
    val resolution: String? = null,
    val mimeType: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

object VideoGrabberHelper {
    private val lock = Any()
    private val capturedMap = LinkedHashMap<String, CapturedMedia>()
    private val installedBridges = Collections.synchronizedMap(WeakHashMap<WebView, Boolean>())
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "lightning-video-grabber").apply { isDaemon = true }
    }
    private var currentFabRef: WeakReference<TextView>? = null
    private var activeWebViewRef: WeakReference<WebView>? = null
    private const val CHANNEL_ID = "lightning_video_grabber_channel"
    private const val FAB_TAG = "LIGHTNING_VIDEO_GRABBER_FAB"
    private const val JS_BRIDGE_NAME = "LightningVideoGrabber"

    fun clear() {
        synchronized(lock) {
            capturedMap.clear()
        }
        Handler(Looper.getMainLooper()).post {
            currentFabRef?.get()?.visibility = View.GONE
        }
    }

    fun getCapturedList(): List<CapturedMedia> {
        return synchronized(lock) { capturedMap.values.toList() }
    }

    fun checkAndNotify(view: WebView, request: WebResourceRequest) {
        val url = request.url.toString()
        val requestHeaders = request.requestHeaders.toMap()
        if (!isHttpUrl(url) || isIgnoredSegment(url)) return

        val path = Uri.parse(url).path.orEmpty().lowercase()
        val knownMime = mimeFromUrl(path)
        if (knownMime != null) {
            captureCandidate(view, url, requestHeaders, knownMime)
        } else if (shouldProbe(url, requestHeaders)) {
            ioExecutor.execute {
                val mime = probeContentType(url, requestHeaders) ?: return@execute
                if (isSupportedMime(mime)) {
                    captureCandidate(view, url, requestHeaders, mime)
                }
            }
        }
    }

    @android.annotation.SuppressLint("JavascriptInterface")
    fun scanPage(view: WebView) {
        if (!view.settings.javaScriptEnabled) return
        activeWebViewRef = WeakReference(view)
        synchronized(installedBridges) {
            if (installedBridges[view] != true) {
                view.addJavascriptInterface(JavascriptBridge(view), JS_BRIDGE_NAME)
                installedBridges[view] = true
            }
        }
        view.evaluateJavascript(DOM_SCANNER, null)
    }

    private fun captureCandidate(
        view: WebView,
        url: String,
        suppliedHeaders: Map<String, String>,
        mimeType: String?,
        resolution: String? = null
    ) {
        if (!isHttpUrl(url) || isIgnoredSegment(url)) return
        view.post {
            val path = Uri.parse(url).path.orEmpty().lowercase()
            val effectiveMime = if (mimeType.isNullOrBlank() || !isSupportedMime(mimeType)) {
                mimeFromUrl(path) ?: mimeType
            } else {
                mimeType
            }
            if (effectiveMime.isNullOrBlank() || !isSupportedMime(effectiveMime)) {
                ioExecutor.execute {
                    val probedMime = probeContentType(url, suppliedHeaders) ?: return@execute
                    if (isSupportedMime(probedMime)) {
                        captureCandidate(view, url, suppliedHeaders, probedMime, resolution)
                    }
                }
                return@post
            }

            val isHls = isHlsMime(effectiveMime) || path.endsWith(".m3u8")
            val isDash = isDashMime(effectiveMime) || path.endsWith(".mpd")
            val media = CapturedMedia(
                url = url,
                headers = completeHeaders(view, url, suppliedHeaders),
                isHls = isHls,
                isDash = isDash,
                resolution = resolution,
                mimeType = effectiveMime
            )
            val key = "$url|${resolution.orEmpty()}"
            val inserted = synchronized(lock) {
                if (capturedMap.containsKey(key)) {
                    false
                } else {
                    capturedMap[key] = media
                    true
                }
            }
            if (!inserted) return@post
            activeWebViewRef = WeakReference(view)
            updateFloatingButton(view)
            if (media.isHls) {
                val weakView = WeakReference(view)
                ioExecutor.execute { parseMasterPlaylist(media, weakView) }
            }
        }
    }

    private fun completeHeaders(
        view: WebView,
        url: String,
        suppliedHeaders: Map<String, String>
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        result.putAll(suppliedHeaders)

        fun hasHeader(name: String) = result.keys.any { it.equals(name, ignoreCase = true) }
        fun addIfMissing(name: String, value: String?) {
            if (!hasHeader(name) && !value.isNullOrBlank()) result[name] = value
        }

        addIfMissing("Referer", view.url)
        addIfMissing("User-Agent", view.settings.userAgentString)
        val cookie = CookieManager.getInstance().getCookie(url)
        if (!cookie.isNullOrBlank()) {
            result.keys.firstOrNull { it.equals("Cookie", ignoreCase = true) }?.let(result::remove)
            result["Cookie"] = cookie
        }
        return result.toMap()
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("http://", ignoreCase = true)

    private fun isIgnoredSegment(url: String): Boolean {
        val path = Uri.parse(url).lastPathSegment.orEmpty().lowercase()
        return path == "init.mp4" || path.endsWith(".ts") || path.endsWith(".m4s")
    }

    private fun mimeFromUrl(path: String): String? = when {
        path.endsWith(".m3u8") || path.endsWith("/master.txt") || path.endsWith("/playlist.txt") ->
            "application/vnd.apple.mpegurl"
        path.endsWith(".mp4") -> "video/mp4"
        path.endsWith(".webm") -> "video/webm"
        path.endsWith(".mpd") -> "application/dash+xml"
        else -> null
    }

    private fun isHlsMime(mimeType: String?): Boolean {
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase()
        return mime == "application/vnd.apple.mpegurl" ||
            mime == "application/x-mpegurl" ||
            mime == "audio/mpegurl"
    }

    private fun isDashMime(mimeType: String?): Boolean =
        mimeType?.substringBefore(';')?.trim()?.equals("application/dash+xml", true) == true

    private fun isSupportedMime(mimeType: String): Boolean =
        isHlsMime(mimeType) || isDashMime(mimeType) ||
            mimeType.substringBefore(';').trim().startsWith("video/", ignoreCase = true)

    private fun shouldProbe(url: String, headers: Map<String, String>): Boolean {
        val uri = Uri.parse(url)
        val path = uri.path.orEmpty().lowercase()
        val lastSegment = uri.lastPathSegment.orEmpty()
        val isPlaylistText = lastSegment.endsWith(".txt")
        val hasNoExtension = !lastSegment.contains('.')
        if (!isPlaylistText && !hasNoExtension) return false

        val clues = "$path ${uri.encodedQuery.orEmpty()}".lowercase()
        val accept = headers.entries.firstOrNull {
            it.key.equals("Accept", ignoreCase = true)
        }?.value.orEmpty()
        return isPlaylistText || accept.contains("video") ||
            clues.containsAny("video", "stream", "playlist", "manifest", "master", "media", "play", "hls")
    }

    private fun String.containsAny(vararg terms: String): Boolean =
        terms.any { contains(it) }

    private fun applyMediaHeaders(connection: HttpURLConnection, headers: Map<String, String>) {
        val allowedHeaders = setOf("referer", "user-agent", "cookie", "accept", "origin")
        headers.forEach { (name, value) ->
            if (name.lowercase() in allowedHeaders) connection.setRequestProperty(name, value)
        }
    }

    private fun probeContentType(url: String, headers: Map<String, String>): String? {
        fun probe(method: String): String? {
            val connection = URL(url).openConnection() as? HttpURLConnection ?: return null
            try {
                connection.requestMethod = method
                connection.connectTimeout = 3500
                connection.readTimeout = 3500
                connection.instanceFollowRedirects = true
                applyMediaHeaders(connection, headers)
                if (method == "GET") connection.setRequestProperty("Range", "bytes=0-0")
                val status = connection.responseCode
                if (status !in 200..399) return null
                return connection.contentType?.substringBefore(';')?.trim()
            } catch (_: IOException) {
                return null
            } finally {
                connection.disconnect()
            }
        }

        val headType = probe("HEAD")
        return if (headType != null && isSupportedMime(headType)) headType else probe("GET")
    }

    private fun parseMasterPlaylist(media: CapturedMedia, viewRef: WeakReference<WebView>) {
        val connection = try {
            URL(media.url).openConnection() as? HttpURLConnection ?: return
        } catch (_: IOException) {
            return
        }
        val variants = mutableListOf<Pair<String, String?>>()
        try {
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.instanceFollowRedirects = true
            applyMediaHeaders(connection, media.headers)
            connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                var pendingResolution: String? = null
                var totalCharacters = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    totalCharacters += line.length
                    if (totalCharacters > 1_000_000) break
                    if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                        val resolution = RESOLUTION_REGEX.find(line)?.let {
                            "${it.groupValues[2]}p"
                        } ?: NAME_REGEX.find(line)?.groupValues?.get(1)
                        pendingResolution = resolution ?: "HLS"
                    } else if (pendingResolution != null && line.isNotBlank() &&
                        !line.startsWith('#')
                    ) {
                        val variantUrl = URI(media.url).resolve(line.trim()).toString()
                        variants += variantUrl to pendingResolution
                        pendingResolution = null
                    }
                }
            }
        } catch (_: IOException) {
            return
        } catch (_: URISyntaxException) {
            return
        } catch (_: IllegalArgumentException) {
            return
        } finally {
            connection.disconnect()
        }

        val view = viewRef.get() ?: return
        variants.forEach { (url, resolution) ->
            captureCandidate(
                view,
                url,
                media.headers,
                "application/vnd.apple.mpegurl",
                resolution
            )
        }
    }

    class JavascriptBridge(view: WebView) {
        private val viewRef = WeakReference(view)

        @JavascriptInterface
        fun onVideoDetected(url: String, mimeType: String?) {
            val view = viewRef.get() ?: return
            view.post {
                captureCandidate(view, url, emptyMap(), mimeType)
            }
        }
    }

    private val DOM_SCANNER = """
        (function() {
          var seen = new Set();
          function send(url, type) {
            if (!url || seen.has(url) || !/^https?:/i.test(url)) return;
            seen.add(url);
            try { $JS_BRIDGE_NAME.onVideoDetected(url, type || ''); } catch (e) {}
          }
          function scan(doc) {
            if (!doc) return;
            doc.querySelectorAll('video').forEach(function(video) {
              send(video.currentSrc, video.getAttribute('type'));
              video.querySelectorAll('source').forEach(function(source) {
                send(source.src, source.type);
              });
            });
            doc.querySelectorAll('source').forEach(function(source) {
              send(source.src, source.type);
            });
            doc.querySelectorAll('iframe').forEach(function(frame) {
              try { scan(frame.contentDocument); } catch (e) {}
            });
          }
          scan(document);
          var observer = new MutationObserver(function() { scan(document); });
          if (document.documentElement) {
            observer.observe(document.documentElement, {
              childList: true, subtree: true, attributes: true, attributeFilter: ['src']
            });
          }
          var timer = setInterval(function() { scan(document); }, 1500);
          setTimeout(function() { clearInterval(timer); observer.disconnect(); }, 60000);
        })();
    """.trimIndent()

    private val RESOLUTION_REGEX = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
    private val NAME_REGEX = Regex("NAME=\"([^\"]+)\"", RegexOption.IGNORE_CASE)

    private fun updateFloatingButton(webView: WebView) {
        val count = getCapturedList().size
        val activity = webView.context.findActivity() ?: return
        val decorView = activity.window.decorView as? ViewGroup ?: return

        var fab = decorView.findViewWithTag<TextView>(FAB_TAG)
        if (count == 0) {
            fab?.visibility = View.GONE
            return
        }

        if (fab == null) {
            fab = createDraggableFab(webView, decorView)
            decorView.addView(fab)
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
            elevation = dp(1000).toFloat()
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
                        activeWebViewRef?.get()?.let(::showBottomSheet)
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
        DownloadTaskManager.initialize(context)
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
            text = "${webView.title.orEmpty().ifBlank { "Halaman" }} · Video (${snapshot.size})"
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

        val downloadsBtn = ImageButton(context).apply {
            setImageResource(android.R.drawable.stat_sys_download)
            contentDescription = "Daftar Unduhan"
            setColorFilter(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { showDownloadManager(context) }
        }

        headerRow.addView(titleText)
        headerRow.addView(downloadsBtn)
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
                text = when {
                    media.isHls -> "#${index + 1} • [M3U8 ${media.resolution ?: "Auto"} -> MP4]"
                    media.isDash -> "#${index + 1} • [MPD -> MP4]"
                    else -> "#${index + 1} • [${directLabel(media)}]"
                }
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
                    val extension = if (media.isHls || media.isDash) "mp4" else directExtension(media)
                    showDownloadConfirmation(
                        context = context,
                        media = media,
                        suggestedFileName = "Lightning_Video_${rawTitle}_${index + 1}.$extension"
                    )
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

    private fun showDownloadConfirmation(
        context: Context,
        media: CapturedMedia,
        suggestedFileName: String
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        val nameInput = EditText(context).apply {
            setSingleLine(true)
            setText(suggestedFileName)
            setSelection(text.length)
            hint = "Nama file"
        }
        val mediaInfo = TextView(context).apply {
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(12), 0, 0)
            text = buildString {
                append("Tipe: ")
                append(
                    when {
                        media.isHls -> "HLS -> MP4"
                        media.isDash -> "DASH -> MP4"
                        directExtension(media) == "mp4" -> "MP4 Langsung"
                        else -> "${directExtension(media).uppercase(Locale.ROOT)} Langsung"
                    }
                )
                media.resolution?.let { append("\nResolusi: $it") }
                append("\nUkuran: ")
                append(if (media.isHls || media.isDash) "Bergantung pada durasi video" else "Memeriksa...")
            }
        }
        content.addView(nameInput)
        content.addView(mediaInfo)

        val confirmation = AlertDialog.Builder(context)
            .setTitle("Konfirmasi Unduhan")
            .setView(content)
            .setPositiveButton("Mulai Unduh", null)
            .setNeutralButton("Salin URL") { _, _ ->
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("URL video", media.url))
                Toast.makeText(context, "URL video disalin", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .create()
        confirmation.setOnShowListener {
            confirmation.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val fileName = normalizeVideoFileName(nameInput.text.toString(), media)
                if (fileName == null) {
                    nameInput.error = "Masukkan nama file yang valid"
                } else {
                    confirmation.dismiss()
                    startDownload(context, media, fileName)
                }
            }
        }
        confirmation.show()

        if (!media.isHls && !media.isDash) {
            ioExecutor.execute {
                val size = contentLength(media)
                Handler(Looper.getMainLooper()).post {
                    if (confirmation.isShowing) {
                        mediaInfo.text = buildString {
                            append("Tipe: ")
                            append(if (directExtension(media) == "mp4") "MP4 Langsung" else "${directExtension(media).uppercase(Locale.ROOT)} Langsung")
                            media.resolution?.let { append("\nResolusi: $it") }
                            append("\nUkuran: ")
                            append(size?.let(::formatFileSize) ?: "Tidak diketahui")
                        }
                    }
                }
            }
        }
    }

    private fun normalizeVideoFileName(value: String, media: CapturedMedia): String? {
        val extension = if (media.isHls || media.isDash) "mp4" else directExtension(media)
        val sanitized = value.trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), "_")
            .trim('.', '_', ' ')
            .removeSuffixIgnoreCase(".$extension")
            .take(180)
            .trimEnd('.', '_', ' ')
        return sanitized.takeIf(String::isNotBlank)?.let { "$it.$extension" }
    }

    private fun String.removeSuffixIgnoreCase(suffix: String): String =
        if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length) else this

    private fun contentLength(media: CapturedMedia): Long? {
        val connection = try {
            URL(media.url).openConnection() as? HttpURLConnection ?: return null
        } catch (_: IOException) {
            return null
        }
        return try {
            connection.requestMethod = "HEAD"
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            applyMediaHeaders(connection, media.headers)
            connection.connect()
            connection.getHeaderFieldLong("Content-Length", -1L).takeIf { it >= 0L }
        } catch (_: IOException) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var size = bytes.toDouble()
        var unit = -1
        while (size >= 1024.0 && unit < units.lastIndex) {
            size /= 1024.0
            unit++
        }
        return String.format(Locale.getDefault(), "%.1f %s", size, units[unit])
    }

    private data class CompletedVideo(
        val name: String,
        val size: Long,
        val uri: Uri,
        val file: File? = null
    )

    private fun showDownloadManager(context: Context) {
        DownloadTaskManager.initialize(context)
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val dialog = Dialog(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(Color.parseColor("#1E1E1E"))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "Daftar Unduhan"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(context).apply {
            text = "Tutup"
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(10), dp(4), dp(10))
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(title)
        header.addView(close)
        root.addView(header)

        val tabs = TabLayout(context).apply {
            setTabTextColors(Color.LTGRAY, Color.WHITE)
            setSelectedTabIndicatorColor(Color.parseColor("#64B5F6"))
            addTab(newTab().setText("Sedang Berjalan"))
            addTab(newTab().setText("Selesai"))
        }
        root.addView(tabs)
        val scrollView = ScrollView(context)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        scrollView.addView(list)
        root.addView(
            scrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        dialog.setContentView(root)
        dialog.show()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#1E1E1E")))
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        var selectedTab = 0
        fun render() {
            list.removeAllViews()
            if (selectedTab == 0) {
                val activeTasks = DownloadTaskManager.tasks.value
                    .filter(VideoDownloadTask::isActive)
                    .sortedByDescending(VideoDownloadTask::updatedAt)
                if (activeTasks.isEmpty()) {
                    list.addView(managerEmptyText(context, "Tidak ada unduhan yang sedang berjalan"))
                    return
                }
                activeTasks.forEach { task ->
                    val card = managerTaskCard(context, task, ::dp)
                    val cancelButton = managerButton(context, "Stop / Batal", "#D32F2F", ::dp)
                    cancelButton.setOnClickListener {
                        if (task.downloadManagerId != null) {
                            val manager = context.getSystemService(DownloadManager::class.java)
                            val removed = manager?.remove(task.downloadManagerId) ?: 0
                            if (removed == 0) {
                                Toast.makeText(context, "Unduhan tidak dapat dihentikan", Toast.LENGTH_LONG).show()
                                return@setOnClickListener
                            }
                        }
                        task.ffmpegSessionId?.let { sessionId -> FFmpegKit.cancel(sessionId) }
                        DownloadTaskManager.cancel(task.id)
                        render()
                    }
                    card.addView(cancelButton)
                    list.addView(card)
                }
            } else {
                val videos = getCompletedVideos(context)
                if (videos.isEmpty()) {
                    list.addView(managerEmptyText(context, "Belum ada file MP4 di folder Download"))
                    return
                }
                videos.forEach { video ->
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(12), dp(12), dp(12))
                        background = managerCardBackground(::dp)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                    }
                    val name = TextView(context).apply {
                        text = video.name
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    }
                    val size = TextView(context).apply {
                        text = formatFileSize(video.size)
                        setTextColor(Color.LTGRAY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(0, dp(4), 0, dp(8))
                    }
                    val actions = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                    }
                    val playButton = managerButton(context, "Putar", "#1E88E5", ::dp)
                    playButton.setOnClickListener { playCompletedVideo(context, video) }
                    val deleteButton = managerButton(context, "Hapus", "#D32F2F", ::dp).apply {
                        setPadding(dp(12), dp(6), dp(12), dp(6))
                    }
                    deleteButton.setOnClickListener {
                        val deleted = if (video.file != null) {
                            video.file.delete()
                        } else {
                            context.contentResolver.delete(video.uri, null, null) > 0
                        }
                        if (deleted) render()
                        else Toast.makeText(context, "Gagal menghapus ${video.name}", Toast.LENGTH_LONG).show()
                    }
                    actions.addView(playButton)
                    actions.addView(deleteButton)
                    card.addView(name)
                    card.addView(size)
                    card.addView(actions)
                    list.addView(card)
                }
            }
        }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                selectedTab = tab.position
                render()
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = render()
        })

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope.launch {
            DownloadTaskManager.tasks.collect { render() }
        }
        dialog.setOnDismissListener { scope.cancel() }
        render()
    }

    private fun managerTaskCard(
        context: Context,
        task: VideoDownloadTask,
        dp: (Int) -> Int
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = managerCardBackground(dp)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
        addView(TextView(context).apply {
            text = task.fileName
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
        val status = when {
            task.status == VideoDownloadTask.STATUS_QUEUED -> "Menunggu..."
            task.ffmpegSessionId != null && task.isHls ->
                "Menggabungkan HLS... · ${formatDuration(task.processedMillis)}"
            task.ffmpegSessionId != null ->
                "Menggabungkan video... · ${formatDuration(task.processedMillis)}"
            task.totalBytes > 0L -> "Mengunduh MP4 · ${formatFileSize(task.bytesDownloaded)} / ${formatFileSize(task.totalBytes)}"
            else -> "Mengunduh MP4 · ${formatFileSize(task.bytesDownloaded)}"
        }
        addView(TextView(context).apply {
            text = status
            setTextColor(Color.LTGRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(5), 0, dp(10))
        })
    }

    private fun managerCardBackground(dp: (Int) -> Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(10).toFloat()
        setColor(Color.parseColor("#2C2C2C"))
    }

    private fun managerEmptyText(context: Context, message: String) = TextView(context).apply {
        text = message
        setTextColor(Color.LTGRAY)
        setGravity(Gravity.CENTER)
        setPadding(0, 48, 0, 48)
    }

    private fun managerButton(
        context: Context,
        label: String,
        color: String,
        dp: (Int) -> Int
    ) = Button(context).apply {
        text = label
        setTextColor(Color.WHITE)
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(Color.parseColor(color))
        }
    }

    private fun formatDuration(milliseconds: Long): String {
        val seconds = milliseconds.coerceAtLeast(0L) / 1000L
        return String.format(Locale.getDefault(), "%d:%02d", seconds / 60L, seconds % 60L)
    }

    private fun getCompletedVideos(context: Context): List<CompletedVideo> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            return directory.listFiles()
                .orEmpty()
                .filter { it.isFile && it.extension.equals("mp4", ignoreCase = true) }
                .map { file ->
                    CompletedVideo(
                        name = file.name,
                        size = file.length(),
                        uri = FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.fileprovider",
                            file
                        ),
                        file = file
                    )
                }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
        }

        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        return try {
            val cursor = context.contentResolver.query(collection, projection, null, null, null)
                ?: return emptyList()
            cursor.use {
                val idColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val pathColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                buildList {
                    while (it.moveToNext()) {
                        val name = it.getString(nameColumn) ?: continue
                        val path = it.getString(pathColumn).orEmpty()
                        if (!name.endsWith(".mp4", ignoreCase = true) ||
                            !path.startsWith(Environment.DIRECTORY_DOWNLOADS)
                        ) continue
                        val id = it.getLong(idColumn)
                        add(
                            CompletedVideo(
                                name = name,
                                size = it.getLong(sizeColumn),
                                uri = Uri.withAppendedPath(collection, id.toString())
                            )
                        )
                    }
                }.sortedBy { video -> video.name.lowercase(Locale.ROOT) }
            }
        } catch (e: SecurityException) {
            Toast.makeText(context, "Tidak dapat membaca folder Download: ${e.message}", Toast.LENGTH_LONG).show()
            emptyList()
        }
    }

    private fun playCompletedVideo(context: Context, video: CompletedVideo) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(video.uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, "Tidak ada pemutar video yang tersedia", Toast.LENGTH_LONG).show()
        } catch (e: SecurityException) {
            Toast.makeText(context, "Tidak dapat membuka ${video.name}: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun startDownload(context: Context, media: CapturedMedia, fileName: String) {
        DownloadTaskManager.initialize(context)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            val activity = context.findActivity()
            if (activity == null) {
                Toast.makeText(context, "Izin penyimpanan tidak tersedia", Toast.LENGTH_LONG).show()
                return
            }
            PermissionX.init(activity)
                .permissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                .request { allGranted, _, _ ->
                    if (allGranted) requestNotificationPermission(context, media, fileName)
                    else Toast.makeText(context, "Izin penyimpanan ditolak", Toast.LENGTH_LONG).show()
                }
            return
        }

        requestNotificationPermission(context, media, fileName)
    }

    private fun requestNotificationPermission(context: Context, media: CapturedMedia, fileName: String) {
        if ((!media.isHls && !media.isDash) ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            performDownload(context.applicationContext, media, fileName)
            return
        }

        val activity = context.findActivity()
        if (activity == null) {
            performDownload(context.applicationContext, media, fileName)
            return
        }
        PermissionX.init(activity)
            .permissions(Manifest.permission.POST_NOTIFICATIONS)
            .request { granted, _, _ ->
                if (!granted) {
                    Toast.makeText(
                        context,
                        "Notifikasi progres tidak diizinkan",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                performDownload(context.applicationContext, media, fileName)
            }
    }

    private fun performDownload(context: Context, media: CapturedMedia, fileName: String) {
        if (media.isHls || media.isDash) {
            downloadAndMergeStream(context, media, fileName)
        } else {
            downloadDirectMedia(context, media, fileName)
        }
    }

    private fun downloadDirectMedia(context: Context, media: CapturedMedia, fileName: String) {
        val taskId = DownloadTaskManager.create(fileName, isHls = false)
        try {
            val req = DownloadManager.Request(Uri.parse(media.url))
            val requestHeaders = LinkedHashMap(media.headers)
            val cookie = CookieManager.getInstance().getCookie(media.url)
            if (!cookie.isNullOrBlank() &&
                requestHeaders.keys.none { it.equals("Cookie", ignoreCase = true) }
            ) {
                requestHeaders["Cookie"] = cookie
            }
            requestHeaders.forEach { (key, value) -> req.addRequestHeader(key, value) }

            req.setTitle(fileName)
            req.setMimeType(media.mimeType ?: if (fileName.endsWith(".webm")) "video/webm" else "video/mp4")
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)

            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                ?: throw IllegalStateException("Download Manager tidak tersedia")
            val downloadId = dm.enqueue(req)
            DownloadTaskManager.attachDownloadManagerId(taskId, downloadId)
            Toast.makeText(context, "Mengunduh: $fileName", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            DownloadTaskManager.fail(taskId)
            Toast.makeText(context, "Gagal unduh: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun downloadAndMergeStream(context: Context, media: CapturedMedia, fileName: String) {
        val outputFile = try {
            val directory = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                File(context.cacheDir, "video-grabber")
            } else {
                @Suppress("DEPRECATION")
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            }
            if (!directory.exists() && !directory.mkdirs()) {
                throw IOException("Tidak dapat membuat folder unduhan")
            }
            File(directory, fileName).apply {
                if (exists() && !delete()) throw IOException("Tidak dapat mengganti file lama")
            }
        } catch (e: IOException) {
            Toast.makeText(context, "Gagal menyiapkan unduhan: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }

        createNotificationChannel(context)
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (notificationManager == null) {
            Toast.makeText(context, "Layanan notifikasi tidak tersedia", Toast.LENGTH_LONG).show()
            return
        }
        val taskId = DownloadTaskManager.create(fileName, isHls = media.isHls)
        val notificationId = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Menggabungkan video")
            .setContentText("Memulai: $fileName")
            .setOngoing(true)
            .setProgress(0, 0, true)
        notificationManager.notify(notificationId, notification.build())
        Toast.makeText(context, "Mulai menggabungkan: $fileName", Toast.LENGTH_SHORT).show()

        val requestHeaders = LinkedHashMap(media.headers)
        val cookie = CookieManager.getInstance().getCookie(media.url)
        if (!cookie.isNullOrBlank()) {
            requestHeaders.keys.firstOrNull { it.equals("Cookie", ignoreCase = true) }
                ?.let(requestHeaders::remove)
            requestHeaders["Cookie"] = cookie
        }
        val selectedHeaders = listOf("Referer", "User-Agent", "Cookie").mapNotNull { name ->
            requestHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.let { name to it.value }
        }
        val arguments = mutableListOf("-y")
        if (selectedHeaders.isNotEmpty()) {
            val headerBlock = selectedHeaders.joinToString(separator = "\r\n", postfix = "\r\n") {
                "${it.first}: ${it.second}"
            }
            arguments.addAll(listOf("-headers", headerBlock))
        }
        arguments.addAll(listOf("-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5"))
        arguments.addAll(listOf("-i", media.url, "-c", "copy"))
        if (media.isHls) arguments.addAll(listOf("-bsf:a", "aac_adtstoasc"))
        arguments.addAll(listOf("-movflags", "+faststart", outputFile.absolutePath))

        val lastProgressUpdate = AtomicLong(0L)
        val callbackStarted = AtomicBoolean(false)
        try {
            val session = FFmpegKit.executeWithArgumentsAsync(
                arguments.toTypedArray(),
                { session ->
                    callbackStarted.set(true)
                    if (ReturnCode.isSuccess(session.returnCode)) {
                        ioExecutor.execute {
                            try {
                                if (!outputFile.isFile || outputFile.length() == 0L) {
                                    throw IOException("FFmpeg menghasilkan file kosong")
                                }
                                val publishedUri = publishOutput(context, outputFile, fileName)
                                DownloadTaskManager.complete(taskId, publishedUri, outputFile.length())
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) outputFile.delete()
                                Handler(Looper.getMainLooper()).post {
                                    notificationManager.notify(
                                        notificationId,
                                        notification
                                            .setSmallIcon(android.R.drawable.stat_sys_download_done)
                                            .setContentTitle("Unduhan selesai")
                                            .setContentText("Tersimpan di Download: $fileName")
                                            .setOngoing(false)
                                            .setProgress(0, 0, false)
                                            .build()
                                    )
                                    Toast.makeText(
                                        context,
                                        "Tersimpan di Download: $fileName",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            } catch (e: Exception) {
                                DownloadTaskManager.fail(taskId)
                                Handler(Looper.getMainLooper()).post {
                                    notificationManager.notify(
                                        notificationId,
                                        notification
                                            .setSmallIcon(android.R.drawable.stat_notify_error)
                                            .setContentTitle("Gagal menyimpan video")
                                            .setContentText(e.localizedMessage ?: "Kesalahan penyimpanan")
                                            .setOngoing(false)
                                            .setProgress(0, 0, false)
                                            .build()
                                    )
                                    Toast.makeText(
                                        context,
                                        "Gagal menyimpan video: ${e.message}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    } else {
                        DownloadTaskManager.fail(taskId)
                        outputFile.delete()
                        Handler(Looper.getMainLooper()).post {
                            notificationManager.notify(
                                notificationId,
                                notification
                                    .setSmallIcon(android.R.drawable.stat_notify_error)
                                    .setContentTitle("Gagal menggabungkan video")
                                    .setContentText("FFmpeg berhenti (${session.returnCode})")
                                    .setOngoing(false)
                                    .setProgress(0, 0, false)
                                    .build()
                            )
                            Toast.makeText(context, "Gagal memproses stream video", Toast.LENGTH_LONG).show()
                        }
                    }
                },
                null,
                { statistics ->
                    val now = System.currentTimeMillis()
                    val previous = lastProgressUpdate.get()
                    if (now - previous >= 1000 && lastProgressUpdate.compareAndSet(previous, now)) {
                        val elapsedSeconds = (statistics.time / 1000).toLong()
                        DownloadTaskManager.updateFfmpegProgress(taskId, statistics.time)
                        Handler(Looper.getMainLooper()).post {
                            notificationManager.notify(
                                notificationId,
                                notification
                                    .setContentText("Diproses: ${elapsedSeconds}s · $fileName")
                                    .setProgress(0, 0, true)
                                    .build()
                            )
                        }
                    }
                }
            )
            if (!callbackStarted.get()) {
                DownloadTaskManager.attachFfmpegSession(taskId, session.sessionId)
            }
        } catch (e: Exception) {
            DownloadTaskManager.fail(taskId)
            notificationManager.notify(
                notificationId,
                notification
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle("Gagal memulai FFmpeg")
                    .setContentText(e.localizedMessage ?: "Kesalahan tidak diketahui")
                    .setOngoing(false)
                    .setProgress(0, 0, false)
                    .build()
            )
            Toast.makeText(context, "Gagal memulai FFmpeg: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun publishOutput(context: Context, outputFile: File, fileName: String): Uri {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return Uri.fromFile(outputFile)

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val destination = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Tidak dapat membuat file di folder Download")
        try {
            val output = resolver.openOutputStream(destination, "w")
                ?: throw IOException("Tidak dapat membuka file unduhan")
            outputFile.inputStream().use { input ->
                output.use { stream -> input.copyTo(stream) }
            }
            val completed = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(destination, completed, null, null)
            return destination
        } catch (e: Exception) {
            resolver.delete(destination, null, null)
            throw e
        }
    }

    private fun directExtension(media: CapturedMedia): String {
        val path = Uri.parse(media.url).path.orEmpty().lowercase()
        val mimeSubtype = media.mimeType?.substringBefore(';')?.substringAfter('/')?.lowercase()
        return when {
            path.endsWith(".webm") || mimeSubtype == "webm" -> "webm"
            path.endsWith(".mov") || mimeSubtype == "quicktime" -> "mov"
            path.endsWith(".mkv") || mimeSubtype == "x-matroska" -> "mkv"
            path.endsWith(".ogv") || mimeSubtype == "ogg" -> "ogv"
            path.endsWith(".mpg") || mimeSubtype == "mpeg" -> "mpg"
            else -> "mp4"
        }
    }

    private fun directLabel(media: CapturedMedia): String =
        directExtension(media).uppercase()

    private fun Context.findActivity(): Activity? {
        var current: Context = this
        while (current is ContextWrapper) {
            if (current is Activity) return current
            val next = current.baseContext
            if (next === current) return null
            current = next
        }
        return current as? Activity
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

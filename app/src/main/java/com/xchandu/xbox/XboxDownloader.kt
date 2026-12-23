package com.xchandu.xbox

import android.content.Context
import android.provider.Settings
import android.media.audiofx.LoudnessEnhancer
import android.media.AudioManager
import android.app.Activity
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Environment
import android.util.Base64
import android.os.StatFs
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread
import kotlin.math.ceil

class XboxDownloader(private val ctx: Context, private val webView: WebView) {

    init { activeWebView = webView }

    private class CancelledException : Exception("Cancelled")

    data class DownloadTask(
        val id: String,
        val url: String,
        val title: String,
        val headersJson: String,
        @Volatile var state: String = "downloading",
        @Volatile var pct: Int = 1,
        @Volatile var status: String = "Connecting...",
        @Volatile var paused: Boolean = false,
        @Volatile var cancelled: Boolean = false,
        val posterUrl: String = "",
        @Volatile var savedPosterPath: String = ""
    )

    companion object {
        val streams = CopyOnWriteArrayList<JSONObject>()
        val debugLogs = CopyOnWriteArrayList<JSONObject>()
        val tasks = ConcurrentHashMap<String, DownloadTask>()
        val taskOrder = CopyOnWriteArrayList<String>()
        private val checked = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        private val probePool = Executors.newFixedThreadPool(6)
        @Volatile var scannedCount = 0
        @Volatile var activeWebView: WebView? = null
        private var lastNotifMs = 0L

        private val skipHosts = listOf(
            "127.0.0.1", "localhost", "cdn.jsdelivr.net", "cdnjs.cloudflare.com", "unpkg.com", "themoviedb.org", "tmdb.org", "gstatic.com", "googleapis.com",
            "google-analytics", "doubleclick", "googletagmanager", "cloudflareinsights",
            "fonts.google", "facebook.com", "youtube.com", "clarity.ms"
        )
        private val hardSkipExts = listOf(
            ".js", ".css", ".svg", ".ico", ".woff", ".woff2", ".ttf", ".otf",
            ".vtt", ".srt", ".wasm", ".map", ".ts", ".m4s"
        )
        private val imgExts = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif")
        private val mediaHints = listOf("proxy", "m3u8", "hls", "mpd", "dash", "stream", "playlist", "master", "vod", "vid", "sacdn", "cdn", "manifest")

        fun onIntercept(url: String, referer: String, ua: String) = onIntercept(url, referer, "", ua)

        fun onIntercept(url: String, referer: String, origin: String, ua: String) {
            val m = HashMap<String, String>()
            if (referer.isNotEmpty()) m["Referer"] = referer
            if (origin.isNotEmpty()) m["Origin"] = origin
            if (ua.isNotEmpty()) m["User-Agent"] = ua
            onIntercept(url, m)
        }

        fun onIntercept(url: String, headers: Map<String, String>?) {
            if (!url.startsWith("http")) return
            scannedCount++
            if (!checked.add(url)) return

            val low = url.lowercase()
            if (skipHosts.any { low.contains(it) }) return
            val path = low.substringBefore("?")
            val hdrs = headers?.toMap() ?: emptyMap()

            val isHlsUrl = path.endsWith(".m3u8") || low.contains(".m3u8?") || low.contains("/m3u8") || low.contains("m3u8-proxy")
            val isDashUrl = path.endsWith(".mpd") || low.contains(".mpd?")
            val isMp4Url = path.endsWith(".mp4") || low.contains(".mp4?") || path.endsWith(".mkv") || path.endsWith(".webm")
            val fetchDest = hdrs.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value?.lowercase() ?: ""
            val isSkipAsset = hardSkipExts.any { path.endsWith(it) } || imgExts.any { path.endsWith(it) }
            val isVideoDest = !isSkipAsset && fetchDest == "video"

            if (isHlsUrl || isDashUrl || isMp4Url || isVideoDest) {
                val ck = getCookieSafe(url)
                val lbl = when {
                    isDashUrl -> "DASH Stream (MPD)"
                    isHlsUrl -> "HLS Stream"
                    else -> "MP4 Video"
                }
                addStream(url, hdrs, ck, lbl)
                return
            }

            if (hardSkipExts.any { path.endsWith(it) }) return
            if (imgExts.any { path.endsWith(it) } && mediaHints.none { low.contains(it) }) return

            probePool.execute { probeUrl(url, hdrs) }
        }

        private fun getCookieSafe(u: String): String =
            try { CookieManager.getInstance().getCookie(u) ?: "" } catch (_: Exception) { "" }

        private fun logDebug(urlStr: String, info: String) {
            val host = try { URL(urlStr).host } catch (_: Exception) { "?" }
            val path = try { URL(urlStr).path.take(40) } catch (_: Exception) { "" }
            val o = JSONObject().apply { put("host", host); put("path", path); put("info", info); put("url", urlStr) }
            debugLogs.add(0, o)
            while (debugLogs.size > 20) debugLogs.removeAt(debugLogs.size - 1)
        }

        private fun probeUrl(urlStr: String, hdrs: Map<String, String>) {
            var conn: HttpURLConnection? = null
            try {
                val ck = getCookieSafe(urlStr)
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 6000
                    readTimeout = 6000
                    setRequestProperty("Accept-Encoding", "identity")
                    for ((k, v) in hdrs) {
                        if (!k.equals("Accept-Encoding", true) && !k.equals("Range", true) && !k.equals("Host", true)) {
                            setRequestProperty(k, v)
                        }
                    }
                    if (ck.isNotEmpty() && hdrs.keys.none { it.equals("Cookie", true) }) setRequestProperty("Cookie", ck)
                }
                val code = conn.responseCode
                val ct = (conn.contentType ?: "").lowercase()
                if (code !in 200..299) {
                    logDebug(urlStr, "HTTP $code")
                    return
                }

                val rawIn: InputStream = conn.inputStream
                val inp: InputStream = if (conn.contentEncoding?.equals("gzip", true) == true) GZIPInputStream(rawIn) else rawIn
                val maxRead = if (ct.contains("json")) 12288 else 2048
                val buf = ByteArray(maxRead)
                var totalRead = 0
                while (totalRead < maxRead) {
                    val n = inp.read(buf, totalRead, maxRead - totalRead)
                    if (n <= 0) break
                    totalRead += n
                }
                try { inp.close() } catch (_: Exception) {}

                val head = if (totalRead > 0) String(buf, 0, totalRead, Charsets.UTF_8) else ""
                val isDash = ct.contains("dash+xml") || head.contains("<MPD")
                val isM3u8 = head.contains("#EXTM3U") || head.contains("#EXT-X-") || head.contains("#EXTINF") || ct.contains("mpegurl")
                val isMp4 = (ct.startsWith("video/") && !ct.contains("mp2t")) ||
                    (totalRead >= 8 && buf[4] == 102.toByte() && buf[5] == 116.toByte() && buf[6] == 121.toByte() && buf[7] == 112.toByte())

                if (isDash) {
                    addStream(urlStr, hdrs, ck, "DASH Video (MPD)")
                    logDebug(urlStr, "OK DASH")
                } else if (isM3u8) {
                    val lbl = if (head.contains("#EXT-X-STREAM-INF")) "HLS Master (HD)" else "HLS Stream"
                    addStream(urlStr, hdrs, ck, lbl)
                    logDebug(urlStr, "OK $lbl")
                } else if (isMp4) {
                    addStream(urlStr, hdrs, ck, "MP4 Video")
                    logDebug(urlStr, "OK MP4")
                } else if (ct.contains("json") || head.trimStart().startsWith("{")) {
                    val clean = head.replace("\\/", "/")
                    val hits = Regex("https?://[^\"'\\s<>]+").findAll(clean)
                    for (h in hits) {
                        val u = h.value
                        val ul = u.lowercase()
                        if (ul.contains("m3u8") || ul.contains(".mpd") || ul.contains("dash") || ul.contains("playlist") || ul.contains("master") || ul.contains(".mp4")) {
                            if (checked.add(u)) probePool.execute { probeUrl(u, hdrs) }
                        }
                    }
                    logDebug(urlStr, "json")
                } else {
                    logDebug(urlStr, ct.substringBefore(";").ifEmpty { "bin" })
                }
            } catch (e: Exception) {
                logDebug(urlStr, "err:${e.javaClass.simpleName}")
            } finally {
                conn?.disconnect()
            }
        }

        private fun addStream(url: String, hdrs: Map<String, String>, ck: String, type: String) {
            if (streams.any { it.optString("url") == url }) return
            val host = try { URL(url).host } catch (_: Exception) { "server" }
            val hJson = JSONObject()
            for ((k, v) in hdrs) hJson.put(k, v)
            if (ck.isNotEmpty() && !hJson.has("Cookie")) hJson.put("Cookie", ck)
            val obj = JSONObject().apply {
                put("url", url); put("type", type); put("host", host); put("headers", hJson)
            }
            if (type.contains("Master") || type.contains("DASH")) streams.add(0, obj) else streams.add(obj)
            while (streams.size > 10) streams.removeAt(streams.size - 1)
            activeWebView?.post {
                activeWebView?.evaluateJavascript("window._onStreamDetected && window._onStreamDetected(${streams.size});", null)
            }
        }

        fun clearStreams() { streams.clear(); debugLogs.clear(); checked.clear(); scannedCount = 0 }
    }

    @JavascriptInterface fun clearDetected() { clearStreams() }
    @JavascriptInterface fun getScannedCount(): Int = scannedCount
    @JavascriptInterface fun getDetectedStreams(): String {
        val arr = JSONArray(); for (s in streams) arr.put(s); return arr.toString()
    }
    @JavascriptInterface fun getDebugLog(): String {
        val arr = JSONArray(); for (d in debugLogs) arr.put(d); return arr.toString()
    }

    @JavascriptInterface
    fun getActiveDownloads(): String {
        val arr = JSONArray()
        for (id in taskOrder) {
            val t = tasks[id] ?: continue
            arr.put(JSONObject().apply {
                put("id", t.id); put("title", t.title); put("pct", t.pct)
                put("status", t.status); put("state", t.state)
            })
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun getOfflineList(): String {
        val f = File(ctx.filesDir, "xbox_offline.json")
        if (!f.exists()) return "[]"
        return try {
            val arr = JSONArray(f.readText())
            val valid = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val u = o.optString("url", "")
                val path = u.removePrefix("file://")
                if (path.isNotEmpty() && File(path).exists()) valid.put(o)
            }
            if (valid.length() != arr.length()) f.writeText(valid.toString())
            valid.toString()
        } catch (_: Exception) { "[]" }
    }

    @JavascriptInterface
    fun pauseDownload(id: String) {
        val t = tasks[id] ?: return
        if (t.state == "downloading") {
            t.paused = true
            t.state = "paused"
            sendProgress(t, t.pct, "Paused (${t.pct}%)", "paused", forceNotif = true)
        }
    }

    @JavascriptInterface
    fun resumeDownload(id: String) {
        val t = tasks[id] ?: return
        if (t.state == "paused") {
            t.paused = false
            t.state = "downloading"
            sendProgress(t, t.pct, "Resuming (${t.pct}%)...", "downloading", forceNotif = true)
        }
    }

    @JavascriptInterface
    fun cancelDownload(id: String) {
        val t = tasks[id] ?: return
        t.cancelled = true
        t.paused = false
        t.state = "cancelled"
        tasks.remove(id)
        taskOrder.remove(id)
        sendProgress(t, 0, "Cancelled", "cancelled", forceNotif = true)
    }

    @JavascriptInterface
    fun retryDownload(id: String) {
        val t = tasks[id] ?: return
        t.cancelled = false
        t.paused = false
        t.state = "downloading"
        t.pct = 1
        t.status = "Retrying..."
        runDownload(t)
    }

    @JavascriptInterface
    fun deleteOffline(fileUrl: String): Boolean {
        return try {
            val path = fileUrl.removePrefix("file://")
            val target = File(path)
            if (target.exists()) {
                val offDir = ctx.getExternalFilesDir("offline")
                if (offDir != null && target.parentFile != null &&
                    target.parentFile!!.parentFile?.absolutePath == offDir.absolutePath
                ) {
                    target.parentFile!!.deleteRecursively()
                } else {
                    target.delete()
                }
            }
            val f = File(ctx.filesDir, "xbox_offline.json")
            if (f.exists()) {
                val arr = JSONArray(f.readText())
                val out = JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    if (o.optString("url") != fileUrl) out.put(o) else { val pp = o.optString("poster", "").removePrefix("file://"); if (pp.isNotEmpty()) try { File(pp).delete() } catch (_: Exception) {} }
                }
                f.writeText(out.toString())
            }
            true
        } catch (_: Exception) { false }
    }

    @Volatile private var currentBoostPct = 0
    private var loudnessEnhancer: LoudnessEnhancer? = null

    @JavascriptInterface
    fun getProxyStreamUrlTyped(url: String, headersJson: String, streamType: String): String =
        XboxStreamProxy.register(url, headersJson, streamType)

    @JavascriptInterface
    fun getProxyStreamUrl(url: String, headersJson: String): String =
        XboxStreamProxy.register(url, headersJson)

    @JavascriptInterface
    fun getLastProxyError(): String = XboxStreamProxy.lastError

    @JavascriptInterface
    fun getFreeSpace(): String {
        return try {
            val st = StatFs(Environment.getDataDirectory().path)
            val gb = (st.availableBlocksLong * st.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)
            String.format(Locale.US, "%.1f GB available", gb)
        } catch (_: Exception) { "Offline Ready" }
    }

    @JavascriptInterface
    fun getPosterDataUrl(pathOrUrl: String): String {
        if (pathOrUrl.isBlank()) return ""
        if (pathOrUrl.startsWith("data:image")) return pathOrUrl
        val clean = pathOrUrl.removePrefix("file://")
        val nm = File(clean).name
        val cands = listOf(
            File(clean),
            File(File(ctx.filesDir, "posters"), nm),
            File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Xbox"), nm)
        )
        val f = cands.firstOrNull { it.exists() && it.length() > 200 } ?: return ""
        return try {
            val bytes = f.readBytes()
            if (bytes.size > 1_800_000) "" else "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (_: Exception) { "" }
    }

    @JavascriptInterface
    fun savePosterForOffline(videoUrl: String, posterHttpUrl: String, title: String) {
        if (!posterHttpUrl.startsWith("http")) return
        thread {
            val safe = title.replace(Regex("[^a-zA-Z0-9._ -]"), "_").take(48).trim().ifEmpty { "Xbox_Video" }
            val saved = downloadPosterToFolder(posterHttpUrl, safe)
            if (saved.isEmpty()) return@thread
            try {
                val f = File(ctx.filesDir, "xbox_offline.json")
                if (f.exists()) {
                    val arr = JSONArray(f.readText())
                    var changed = false
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        if (o.optString("url") == videoUrl) {
                            o.put("poster", saved)
                            changed = true
                        }
                    }
                    if (changed) f.writeText(arr.toString())
                }
            } catch (_: Exception) {}
            webView.post { webView.evaluateJavascript("window._onPosterSaved && window._onPosterSaved();", null) }
        }
    }

    @JavascriptInterface
    fun getBrightness(): Float {
        val act = ctx as? Activity ?: return 0.5f
        val cur = act.window.attributes.screenBrightness
        if (cur in 0f..1f) return cur
        return try {
            val sys = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            (sys / 255f).coerceIn(0.05f, 1f)
        } catch (_: Exception) { 0.5f }
    }

    @JavascriptInterface
    fun setBrightness(level: Float) {
        val act = ctx as? Activity ?: return
        val clamped = level.coerceIn(0.02f, 1.0f)
        act.runOnUiThread {
            try {
                val lp = act.window.attributes
                lp.screenBrightness = clamped
                act.window.attributes = lp
            } catch (_: Exception) {}
        }
    }

    @JavascriptInterface
    fun getVolumePercent(): Int {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val basePct = ((cur * 100f) / max).toInt().coerceIn(0, 100)
            if (basePct >= 100 && currentBoostPct > 0) 100 + currentBoostPct else basePct
        } catch (_: Exception) { 50 }
    }

    @JavascriptInterface
    fun setVolumePercent(pct: Int) {
        val clamped = pct.coerceIn(0, 200)
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            if (clamped <= 100) {
                currentBoostPct = 0
                val target = Math.round((clamped / 100f) * max).coerceIn(0, max)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                applyLoudnessBoost(0)
            } else {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
                currentBoostPct = clamped - 100
                applyLoudnessBoost(currentBoostPct)
            }
        } catch (_: Exception) {}
    }

    private fun applyLoudnessBoost(extraPct: Int) {
        try {
            if (extraPct <= 0) {
                loudnessEnhancer?.setTargetGain(0)
                loudnessEnhancer?.enabled = false
                return
            }
            if (loudnessEnhancer == null) loudnessEnhancer = LoudnessEnhancer(0)
            loudnessEnhancer?.setTargetGain(extraPct * 12)
            loudnessEnhancer?.enabled = true
        } catch (_: Exception) {}
    }

    @JavascriptInterface
    fun startDownloadWithPoster(url: String, title: String, posterUrl: String, headersJson: String) {
        val id = "dl_" + System.currentTimeMillis()
        val cleanTitle = title.trim().ifEmpty { "Xbox_Video" }
        val task = DownloadTask(id, url, cleanTitle, headersJson, posterUrl = posterUrl.trim())
        tasks[id] = task
        taskOrder.add(0, id)
        runDownload(task)
    }

    private fun downloadPosterToFolder(posterUrl: String, safe: String): String {
        if (!posterUrl.startsWith("http")) return ""
        return try {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Xbox")
            if (!dir.exists()) dir.mkdirs()
            val privDir = File(ctx.filesDir, "posters").apply { if (!exists()) mkdirs() }
            val privOut = File(privDir, "${safe}_poster.jpg")
            val extOut = File(dir, "${safe}_poster.jpg")
            val c = (URL(posterUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true; connectTimeout = 8000; readTimeout = 8000
            }
            if (c.responseCode in 200..299) {
                val bytes = c.inputStream.use { it.readBytes() }
                c.disconnect()
                if (bytes.size < 200) return ""
                try { privOut.writeBytes(bytes) } catch (_: Exception) {}
                try { extOut.writeBytes(bytes) } catch (_: Exception) {}
                if (privOut.exists()) "file://${privOut.absolutePath}" else "file://${extOut.absolutePath}"
            } else { c.disconnect(); "" }
        } catch (_: Exception) { "" }
    }

    @JavascriptInterface
    fun startDownloadJson(url: String, title: String, headersJson: String) {
        val id = "dl_" + System.currentTimeMillis()
        val cleanTitle = title.trim().ifEmpty { "Xbox_Video" }
        val task = DownloadTask(id, url, cleanTitle, headersJson)
        tasks[id] = task
        taskOrder.add(0, id)
        runDownload(task)
    }

    @JavascriptInterface
    fun startDownload(url: String, title: String, referer: String, ua: String) {
        val j = JSONObject().apply {
            if (referer.isNotEmpty()) put("Referer", referer)
            if (ua.isNotEmpty()) put("User-Agent", ua)
        }
        startDownloadJson(url, title, j.toString())
    }

    private fun runDownload(task: DownloadTask) {
        val safe = task.title.replace(Regex("[^a-zA-Z0-9._ -]"), "_").take(48).trim().ifEmpty { "Xbox_Video" }
        val hdrs = HashMap<String, String>()
        try {
            val jo = JSONObject(task.headersJson)
            val it = jo.keys()
            while (it.hasNext()) { val k = it.next(); hdrs[k] = jo.optString(k) }
        } catch (_: Exception) {}

        sendProgress(task, 1, "Connecting...", "downloading", forceNotif = true)
        thread {
            try {
                checkState(task)
                if (task.posterUrl.isNotEmpty() && task.savedPosterPath.isEmpty()) {
                    task.savedPosterPath = downloadPosterToFolder(task.posterUrl, safe)
                }
                val conn = openConn(task.url, hdrs)
                val ct = (conn.contentType ?: "").lowercase()
                val rawIn = conn.inputStream
                val inp = if (conn.contentEncoding?.equals("gzip", true) == true) GZIPInputStream(rawIn) else rawIn
                val isManifest = task.url.lowercase().contains(".m3u8") || task.url.lowercase().contains(".mpd") ||
                    ct.contains("mpegurl") || ct.contains("dash+xml") || ct.contains("xml") || ct.contains("text/")
                if (isManifest) {
                    val txt = inp.bufferedReader().use { it.readText() }
                    conn.disconnect()
                    when {
                        txt.contains("<MPD") -> downloadDash(task, txt, safe, hdrs)
                        txt.contains("#EXTM3U") || txt.contains("#EXTINF") -> downloadHls(task, txt, safe, hdrs)
                        else -> downloadMp4(task, safe, hdrs)
                    }
                } else {
                    inp.close(); conn.disconnect()
                    downloadMp4(task, safe, hdrs)
                }
            } catch (_: CancelledException) {
                tasks.remove(task.id)
                taskOrder.remove(task.id)
                sendProgress(task, 0, "Cancelled", "cancelled", forceNotif = true)
            } catch (e: Exception) {
                if (task.cancelled) {
                    tasks.remove(task.id)
                    taskOrder.remove(task.id)
                    sendProgress(task, 0, "Cancelled", "cancelled", forceNotif = true)
                } else {
                    sendProgress(task, task.pct, "Failed: ${e.message?.take(42)}", "failed", forceNotif = true)
                }
            }
        }
    }

    private fun checkState(task: DownloadTask) {
        if (task.cancelled) throw CancelledException()
        if (task.paused) {
            sendProgress(task, task.pct, "Paused (${task.pct}%)", "paused", forceNotif = true)
            while (task.paused && !task.cancelled) {
                try { Thread.sleep(250) } catch (_: InterruptedException) {}
            }
            if (task.cancelled) throw CancelledException()
            sendProgress(task, task.pct, "Resuming (${task.pct}%)...", "downloading", forceNotif = true)
        }
    }

    private fun openConn(u: String, hdrs: Map<String, String>): HttpURLConnection {
        val c = URL(u).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true; c.connectTimeout = 15000; c.readTimeout = 25000
        c.setRequestProperty("Accept-Encoding", "identity")
        for ((k, v) in hdrs) {
            if (!k.equals("Accept-Encoding", true) && !k.equals("Range", true) && !k.equals("Host", true)) {
                c.setRequestProperty(k, v)
            }
        }
        return c
    }

    private fun readTextConn(u: String, hdrs: Map<String, String>): String {
        val c = openConn(u, hdrs)
        val raw = c.inputStream
        val inp = if (c.contentEncoding?.equals("gzip", true) == true) GZIPInputStream(raw) else raw
        val txt = inp.bufferedReader().use { it.readText() }
        c.disconnect()
        return txt
    }

    private fun uniqueFile(dir: File, baseName: String, ext: String): File {
        var f = File(dir, "$baseName.$ext")
        if (!f.exists()) return f
        return File(dir, "${baseName}_${System.currentTimeMillis() % 10000}.$ext")
    }

    private fun downloadMp4(task: DownloadTask, safe: String, hdrs: Map<String, String>) {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Xbox")
        if (!dir.exists()) dir.mkdirs()
        val out = uniqueFile(dir, safe, "mp4")
        val conn = openConn(task.url, hdrs)
        val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
        var done = 0L; var last = -1
        try {
            conn.inputStream.use { inp ->
                FileOutputStream(out).use { fos ->
                    val buf = ByteArray(16384)
                    while (true) {
                        checkState(task)
                        val n = inp.read(buf); if (n <= 0) break
                        fos.write(buf, 0, n); done += n
                        val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(1, 99) else 50
                        if (pct != last) { last = pct; sendProgress(task, pct, "Downloading $pct%", "downloading") }
                    }
                }
            }
            saveMeta(task.title, "file://${out.absolutePath}", "${out.length() / 1048576} MB • MP4", task.savedPosterPath)
            tasks.remove(task.id); taskOrder.remove(task.id)
            sendProgress(task, 100, "Done", "done", forceNotif = true)
        } catch (e: Exception) {
            out.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadDash(task: DownloadTask, mpdXml: String, safe: String, hdrs: Map<String, String>) {
        val cleanXml = mpdXml.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(cleanXml.toByteArray(Charsets.UTF_8)))
        val mpdEl = doc.documentElement
        val mpdDurSec = parseIsoDurationSec(mpdEl.getAttribute("mediaPresentationDuration"))

        val videoUrls = extractDashTrack(mpdEl, task.url, mpdDurSec, "video")
        val audioUrls = extractDashTrack(mpdEl, task.url, mpdDurSec, "audio")
        if (videoUrls.isEmpty()) throw Exception("No DASH video track found")

        val tmpDir = File(ctx.cacheDir, "dash_${System.currentTimeMillis()}")
        tmpDir.mkdirs()
        val vFile = File(tmpDir, "v.mp4")
        val aFile = File(tmpDir, "a.mp4")
        val totalSegs = videoUrls.size + audioUrls.size
        var doneSegs = 0

        try {
            downloadSegList(task, videoUrls, vFile, hdrs) {
                doneSegs++
                val pct = ((doneSegs * 92) / totalSegs.coerceAtLeast(1)).coerceIn(1, 92)
                sendProgress(task, pct, "Video $pct% ($doneSegs/$totalSegs)", "downloading")
            }
            val hasAudio = audioUrls.isNotEmpty()
            if (hasAudio) {
                downloadSegList(task, audioUrls, aFile, hdrs) {
                    doneSegs++
                    val pct = ((doneSegs * 94) / totalSegs.coerceAtLeast(1)).coerceIn(1, 94)
                    sendProgress(task, pct, "Audio $pct% ($doneSegs/$totalSegs)", "downloading")
                }
            }
            checkState(task)
            val outDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Xbox")
            if (!outDir.exists()) outDir.mkdirs()
            val outFile = uniqueFile(outDir, safe, "mp4")

            if (hasAudio && aFile.length() > 0) {
                sendProgress(task, 96, "Merging Video + Audio...", "downloading", forceNotif = true)
                try {
                    muxVideoAndAudio(vFile, aFile, outFile)
                } catch (_: Exception) {
                    vFile.copyTo(outFile, overwrite = true)
                }
            } else {
                vFile.copyTo(outFile, overwrite = true)
            }

            saveMeta(task.title, "file://${outFile.absolutePath}", "${outFile.length() / 1048576} MB • MP4 HD", task.savedPosterPath)
            tasks.remove(task.id); taskOrder.remove(task.id)
            sendProgress(task, 100, "Done", "done", forceNotif = true)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun downloadSegList(task: DownloadTask, urls: List<String>, outFile: File, hdrs: Map<String, String>, onSegDone: () -> Unit) {
        FileOutputStream(outFile).use { fos ->
            val buf = ByteArray(16384)
            for (i in urls.indices) {
                checkState(task)
                var ok = false
                for (attempt in 1..2) {
                    checkState(task)
                    var c: HttpURLConnection? = null
                    try {
                        c = openConn(urls[i], hdrs)
                        val code = c.responseCode
                        if ((code == 404 || code == 410) && i >= 5) return
                        if (code !in 200..299) throw Exception("HTTP $code")
                        c.inputStream.use { inp ->
                            while (true) {
                                checkState(task)
                                val n = inp.read(buf); if (n <= 0) break
                                fos.write(buf, 0, n)
                            }
                        }
                        ok = true; break
                    } catch (ce: CancelledException) {
                        throw ce
                    } catch (e: Exception) {
                        if (attempt == 2) throw Exception("Seg $i: ${e.message?.take(24)}")
                    } finally {
                        c?.disconnect()
                    }
                }
                if (ok) onSegDone()
            }
        }
    }

    private fun muxVideoAndAudio(videoFile: File, audioFile: File, outFile: File) {
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val vEx = MediaExtractor()
        val aEx = MediaExtractor()
        try {
            vEx.setDataSource(videoFile.absolutePath)
            aEx.setDataSource(audioFile.absolutePath)
            var vIn = -1
            for (i in 0 until vEx.trackCount) {
                if ((vEx.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) { vIn = i; break }
            }
            var aIn = -1
            for (i in 0 until aEx.trackCount) {
                if ((aEx.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { aIn = i; break }
            }
            if (vIn < 0) throw Exception("No video track")
            vEx.selectTrack(vIn)
            val vOut = muxer.addTrack(vEx.getTrackFormat(vIn))
            val aOut = if (aIn >= 0) { aEx.selectTrack(aIn); muxer.addTrack(aEx.getTrackFormat(aIn)) } else -1
            muxer.start()

            val buf = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            fun copy(ex: MediaExtractor, outTrack: Int) {
                while (true) {
                    info.offset = 0
                    info.size = ex.readSampleData(buf, 0)
                    if (info.size < 0) break
                    info.presentationTimeUs = maxOf(0L, ex.sampleTime)
                    info.flags = if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    muxer.writeSampleData(outTrack, buf, info)
                    ex.advance()
                }
            }
            copy(vEx, vOut)
            if (aOut >= 0) copy(aEx, aOut)
            muxer.stop()
        } finally {
            try { vEx.release() } catch (_: Exception) {}
            try { aEx.release() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
        }
    }

    private fun directChild(el: Element, tag: String): Element? {
        val cn = el.childNodes
        for (i in 0 until cn.length) {
            val n = cn.item(i)
            if (n is Element && n.tagName.equals(tag, true)) return n
        }
        return null
    }

    private fun resolveBase(parentUrl: String, el: Element): String {
        val b = directChild(el, "BaseURL")?.textContent?.trim() ?: ""
        return if (b.isEmpty()) parentUrl else resolveUrl(parentUrl, b)
    }

    private fun resolveUrl(base: String, rel: String): String =
        if (rel.startsWith("http://") || rel.startsWith("https://")) rel else URL(URL(base), rel).toString()

    private fun parseIsoDurationSec(iso: String): Double {
        if (iso.isBlank()) return 0.0
        val m = Regex("""PT(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?""").find(iso) ?: return 0.0
        val h = m.groupValues[1].toDoubleOrNull() ?: 0.0
        val mn = m.groupValues[2].toDoubleOrNull() ?: 0.0
        val sc = m.groupValues[3].toDoubleOrNull() ?: 0.0
        return h * 3600.0 + mn * 60.0 + sc
    }

    private fun substTemplate(tmpl: String, repId: String, bw: String, num: Long, time: Long): String {
        var r = tmpl.replace("\$RepresentationID\$", repId).replace("\$Bandwidth\$", bw)
        r = Regex("""\x24Number%([^\x24]+)\x24""").replace(r) { String.format(Locale.US, "%${it.groupValues[1]}", num) }
        r = Regex("""\x24Time%([^\x24]+)\x24""").replace(r) { String.format(Locale.US, "%${it.groupValues[1]}", time) }
        return r.replace("\$Number\$", num.toString()).replace("\$Time\$", time.toString()).replace("\$\$", "\$")
    }

    private fun extractDashTrack(mpdEl: Element, mpdUrl: String, mpdDurSec: Double, wantType: String): List<String> {
        val mpdBase = resolveBase(mpdUrl, mpdEl)
        val periods = mpdEl.getElementsByTagName("Period")
        val periodEl = if (periods.length > 0) periods.item(0) as Element else mpdEl
        val periodBase = if (periodEl !== mpdEl) resolveBase(mpdBase, periodEl) else mpdBase
        val durSec = parseIsoDurationSec(periodEl.getAttribute("duration")).takeIf { it > 0 } ?: mpdDurSec

        var bestAs: Element? = null
        var bestRep: Element? = null
        var bestBw = -1L

        val asList = periodEl.getElementsByTagName("AdaptationSet")
        for (i in 0 until asList.length) {
            val asEl = asList.item(i) as Element
            val asMime = asEl.getAttribute("mimeType").lowercase()
            val asType = asEl.getAttribute("contentType").lowercase()
            val reps = asEl.getElementsByTagName("Representation")
            for (j in 0 until reps.length) {
                val repEl = reps.item(j) as Element
                val rMime = repEl.getAttribute("mimeType").lowercase()
                val matches = asType == wantType || asMime.startsWith("$wantType/") || rMime.startsWith("$wantType/")
                if (!matches) continue
                val bw = repEl.getAttribute("bandwidth").toLongOrNull() ?: 0L
                if (bestRep == null || bw > bestBw) { bestBw = bw; bestAs = asEl; bestRep = repEl }
            }
        }
        val asEl = bestAs ?: return emptyList()
        val repEl = bestRep ?: return emptyList()
        val effBase = resolveBase(resolveBase(periodBase, asEl), repEl)
        val out = ArrayList<String>()

        val segList = directChild(repEl, "SegmentList") ?: directChild(asEl, "SegmentList")
        if (segList != null) {
            val initSrc = directChild(segList, "Initialization")?.getAttribute("sourceURL") ?: ""
            if (initSrc.isNotEmpty()) out.add(resolveUrl(effBase, initSrc))
            val segNodes = segList.getElementsByTagName("SegmentURL")
            for (k in 0 until segNodes.length) {
                val media = (segNodes.item(k) as Element).getAttribute("media")
                if (media.isNotEmpty()) out.add(resolveUrl(effBase, media))
            }
            return out
        }

        val repTmpl = directChild(repEl, "SegmentTemplate")
        val asTmpl = directChild(asEl, "SegmentTemplate")
        if (repTmpl != null || asTmpl != null) {
            fun attr(k: String) = (repTmpl?.getAttribute(k)?.takeIf { it.isNotEmpty() } ?: asTmpl?.getAttribute(k) ?: "")
            val repId = repEl.getAttribute("id")
            val bwStr = repEl.getAttribute("bandwidth")
            val initTmpl = attr("initialization").ifEmpty {
                directChild(repTmpl ?: asTmpl!!, "Initialization")?.getAttribute("sourceURL") ?: ""
            }
            val mediaTmpl = attr("media")
            val startNum = attr("startNumber").toLongOrNull() ?: 1L
            val timescale = attr("timescale").toLongOrNull() ?: 1L
            val segDur = attr("duration").toLongOrNull() ?: 0L

            if (initTmpl.isNotEmpty()) out.add(resolveUrl(effBase, substTemplate(initTmpl, repId, bwStr, startNum, 0L)))
            val tl = (repTmpl?.let { directChild(it, "SegmentTimeline") }) ?: (asTmpl?.let { directChild(it, "SegmentTimeline") })
            if (tl != null && mediaTmpl.isNotEmpty()) {
                val sNodes = tl.getElementsByTagName("S")
                var curTime = 0L; var curNum = startNum
                for (k in 0 until sNodes.length) {
                    val sEl = sNodes.item(k) as Element
                    sEl.getAttribute("t").toLongOrNull()?.let { curTime = it }
                    val d = sEl.getAttribute("d").toLongOrNull() ?: continue
                    val rAttr = sEl.getAttribute("r").toIntOrNull() ?: 0
                    val repeats = if (rAttr < 0 && durSec > 0 && d > 0) {
                        ((durSec * timescale - curTime) / d).toInt().coerceIn(0, 4000)
                    } else rAttr.coerceAtLeast(0)
                    for (step in 0..repeats) {
                        out.add(resolveUrl(effBase, substTemplate(mediaTmpl, repId, bwStr, curNum, curTime)))
                        curNum++; curTime += d
                    }
                }
                return out
            }
            if (segDur > 0 && mediaTmpl.isNotEmpty()) {
                val segSec = segDur.toDouble() / timescale.coerceAtLeast(1L).toDouble()
                val count = if (durSec > 0 && segSec > 0) ceil(durSec / segSec).toInt().coerceIn(1, 5000) else 600
                for (i in 0 until count) {
                    out.add(resolveUrl(effBase, substTemplate(mediaTmpl, repId, bwStr, startNum + i, i * segDur)))
                }
                return out
            }
        }

        if (effBase != mpdUrl) out.add(effBase)
        return out
    }

    private fun downloadHls(task: DownloadTask, firstTxt: String, safe: String, hdrs: Map<String, String>) {
        var playUrl = task.url; var txt = firstTxt
        if (txt.contains("#EXT-X-STREAM-INF")) {
            val l = txt.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            if (l.isNotEmpty()) { playUrl = URL(URL(playUrl), l.last()).toString(); txt = readTextConn(playUrl, hdrs) }
        }
        val base = URL(playUrl)
        val segs = txt.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        if (segs.isEmpty()) throw Exception("No video segments found")

        val dir = File(ctx.getExternalFilesDir("offline"), "${safe}_${System.currentTimeMillis()}")
        dir.mkdirs()
        val local = StringBuilder(); var idx = 0; var bytes = 0L
        val keyRegex = Regex("""URI="([^"]+)"""")

        try {
            for (raw in txt.lines()) {
                val ln = raw.trim(); if (ln.isEmpty()) continue
                if (ln.startsWith("#EXT-X-KEY") && ln.contains("URI=\"")) {
                    val m = keyRegex.find(ln)
                    if (m != null) {
                        val kf = File(dir, "key_$idx.key")
                        openConn(URL(base, m.groupValues[1]).toString(), hdrs).inputStream.use { i -> FileOutputStream(kf).use { o -> i.copyTo(o) } }
                        local.append(ln.replace(m.groupValues[1], kf.name)).append("\n")
                    } else local.append(ln).append("\n")
                } else if (ln.startsWith("#")) {
                    local.append(ln).append("\n")
                } else {
                    checkState(task)
                    val sf = File(dir, "s_$idx.ts")
                    var ok = false
                    for (attempt in 1..2) {
                        checkState(task)
                        try {
                            openConn(URL(base, ln).toString(), hdrs).inputStream.use { i -> FileOutputStream(sf).use { o -> i.copyTo(o) } }
                            ok = true; break
                        } catch (ce: CancelledException) {
                            throw ce
                        } catch (_: Exception) { if (attempt == 2) throw Exception("Segment $idx failed") }
                    }
                    if (ok) bytes += sf.length()
                    local.append("s_$idx.ts\n"); idx++
                    val pct = ((idx * 100) / segs.size).coerceIn(1, 99)
                    sendProgress(task, pct, "Downloading $pct% ($idx/${segs.size})", "downloading")
                }
            }
            val m3u = File(dir, "index.m3u8"); m3u.writeText(local.toString())
            saveMeta(task.title, "file://${m3u.absolutePath}", "${bytes / 1048576} MB • Offline HD", task.savedPosterPath)
            tasks.remove(task.id); taskOrder.remove(task.id)
            sendProgress(task, 100, "Done", "done", forceNotif = true)
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }

    private fun saveMeta(title: String, url: String, info: String, poster: String = "") {
        val f = File(ctx.filesDir, "xbox_offline.json")
        val arr = if (f.exists()) JSONArray(f.readText()) else JSONArray()
        val out = JSONArray().apply { put(JSONObject().apply { put("name", title); put("url", url); put("size_mb", info); if (poster.isNotEmpty()) put("poster", poster) }) }
        for (i in 0 until arr.length()) out.put(arr.get(i))
        f.writeText(out.toString())
    }

    private fun sendProgress(task: DownloadTask, pct: Int, status: String, state: String, forceNotif: Boolean = false) {
        task.pct = pct
        task.status = status
        task.state = state

        val now = System.currentTimeMillis()
        val activeCnt = tasks.values.count { it.state == "downloading" || it.state == "paused" }
        if (activeCnt == 0) {
            DownloadForegroundService.stop(ctx)
        } else if (forceNotif || now - lastNotifMs > 900L) {
            lastNotifMs = now
            DownloadForegroundService.update(ctx, task.title, pct, status, activeCnt)
        }

        val js = "window._dlProgress && window._dlProgress(${JSONObject.quote(task.id)},${JSONObject.quote(task.title)},$pct,${JSONObject.quote(status)},${JSONObject.quote(state)});"
        webView.post { webView.evaluateJavascript(js, null) }
    }
}

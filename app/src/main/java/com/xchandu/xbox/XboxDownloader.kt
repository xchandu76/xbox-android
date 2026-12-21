package com.xchandu.xbox

import android.content.Context
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class XboxDownloader(private val ctx: Context, private val webView: WebView) {

    init { activeWebView = webView }

    companion object {
        val streams = CopyOnWriteArrayList<JSONObject>()
        private val checked = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        private val probePool = Executors.newFixedThreadPool(4)
        @Volatile var scannedCount = 0
        @Volatile var activeWebView: WebView? = null

        private val skipHosts = listOf(
            "themoviedb.org", "tmdb.org", "gstatic.com", "googleapis.com",
            "google-analytics", "doubleclick", "googletagmanager", "cloudflareinsights",
            "fonts.google", "facebook.com", "eporner.com", "youtube.com"
        )
        private val skipExts = listOf(
            ".js", ".css", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".ico",
            ".woff", ".woff2", ".ttf", ".otf", ".vtt", ".srt", ".wasm", ".map", ".ts", ".m4s"
        )

        fun onIntercept(url: String, referer: String, ua: String) {
            onIntercept(url, referer, "", ua)
        }

        fun onIntercept(url: String, referer: String, origin: String, ua: String) {
            if (!url.startsWith("http")) return
            scannedCount++
            if (!checked.add(url)) return

            val low = url.lowercase()
            if (skipHosts.any { low.contains(it) }) return
            val path = low.substringBefore("?")

            val isHlsUrl = path.endsWith(".m3u8") || low.contains(".m3u8?") || low.contains("/m3u8") || low.contains("m3u8-proxy")
            val isMp4Url = path.endsWith(".mp4") || low.contains(".mp4?") || path.endsWith(".mkv") || path.endsWith(".webm")

            if (isHlsUrl || isMp4Url) {
                val ck = getCookieSafe(url)
                addStream(url, referer, origin, ua, ck, if (isHlsUrl) "HLS Stream" else "MP4 Video")
                return
            }

            if (skipExts.any { path.endsWith(it) }) return

            // Background magic-byte probe for extensionless / proxy / obfuscated streams (VidLink etc.)
            probePool.execute { probeUrl(url, referer, origin, ua) }
        }

        private fun getCookieSafe(u: String): String =
            try { CookieManager.getInstance().getCookie(u) ?: "" } catch (_: Exception) { "" }

        private fun probeUrl(urlStr: String, ref: String, org: String, ua: String) {
            var conn: HttpURLConnection? = null
            try {
                val ck = getCookieSafe(urlStr)
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("Range", "bytes=0-511")
                    if (ua.isNotEmpty()) setRequestProperty("User-Agent", ua)
                    if (ref.isNotEmpty()) setRequestProperty("Referer", ref)
                    if (org.isNotEmpty()) setRequestProperty("Origin", org)
                    if (ck.isNotEmpty()) setRequestProperty("Cookie", ck)
                }
                val code = conn.responseCode
                if (code !in 200..299) return
                val ct = (conn.contentType ?: "").lowercase()
                val buf = ByteArray(512)
                val n = conn.inputStream.use { it.read(buf) }
                val head = if (n > 0) String(buf, 0, n, Charsets.UTF_8).trimStart() else ""

                if (head.startsWith("#EXTM3U") || ct.contains("mpegurl")) {
                    val lbl = if (head.contains("#EXT-X-STREAM-INF")) "HLS Master (HD)" else "HLS Stream"
                    addStream(urlStr, ref, org, ua, ck, lbl)
                } else if (ct.startsWith("video/") && !ct.contains("mp2t")) {
                    addStream(urlStr, ref, org, ua, ck, "MP4 Video")
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }

        private fun addStream(url: String, ref: String, org: String, ua: String, ck: String, type: String) {
            if (streams.any { it.optString("url") == url }) return
            val host = try { URL(url).host } catch (_: Exception) { "server" }
            val obj = JSONObject().apply {
                put("url", url); put("referer", ref); put("origin", org)
                put("ua", ua); put("cookie", ck); put("type", type); put("host", host)
            }
            if (type.contains("Master")) streams.add(0, obj) else streams.add(obj)
            while (streams.size > 10) streams.removeAt(streams.size - 1)
            activeWebView?.post {
                activeWebView?.evaluateJavascript("window._onStreamDetected && window._onStreamDetected(${streams.size});", null)
            }
        }

        fun clearStreams() {
            streams.clear()
            checked.clear()
            scannedCount = 0
        }
    }

    @JavascriptInterface fun clearDetected() { clearStreams() }
    @JavascriptInterface fun getScannedCount(): Int = scannedCount
    @JavascriptInterface fun getDetectedStreams(): String {
        val arr = JSONArray(); for (s in streams) arr.put(s); return arr.toString()
    }
    @JavascriptInterface fun getOfflineList(): String {
        val f = File(ctx.filesDir, "xbox_offline.json")
        return if (f.exists()) f.readText() else "[]"
    }

    @JavascriptInterface
    fun startDownload(url: String, title: String, referer: String, ua: String) {
        startDownloadEx(url, title, referer, "", ua, "")
    }

    @JavascriptInterface
    fun startDownloadEx(url: String, title: String, referer: String, origin: String, ua: String, cookie: String) {
        val id = "dl_" + System.currentTimeMillis()
        val safe = title.replace(Regex("[^a-zA-Z0-9._ -]"), "_").take(48).trim()
        sendProgress(id, title, 1, "Connecting...")
        thread {
            try {
                val conn = openConn(url, referer, origin, ua, cookie)
                val ct = (conn.contentType ?: "").lowercase()
                val isHls = url.lowercase().contains(".m3u8") || ct.contains("mpegurl") || ct.contains("text/") || ct.contains("octet-stream")
                if (isHls) {
                    val txt = conn.inputStream.bufferedReader().use { it.readText() }
                    conn.disconnect()
                    if (txt.trimStart().startsWith("#EXTM3U")) {
                        downloadHls(id, url, txt, title, safe, referer, origin, ua, cookie)
                    } else {
                        downloadMp4(id, url, title, safe, referer, origin, ua, cookie)
                    }
                } else {
                    conn.disconnect()
                    downloadMp4(id, url, title, safe, referer, origin, ua, cookie)
                }
            } catch (e: Exception) {
                sendProgress(id, title, 0, "Failed: ${e.message?.take(42)}")
            }
        }
    }

    private fun openConn(u: String, ref: String, org: String, ua: String, ck: String): HttpURLConnection {
        val c = URL(u).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true; c.connectTimeout = 15000; c.readTimeout = 25000
        if (ua.isNotEmpty()) c.setRequestProperty("User-Agent", ua)
        if (ref.isNotEmpty()) c.setRequestProperty("Referer", ref)
        if (org.isNotEmpty()) c.setRequestProperty("Origin", org)
        if (ck.isNotEmpty()) c.setRequestProperty("Cookie", ck)
        return c
    }

    private fun downloadMp4(id: String, u: String, title: String, safe: String, ref: String, org: String, ua: String, ck: String) {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Xbox")
        if (!dir.exists()) dir.mkdirs()
        val out = File(dir, "$safe.mp4")
        val conn = openConn(u, ref, org, ua, ck)
        val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
        var done = 0L; var last = -1
        conn.inputStream.use { inp ->
            FileOutputStream(out).use { fos ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = inp.read(buf); if (n <= 0) break
                    fos.write(buf, 0, n); done += n
                    val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(1, 99) else 50
                    if (pct != last) { last = pct; sendProgress(id, title, pct, "Downloading $pct%") }
                }
            }
        }
        saveMeta(title, "file://${out.absolutePath}", "${out.length() / 1048576} MB • MP4")
        sendProgress(id, title, 100, "Done")
    }

    private fun downloadHls(id: String, u: String, firstTxt: String, title: String, safe: String, ref: String, org: String, ua: String, ck: String) {
        var playUrl = u
        var txt = firstTxt
        if (txt.contains("#EXT-X-STREAM-INF")) {
            val l = txt.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            if (l.isNotEmpty()) {
                playUrl = URL(URL(playUrl), l.last()).toString()
                txt = openConn(playUrl, ref, org, ua, ck).inputStream.bufferedReader().use { it.readText() }
            }
        }
        val base = URL(playUrl)
        val segs = txt.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        if (segs.isEmpty()) throw Exception("No video segments found")

        val dir = File(ctx.getExternalFilesDir("offline"), "${safe}_${System.currentTimeMillis()}")
        dir.mkdirs()
        val local = StringBuilder(); var idx = 0; var bytes = 0L
        val keyRegex = Regex("""URI="([^"]+)"""")

        for (raw in txt.lines()) {
            val ln = raw.trim(); if (ln.isEmpty()) continue
            if (ln.startsWith("#EXT-X-KEY") && ln.contains("URI=\"")) {
                val m = keyRegex.find(ln)
                if (m != null) {
                    val keyUrl = URL(base, m.groupValues[1]).toString()
                    val kf = File(dir, "key_$idx.key")
                    openConn(keyUrl, ref, org, ua, ck).inputStream.use { i -> FileOutputStream(kf).use { o -> i.copyTo(o) } }
                    local.append(ln.replace(m.groupValues[1], kf.name)).append("\n")
                } else local.append(ln).append("\n")
            } else if (ln.startsWith("#")) {
                local.append(ln).append("\n")
            } else {
                val segUrl = URL(base, ln).toString()
                val sf = File(dir, "s_$idx.ts")
                var ok = false
                for (attempt in 1..2) {
                    try {
                        openConn(segUrl, ref, org, ua, ck).inputStream.use { i -> FileOutputStream(sf).use { o -> i.copyTo(o) } }
                        ok = true; break
                    } catch (_: Exception) { if (attempt == 2) throw Exception("Segment $idx failed") }
                }
                if (ok) bytes += sf.length()
                local.append("s_$idx.ts\n"); idx++
                val pct = ((idx * 100) / segs.size).coerceIn(1, 99)
                sendProgress(id, title, pct, "Downloading $pct% ($idx/${segs.size})")
            }
        }
        val m3u = File(dir, "index.m3u8"); m3u.writeText(local.toString())
        saveMeta(title, "file://${m3u.absolutePath}", "${bytes / 1048576} MB • Offline HD")
        sendProgress(id, title, 100, "Done")
    }

    private fun saveMeta(title: String, url: String, info: String) {
        val f = File(ctx.filesDir, "xbox_offline.json")
        val arr = if (f.exists()) JSONArray(f.readText()) else JSONArray()
        val out = JSONArray().apply { put(JSONObject().apply { put("name", title); put("url", url); put("size_mb", info) }) }
        for (i in 0 until arr.length()) out.put(arr.get(i))
        f.writeText(out.toString())
    }

    private fun sendProgress(id: String, title: String, pct: Int, status: String) {
        val t = title.replace("'", ""); val st = status.replace("'", "")
        webView.post { webView.evaluateJavascript("window._dlProgress && window._dlProgress('$id','$t',$pct,'$st');", null) }
    }
}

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
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

class XboxDownloader(private val ctx: Context, private val webView: WebView) {

    init { activeWebView = webView }

    companion object {
        val streams = CopyOnWriteArrayList<JSONObject>()
        val debugLogs = CopyOnWriteArrayList<JSONObject>()
        private val checked = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        private val probePool = Executors.newFixedThreadPool(6)
        @Volatile var scannedCount = 0
        @Volatile var activeWebView: WebView? = null

        private val skipHosts = listOf(
            "themoviedb.org", "tmdb.org", "gstatic.com", "googleapis.com",
            "google-analytics", "doubleclick", "googletagmanager", "cloudflareinsights",
            "fonts.google", "facebook.com", "eporner.com", "youtube.com"
        )
        private val hardSkipExts = listOf(
            ".js", ".css", ".svg", ".ico", ".woff", ".woff2", ".ttf", ".otf",
            ".vtt", ".srt", ".wasm", ".map", ".ts", ".m4s"
        )
        private val imgExts = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif")
        private val mediaHints = listOf("proxy", "m3u8", "hls", "stream", "playlist", "master", "vod", "vid", "storm", "cdn", "pl-", "manifest")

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
            val isMp4Url = path.endsWith(".mp4") || low.contains(".mp4?") || path.endsWith(".mkv") || path.endsWith(".webm")

            if (isHlsUrl || isMp4Url) {
                val ck = getCookieSafe(url)
                addStream(url, hdrs, ck, if (isHlsUrl) "HLS Stream" else "MP4 Video")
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
                val maxRead = if (ct.contains("json")) 12288 else 1536
                val buf = ByteArray(maxRead)
                var totalRead = 0
                while (totalRead < maxRead) {
                    val n = inp.read(buf, totalRead, maxRead - totalRead)
                    if (n <= 0) break
                    totalRead += n
                }
                try { inp.close() } catch (_: Exception) {}

                val head = if (totalRead > 0) String(buf, 0, totalRead, Charsets.UTF_8) else ""
                val isM3u8 = head.contains("#EXTM3U") || head.contains("#EXT-X-") || head.contains("#EXTINF") || ct.contains("mpegurl")
                val isMp4 = (ct.startsWith("video/") && !ct.contains("mp2t")) ||
                    (totalRead >= 8 && buf[4] == 102.toByte() && buf[5] == 116.toByte() && buf[6] == 121.toByte() && buf[7] == 112.toByte())

                if (isM3u8) {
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
                        if (ul.contains("m3u8") || ul.contains("playlist") || ul.contains("master") || ul.contains("proxy") || ul.contains(".mp4")) {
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
            if (type.contains("Master")) streams.add(0, obj) else streams.add(obj)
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
    @JavascriptInterface fun getOfflineList(): String {
        val f = File(ctx.filesDir, "xbox_offline.json")
        return if (f.exists()) f.readText() else "[]"
    }

    @JavascriptInterface
    fun startDownloadJson(url: String, title: String, headersJson: String) {
        val id = "dl_" + System.currentTimeMillis()
        val safe = title.replace(Regex("[^a-zA-Z0-9._ -]"), "_").take(48).trim()
        val hdrs = HashMap<String, String>()
        try {
            val jo = JSONObject(headersJson)
            val it = jo.keys()
            while (it.hasNext()) { val k = it.next(); hdrs[k] = jo.optString(k) }
        } catch (_: Exception) {}
        sendProgress(id, title, 1, "Connecting...")
        thread {
            try {
                val conn = openConn(url, hdrs)
                val ct = (conn.contentType ?: "").lowercase()
                val rawIn = conn.inputStream
                val inp = if (conn.contentEncoding?.equals("gzip", true) == true) GZIPInputStream(rawIn) else rawIn
                val isText = url.lowercase().contains(".m3u8") || ct.contains("mpegurl") || ct.contains("text/") || ct.contains("octet-stream")
                if (isText) {
                    val txt = inp.bufferedReader().use { it.readText() }
                    conn.disconnect()
                    if (txt.contains("#EXTM3U") || txt.contains("#EXTINF")) {
                        downloadHls(id, url, txt, title, safe, hdrs)
                    } else {
                        downloadMp4(id, url, title, safe, hdrs)
                    }
                } else {
                    inp.close(); conn.disconnect()
                    downloadMp4(id, url, title, safe, hdrs)
                }
            } catch (e: Exception) {
                sendProgress(id, title, 0, "Failed: ${e.message?.take(42)}")
            }
        }
    }

    @JavascriptInterface
    fun startDownload(url: String, title: String, referer: String, ua: String) {
        val j = JSONObject().apply { if (referer.isNotEmpty()) put("Referer", referer); if (ua.isNotEmpty()) put("User-Agent", ua) }
        startDownloadJson(url, title, j.toString())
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

    private fun downloadMp4(id: String, u: String, title: String, safe: String, hdrs: Map<String, String>) {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Xbox")
        if (!dir.exists()) dir.mkdirs()
        val out = File(dir, "$safe.mp4")
        val conn = openConn(u, hdrs)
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

    private fun downloadHls(id: String, u: String, firstTxt: String, title: String, safe: String, hdrs: Map<String, String>) {
        var playUrl = u
        var txt = firstTxt
        if (txt.contains("#EXT-X-STREAM-INF")) {
            val l = txt.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            if (l.isNotEmpty()) {
                playUrl = URL(URL(playUrl), l.last()).toString()
                txt = readTextConn(playUrl, hdrs)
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
                    val kf = File(dir, "key_$idx.key")
                    openConn(URL(base, m.groupValues[1]).toString(), hdrs).inputStream.use { i -> FileOutputStream(kf).use { o -> i.copyTo(o) } }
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
                        openConn(segUrl, hdrs).inputStream.use { i -> FileOutputStream(sf).use { o -> i.copyTo(o) } }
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
        val t = title.replace("\\", "").replace("'", "")
        val st = status.replace("\\", "").replace("'", "")
        webView.post { webView.evaluateJavascript("window._dlProgress && window._dlProgress('$id','$t',$pct,'$st');", null) }
    }
}

package com.xchandu.xbox

import android.content.Context
import android.os.Environment
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class XboxDownloader(private val ctx: Context, private val webView: WebView) {

    companion object {
        val streams = CopyOnWriteArrayList<JSONObject>()

        fun onIntercept(url: String, referer: String, ua: String) {
            val low = url.lowercase().substringBefore("?")
            val isVid = low.endsWith(".m3u8") || low.endsWith(".mp4") || low.endsWith(".mkv") ||
                url.lowercase().contains(".m3u8?") || url.lowercase().contains(".mp4?")
            if (!isVid) return
            if (streams.any { it.optString("url") == url }) return
            val obj = JSONObject().apply {
                put("url", url)
                put("referer", referer)
                put("ua", ua)
                put("type", if (url.lowercase().contains(".m3u8")) "HLS" else "MP4")
            }
            streams.add(0, obj)
            while (streams.size > 6) streams.removeAt(streams.size - 1)
        }

        fun clearStreams() { streams.clear() }
    }

    @JavascriptInterface
    fun clearDetected() { clearStreams() }

    @JavascriptInterface
    fun getDetectedStreams(): String {
        val arr = JSONArray()
        for (s in streams) arr.put(s)
        return arr.toString()
    }

    @JavascriptInterface
    fun getOfflineList(): String {
        val f = File(ctx.filesDir, "xbox_offline.json")
        return if (f.exists()) f.readText() else "[]"
    }

    @JavascriptInterface
    fun startDownload(url: String, title: String, referer: String, ua: String) {
        val id = "dl_" + System.currentTimeMillis()
        val safe = title.replace(Regex("[^a-zA-Z0-9._ -]"), "_").take(50).trim()
        sendProgress(id, title, 1, "Starting...")
        thread {
            try {
                if (url.lowercase().contains(".m3u8")) {
                    downloadHls(id, url, title, safe, referer, ua)
                } else {
                    downloadMp4(id, url, title, safe, referer, ua)
                }
            } catch (e: Exception) {
                sendProgress(id, title, 0, "Failed: ${e.message?.take(40)}")
            }
        }
    }

    private fun openConn(urlStr: String, referer: String, ua: String): HttpURLConnection {
        val c = URL(urlStr).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = 15000
        c.readTimeout = 20000
        if (ua.isNotEmpty()) c.setRequestProperty("User-Agent", ua)
        if (referer.isNotEmpty()) c.setRequestProperty("Referer", referer)
        return c
    }

    private fun downloadMp4(id: String, urlStr: String, title: String, safe: String, ref: String, ua: String) {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Xbox")
        if (!dir.exists()) dir.mkdirs()
        val out = File(dir, "$safe.mp4")
        val conn = openConn(urlStr, ref, ua)
        val total = conn.contentLengthLong
        var done = 0L
        var lastPct = -1
        conn.inputStream.use { inp ->
            FileOutputStream(out).use { fos ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    done += n
                    val pct = if (total > 0) ((done * 100) / total).toInt() else 50
                    if (pct != lastPct) { lastPct = pct; sendProgress(id, title, pct, "Downloading $pct%") }
                }
            }
        }
        saveMeta(title, "file://${out.absolutePath}", "${out.length() / (1024 * 1024)} MB • MP4")
        sendProgress(id, title, 100, "Done")
    }

    private fun downloadHls(id: String, urlStr: String, title: String, safe: String, ref: String, ua: String) {
        var playUrl = urlStr
        var text = openConn(playUrl, ref, ua).inputStream.bufferedReader().use { it.readText() }
        if (text.contains("#EXT-X-STREAM-INF")) {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            if (lines.isNotEmpty()) {
                playUrl = URL(URL(playUrl), lines.last()).toString()
                text = openConn(playUrl, ref, ua).inputStream.bufferedReader().use { it.readText() }
            }
        }
        val base = URL(playUrl)
        val segs = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        if (segs.isEmpty()) throw Exception("No video segments found")

        val dir = File(ctx.getExternalFilesDir("offline"), "${safe}_${System.currentTimeMillis()}")
        dir.mkdirs()
        val localM3u8 = StringBuilder()
        var segIdx = 0
        var totalBytes = 0L

        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                localM3u8.append(line).append("\n")
            } else {
                val segUrl = URL(base, line).toString()
                val segFile = File(dir, "s_$segIdx.ts")
                openConn(segUrl, ref, ua).inputStream.use { inp ->
                    FileOutputStream(segFile).use { fos -> inp.copyTo(fos) }
                }
                totalBytes += segFile.length()
                localM3u8.append("s_$segIdx.ts\n")
                segIdx++
                val pct = ((segIdx * 100) / segs.size).coerceIn(1, 99)
                sendProgress(id, title, pct, "Downloading $pct% ($segIdx/${segs.size})")
            }
        }
        val m3u8File = File(dir, "index.m3u8")
        m3u8File.writeText(localM3u8.toString())
        saveMeta(title, "file://${m3u8File.absolutePath}", "${totalBytes / (1024 * 1024)} MB • Offline HD")
        sendProgress(id, title, 100, "Done")
    }

    private fun saveMeta(title: String, url: String, info: String) {
        val f = File(ctx.filesDir, "xbox_offline.json")
        val arr = if (f.exists()) JSONArray(f.readText()) else JSONArray()
        val item = JSONObject().apply { put("name", title); put("url", url); put("size_mb", info) }
        val newArr = JSONArray().apply { put(item) }
        for (i in 0 until arr.length()) newArr.put(arr.get(i))
        f.writeText(newArr.toString())
    }

    private fun sendProgress(id: String, title: String, pct: Int, status: String) {
        val t = title.replace("'", "")
        val s = status.replace("'", "")
        webView.post {
            webView.evaluateJavascript("window._dlProgress && window._dlProgress('$id','$t',$pct,'$s');", null)
        }
    }
}

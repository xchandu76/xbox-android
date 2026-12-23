package com.xchandu.xbox

import android.util.Base64
import android.webkit.CookieManager
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

object XboxStreamProxy {
    private data class Entry(val url: String, val headers: Map<String, String>)

    private const val MANIFEST_NAME = "__manifest__.mpd"
    private const val DEF_UA = "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val entries = ConcurrentHashMap<String, Entry>()
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    @Volatile private var port = 0
    @Volatile private var lastDashId = ""
    @Volatile private var lastDashBase = ""
    @Volatile var lastError = ""

    @Synchronized
    private fun ensureStarted() {
        if (server != null && !server!!.isClosed && port > 0) return
        val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        server = ss
        port = ss.localPort
        pool.execute {
            while (!ss.isClosed) {
                try {
                    val sock = ss.accept()
                    pool.execute { handle(sock) }
                } catch (_: Exception) { break }
            }
        }
    }

    fun register(url: String, headersJson: String, streamType: String = ""): String {
        ensureStarted()
        lastError = ""
        val id = "s" + System.currentTimeMillis() + "_" + (Math.random() * 9999).toInt()
        val hdrs = HashMap<String, String>()
        try {
            val jo = JSONObject(headersJson)
            val ks = jo.keys()
            while (ks.hasNext()) { val k = ks.next(); hdrs[k] = jo.optString(k) }
        } catch (_: Exception) {}
        entries[id] = Entry(url, hdrs)
        if (entries.size > 40) entries.keys.take(15).forEach { entries.remove(it) }

        val low = url.lowercase()
        val stLow = streamType.lowercase()
        if (stLow.contains("dash") || stLow.contains("mpd") || low.contains(".mpd") || low.contains("/dash")) {
            val baseDir = url.substringBefore("?").substringBeforeLast("/") + "/"
            lastDashId = id
            lastDashBase = baseDir
            return "http://127.0.0.1:$port/dash/$id/${encUrl(baseDir)}/$MANIFEST_NAME"
        }
        val ext = if (stLow.contains("hls") || low.contains("m3u8") || low.contains("hls")) ".m3u8" else ".mp4"
        return "http://127.0.0.1:$port/play/$id$ext"
    }

    private fun encUrl(u: String): String =
        Base64.encodeToString(u.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun decUrl(s: String): String =
        String(Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)

    private fun unescapeXml(s: String): String =
        s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")

    private fun escapeXml(s: String): String =
        s.replace("&", "&amp;")

    private fun isFileBaseUrl(u: String): Boolean {
        if (u.endsWith("/")) return false
        val noQ = u.substringBefore("?").lowercase()
        return u.contains("?") ||
            noQ.endsWith(".mp4") || noQ.endsWith(".m4s") || noQ.endsWith(".m4v") ||
            noQ.endsWith(".m4a") || noQ.endsWith(".webm") || noQ.endsWith(".ts") ||
            noQ.endsWith(".mkv") || noQ.endsWith(".aac")
    }

    private fun resolveRel(base: String, rel: String): String =
        if (rel.startsWith("http://") || rel.startsWith("https://")) rel else URL(URL(base), rel).toString()

    private fun readRest(head: ByteArray, headLen: Int, inp: InputStream): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(head, 0, headLen)
        val buf = ByteArray(16384)
        while (true) {
            val n = inp.read(buf); if (n <= 0) break
            baos.write(buf, 0, n)
        }
        return baos.toByteArray()
    }

    private fun handle(sock: Socket) {
        var conn: HttpURLConnection? = null
        try {
            sock.soTimeout = 20000
            val br = BufferedReader(InputStreamReader(sock.getInputStream()))
            val reqLine = br.readLine() ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]

            var rangeHdr = ""
            while (true) {
                val ln = br.readLine() ?: break
                if (ln.isEmpty()) break
                if (ln.startsWith("Range:", true)) rangeHdr = ln.substringAfter(":").trim()
            }

            val out = sock.getOutputStream()
            if (method == "OPTIONS") {
                out.write("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, HEAD, OPTIONS\r\nAccess-Control-Allow-Headers: *\r\nAccess-Control-Max-Age: 86400\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush(); return
            }

            var id = ""
            var targetUrl = ""
            var isSegReq = false
            if (path.startsWith("/play/")) {
                id = path.removePrefix("/play/").substringBefore(".").substringBefore("?")
                targetUrl = entries[id]?.url ?: ""
            } else if (path.startsWith("/seg?")) {
                isSegReq = true
                val q = path.substringAfter("?").split("&").associate {
                    val kv = it.split("=", limit = 2)
                    kv[0] to (if (kv.size > 1) kv[1] else "")
                }
                id = q["id"] ?: ""
                targetUrl = q["u"]?.let { try { decUrl(it) } catch (_: Exception) { "" } } ?: ""
            } else if (path.startsWith("/dash/")) {
                val rest = path.removePrefix("/dash/")
                val s1 = rest.indexOf('/')
                val s2 = if (s1 > 0) rest.indexOf('/', s1 + 1) else -1
                if (s1 > 0 && s2 > s1) {
                    id = rest.substring(0, s1)
                    val encBase = rest.substring(s1 + 1, s2)
                    val rel = rest.substring(s2 + 1)
                    if (rel.substringBefore("?") == MANIFEST_NAME) {
                        targetUrl = entries[id]?.url ?: ""
                    } else {
                        isSegReq = true
                        val base = try { decUrl(encBase) } catch (_: Exception) { "" }
                        targetUrl = if (base.isNotEmpty()) resolveRel(base, rel) else ""
                    }
                }
            } else if (lastDashId.isNotEmpty() && lastDashBase.isNotEmpty()) {
                isSegReq = true
                id = lastDashId
                targetUrl = resolveRel(lastDashBase, path)
            }

            val entry = entries[id]
            if (entry == null || targetUrl.isEmpty()) {
                lastError = "Proxy 404: ${path.take(40)}"
                writeErr(out, 404); return
            }

            val sendRange = rangeHdr.isNotEmpty() && (isSegReq || path.endsWith(".mp4"))
            conn = openUpstream(targetUrl, entry.headers, if (sendRange) rangeHdr else "", true)
            var code = conn.responseCode
            if (code == 403) {
                try { conn.disconnect() } catch (_: Exception) {}
                conn = openUpstream(targetUrl, entry.headers, if (sendRange) rangeHdr else "", false)
                code = conn.responseCode
            }
            if (code !in 200..299 && code != 206) {
                lastError = "Upstream HTTP $code"
                writeErr(out, code); return
            }

            var ct = conn.contentType ?: "application/octet-stream"
            val finalUrl = conn.url.toString()
            val finalDir = finalUrl.substringBefore("?").substringBeforeLast("/") + "/"
            val isGzip = conn.contentEncoding?.equals("gzip", true) == true

            if (method == "HEAD") {
                val hb = StringBuilder("HTTP/1.1 $code OK\r\nContent-Type: $ct\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Expose-Headers: Content-Length, Content-Range, Content-Type\r\nAccept-Ranges: bytes\r\n")
                if (!isGzip) conn.getHeaderField("Content-Length")?.let { hb.append("Content-Length: $it\r\n") }
                hb.append("Connection: close\r\n\r\n")
                out.write(hb.toString().toByteArray()); out.flush(); return
            }

            val rawIn = conn.inputStream
            val inp: InputStream = if (isGzip) GZIPInputStream(rawIn) else rawIn
            val headBuf = ByteArray(128)
            var headLen = 0
            while (headLen < 64) {
                val n = inp.read(headBuf, headLen, 64 - headLen)
                if (n <= 0) break
                headLen += n
            }
            val headStr = String(headBuf, 0, headLen, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')

            // 1. HLS Playlist Rewrite
            if (headStr.startsWith("#EXTM3U") || headStr.startsWith("#EXT-X-")) {
                val txt = String(readRest(headBuf, headLen, inp), Charsets.UTF_8)
                val uriRx = Regex("URI=\"([^\"]+)\"")
                val sb = StringBuilder()
                for (line in txt.lines()) {
                    val tr = line.trim(); if (tr.isEmpty()) continue
                    if (tr.startsWith("#")) {
                        val rw = uriRx.replace(tr) { m ->
                            val abs = resolveRel(finalUrl, m.groupValues[1])
                            "URI=\"http://127.0.0.1:$port/seg?id=$id&u=${encUrl(abs)}\""
                        }
                        sb.append(rw).append("\n")
                    } else {
                        val abs = resolveRel(finalUrl, tr)
                        sb.append("http://127.0.0.1:$port/seg?id=$id&u=${encUrl(abs)}\n")
                    }
                }
                val bytes = sb.toString().toByteArray(Charsets.UTF_8)
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
                out.write(hdr.toByteArray()); out.write(bytes); out.flush(); return
            }

            // 2. DASH MPD Rewrite (handles file BaseURL, dir BaseURL, &amp;, absolute & root-relative templates)
            val maybeMpd = !isSegReq && (ct.contains("dash", true) || ct.contains("xml", true) || path.endsWith(".mpd") ||
                headStr.startsWith("<?xml") || headStr.startsWith("<MPD", true) || headStr.startsWith("<!--"))
            if (maybeMpd) {
                val allBytes = readRest(headBuf, headLen, inp)
                val txt = String(allBytes, Charsets.UTF_8)
                if (txt.contains("<MPD", ignoreCase = true)) {
                    lastDashId = id
                    lastDashBase = finalDir

                    val baseRx = Regex("<BaseURL[^>]*>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)
                    var rw = baseRx.replace(txt) { m ->
                        val orig = unescapeXml(m.groupValues[1].trim())
                        val abs = resolveRel(finalUrl, orig)
                        if (isFileBaseUrl(abs)) {
                            "<BaseURL>http://127.0.0.1:$port/seg?id=$id&amp;u=${encUrl(abs)}</BaseURL>"
                        } else {
                            val dir = if (abs.endsWith("/")) abs else "$abs/"
                            "<BaseURL>http://127.0.0.1:$port/dash/$id/${encUrl(dir)}/</BaseURL>"
                        }
                    }

                    val attrRx = Regex("\\b(initialization|media|sourceURL)=\"([^\"]+)\"")
                    rw = attrRx.replace(rw) { m ->
                        val attr = m.groupValues[1]
                        val u = unescapeXml(m.groupValues[2])
                        if (u.startsWith("http://127.0.0.1")) {
                            m.value
                        } else if (u.startsWith("http://") || u.startsWith("https://") || u.startsWith("/")) {
                            val abs = if (u.startsWith("/")) resolveRel(finalUrl, u) else u
                            val dir = abs.substringBefore("?").substringBeforeLast("/") + "/"
                            if (abs.startsWith(dir)) {
                                val tail = escapeXml(abs.substring(dir.length))
                                "$attr=\"http://127.0.0.1:$port/dash/$id/${encUrl(dir)}/$tail\""
                            } else m.value
                        } else m.value
                    }

                    if (!rw.contains("<BaseURL", ignoreCase = true)) {
                        val mpdMatch = Regex("<MPD\\b[^>]*>", RegexOption.IGNORE_CASE).find(rw)
                        if (mpdMatch != null) {
                            val ins = "\n<BaseURL>http://127.0.0.1:$port/dash/$id/${encUrl(finalDir)}/</BaseURL>"
                            rw = rw.substring(0, mpdMatch.range.last + 1) + ins + rw.substring(mpdMatch.range.last + 1)
                        }
                    }
                    val bytes = rw.toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/dash+xml\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
                    out.write(hdr.toByteArray()); out.write(bytes); out.flush(); return
                } else {
                    val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $ct\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${allBytes.size}\r\nConnection: close\r\n\r\n"
                    out.write(hdr.toByteArray()); out.write(allBytes); out.flush(); return
                }
            }

            // 3. Raw Media Segments / MP4
            if (isSegReq && (ct.startsWith("image/", true) || ct.startsWith("text/", true))) {
                ct = "application/octet-stream"
            }
            val statusTxt = if (code == 206) "Partial Content" else "OK"
            val hb = StringBuilder("HTTP/1.1 $code $statusTxt\r\nContent-Type: $ct\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Expose-Headers: Content-Length, Content-Range, Content-Type\r\nAccept-Ranges: bytes\r\n")
            if (!isGzip) {
                conn.getHeaderField("Content-Range")?.let { hb.append("Content-Range: $it\r\n") }
                conn.getHeaderField("Content-Length")?.let { hb.append("Content-Length: $it\r\n") }
            }
            hb.append("Connection: close\r\n\r\n")
            out.write(hb.toString().toByteArray())
            if (headLen > 0) out.write(headBuf, 0, headLen)
            val buf = ByteArray(32768)
            while (true) {
                val n = inp.read(buf); if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        } catch (e: Exception) {
            if (lastError.isEmpty()) lastError = "Proxy: ${e.javaClass.simpleName}"
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun openUpstream(targetUrl: String, hdrs: Map<String, String>, rangeHdr: String, withRef: Boolean): HttpURLConnection {
        return (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 12000
            readTimeout = 22000
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Accept", "*/*")
            var hasUa = false; var hasCk = false; var hasOrigin = false; var refVal = ""
            for ((k, v) in hdrs) {
                if (k.equals("User-Agent", true)) hasUa = true
                if (k.equals("Cookie", true)) hasCk = true
                if (k.equals("Origin", true)) hasOrigin = true
                if (k.equals("Referer", true)) refVal = v
                if (!withRef && (k.equals("Referer", true) || k.equals("Origin", true))) continue
                if (!k.equals("Host", true) && !k.equals("Range", true) && !k.equals("Accept-Encoding", true)) {
                    setRequestProperty(k, v)
                }
            }
            if (withRef && !hasOrigin && refVal.startsWith("http")) {
                try {
                    val ru = URL(refVal)
                    setRequestProperty("Origin", "${ru.protocol}://${ru.host}")
                } catch (_: Exception) {}
            }
            if (!hasUa) setRequestProperty("User-Agent", DEF_UA)
            if (!hasCk) {
                val ck = try { CookieManager.getInstance().getCookie(targetUrl) ?: "" } catch (_: Exception) { "" }
                if (ck.isNotEmpty()) setRequestProperty("Cookie", ck)
            }
            if (rangeHdr.isNotEmpty()) setRequestProperty("Range", rangeHdr)
        }
    }

    private fun writeErr(out: OutputStream, code: Int) {
        try {
            out.write("HTTP/1.1 $code Error\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
        } catch (_: Exception) {}
    }
}

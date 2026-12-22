package com.xchandu.xbox

import android.util.Base64
import org.json.JSONObject
import java.io.BufferedReader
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

    private val entries = ConcurrentHashMap<String, Entry>()
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    @Volatile private var port = 0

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

    fun register(url: String, headersJson: String): String {
        ensureStarted()
        val id = "s" + System.currentTimeMillis() + "_" + (Math.random() * 9999).toInt()
        val hdrs = HashMap<String, String>()
        try {
            val jo = JSONObject(headersJson)
            val ks = jo.keys()
            while (ks.hasNext()) { val k = ks.next(); hdrs[k] = jo.optString(k) }
        } catch (_: Exception) {}
        entries[id] = Entry(url, hdrs)
        if (entries.size > 40) entries.keys.take(15).forEach { entries.remove(it) }
        val ext = if (url.lowercase().contains("m3u8") || url.lowercase().contains("hls")) ".m3u8" else ".mp4"
        return "http://127.0.0.1:$port/play/$id$ext"
    }

    private fun encUrl(u: String): String =
        Base64.encodeToString(u.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun decUrl(s: String): String =
        String(Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)

    private fun resolveRel(base: String, rel: String): String =
        if (rel.startsWith("http://") || rel.startsWith("https://")) rel else URL(URL(base), rel).toString()

    private fun handle(sock: Socket) {
        var conn: HttpURLConnection? = null
        try {
            sock.soTimeout = 18000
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
                out.write("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush(); return
            }

            var id = ""
            var targetUrl = ""
            if (path.startsWith("/play/")) {
                id = path.removePrefix("/play/").substringBefore(".").substringBefore("?")
                targetUrl = entries[id]?.url ?: ""
            } else if (path.startsWith("/seg?")) {
                val q = path.substringAfter("?").split("&").associate {
                    val kv = it.split("=", limit = 2)
                    kv[0] to (if (kv.size > 1) kv[1] else "")
                }
                id = q["id"] ?: ""
                targetUrl = q["u"]?.let { try { decUrl(it) } catch (_: Exception) { "" } } ?: ""
            }

            val entry = entries[id]
            if (entry == null || targetUrl.isEmpty()) {
                writeErr(out, 404); return
            }

            conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 12000
                readTimeout = 20000
                setRequestProperty("Accept-Encoding", "identity")
                for ((k, v) in entry.headers) {
                    if (!k.equals("Host", true) && !k.equals("Range", true) && !k.equals("Accept-Encoding", true)) {
                        setRequestProperty(k, v)
                    }
                }
                if (rangeHdr.isNotEmpty() && !targetUrl.lowercase().contains(".m3u8")) {
                    setRequestProperty("Range", rangeHdr)
                }
            }

            val code = conn.responseCode
            if (code !in 200..299 && code != 206) { writeErr(out, code); return }

            val ct = conn.contentType ?: "application/octet-stream"
            val finalUrl = conn.url.toString()
            val isHls = ct.contains("mpegurl", true) || targetUrl.lowercase().contains(".m3u8") || path.contains(".m3u8")

            if (isHls) {
                val raw = conn.inputStream
                val inp = if (conn.contentEncoding?.equals("gzip", true) == true) GZIPInputStream(raw) else raw
                val txt = inp.bufferedReader().use { it.readText() }
                if (txt.contains("#EXTM3U") || txt.contains("#EXTINF")) {
                    val uriRx = Regex("""URI="([^"]+)"""")
                    val sb = StringBuilder()
                    for (line in txt.lines()) {
                        val tr = line.trim()
                        if (tr.isEmpty()) continue
                        if (tr.startsWith("#")) {
                            val rw = uriRx.replace(tr) { m ->
                                val abs = resolveRel(finalUrl, m.groupValues[1])
                                """URI="http://127.0.0.1:$port/seg?id=$id&u=${encUrl(abs)}""""
                            }
                            sb.append(rw).append("\n")
                        } else {
                            val abs = resolveRel(finalUrl, tr)
                            sb.append("http://127.0.0.1:$port/seg?id=$id&u=${encUrl(abs)}\n")
                        }
                    }
                    val bytes = sb.toString().toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
                    out.write(hdr.toByteArray()); out.write(bytes); out.flush()
                    return
                }
            }

            val statusTxt = if (code == 206) "Partial Content" else "OK"
            val hb = StringBuilder("HTTP/1.1 $code $statusTxt\r\n")
            hb.append("Content-Type: $ct\r\n")
            hb.append("Access-Control-Allow-Origin: *\r\n")
            hb.append("Accept-Ranges: bytes\r\n")
            conn.getHeaderField("Content-Range")?.let { hb.append("Content-Range: $it\r\n") }
            conn.getHeaderField("Content-Length")?.let { hb.append("Content-Length: $it\r\n") }
            hb.append("Connection: close\r\n\r\n")
            out.write(hb.toString().toByteArray())

            if (method != "HEAD") {
                val buf = ByteArray(32768)
                conn.inputStream.use { inp ->
                    while (true) {
                        val n = inp.read(buf); if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            out.flush()
        } catch (_: Exception) {
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun writeErr(out: OutputStream, code: Int) {
        try {
            out.write("HTTP/1.1 $code Error\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
        } catch (_: Exception) {}
    }
}

package com.qareeb.app
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.*
import kotlin.concurrent.thread

data class Peer(val ip: String, val port: Int, val proto: String, val alias: String, val fp: String)

class Net(private val ui: MainActivity) {
    private val port = 53317
    private val group = InetAddress.getByName("224.0.0.167")
    private val me = UUID.randomUUID().toString()
    val peers = ConcurrentHashMap<String, Peer>()
    private var server: ServerSocket? = null
    private var udp: MulticastSocket? = null
    @Volatile private var session: String? = null
    @Volatile private var last = 0L
    private var senderIp = ""
    private val pending = ConcurrentHashMap<String, JSONObject>()

    private fun info() = JSONObject().put("alias", "قريب " + Build.MODEL).put("version", "2.0")
        .put("deviceModel", Build.MODEL).put("deviceType", "mobile").put("fingerprint", me)
        .put("port", port).put("protocol", "http").put("download", false)

    fun start() {
        thread {
            try {
                val sv = ServerSocket(port); server = sv
                while (true) {
                    val s = sv.accept()
                    thread { try { s.use { serve(it) } } catch (e: Exception) { ui.status("خطأ: ${e.message}") } }
                }
            } catch (e: Exception) { if (server?.isClosed != true) ui.status("المنفذ مشغول، أغلق LocalSend على هذا الهاتف") }
        }
        thread {
            try {
                val u = MulticastSocket(port); udp = u
                u.joinGroup(group)
                announce(true)
                val buf = ByteArray(4096)
                while (true) {
                    val p = DatagramPacket(buf, buf.size); u.receive(p)
                    try {
                        val j = JSONObject(String(p.data, 0, p.length))
                        if (add(j, p.address.hostAddress!!) && j.optBoolean("announce")) announce(false)
                    } catch (_: org.json.JSONException) {}
                }
            } catch (e: Exception) { if (udp?.isClosed != true) ui.status("تعذر البحث: ${e.message}") }
        }
    }
    fun stop() { server?.close(); udp?.close() }
    fun refresh() { peers.clear(); ui.showPeers(); announce(true) }
    private fun announce(first: Boolean) {
        thread {
            try {
                val b = info().put("announce", first).toString().toByteArray()
                udp?.send(DatagramPacket(b, b.size, group, port))
            } catch (e: IOException) { ui.status("تأكد من اتصال الواي فاي") }
        }
    }
    private fun add(j: JSONObject, ip: String): Boolean {
        val fp = j.optString("fingerprint")
        if (fp == me) return false
        peers[fp] = Peer(ip, j.optInt("port", port), j.optString("protocol", "https"), j.optString("alias", ip), fp)
        ui.showPeers()
        return true
    }

    private fun line(i: InputStream): String {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = i.read()
            if (c < 0 || c == '\n'.code) break
            if (b.size() > 8192) throw IOException("header")
            b.write(c)
        }
        return b.toString("UTF-8").trim()
    }
    private fun body(i: InputStream, h: Map<String, String>, out: OutputStream, max: Long, progress: (Long) -> Unit = {}) {
        val buf = ByteArray(65536)
        var total = 0L
        fun copy(n: Long) {
            var left = n
            while (left > 0) {
                val r = i.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (r < 0) throw EOFException()
                total += r; left -= r
                if (total > max) throw IOException("too big")
                out.write(buf, 0, r); progress(total)
            }
        }
        if (h["transfer-encoding"] == "chunked") {
            while (true) {
                val n = line(i).substringBefore(';').toLong(16)
                if (n == 0L) break
                copy(n); line(i)
            }
        } else copy(h["content-length"]?.toLong() ?: 0L)
    }
    private fun serve(s: Socket) {
        s.soTimeout = 30000
        val i = BufferedInputStream(s.getInputStream())
        val req = line(i).split(" ")
        if (req.size < 2) return
        val h = HashMap<String, String>()
        while (true) {
            val l = line(i)
            if (l.isEmpty()) break
            h[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim()
        }
        val u = Uri.parse(req[1])
        val ip = s.inetAddress.hostAddress!!
        fun reply(code: Int, json: String) {
            val b = json.toByteArray()
            s.getOutputStream().write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray() + b)
        }
        fun json(): JSONObject {
            val o = ByteArrayOutputStream(); body(i, h, o, 1_000_000L)
            return JSONObject(o.toString("UTF-8"))
        }
        when (u.path?.substringAfterLast('/')) {
            "register" -> { add(json(), ip); reply(200, info().toString()) }
            "info" -> reply(200, info().toString())
            "prepare-upload" -> prepare(json(), ip, ::reply)
            "upload" -> {
                val id = u.getQueryParameter("fileId") ?: ""
                val f = pending[id]
                if (f == null || ip != senderIp || u.getQueryParameter("sessionId") != session ||
                    u.getQueryParameter("token") != f.getString("token")) return reply(403, "")
                save(f, i, h)
                pending.remove(id)
                if (pending.isEmpty()) session = null
                reply(200, "")
            }
            "cancel" -> { if (ip == senderIp) { session = null; pending.clear() }; reply(200, "") }
            else -> reply(404, "")
        }
    }
    private fun prepare(j: JSONObject, ip: String, reply: (Int, String) -> Unit) {
        synchronized(this) {
            if (session != null && System.currentTimeMillis() - last < 60000) return reply(409, "")
            session = UUID.randomUUID().toString(); senderIp = ip
            last = System.currentTimeMillis(); pending.clear()
        }
        val files = j.getJSONObject("files")
        val ids = files.keys().asSequence().toList()
        val who = j.getJSONObject("info").optString("alias", ip)
        val one = files.getJSONObject(ids[0])
        if (ids.size == 1 && one.optString("fileType").startsWith("text") && !one.isNull("preview")) {
            ui.message(who, one.getString("preview")); session = null
            return reply(204, "")
        }
        val names = ids.joinToString("\n") { files.getJSONObject(it).getString("fileName") }
        if (!ui.ask("$who يريد إرسال:\n$names")) { session = null; return reply(403, "") }
        val tokens = JSONObject()
        for (id in ids) {
            val t = UUID.randomUUID().toString()
            tokens.put(id, t)
            pending[id] = files.getJSONObject(id).put("token", t)
        }
        last = System.currentTimeMillis()
        reply(200, JSONObject().put("sessionId", session).put("files", tokens).toString())
    }
    private fun save(f: JSONObject, i: InputStream, h: Map<String, String>) {
        val cr = ui.contentResolver
        val name = f.getString("fileName").substringAfterLast('/')
        val v = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.IS_PENDING, 1) }
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw IOException("save")
        try {
            val size = f.getLong("size")
            cr.openOutputStream(uri)!!.use { o ->
                body(i, h, o, size) { n -> last = System.currentTimeMillis(); ui.progress(name, n, size) }
            }
            cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            ui.status("حُفظ في التنزيلات: $name")
        } catch (e: Exception) { cr.delete(uri, null, null); session = null; throw e }
    }

    private fun connect(p: Peer, path: String): HttpURLConnection {
        val c = URL("${p.proto}://${p.ip}:${p.port}/api/localsend/v2/$path").openConnection() as HttpURLConnection
        if (c is HttpsURLConnection) {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(a: Array<X509Certificate>, t: String) {}
                override fun checkServerTrusted(a: Array<X509Certificate>, t: String) {
                    val hex = MessageDigest.getInstance("SHA-256").digest(a[0].encoded).joinToString("") { "%02x".format(it) }
                    if (!hex.equals(p.fp, true)) throw CertificateException("fingerprint")
                }
                override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
            }
            c.sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }.socketFactory
            c.hostnameVerifier = HostnameVerifier { _, _ -> true }
        }
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = 8000; c.readTimeout = 90000
        return c
    }
    fun send(p: Peer, uris: List<Uri>, text: String?) {
        thread {
            try {
                val files = JSONObject()
                val src = HashMap<String, Pair<Long, () -> InputStream>>()
                fun put(n: String, size: Long, type: String, stream: () -> InputStream): JSONObject {
                    val k = UUID.randomUUID().toString()
                    val o = JSONObject().put("id", k).put("fileName", n).put("size", size).put("fileType", type)
                    files.put(k, o); src[k] = Pair(size, stream)
                    return o
                }
                if (text != null) {
                    val b = text.toByteArray()
                    put("message.txt", b.size.toLong(), "text/plain") { b.inputStream() }.put("preview", text)
                }
                val cr = ui.contentResolver
                for (u in uris) cr.query(u, null, null, null, null)!!.use { q ->
                    q.moveToFirst()
                    put(q.getString(q.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)),
                        q.getLong(q.getColumnIndexOrThrow(OpenableColumns.SIZE)),
                        cr.getType(u) ?: "application/octet-stream") { cr.openInputStream(u)!! }
                }
                ui.status("بانتظار موافقة ${p.alias}…")
                val c = connect(p, "prepare-upload")
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(JSONObject().put("info", info()).put("files", files).toString().toByteArray()) }
                val code = c.responseCode
                if (code == 200) {
                    val r = JSONObject(c.inputStream.reader().readText())
                    val t = r.getJSONObject("files")
                    for (k in t.keys()) {
                        val item = src[k]!!
                        val up = connect(p, "upload?sessionId=${r.getString("sessionId")}&fileId=$k&token=${t.getString(k)}")
                        up.setFixedLengthStreamingMode(item.first)
                        var n = 0L
                        item.second().use { input ->
                            up.outputStream.use { o ->
                                val b = ByteArray(65536)
                                while (true) {
                                    val x = input.read(b)
                                    if (x < 0) break
                                    o.write(b, 0, x); n += x
                                    ui.progress("إرسال", n, item.first)
                                }
                            }
                        }
                        if (up.responseCode != 200) throw IOException("HTTP ${up.responseCode}")
                    }
                }
                ui.status(when (code) { 200, 204 -> "تم الإرسال"; 403 -> "رُفض الطلب"; 409 -> "الجهاز مشغول"; else -> "فشل: $code" })
            } catch (e: Exception) { ui.status("فشل الإرسال: ${e.message}") }
        }
    }
}

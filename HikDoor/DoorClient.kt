package com.hikdoor.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/** Opens doors, tests connections and grabs doorbell snapshots. */
object DoorClient {

    /** Tries the local address first, then the outside address (e.g. Tailscale) if set. */
    fun open(c: DoorConfig): Result<String> {
        val r = openOnce(c)
        val alt = remote(c)
        if (r.isFailure && r.exceptionOrNull() is IOException && alt != null) return openOnce(alt)
        return r
    }

    fun test(c: DoorConfig): Result<String> {
        val r = testOnce(c)
        val alt = remote(c)
        if (r.isFailure && r.exceptionOrNull() is IOException && alt != null)
            return testOnce(alt).map { "$it  (من العنوان الخارجي)" }
        return r
    }

    /** JPEG from the doorbell / camera (Hikvision ISAPI). Uses the door's username and password. */
    fun snapshot(c: DoorConfig): Result<ByteArray> = runCatching {
        val cam = withAddress(c, c.camIp.ifBlank { c.ip })
        var last = 0
        for (ch in listOf("101", "1")) {
            val r = Http.request(cam, "GET", "/ISAPI/Streaming/channels/$ch/picture", null, null)
            last = r.code
            if (r.code == 401) error("اسم المستخدم أو كلمة المرور غلط")
            if (r.code in 200..299 && r.bytes.size > 1000) return@runCatching r.bytes
        }
        error("الكاميرا ما رجّعت صورة (HTTP $last) — تأكد من عنوان الجرس")
    }

    private fun remote(c: DoorConfig) = if (c.remoteIp.isBlank()) null else withAddress(c, c.remoteIp)

    /** Accepts "1.2.3.4" or "1.2.3.4:8080". */
    fun withAddress(c: DoorConfig, addr: String): DoorConfig {
        val a = addr.trim()
        val host = a.substringBefore(":")
        val port = a.substringAfter(":", "").toIntOrNull() ?: c.port
        return c.copy(ip = host, port = port)
    }

    private fun openOnce(c: DoorConfig) = when (c.system) {
        DoorSystem.HIKVISION -> openHik(c)
        DoorSystem.HID -> openHid(c)
    }

    private fun testOnce(c: DoorConfig) = when (c.system) {
        DoorSystem.HIKVISION -> testHik(c)
        DoorSystem.HID -> testHid(c)
    }

    // ---------------- Hikvision (ISAPI) ----------------

    private fun openHik(c: DoorConfig): Result<String> = runCatching {
        val path = "/ISAPI/AccessControl/RemoteControl/door/${c.doorNo}"
        val bodies = listOf(
            """<RemoteControlDoor version="2.0" xmlns="http://www.isapi.org/ver20/XMLSchema"><cmd>open</cmd></RemoteControlDoor>""",
            """<RemoteControlDoor><cmd>open</cmd></RemoteControlDoor>"""
        )
        var last: Http.Resp? = null
        for (b in bodies) {
            val r = Http.request(c, "PUT", path, b, "application/xml; charset=UTF-8")
            last = r
            if (r.code == 401) error("اسم المستخدم أو كلمة المرور غلط")
            if (r.code in 200..299) return@runCatching "تم فتح ${c.title} ✅"
        }
        val sub = Regex("<subStatusCode>(.*?)</subStatusCode>").find(last?.body ?: "")?.groupValues?.get(1)
        error("الجهاز رفض الأمر (HTTP ${last?.code}${if (sub != null) " — $sub" else ""})")
    }

    private fun testHik(c: DoorConfig): Result<String> = runCatching {
        val r = Http.request(c, "GET", "/ISAPI/System/deviceInfo", null, null)
        if (r.code == 401) error("اسم المستخدم أو كلمة المرور غلط")
        if (r.code !in 200..299) error("HTTP ${r.code}")
        "متصل ✅  الموديل: ${xmlTag(r.body, "model")}"
    }

    // ---------------- HID VertX / Edge EVO (XML API) ----------------

    private const val HID_PATH = "/cgi-bin/vertx_xml.cgi"

    private fun hidXml(inner: String) =
        """<?xml version="1.0" encoding="UTF-8"?><VertXMessage xmlns:hid="http://www.hidcorp.com/VertX">$inner</VertXMessage>"""

    private fun hidPost(c: DoorConfig, inner: String): Http.Resp {
        val form = "XML=" + URLEncoder.encode(hidXml(inner), "UTF-8")
        return Http.request(c, "POST", HID_PATH, form, "application/x-www-form-urlencoded")
    }

    private fun openHid(c: DoorConfig): Result<String> = runCatching {
        val name = c.doorName.replace("\"", "")
        val r = hidPost(c, """<hid:Doors action="CM" command="grantAccess" doorName="$name"/>""")
        if (r.code == 401) error("اسم المستخدم أو كلمة المرور غلط")
        if (r.code == 404) error("الجهاز ما يدعم هالأمر — تأكد إنه وحدة تحكم HID Edge أو VertX")
        if (r.code !in 200..299) error("HTTP ${r.code}")
        if (r.body.contains("hid:Error", true)) {
            val msg = Regex("""errorMessage="([^"]*)"""").find(r.body)?.groupValues?.get(1)
            error("الجهاز رفض الأمر${if (msg != null) " — $msg" else ""} (تأكد من اسم الباب)")
        }
        "تم فتح ${c.title} ✅"
    }

    private fun testHid(c: DoorConfig): Result<String> = runCatching {
        val r = hidPost(c, """<hid:Doors action="LR" responseFormat="status"/>""")
        if (r.code == 401) error("اسم المستخدم أو كلمة المرور غلط")
        if (r.code !in 200..299) error("HTTP ${r.code} — تأكد إنه وحدة تحكم HID Edge أو VertX")
        val doors = Regex("""doorName="([^"]*)"""").findAll(r.body).map { it.groupValues[1] }.toList()
        if (doors.isEmpty()) "متصل ✅" else "متصل ✅  الأبواب: ${doors.joinToString("، ")}"
    }

    private fun xmlTag(xml: String, t: String) = Regex("<$t>(.*?)</$t>").find(xml)?.groupValues?.get(1) ?: "?"
}

/** HttpURLConnection with Basic/Digest auth. */
object Http {
    class Resp(val code: Int, val bytes: ByteArray) { val body get() = String(bytes) }
    private class Raw(val code: Int, val bytes: ByteArray, val auth: String?)

    fun request(c: DoorConfig, method: String, path: String, body: String?, type: String?): Resp {
        val first = send(c, method, path, body, type, null)
        if (first.code != 401 || first.auth == null) return Resp(first.code, first.bytes)
        val r = send(c, method, path, body, type, authFor(first.auth, c, method, path))
        return Resp(r.code, r.bytes)
    }

    /** Builds the Authorization header for a challenge (Digest or Basic). */
    fun authFor(challenge: String, c: DoorConfig, method: String, path: String): String =
        if (challenge.startsWith("Digest", true)) digest(challenge, c, method, path)
        else "Basic " + android.util.Base64.encodeToString("${c.user}:${c.pass}".toByteArray(), android.util.Base64.NO_WRAP)

    private fun send(c: DoorConfig, method: String, path: String, body: String?, type: String?, auth: String?): Raw {
        val conn = URL(c.baseUrl + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 4000
            conn.readTimeout = 8000
            conn.useCaches = false
            if (auth != null) conn.setRequestProperty("Authorization", auth)
            if (body != null) {
                conn.doOutput = true
                if (type != null) conn.setRequestProperty("Content-Type", type)
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            return Raw(code, bytes, conn.getHeaderField("WWW-Authenticate"))
        } finally { conn.disconnect() }
    }

    private fun digest(header: String, c: DoorConfig, method: String, uri: String): String {
        val p = Regex("""(\w+)=(?:"([^"]*)"|([^,\s]+))""").findAll(header)
            .associate { it.groupValues[1].lowercase() to it.groupValues[2].ifEmpty { it.groupValues[3] } }
        val realm = p["realm"] ?: ""; val nonce = p["nonce"] ?: ""; val opaque = p["opaque"]
        val qop = p["qop"]?.split(",")?.map { it.trim() }?.firstOrNull { it == "auth" }
        val nc = "00000001"
        val cnonce = ByteArray(8).also { SecureRandom().nextBytes(it) }.toHex().lowercase()
        val ha1 = md5("${c.user}:$realm:${c.pass}")
        val ha2 = md5("$method:$uri")
        val resp = if (qop != null) md5("$ha1:$nonce:$nc:$cnonce:$qop:$ha2") else md5("$ha1:$nonce:$ha2")
        return buildString {
            append("Digest username=\"${c.user}\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", algorithm=MD5, response=\"$resp\"")
            if (qop != null) append(", qop=$qop, nc=$nc, cnonce=\"$cnonce\"")
            if (opaque != null) append(", opaque=\"$opaque\"")
        }
    }

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).toHex().lowercase()
}

/** Turns network exceptions into a short, clear Arabic message. */
object Errors {
    fun text(ctx: Context, t: Throwable): String {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val onVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        return when (t) {
            is java.net.SocketTimeoutException, is java.net.ConnectException,
            is java.net.NoRouteToHostException, is java.net.UnknownHostException ->
                if (!onWifi && !onVpn) "أنت مو على الواي فاي — اتصل بشبكة المكان، أو شغّل Tailscale"
                else "الجهاز ما يرد — تأكد من الـ IP وإن الجهاز شغال"
            else -> t.message ?: "خطأ غير معروف"
        }
    }
}

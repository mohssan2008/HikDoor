package com.hikdoor.app

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/** Opens a door on either system and tests the connection. */
object DoorClient {

    fun open(c: DoorConfig): Result<String> = when (c.system) {
        DoorSystem.HIKVISION -> openHik(c)
        DoorSystem.HID -> openHid(c)
    }

    fun test(c: DoorConfig): Result<String> = when (c.system) {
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
            if (r.code in 200..299) return@runCatching "تم فتح ${c.system.title} ✅"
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
        "تم فتح ${c.system.title} ✅"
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

/** HttpURLConnection with Basic/Digest auth (both systems use one or the other). */
object Http {
    data class Resp(val code: Int, val body: String)
    private class Raw(val code: Int, val body: String, val auth: String?)

    fun request(c: DoorConfig, method: String, path: String, body: String?, type: String?): Resp {
        val first = send(c, method, path, body, type, null)
        if (first.code != 401 || first.auth == null) return Resp(first.code, first.body)
        val auth = if (first.auth.startsWith("Digest", true)) digest(first.auth, c, method, path)
        else "Basic " + android.util.Base64.encodeToString("${c.user}:${c.pass}".toByteArray(), android.util.Base64.NO_WRAP)
        val r = send(c, method, path, body, type, auth)
        return Resp(r.code, r.body)
    }

    private fun send(c: DoorConfig, method: String, path: String, body: String?, type: String?, auth: String?): Raw {
        val conn = URL(c.baseUrl + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 4000
            conn.readTimeout = 6000
            conn.useCaches = false
            if (auth != null) conn.setRequestProperty("Authorization", auth)
            if (body != null) {
                conn.doOutput = true
                if (type != null) conn.setRequestProperty("Content-Type", type)
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return Raw(code, text, conn.getHeaderField("WWW-Authenticate"))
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

package com.hikdoor.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The door systems the app supports. */
enum class DoorSystem(val id: String, val title: String) {
    HIKVISION("hik", "هيك فيجن"),
    HID("hid", "HID");

    companion object { fun of(id: String?) = values().firstOrNull { it.id == id } ?: HIKVISION }
}

/** One door. Any number of doors can be added. */
data class DoorConfig(
    val id: String = UUID.randomUUID().toString().take(8),
    val name: String = "",
    val system: DoorSystem = DoorSystem.HIKVISION,
    val ip: String = "",
    val port: Int = 80,
    val user: String = "admin",
    val pass: String = "",
    val doorNo: Int = 1,             // Hikvision: door number (1, 2…)
    val doorName: String = "Door 1", // HID: door name as it appears in the controller
    val tag: String = "",            // UID (hex) of this door's NFC sticker
    val remoteIp: String = "",       // address used from outside (e.g. Tailscale IP), optional
    val camIp: String = "",          // doorbell / camera address for a snapshot, optional
    val isGuest: Boolean = false,    // added from a guest key
    val expiresAt: Long = 0,         // guest key expiry (ms), 0 = never
) {
    val isComplete get() = ip.isNotBlank() && user.isNotBlank() && pass.isNotBlank()
    val baseUrl get() = "http://$ip:$port"
    val title get() = name.ifBlank { "باب ${system.title}" }
    val expired get() = expiresAt in 1..System.currentTimeMillis()

    fun toJson() = JSONObject()
        .put("id", id).put("name", name).put("system", system.id)
        .put("ip", ip).put("port", port).put("user", user).put("pass", pass)
        .put("doorNo", doorNo).put("doorName", doorName).put("tag", tag)
        .put("remoteIp", remoteIp).put("camIp", camIp)
        .put("isGuest", isGuest).put("expiresAt", expiresAt)

    companion object {
        fun fromJson(o: JSONObject) = DoorConfig(
            id = o.optString("id").ifEmpty { UUID.randomUUID().toString().take(8) },
            name = o.optString("name"),
            system = DoorSystem.of(o.optString("system")),
            ip = o.optString("ip"),
            port = o.optInt("port", 80),
            user = o.optString("user", "admin"),
            pass = o.optString("pass"),
            doorNo = o.optInt("doorNo", 1),
            doorName = o.optString("doorName", "Door 1"),
            tag = o.optString("tag"),
            remoteIp = o.optString("remoteIp"),
            camIp = o.optString("camIp"),
            isGuest = o.optBoolean("isGuest", false),
            expiresAt = o.optLong("expiresAt", 0),
        )
    }
}

object Prefs {
    private fun prefs(ctx: Context): SharedPreferences {
        val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        return EncryptedSharedPreferences.create(
            ctx, "hikdoor_secure", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    /** All doors. Expired guest doors are removed automatically. */
    fun doors(ctx: Context): List<DoorConfig> {
        val p = prefs(ctx)
        val raw = p.getString("doors", null) ?: return migrateOld(ctx, p)
        val arr = JSONArray(raw)
        val all = (0 until arr.length()).map { DoorConfig.fromJson(arr.getJSONObject(it)) }
        val alive = all.filterNot { it.expired }
        if (alive.size != all.size) saveAll(ctx, alive)
        return alive
    }

    private fun saveAll(ctx: Context, list: List<DoorConfig>) {
        val arr = JSONArray(); list.forEach { arr.put(it.toJson()) }
        prefs(ctx).edit().putString("doors", arr.toString()).apply()
    }

    fun door(ctx: Context, id: String?): DoorConfig? = doors(ctx).firstOrNull { it.id == id }
    fun doorForTag(ctx: Context, tag: String): DoorConfig? =
        if (tag.isEmpty()) null else doors(ctx).firstOrNull { it.tag == tag }

    /** Adds or updates a door (matched by id). */
    fun saveDoor(ctx: Context, d: DoorConfig) {
        val list = doors(ctx).toMutableList()
        val i = list.indexOfFirst { it.id == d.id }
        if (i >= 0) list[i] = d else list.add(d)
        saveAll(ctx, list)
    }

    fun deleteDoor(ctx: Context, id: String) = saveAll(ctx, doors(ctx).filterNot { it.id == id })

    /** One sticker = one door: registering it on a door removes it from any other. */
    fun setTag(ctx: Context, id: String, tag: String) =
        saveAll(ctx, doors(ctx).map {
            when {
                it.id == id -> it.copy(tag = tag)
                it.tag == tag -> it.copy(tag = "")
                else -> it
            }
        })

    // ---------- App-wide options ----------

    fun requireBio(ctx: Context) = prefs(ctx).getBoolean("opt.bio", false)
    fun setRequireBio(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("opt.bio", v).apply()

    fun notifyOpen(ctx: Context) = prefs(ctx).getBoolean("opt.notify", false)
    fun setNotifyOpen(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("opt.notify", v).apply()

    /** Which door each home-screen widget opens. */
    fun widgetDoor(ctx: Context, widgetId: Int) = prefs(ctx).getString("widget.$widgetId", null)
    fun setWidgetDoor(ctx: Context, widgetId: Int, doorId: String) =
        prefs(ctx).edit().putString("widget.$widgetId", doorId).apply()

    // ---------- Guest keys ----------

    private const val GUEST_PREFIX = "HIKDOOR-KEY:"
    private val guestKey = SecretKeySpec(
        MessageDigest.getInstance("SHA-256").digest("hikdoor-guest-key-v1".toByteArray()), "AES")

    /** Builds a shareable code that adds this door to a guest's app until [hours] from now. */
    fun makeGuestCode(d: DoorConfig, hours: Int, guestName: String): String {
        val exp = System.currentTimeMillis() + hours * 3_600_000L
        val json = d.copy(
            id = UUID.randomUUID().toString().take(8),
            name = guestName.ifBlank { d.title }, tag = "", isGuest = true, expiresAt = exp
        ).toJson().toString()
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, guestKey, GCMParameterSpec(128, iv))
        val out = iv + c.doFinal(json.toByteArray())
        return GUEST_PREFIX + Base64.encodeToString(out, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    /** Reads a guest code; returns the door or null if invalid / expired. */
    fun readGuestCode(code: String): DoorConfig? = runCatching {
        val body = code.trim().substringAfter(GUEST_PREFIX).trim()
        val raw = Base64.decode(body, Base64.NO_WRAP or Base64.URL_SAFE)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, guestKey, GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        val d = DoorConfig.fromJson(JSONObject(String(c.doFinal(raw.copyOfRange(12, raw.size)))))
        if (d.expired) null else d
    }.getOrNull()

    // ---------- Migration from version 1 (two fixed doors) ----------

    private fun migrateOld(ctx: Context, p: SharedPreferences): List<DoorConfig> {
        val list = DoorSystem.values().mapNotNull { s ->
            val k = s.id
            val ip = p.getString("$k.ip", "") ?: ""
            if (ip.isBlank()) null else DoorConfig(
                name = "باب ${s.title}", system = s, ip = ip,
                port = p.getInt("$k.port", 80),
                user = p.getString("$k.user", "admin") ?: "admin",
                pass = p.getString("$k.pass", "") ?: "",
                doorNo = p.getInt("$k.door", 1),
                doorName = p.getString("$k.doorName", "Door 1") ?: "Door 1",
                tag = p.getString("$k.tag", "") ?: "",
            )
        }
        saveAll(ctx, list)
        return list
    }

    // ---------- Log ----------

    fun log(ctx: Context): String = prefs(ctx).getString("log", "") ?: ""
    fun addLog(ctx: Context, msg: String) {
        val lines = (listOf("${now()}  $msg") + log(ctx).lines().filter { it.isNotBlank() }).take(40)
        prefs(ctx).edit().putString("log", lines.joinToString("\n")).apply()
    }

    fun now(): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
    fun dateText(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))
}

fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }

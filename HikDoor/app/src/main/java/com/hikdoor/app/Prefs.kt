package com.hikdoor.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The two door systems the app supports. */
enum class DoorSystem(val id: String, val title: String) {
    HIKVISION("hik", "باب هيك فيجن"),
    HID("hid", "باب HID");

    companion object { fun of(id: String?) = values().firstOrNull { it.id == id } }
}

/** Settings for one door, stored encrypted on the phone. */
data class DoorConfig(
    val system: DoorSystem,
    val ip: String,
    val port: Int,
    val user: String,
    val pass: String,
    val doorNo: Int,        // Hikvision: door number (1, 2…)
    val doorName: String,   // HID: door name as it appears in the controller
) {
    val isComplete get() = ip.isNotBlank() && user.isNotBlank() && pass.isNotBlank()
    val baseUrl get() = "http://$ip:$port"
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

    fun load(ctx: Context, s: DoorSystem): DoorConfig {
        val p = prefs(ctx); val k = s.id
        return DoorConfig(
            system = s,
            ip = p.getString("$k.ip", "") ?: "",
            port = p.getInt("$k.port", 80),
            user = p.getString("$k.user", "admin") ?: "admin",
            pass = p.getString("$k.pass", "") ?: "",
            doorNo = p.getInt("$k.door", 1),
            doorName = p.getString("$k.doorName", "Door 1") ?: "Door 1",
        )
    }

    fun save(ctx: Context, c: DoorConfig) {
        val k = c.system.id
        prefs(ctx).edit()
            .putString("$k.ip", c.ip.trim())
            .putInt("$k.port", c.port)
            .putString("$k.user", c.user.trim())
            .putString("$k.pass", c.pass)
            .putInt("$k.door", c.doorNo)
            .putString("$k.doorName", c.doorName.trim())
            .apply()
    }

    /** UID (hex) of the NFC sticker registered for this door. Empty = none. */
    fun tagId(ctx: Context, s: DoorSystem): String = prefs(ctx).getString("${s.id}.tag", "") ?: ""
    fun setTagId(ctx: Context, s: DoorSystem, id: String) {
        val e = prefs(ctx).edit()
        // one sticker = one door
        DoorSystem.values().forEach { if (it != s && tagId(ctx, it) == id) e.putString("${it.id}.tag", "") }
        e.putString("${s.id}.tag", id).apply()
    }
    fun doorForTag(ctx: Context, id: String): DoorSystem? =
        DoorSystem.values().firstOrNull { tagId(ctx, it).isNotEmpty() && tagId(ctx, it) == id }

    fun log(ctx: Context): String = prefs(ctx).getString("log", "") ?: ""
    fun addLog(ctx: Context, msg: String) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val lines = (listOf("$time  $msg") + log(ctx).lines().filter { it.isNotBlank() }).take(30)
        prefs(ctx).edit().putString("log", lines.joinToString("\n")).apply()
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }

package com.hikdoor.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.net.HttpURLConnection
import java.net.URL

/**
 * Keeps a connection to every Hikvision door (alertStream) and shows a
 * notification when a door is opened or someone rings. Works on the same
 * network, or from outside through Tailscale (uses the outside address if set).
 */
class EventService : Service() {

    @Volatile private var running = false
    private val threads = mutableListOf<Thread>()
    private val lastNotified = mutableMapOf<String, Long>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels(this)
        val n = Notification.Builder(this, CH_SERVICE)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("مراقبة الأبواب شغالة")
            .setContentText("يجيك إشعار إذا انفتح باب")
            .setContentIntent(mainIntent(this))
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, n)

        if (!running) {
            running = true
            Prefs.doors(this).filter { it.system == DoorSystem.HIKVISION && it.isComplete && !it.isGuest }
                .forEach { d -> threads += Thread { watchLoop(d) }.also { it.start() } }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        threads.forEach { it.interrupt() }
        super.onDestroy()
    }

    private fun watchLoop(door: DoorConfig) {
        val addresses = listOfNotNull(door, door.remoteIp.takeIf { it.isNotBlank() }?.let { DoorClient.withAddress(door, it) })
        var i = 0
        while (running) {
            try { watch(addresses[i % addresses.size]) } catch (_: Exception) {}
            i++
            try { Thread.sleep(10_000) } catch (_: InterruptedException) { return }
        }
    }

    /** Reads the device's event stream until it drops. */
    private fun watch(d: DoorConfig) {
        val path = "/ISAPI/Event/notification/alertStream"
        // First call only to get the auth challenge
        val probe = URL(d.baseUrl + path).openConnection() as HttpURLConnection
        probe.connectTimeout = 5000; probe.readTimeout = 5000
        val challenge = try { probe.responseCode; probe.getHeaderField("WWW-Authenticate") } finally { probe.disconnect() }

        val conn = URL(d.baseUrl + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 90_000   // devices send a heartbeat every few seconds
        if (challenge != null) conn.setRequestProperty("Authorization", Http.authFor(challenge, d, "GET", path))
        try {
            if (conn.responseCode !in 200..299) return
            val buf = StringBuilder()
            conn.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!running) return
                    buf.append(line).append('\n')
                    val end = buf.indexOf("</EventNotificationAlert>")
                    if (end >= 0) {
                        val start = buf.indexOf("<EventNotificationAlert")
                        if (start in 0 until end) handle(d, buf.substring(start, end))
                        buf.delete(0, end + 25)
                    }
                    if (buf.length > 64_000) buf.setLength(0)
                }
            }
        } finally { conn.disconnect() }
    }

    private fun tag(xml: String, t: String) = Regex("<$t>(.*?)</$t>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.trim()

    private fun handle(d: DoorConfig, xml: String) {
        val type = tag(xml, "eventType") ?: return
        if (tag(xml, "eventState") == "inactive") return   // heartbeat
        val minor = tag(xml, "minorEventType")?.toIntOrNull()
        val text = when {
            type.contains("VideoIntercom", true) && xml.contains("ring", true) -> "أحد يدق الجرس 🔔"
            type.contains("VideoIntercom", true) || type.contains("AccessController", true) -> when (minor) {
                // Common Hikvision access-control codes
                21, 22 -> "انفتح الباب 🚪"
                1, 8, 38, 75 -> "دخول بالبطاقة/البصمة ✅"
                9, 39, 76 -> "محاولة دخول مرفوضة ❌"
                null -> "حدث على الباب (${tag(xml, "eventDescription") ?: type})"
                else -> return  // ignore other codes to avoid spam
            }
            else -> return
        }
        val now = System.currentTimeMillis()
        if (now - (lastNotified[d.id] ?: 0) < 8_000) return
        lastNotified[d.id] = now
        Prefs.addLog(this, "إشعار — ${d.title}: $text")
        notifyDoor(this, d, text)
    }

    companion object {
        private const val CH_SERVICE = "service"
        private const val CH_EVENTS = "events"

        fun channels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_SERVICE, "مراقبة الأبواب", NotificationManager.IMPORTANCE_MIN))
            nm.createNotificationChannel(NotificationChannel(CH_EVENTS, "فتح الأبواب", NotificationManager.IMPORTANCE_HIGH))
        }

        private fun mainIntent(ctx: Context) = PendingIntent.getActivity(ctx, 0,
            Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

        fun notifyDoor(ctx: Context, d: DoorConfig, text: String) {
            channels(ctx)
            val n = Notification.Builder(ctx, CH_EVENTS)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle(d.title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(mainIntent(ctx))
                .build()
            ctx.getSystemService(NotificationManager::class.java).notify(d.id.hashCode(), n)
        }

        fun start(ctx: Context) {
            val i = Intent(ctx, EventService::class.java)
            ctx.stopService(i)   // restart so new/edited doors are picked up
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, EventService::class.java)) }
    }
}

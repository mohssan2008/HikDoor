package com.hikdoor.app

import android.content.Context
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Invisible screen. Started by:
 *  - touching a registered NFC sticker → opens the door that sticker belongs to
 *  - a home-screen shortcut or widget (extra "door" = door id)
 * Asks for fingerprint/face first if that option is on.
 */
class OpenDoorActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val fromNfc = intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED
        val door: DoorConfig? = if (fromNfc) {
            val tag: Tag? = if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
            val id = tag?.id?.toHex() ?: ""
            Prefs.doorForTag(this, id).also {
                if (it == null) Prefs.addLog(this, "لاصقة غير مسجلة ($id)")
            }
        } else Prefs.door(this, intent.getStringExtra("door"))

        if (door == null) {
            toast(if (fromNfc) "هذي اللاصقة مو مسجلة ❌" else "الباب انحذف أو انتهى مفتاح الضيف")
            finish(); return
        }
        if (!door.isComplete) { toast("ادخل إعدادات ${door.title} من التطبيق"); finish(); return }

        val source = when {
            fromNfc -> "NFC"
            intent.getBooleanExtra("widget", false) -> "ويدجت"
            else -> "اختصار"
        }
        Bio.guard(this, door.title, ok = { open(door, source) }, cancelled = { finish() })
    }

    private fun open(door: DoorConfig, source: String) {
        toast("جاري فتح ${door.title}…")
        Thread {
            val r = DoorClient.open(door)
            runOnUiThread {
                val msg = r.getOrElse { "${door.title}: ${Errors.text(this, it)}" }
                Prefs.addLog(this, "$source — $msg")
                if (r.isSuccess) vibrate()
                toast(msg)
                finish()
            }
        }.start()
    }

    private fun toast(s: String) = Toast.makeText(applicationContext, s, Toast.LENGTH_LONG).show()

    private fun vibrate() {
        val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
        else @Suppress("DEPRECATION") v.vibrate(150)
    }
}

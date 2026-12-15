package com.hikdoor.app

import android.app.Activity
import android.content.Context
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.Toast

/**
 * Invisible screen. Started by:
 *  - touching a registered NFC sticker → opens the door that sticker belongs to
 *  - a home-screen shortcut (extra "door" = hik / hid)
 */
class OpenDoorActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val fromNfc = intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED
        val door: DoorSystem? = if (fromNfc) {
            val tag: Tag? = if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
            val id = tag?.id?.toHex() ?: ""
            Prefs.doorForTag(this, id).also {
                if (it == null) Prefs.addLog(this, "لاصقة غير مسجلة ($id)")
            }
        } else DoorSystem.of(intent.getStringExtra("door"))

        if (door == null) { toast(if (fromNfc) "هذي اللاصقة مو مسجلة ❌" else "باب غير معروف"); finish(); return }

        val cfg = Prefs.load(this, door)
        if (!cfg.isComplete) { toast("ادخل إعدادات ${door.title} من التطبيق"); finish(); return }

        val source = if (fromNfc) "NFC" else "اختصار"
        toast("جاري فتح ${door.title}…")
        Thread {
            val r = DoorClient.open(cfg)
            runOnUiThread {
                val msg = r.getOrElse { "${door.title}: فشل — ${it.message ?: "تأكد إنك على نفس الواي فاي"}" }
                Prefs.addLog(this, "$source — $msg")
                if (r.isSuccess) vibrate()
                toast(msg)
                finish()
            }
        }.start()
    }

    private fun toast(s: String) = Toast.makeText(applicationContext, s, Toast.LENGTH_SHORT).show()

    private fun vibrate() {
        val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
        else @Suppress("DEPRECATION") v.vibrate(150)
    }
}

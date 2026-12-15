package com.hikdoor.app

import android.app.PendingIntent
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/** Main screen: one card per door (Hikvision / HID), each with open, settings and sticker buttons. */
class MainActivity : AppCompatActivity() {

    private var nfc: NfcAdapter? = null
    private var registeringFor: DoorSystem? = null
    private var registerDialog: AlertDialog? = null

    private val statusViews = mutableMapOf<DoorSystem, TextView>()
    private val tagViews = mutableMapOf<DoorSystem, TextView>()
    private lateinit var txtLog: TextView

    private val dp get() = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nfc = NfcAdapter.getDefaultAdapter(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(16), px(16), px(16))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        DoorSystem.values().forEach { root.addView(doorCard(it)) }

        root.addView(title("سجل الفتح"))
        txtLog = TextView(this).apply { textSize = 13f; setPadding(px(4), 0, px(4), 0) }
        root.addView(txtLog)

        if (nfc == null) root.addView(TextView(this).apply { text = "⚠️ الجوال ما يدعم NFC" }, 0)

        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }

    // ---------- UI ----------

    private fun doorCard(door: DoorSystem): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(14), px(14), px(14))
            background = GradientDrawable().apply {
                cornerRadius = px(16).toFloat()
                setStroke(px(1), Color.parseColor("#33888888"))
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(14) }
        }
        card.addView(title(door.title).apply { setPadding(0, 0, 0, px(8)) })

        val color = if (door == DoorSystem.HIKVISION) "#1D9E75" else "#185FA5"
        card.addView(Button(this).apply {
            text = "🔓 افتح"
            textSize = 22f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = px(12).toFloat(); setColor(Color.parseColor(color)) }
            layoutParams = LinearLayout.LayoutParams(-1, px(80))
            setOnClickListener { openDoor(door) }
        })

        val status = TextView(this).apply { textSize = 14f; setPadding(px(2), px(8), px(2), px(4)) }
        statusViews[door] = status; card.addView(status)

        val tag = TextView(this).apply { textSize = 13f; setPadding(px(2), 0, px(2), px(4)) }
        tagViews[door] = tag; card.addView(tag)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "⚙️ الإعدادات"; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener { showSettings(door) }
        })
        row.addView(Button(this).apply {
            text = "تسجيل لاصقة"; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener { startRegister(door) }
        })
        card.addView(row)
        return card
    }

    private fun title(s: String) = TextView(this).apply {
        text = s; textSize = 18f; setTypeface(typeface, Typeface.BOLD)
        setPadding(0, px(6), 0, px(6))
    }

    private fun refresh() {
        DoorSystem.values().forEach { d ->
            val id = Prefs.tagId(this, d)
            tagViews[d]?.text = if (id.isEmpty()) "ما فيه لاصقة مسجلة" else "اللاصقة: $id"
            if (statusViews[d]?.text.isNullOrEmpty()) {
                val c = Prefs.load(this, d)
                statusViews[d]?.text = if (c.isComplete) "IP: ${c.ip}" else "اضغط الإعدادات وادخل بيانات الجهاز"
            }
        }
        txtLog.text = Prefs.log(this).ifEmpty { "—" }
    }

    private fun openDoor(door: DoorSystem) {
        val cfg = Prefs.load(this, door)
        if (!cfg.isComplete) { showSettings(door); return }
        statusViews[door]?.text = "جاري الفتح…"
        Thread {
            val r = DoorClient.open(cfg)
            runOnUiThread {
                val msg = r.getOrElse { "فشل: ${it.message}" }
                Prefs.addLog(this, "زر — ${if (r.isSuccess) msg else "${door.title}: $msg"}")
                statusViews[door]?.text = msg
                refresh()
            }
        }.start()
    }

    // ---------- Settings dialog ----------

    private fun showSettings(door: DoorSystem) {
        val c = Prefs.load(this, door)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(20), px(8), px(20), 0)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        fun field(hint: String, value: String, type: Int) = EditText(this).apply {
            this.hint = hint; setText(value); inputType = type
            textDirection = View.TEXT_DIRECTION_LTR
        }.also { box.addView(it) }

        val ip = field("عنوان IP — مثال 192.168.1.100", c.ip, InputType.TYPE_CLASS_TEXT)
        val port = field("المنفذ (80)", c.port.toString(), InputType.TYPE_CLASS_NUMBER)
        val user = field("اسم المستخدم", c.user, InputType.TYPE_CLASS_TEXT)
        val pass = field("كلمة المرور", c.pass, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val doorField = if (door == DoorSystem.HIKVISION)
            field("رقم الباب (1)", c.doorNo.toString(), InputType.TYPE_CLASS_NUMBER)
        else field("اسم الباب في جهاز HID (مثال Door 1)", c.doorName, InputType.TYPE_CLASS_TEXT)
        val result = TextView(this).apply { setPadding(0, px(8), 0, 0) }.also { box.addView(it) }

        fun read() = c.copy(
            ip = ip.text.toString().trim(),
            port = port.text.toString().toIntOrNull() ?: 80,
            user = user.text.toString().trim(),
            pass = pass.text.toString(),
            doorNo = if (door == DoorSystem.HIKVISION) doorField.text.toString().toIntOrNull() ?: 1 else c.doorNo,
            doorName = if (door == DoorSystem.HID) doorField.text.toString().trim().ifEmpty { "Door 1" } else c.doorName,
        )

        val dlg = AlertDialog.Builder(this)
            .setTitle("إعدادات ${door.title}")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("حفظ") { _, _ ->
                Prefs.save(this, read()); statusViews[door]?.text = ""; refresh()
            }
            .setNeutralButton("اختبار", null)
            .setNegativeButton("إلغاء", null)
            .show()
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            result.text = "جاري الاختبار…"
            val cfg = read()
            Thread { val r = DoorClient.test(cfg)
                runOnUiThread { result.text = r.getOrElse { "فشل الاتصال: ${it.message}" } } }.start()
        }
    }

    // ---------- NFC sticker registration ----------

    private fun startRegister(door: DoorSystem) {
        val adapter = nfc ?: return
        if (!adapter.isEnabled) {
            Toast.makeText(this, "شغّل الـ NFC من الإعدادات", Toast.LENGTH_LONG).show()
            startActivity(Intent(android.provider.Settings.ACTION_NFC_SETTINGS)); return
        }
        registeringFor = door
        registerDialog = AlertDialog.Builder(this)
            .setTitle("لاصقة ${door.title}")
            .setMessage("قرّب اللاصقة من ظهر الجوال الحين…")
            .setNegativeButton("إلغاء", null)
            .setOnDismissListener { registeringFor = null }
            .show()
    }

    override fun onResume() {
        super.onResume()
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getActivity(this, 0,
            Intent(this, javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        nfc?.enableForegroundDispatch(this, pi, null, null)
        refresh()
    }

    override fun onPause() { super.onPause(); nfc?.disableForegroundDispatch(this) }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val tag: Tag = (if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)) ?: return
        val id = tag.id.toHex()

        val door = registeringFor
        if (door == null) {
            // App open and a sticker touched → open its door
            Prefs.doorForTag(this, id)?.let { openDoor(it) }
                ?: Toast.makeText(this, "هذي اللاصقة مو مسجلة", Toast.LENGTH_SHORT).show()
            return
        }
        val ok = writeSticker(tag, door)
        registerDialog?.dismiss()
        if (ok) {
            Prefs.setTagId(this, door, id)
            statusViews[door]?.text = "تم تسجيل اللاصقة ✅ — سكّر التطبيق والمسها عشان تجرب"
        } else {
            statusViews[door]?.text = "ما قدرت أكتب على اللاصقة — جرّب لاصقة NTAG213/215 فاضية"
        }
        refresh()
    }

    /** Writes hikdoor://open?door=… + an app record so touching the sticker launches this app. */
    private fun writeSticker(tag: Tag, door: DoorSystem): Boolean {
        val msg = NdefMessage(arrayOf(
            NdefRecord.createUri("hikdoor://open?door=${door.id}"),
            NdefRecord.createApplicationRecord(packageName)
        ))
        return try {
            val ndef = Ndef.get(tag)
            if (ndef != null) {
                ndef.connect()
                if (!ndef.isWritable || ndef.maxSize < msg.byteArrayLength) { ndef.close(); return false }
                ndef.writeNdefMessage(msg); ndef.close(); true
            } else {
                val f = NdefFormatable.get(tag) ?: return false
                f.connect(); f.format(msg); f.close(); true
            }
        } catch (e: Exception) { false }
    }
}

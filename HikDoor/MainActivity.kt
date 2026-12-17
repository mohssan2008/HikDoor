package com.hikdoor.app

import android.Manifest
import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/** Main screen: a card for every door, app options, guest keys and the log. */
class MainActivity : AppCompatActivity() {

    private var nfc: NfcAdapter? = null
    private var registeringFor: String? = null
    private var registerDialog: AlertDialog? = null

    private lateinit var doorsBox: LinearLayout
    private lateinit var txtLog: TextView
    private val statusViews = mutableMapOf<String, TextView>()
    private val statusText = mutableMapOf<String, String>()

    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nfc = NfcAdapter.getDefaultAdapter(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(16), px(16), px(16))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        if (nfc == null) root.addView(TextView(this).apply { text = "⚠️ الجوال ما يدعم NFC" })

        doorsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(doorsBox)

        root.addView(Button(this).apply {
            text = "➕ إضافة باب"; textSize = 17f
            setOnClickListener { showSettings(DoorConfig(name = "باب ${Prefs.doors(this@MainActivity).size + 1}")) }
        })
        root.addView(Button(this).apply {
            text = "📥 إضافة مفتاح ضيف"
            setOnClickListener { importGuest() }
        })

        // ---- App options ----
        root.addView(title("الخيارات"))
        root.addView(Switch(this).apply {
            text = "🔒 اطلب البصمة أو الوجه قبل الفتح"
            isChecked = Prefs.requireBio(this@MainActivity)
            setPadding(0, px(6), 0, px(6))
            setOnCheckedChangeListener { b, on ->
                if (on && !Bio.available(this@MainActivity)) {
                    b.isChecked = false
                    Toast.makeText(this@MainActivity, "فعّل البصمة أو قفل الشاشة في الجوال أول", Toast.LENGTH_LONG).show()
                } else Prefs.setRequireBio(this@MainActivity, on)
            }
        })
        root.addView(Switch(this).apply {
            text = "🔔 إشعار إذا انفتح الباب (هيك فيجن)"
            isChecked = Prefs.notifyOpen(this@MainActivity)
            setPadding(0, px(6), 0, px(6))
            setOnCheckedChangeListener { _, on ->
                Prefs.setNotifyOpen(this@MainActivity, on)
                if (on) {
                    if (Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                    EventService.start(this@MainActivity)
                } else EventService.stop(this@MainActivity)
            }
        })

        root.addView(title("سجل الفتح"))
        txtLog = TextView(this).apply { textSize = 13f; setPadding(px(4), 0, px(4), 0) }
        root.addView(txtLog)

        setContentView(ScrollView(this).apply { addView(root) })
        if (Prefs.notifyOpen(this)) EventService.start(this)
    }

    // ---------- Door list ----------

    private fun rebuild() {
        doorsBox.removeAllViews(); statusViews.clear()
        val doors = Prefs.doors(this)
        if (doors.isEmpty()) doorsBox.addView(TextView(this).apply {
            text = "ما فيه أبواب للحين. اضغط \"إضافة باب\" تحت."
            textSize = 15f; setPadding(px(4), px(8), px(4), px(16))
        })
        doors.forEach { doorsBox.addView(doorCard(it)) }
        txtLog.text = Prefs.log(this).ifEmpty { "—" }
        updateShortcuts(doors)
        DoorWidget.updateAll(this)
    }

    private fun doorCard(d: DoorConfig): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(12), px(14), px(12))
            background = GradientDrawable().apply {
                cornerRadius = px(16).toFloat()
                setStroke(px(1), Color.parseColor("#33888888"))
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(12) }
        }
        card.addView(title(d.title).apply { setPadding(0, 0, 0, px(2)) })
        card.addView(TextView(this).apply {
            text = if (d.isGuest) "🎟 مفتاح ضيف — ينتهي ${Prefs.dateText(d.expiresAt)}"
                   else "${d.system.title}  •  ${d.ip.ifBlank { "بدون إعدادات" }}" +
                        if (d.remoteIp.isNotBlank()) "  •  🌍 من برا" else ""
            textSize = 12f; setPadding(0, 0, 0, px(8))
        })

        val color = when {
            d.isGuest -> "#BA7517"
            d.system == DoorSystem.HIKVISION -> "#1D9E75"
            else -> "#185FA5"
        }
        card.addView(Button(this).apply {
            text = "🔓 افتح"; textSize = 20f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = px(12).toFloat(); setColor(Color.parseColor(color)) }
            layoutParams = LinearLayout.LayoutParams(-1, px(68))
            setOnClickListener { openDoor(d.id) }
        })

        val status = TextView(this).apply {
            textSize = 14f; setPadding(px(2), px(6), px(2), px(2))
            text = statusText[d.id] ?: if (d.tag.isEmpty()) "ما فيه لاصقة مسجلة" else "اللاصقة: ${d.tag}"
        }
        statusViews[d.id] = status; card.addView(status)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun small(label: String, click: () -> Unit) = row.addView(Button(this).apply {
            text = label; textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener { click() }
        })
        if (d.camIp.isNotBlank()) small("👁 مين عند الباب") { showSnapshot(d.id) }
        small("⚙️ الإعدادات") { Prefs.door(this, d.id)?.let { if (it.isGuest) guestOptions(it) else showSettings(it) } }
        small("لاصقة") { startRegister(d) }
        card.addView(row)
        return card
    }

    private fun title(s: String) = TextView(this).apply {
        text = s; textSize = 18f; setTypeface(typeface, Typeface.BOLD)
        setPadding(0, px(10), 0, px(6))
    }

    private fun setStatus(id: String, s: String) { statusText[id] = s; statusViews[id]?.text = s }

    private fun openDoor(id: String) {
        val d = Prefs.door(this, id) ?: run { rebuild(); return }
        if (!d.isComplete) { showSettings(d); return }
        Bio.guard(this, d.title, ok = {
            setStatus(id, "جاري الفتح…")
            Thread {
                val r = DoorClient.open(d)
                runOnUiThread {
                    val msg = r.getOrElse { Errors.text(this, it) }
                    Prefs.addLog(this, "زر — ${if (r.isSuccess) msg else "${d.title}: $msg"}")
                    setStatus(id, msg)
                    txtLog.text = Prefs.log(this)
                }
            }.start()
        })
    }

    // ---------- Doorbell snapshot ----------

    private fun showSnapshot(id: String) {
        val d = Prefs.door(this, id) ?: return
        val img = ImageView(this).apply { adjustViewBounds = true; setPadding(px(8), px(8), px(8), px(8)) }
        val info = TextView(this).apply { text = "جاري جلب الصورة…"; setPadding(px(20), px(8), px(20), 0) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(info); addView(img) }
        val dlg = AlertDialog.Builder(this)
            .setTitle(d.title)
            .setView(box)
            .setPositiveButton("🔓 افتح") { _, _ -> openDoor(id) }
            .setNeutralButton("تحديث", null)
            .setNegativeButton("إغلاق", null)
            .show()
        fun load() {
            info.text = "جاري جلب الصورة…"
            Thread {
                val r = DoorClient.snapshot(d)
                runOnUiThread {
                    r.onSuccess { b ->
                        img.setImageBitmap(BitmapFactory.decodeByteArray(b, 0, b.size))
                        info.text = Prefs.now()
                    }.onFailure { info.text = Errors.text(this, it) }
                }
            }.start()
        }
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { load() }
        load()
    }

    // ---------- Add / edit / delete door ----------

    private fun showSettings(c: DoorConfig) {
        val isNew = Prefs.door(this, c.id) == null
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(20), px(8), px(20), 0)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        fun label(s: String) = box.addView(TextView(this).apply { text = s; textSize = 12f; setPadding(0, px(10), 0, 0) })
        fun field(hint: String, value: String, type: Int, ltr: Boolean = true) = EditText(this).apply {
            this.hint = hint; setText(value); inputType = type
            if (ltr) textDirection = View.TEXT_DIRECTION_LTR
        }.also { box.addView(it) }

        val name = field("اسم الباب — مثال: باب البيت", c.name, InputType.TYPE_CLASS_TEXT, ltr = false)

        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rHik = RadioButton(this).apply { id = View.generateViewId(); text = "هيك فيجن" }
        val rHid = RadioButton(this).apply { id = View.generateViewId(); text = "HID" }
        group.addView(rHik); group.addView(rHid)
        group.check(if (c.system == DoorSystem.HID) rHid.id else rHik.id)
        box.addView(group)

        val ip = field("عنوان IP — مثال 192.168.1.100", c.ip, InputType.TYPE_CLASS_TEXT)
        val port = field("المنفذ (80)", c.port.toString(), InputType.TYPE_CLASS_NUMBER)
        val user = field("اسم المستخدم", c.user, InputType.TYPE_CLASS_TEXT)
        val pass = field("كلمة المرور", c.pass, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val doorNo = field("رقم الباب في جهاز هيك فيجن (1)", c.doorNo.toString(), InputType.TYPE_CLASS_NUMBER)
        val doorName = field("اسم الباب في جهاز HID (مثال Door 1)", c.doorName, InputType.TYPE_CLASS_TEXT)

        label("🌍 للفتح من برا (اختياري): عنوان Tailscale للجهاز")
        val remote = field("مثال 100.101.102.103", c.remoteIp, InputType.TYPE_CLASS_TEXT)
        label("👁 للصورة قبل الفتح (اختياري): IP الجرس أو الكاميرا")
        val cam = field("مثال 192.168.1.50", c.camIp, InputType.TYPE_CLASS_TEXT)

        fun syncType() {
            val hid = group.checkedRadioButtonId == rHid.id
            doorNo.visibility = if (hid) View.GONE else View.VISIBLE
            doorName.visibility = if (hid) View.VISIBLE else View.GONE
        }
        group.setOnCheckedChangeListener { _, _ -> syncType() }; syncType()

        val result = TextView(this).apply { setPadding(0, px(8), 0, 0) }.also { box.addView(it) }

        fun read() = c.copy(
            name = name.text.toString().trim(),
            system = if (group.checkedRadioButtonId == rHid.id) DoorSystem.HID else DoorSystem.HIKVISION,
            ip = ip.text.toString().trim(),
            port = port.text.toString().toIntOrNull() ?: 80,
            user = user.text.toString().trim(),
            pass = pass.text.toString(),
            doorNo = doorNo.text.toString().toIntOrNull() ?: 1,
            doorName = doorName.text.toString().trim().ifEmpty { "Door 1" },
            remoteIp = remote.text.toString().trim(),
            camIp = cam.text.toString().trim(),
        )

        var dlg: AlertDialog? = null
        fun link(text: String, color: String, click: () -> Unit) = box.addView(TextView(this).apply {
            this.text = text; textSize = 15f; setTextColor(Color.parseColor(color))
            setPadding(0, px(14), 0, px(4)); setOnClickListener { click() }
        })
        if (!isNew) {
            link("🎟 أرسل مفتاح ضيف لهذا الباب", "#185FA5") { makeGuest(read()) }
            link("🗑 حذف هذا الباب", "#C62828") {
                AlertDialog.Builder(this)
                    .setMessage("أكيد تبي تحذف ${c.title}؟")
                    .setPositiveButton("حذف") { _, _ -> Prefs.deleteDoor(this, c.id); dlg?.dismiss(); rebuild() }
                    .setNegativeButton("لا", null).show()
            }
        }

        val shown = AlertDialog.Builder(this)
            .setTitle(if (isNew) "باب جديد" else "إعدادات ${c.title}")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("حفظ") { _, _ ->
                Prefs.saveDoor(this, read()); statusText.remove(c.id); rebuild()
                if (Prefs.notifyOpen(this)) EventService.start(this)
            }
            .setNeutralButton("اختبار", null)
            .setNegativeButton("إلغاء", null)
            .show()

        dlg = shown
        shown.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            result.text = "جاري الاختبار…"
            val cfg = read()
            Thread { val r = DoorClient.test(cfg)
                runOnUiThread { result.text = r.getOrElse { "فشل: ${Errors.text(this, it)}" } } }.start()
        }
    }

    // ---------- Guest keys ----------

    private fun makeGuest(d: DoorConfig) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(20), px(8), px(20), 0)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val name = EditText(this).apply { hint = "اسم يظهر عند الضيف — مثال: باب أبو محمد" }
        box.addView(name)
        val options = listOf(2 to "ساعتين", 6 to "٦ ساعات", 24 to "يوم", 72 to "٣ أيام", 168 to "أسبوع")
        val group = RadioGroup(this)
        options.forEach { (h, label) ->
            group.addView(RadioButton(this).apply { id = h; text = label })
        }
        group.check(24)
        box.addView(TextView(this).apply { text = "مدة المفتاح:"; setPadding(0, px(10), 0, 0) })
        box.addView(group)

        AlertDialog.Builder(this)
            .setTitle("مفتاح ضيف — ${d.title}")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("إرسال") { _, _ ->
                val hours = group.checkedRadioButtonId
                val code = Prefs.makeGuestCode(d, hours, name.text.toString().trim())
                val msg = "مفتاح باب (${options.first { it.first == hours }.second}).\n" +
                    "١- ثبّت تطبيق \"فتح الباب\"\n٢- انسخ هالرسالة كاملة\n٣- افتح التطبيق واضغط \"إضافة مفتاح ضيف\"\n\n$code"
                startActivity(Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, msg), "أرسل المفتاح"))
                Prefs.addLog(this, "مفتاح ضيف — ${d.title} لمدة ${options.first { it.first == hours }.second}")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun importGuest() {
        val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            ?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        val input = EditText(this).apply {
            hint = "الصق رسالة المفتاح هنا"
            if (clip.contains("HIKDOOR-KEY:")) setText(clip)
            minLines = 3
        }
        AlertDialog.Builder(this)
            .setTitle("إضافة مفتاح ضيف")
            .setView(LinearLayout(this).apply { setPadding(px(20), px(8), px(20), 0); addView(input, -1, -2) })
            .setPositiveButton("إضافة") { _, _ ->
                val text = input.text.toString()
                val code = Regex("HIKDOOR-KEY:[A-Za-z0-9_\\-=]+").find(text)?.value ?: text
                val d = Prefs.readGuestCode(code)
                if (d == null) Toast.makeText(this, "المفتاح غلط أو منتهي", Toast.LENGTH_LONG).show()
                else {
                    Prefs.saveDoor(this, d); rebuild()
                    Toast.makeText(this, "تمت إضافة ${d.title} ✅", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun guestOptions(d: DoorConfig) {
        AlertDialog.Builder(this)
            .setTitle(d.title)
            .setMessage("مفتاح ضيف ينتهي ${Prefs.dateText(d.expiresAt)}.\nبعدها ينحذف لحاله.")
            .setPositiveButton("حذف الآن") { _, _ -> Prefs.deleteDoor(this, d.id); rebuild() }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    // ---------- Shortcuts (long-press the app icon) ----------

    private fun updateShortcuts(doors: List<DoorConfig>) {
        if (Build.VERSION.SDK_INT < 25) return
        val sm = getSystemService(ShortcutManager::class.java) ?: return
        val max = sm.maxShortcutCountPerActivity.coerceAtMost(4)
        val list = doors.filter { it.isComplete }.take(max).map { d ->
            ShortcutInfo.Builder(this, "door_${d.id}")
                .setShortLabel(d.title.take(24))
                .setIcon(Icon.createWithResource(this, android.R.drawable.ic_lock_lock))
                .setIntent(Intent("com.hikdoor.app.OPEN").setClass(this, OpenDoorActivity::class.java)
                    .putExtra("door", d.id))
                .build()
        }
        try { sm.dynamicShortcuts = list } catch (_: Exception) {}
    }

    // ---------- NFC sticker registration ----------

    private fun startRegister(d: DoorConfig) {
        val adapter = nfc ?: return
        if (!adapter.isEnabled) {
            Toast.makeText(this, "شغّل الـ NFC من الإعدادات", Toast.LENGTH_LONG).show()
            startActivity(Intent(android.provider.Settings.ACTION_NFC_SETTINGS)); return
        }
        registeringFor = d.id
        registerDialog = AlertDialog.Builder(this)
            .setTitle("لاصقة ${d.title}")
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
        rebuild()
    }

    override fun onPause() { super.onPause(); nfc?.disableForegroundDispatch(this) }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val tag: Tag = (if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)) ?: return
        val uid = tag.id.toHex()

        val doorId = registeringFor
        if (doorId == null) {
            Prefs.doorForTag(this, uid)?.let { openDoor(it.id) }
                ?: Toast.makeText(this, "هذي اللاصقة مو مسجلة", Toast.LENGTH_SHORT).show()
            return
        }
        val ok = writeSticker(tag, doorId)
        registerDialog?.dismiss()
        statusText[doorId] = if (ok) {
            Prefs.setTag(this, doorId, uid)
            "تم تسجيل اللاصقة ✅ — سكّر التطبيق والمسها عشان تجرب"
        } else "ما قدرت أكتب على اللاصقة — جرّب لاصقة NTAG213/215 فاضية"
        rebuild()
    }

    private fun writeSticker(tag: Tag, doorId: String): Boolean {
        val msg = NdefMessage(arrayOf(
            NdefRecord.createUri("hikdoor://open?door=$doorId"),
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

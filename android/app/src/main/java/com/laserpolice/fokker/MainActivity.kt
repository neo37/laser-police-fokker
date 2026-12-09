package com.laserpolice.fokker

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.laserpolice.fokker.databinding.ActivityMainBinding
import java.io.File
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var usb: UsbSerialManager
    private val imagesDir by lazy { File(filesDir, "images").apply { mkdirs() } }

    private val ACTION_PERM = "com.laserpolice.fokker.USB_PERMISSION"
    private var lastBwBitmap: Bitmap? = null
    private var lastBwName: String? = null
    private var lastStatus = ""

    // выбор изображения из системы
    private val pickImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importImage(it) }
    }

    private val permReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == ACTION_PERM) refreshUsb()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        usb = UsbSerialManager(this)
        Engraver.openConnection = { openFreshConnection() }
        Engraver.listener = { runOnUiThread { updateUi() } }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(permReceiver, IntentFilter(ACTION_PERM), Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(permReceiver, IntentFilter(ACTION_PERM))
        }

        b.canvas.onChanged = { syncPropsFromCanvas(); b.canvas.invalidate() }

        wireButtons()
        wireSliders()
        setupBwSpinners()
        refreshGallery()
        refreshUsb()
        updateUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(permReceiver) } catch (_: Exception) {}
        Engraver.listener = null
    }

    // ── USB ───────────────────────────────────────────────
    private fun openFreshConnection(): GrblConnection {
        val driver = usb.findDriver() ?: throw RuntimeException("Гравер не найден на USB")
        if (!usb.hasPermission(driver)) throw RuntimeException("Нет прав USB — нажми «Подключить»")
        return usb.openGrbl(driver)
    }

    private fun refreshUsb() {
        val driver = usb.findDriver()
        if (driver == null) {
            b.tvUsb.text = "Гравер не найден — воткни OTG-кабель"
            b.tvUsb.setTextColor(Color.parseColor("#FF4444"))
        } else if (!usb.hasPermission(driver)) {
            b.tvUsb.text = "Устройство найдено — нужно разрешение"
            b.tvUsb.setTextColor(Color.parseColor("#FFDD00"))
        } else {
            b.tvUsb.text = "Подключено: ${driver.device.productName ?: driver.javaClass.simpleName}"
            b.tvUsb.setTextColor(Color.parseColor("#00FF00"))
        }
    }

    private fun requestUsb() {
        val driver = usb.findDriver()
        if (driver == null) { toast("Гравер не найден. Воткни OTG-кабель и включи гравер."); return }
        if (usb.hasPermission(driver)) { refreshUsb(); toast("Уже подключено"); return }
        val pi = PendingIntent.getBroadcast(
            this, 0, Intent(ACTION_PERM).setPackage(packageName),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        )
        usb.requestPermission(driver, pi)
    }

    // ── Кнопки ────────────────────────────────────────────
    private fun wireButtons() {
        b.btnConnect.setOnClickListener { requestUsb() }
        b.btnCalibrate.setOnClickListener {
            setBusy("Юстировка…")
            Thread {
                val (ok, msg) = Engraver.calibrate()
                runOnUiThread { if (!ok) toast(msg); updateUi() }
            }.start()
        }
        b.btnMark.setOnClickListener { startMarking() }
        b.btnMarkStop.setOnClickListener { b.btnMarkStop.isEnabled = false; Thread { Engraver.markStopAxis() }.start() }
        b.btnMarkAbort.setOnClickListener { Thread { Engraver.markAbortNow() }.start() }
        b.btnDelete.setOnClickListener { deleteSelected() }
        b.btnAddImage.setOnClickListener { pickImage.launch(arrayOf("image/*")) }
        b.btnBwConvert.setOnClickListener { bwConvert() }
        b.btnBwAdd.setOnClickListener { bwAddToCanvas() }
        b.btnSaveGcode.setOnClickListener { saveGcode() }
        b.btnEngrave.setOnClickListener { startEngrave() }
        b.btnStop.setOnClickListener { Thread { Engraver.stop() }.start() }
        b.btnHomingOk.setOnClickListener { b.ovHoming.visibility = View.GONE }
        b.btnRecalContinue.setOnClickListener { Thread { Engraver.resumeRecal("continue") }.start() }
        b.btnRecalRezero.setOnClickListener { Thread { Engraver.resumeRecal("recalibrate") }.start() }

        // props edit
        val applyProps = {
            val o = sel()
            if (o != null) {
                o.x = b.etX.text.toString().toDoubleOrNull() ?: o.x
                o.y = b.etY.text.toString().toDoubleOrNull() ?: o.y
                o.w = max(1.0, b.etW.text.toString().toDoubleOrNull() ?: o.w)
                o.h = max(1.0, b.etH.text.toString().toDoubleOrNull() ?: o.h)
                o.rot = b.etRot.text.toString().toDoubleOrNull() ?: o.rot
                b.canvas.invalidate(); recalcTime()
            }
        }
        for (et in listOf(b.etX, b.etY, b.etW, b.etH, b.etRot)) et.setOnFocusChangeListener { _, f -> if (!f) applyProps() }
        b.etScale.setOnFocusChangeListener { _, f ->
            if (!f) {
                val o = sel()
                val s = b.etScale.text.toString().toDoubleOrNull() ?: 1.0
                if (o != null && o.origW > 0) { o.w = o.origW * s; o.h = o.origH * s; syncPropsFromCanvas(); b.canvas.invalidate(); recalcTime() }
            }
        }
    }

    private fun wireSliders() {
        val l = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) = updateSliderLabels()
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }
        for (sb in listOf(b.sbPower, b.sbSpeed, b.sbSpacing)) sb.setOnSeekBarChangeListener(l)
        val bwL = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) = updateSliderLabels()
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }
        for (sb in listOf(b.sbThresh, b.sbBr, b.sbCt, b.sbGm, b.sbBl)) sb.setOnSeekBarChangeListener(bwL)
        updateSliderLabels()
    }

    private fun powerVal() = (b.sbPower.progress * 10).coerceAtLeast(50)
    private fun speedVal() = b.sbSpeed.progress.coerceAtLeast(200)
    private fun spacingVal() = 0.05 + b.sbSpacing.progress * 0.01

    private fun updateSliderLabels() {
        b.tvPower.text = "Мощность: ${b.sbPower.progress}%"
        b.tvSpeed.text = "Скорость: ${speedVal()} мм/мин"
        b.tvSpacing.text = "Шаг строк: ${"%.2f".format(spacingVal())} мм"
        b.tvThresh.text = "Порог: ${b.sbThresh.progress}"
        b.tvBr.text = "Яркость: ${"%.2f".format(b.sbBr.progress / 100.0)}"
        b.tvCt.text = "Контраст: ${"%.2f".format(b.sbCt.progress / 100.0)}"
        b.tvGm.text = "Гамма: ${"%.2f".format(b.sbGm.progress / 100.0)}"
        b.tvBl.text = "Blur: ${"%.1f".format(b.sbBl.progress * 0.25)}"
        recalcTime()
    }

    // ── Галерея / изображения ──────────────────────────────
    private fun listImages(): List<String> =
        imagesDir.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted() ?: emptyList()

    private fun importImage(uri: Uri) {
        try {
            val name = queryName(uri) ?: "img_${System.currentTimeMillis()}.png"
            val dest = File(imagesDir, name)
            contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } }
            refreshGallery(); setupBwSpinners(); toast("Добавлено: $name")
        } catch (e: Exception) { toast("Не удалось: ${e.message}") }
    }

    private fun queryName(uri: Uri): String? {
        var name: String? = null
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) name = c.getString(idx)
        }
        return name
    }

    private fun refreshGallery() {
        b.llGallery.removeAllViews()
        for (name in listImages()) {
            val iv = ImageView(this)
            val px = (72 * resources.displayMetrics.density).toInt()
            iv.layoutParams = LinearLayout.LayoutParams(px, px).apply { marginEnd = 8 }
            iv.scaleType = ImageView.ScaleType.CENTER_INSIDE
            iv.setBackgroundColor(Color.parseColor("#1E1E1E"))
            iv.setImageBitmap(decodeSampled(File(imagesDir, name), 150))
            iv.setOnClickListener { addImageToCanvas(name) }
            b.llGallery.addView(iv)
        }
    }

    private fun decodeSampled(file: File, maxDim: Int): Bitmap? {
        if (!file.exists()) return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, o)
        var s = 1
        while (max(o.outWidth, o.outHeight) / s > maxDim) s *= 2
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = s })
    }

    private fun addImageToCanvas(name: String) {
        val bmp = decodeSampled(File(imagesDir, name), 600) ?: return
        val ratio = bmp.height.toDouble() / bmp.width
        val item = LayoutItem(name, 0.0, 0.0, 60.0, 60.0 * ratio)
        item.bitmap = bmp
        item.x = max(0.0, Engraver.workW / 2 - item.w / 2)
        item.y = max(0.0, Engraver.workH / 2 - item.h / 2)
        item.origW = item.w; item.origH = item.h
        b.canvas.objects.add(item)
        b.canvas.selIdx = b.canvas.objects.size - 1
        b.canvas.invalidate()
        syncPropsFromCanvas(); recalcTime()
        b.btnEngrave.isEnabled = true
    }

    private fun deleteSelected() {
        val i = b.canvas.selIdx
        if (i in b.canvas.objects.indices) {
            b.canvas.objects.removeAt(i)
            b.canvas.selIdx = if (b.canvas.objects.isEmpty()) -1 else min(i, b.canvas.objects.size - 1)
            b.canvas.invalidate(); syncPropsFromCanvas(); recalcTime()
            if (b.canvas.objects.isEmpty()) b.btnEngrave.isEnabled = false
        }
    }

    private fun sel(): LayoutItem? = b.canvas.selIdx.let { if (it in b.canvas.objects.indices) b.canvas.objects[it] else null }

    private fun syncPropsFromCanvas() {
        val o = sel()
        if (o == null) {
            b.boxProps.visibility = View.GONE; b.tvNoSel.visibility = View.VISIBLE
        } else {
            b.boxProps.visibility = View.VISIBLE; b.tvNoSel.visibility = View.GONE
            b.etX.setText("%.1f".format(o.x)); b.etY.setText("%.1f".format(o.y))
            b.etW.setText("%.1f".format(o.w)); b.etH.setText("%.1f".format(o.h))
            b.etRot.setText("%.0f".format(o.rot))
            b.etScale.setText("%.2f".format(if (o.origW > 0) o.w / o.origW else 1.0))
        }
    }

    private fun recalcTime() {
        var mm2 = 0.0
        for (o in b.canvas.objects) mm2 += o.w * o.h * 0.5
        if (b.canvas.objects.isEmpty()) { b.tvEst.text = "Расчёт времени: —"; return }
        val travel = mm2 / spacingVal()
        val t = travel / (speedVal() / 60.0)
        b.tvEst.text = "Расчёт времени: ~${(t / 60).toInt()}м ${(t % 60).toInt()}с"
    }

    // ── B&W ────────────────────────────────────────────────
    private fun setupBwSpinners() {
        val imgs = listOf("— выбери —") + listImages()
        b.spBwImg.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, imgs)
        if (b.spBwMethod.adapter == null) {
            b.spBwMethod.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                listOf("Floyd-Steinberg", "Atkinson", "Bayer (сетка)", "Порог"))
        }
    }

    private fun bwConvert() {
        val name = b.spBwImg.selectedItem?.toString() ?: return
        if (name.startsWith("—")) { toast("Выбери изображение"); return }
        val src = decodeSampled(File(imagesDir, name), 1000) ?: return
        val method = when (b.spBwMethod.selectedItemPosition) {
            1 -> BwConverter.Method.ATKINSON; 2 -> BwConverter.Method.BAYER
            3 -> BwConverter.Method.THRESHOLD; else -> BwConverter.Method.FLOYD
        }
        val mode = when (b.rgMode.checkedRadioButtonId) {
            R.id.rbTW -> BwConverter.Mode.TRANSPARENT_WHITE
            R.id.rbTB -> BwConverter.Mode.TRANSPARENT_BLACK
            else -> BwConverter.Mode.BW
        }
        b.tvBwStatus.text = "⏳ Обработка…"
        Thread {
            val out = BwConverter.convert(
                src, method, b.sbThresh.progress, b.sbBr.progress / 100.0, b.sbCt.progress / 100.0,
                b.sbGm.progress / 100.0, b.sbBl.progress * 0.25, b.cbSharpen.isChecked, b.cbInvert.isChecked, mode
            )
            val stem = name.substringBeforeLast('.')
            val sfx = when (mode) { BwConverter.Mode.BW -> "bw"; BwConverter.Mode.TRANSPARENT_WHITE -> "tw"; else -> "tb" }
            val saveName = "${stem}_${sfx}_t${b.sbThresh.progress}.png"
            File(imagesDir, saveName).outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
            lastBwBitmap = out; lastBwName = saveName
            runOnUiThread {
                b.ivBwPreview.visibility = View.VISIBLE; b.ivBwPreview.setImageBitmap(out)
                b.btnBwAdd.isEnabled = true
                b.tvBwStatus.text = "✓ Сохранено: $saveName"
                refreshGallery(); setupBwSpinners()
            }
        }.start()
    }

    private fun bwAddToCanvas() { lastBwName?.let { addImageToCanvas(it) } }

    // ── Разметка ───────────────────────────────────────────
    private fun startMarking() {
        if (sel() == null) { toast("Сначала выбери изображение на холсте"); return }
        val step = (b.etMarkStep.text.toString().toDoubleOrNull() ?: 1.0) * 10.0
        val cross = b.etMarkCross.text.toString().toDoubleOrNull() ?: 2.0
        val dwell = b.etMarkDwell.text.toString().toDoubleOrNull() ?: 0.6
        Thread {
            val (ok, msg) = Engraver.markBegin(step, cross, powerVal(), speedVal(), dwell)
            runOnUiThread { if (!ok) toast(msg); updateUi() }
        }.start()
    }

    private fun applyMarkRect(corners: List<DoubleArray>) {
        val c0 = corners[0]; val c1 = corners[1]
        val left = min(c0[0], c1[0]); val right = max(c0[0], c1[0])
        val bottom = min(c0[1], c1[1]); val top = max(c0[1], c1[1])
        b.canvas.markRect = RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
        val rectW = right - left; val rectH = top - bottom
        val o = sel()
        if (o != null && rectW >= 1 && rectH >= 1) {
            val bmp = o.bitmap
            var ar = if (bmp != null && bmp.height > 0) bmp.width.toDouble() / bmp.height else o.w / o.h
            if (ar <= 0 || ar.isNaN()) ar = 1.0
            val w: Double; val h: Double
            if (rectW / rectH > ar) { h = rectH; w = h * ar } else { w = rectW; h = w / ar }
            o.w = w; o.h = h; o.x = left + (rectW - w) / 2; o.y = bottom + (rectH - h) / 2
            o.origW = w; o.origH = h
            syncPropsFromCanvas(); recalcTime()
        }
        b.canvas.invalidate()
        b.tvStatus.text = "Размечено: ${rectW.toInt()}×${rectH.toInt()} мм"
    }

    // ── Гравировка ─────────────────────────────────────────
    private fun buildItems(): List<Pair<Bitmap, LayoutItem>> {
        val out = ArrayList<Pair<Bitmap, LayoutItem>>()
        for (o in b.canvas.objects) {
            val full = decodeSampled(File(imagesDir, o.name), 1500) ?: o.bitmap ?: continue
            out.add(full to o)
        }
        return out
    }

    private fun startEngrave() {
        if (b.canvas.objects.isEmpty()) return
        if (Engraver.needsHoming && !Engraver.originSet) { b.ovHoming.visibility = View.VISIBLE; return }
        b.btnEngrave.isEnabled = false
        setBusy("Старт…")
        val items = buildItems()
        Thread {
            val (ok, msg) = Engraver.startEngrave(items, powerVal(), speedVal(), spacingVal(),
                b.etRecal.text.toString().toIntOrNull() ?: 0)
            runOnUiThread {
                if (!ok && msg == "NEEDS_HOMING") b.ovHoming.visibility = View.VISIBLE
                else if (!ok) toast(msg)
                updateUi()
            }
        }.start()
    }

    private fun saveGcode() {
        if (b.canvas.objects.isEmpty()) { toast("Нет изображений"); return }
        b.tvGcodeInfo.text = "⏳ Генерация…"
        val items = buildItems()
        Thread {
            val cmds = GcodeGen.forLayout(items, powerVal(), speedVal(), spacingVal())
            val dir = getExternalFilesDir(null) ?: filesDir
            val f = File(dir, "output_${System.currentTimeMillis()}.gcode")
            f.writeText(cmds.joinToString("\n") + "\n")
            runOnUiThread { b.tvGcodeInfo.text = "Сохранено: ${f.absolutePath} (${cmds.size} строк)" }
        }.start()
    }

    // ── UI-состояние из Engraver ───────────────────────────
    private fun setBusy(msg: String) { b.tvStatus.text = msg }

    private fun updateUi() {
        val s = Engraver.status
        b.tvStatus.text = Engraver.message
        b.pbProgress.progress = Engraver.progress

        b.tvCalib.text = if (Engraver.originSet) "✓ 0,0 задан — вернётся сюда" else "Не задано"
        b.tvCalib.setTextColor(Color.parseColor(if (Engraver.originSet) "#00FF00" else "#666666"))

        b.ovHoming.visibility = if (Engraver.needsHoming && !Engraver.originSet && b.ovHoming.visibility == View.VISIBLE) View.VISIBLE else b.ovHoming.visibility
        b.ovRecal.visibility = if (s == "recalibrating") {
            b.tvRecalMsg.text = "Лазер вернулся в 0,0 — пауза ${Engraver.recalIdx}/${Engraver.recalTotal}. Проверь позицию и нажми «Продолжить» или «Переюстировать»."
            View.VISIBLE
        } else View.GONE

        // Разметка
        if (s == "marking") {
            b.ovMark.visibility = View.VISIBLE
            b.btnMark.isEnabled = false; b.btnMarkStop.isEnabled = true
            val ci = Engraver.markCorner; val axis = Engraver.markAxis
            b.tvMarkProgress.text = markDots(ci, axis)
            val name = if (ci == 0) "верхний-левый" else "нижний-правый"
            b.tvMarkPhase.text = "Угол ${ci + 1} ($name) — ось ${axis.uppercase()}\n" +
                if (axis == "x") "Лазер ползёт вправо. СТОП на левом крае." else "Лазер ползёт вверх. СТОП на верхнем крае."
            b.tvMarkPos.text = "X ${Engraver.markX} · Y ${Engraver.markY} мм"
        } else {
            b.ovMark.visibility = View.GONE
            b.btnMark.isEnabled = true
        }
        if (s == "mark_done" && lastStatus != "mark_done" && Engraver.markCorners.size == 2) {
            applyMarkRect(Engraver.markCorners)
        }

        b.btnEngrave.isEnabled = b.canvas.objects.isNotEmpty() &&
            s != "engraving" && s != "marking" && s != "homing" && s != "connecting" && s != "generating"

        lastStatus = s
        refreshUsb()
    }

    private fun markDots(ci: Int, axis: String): String {
        val cur = ci * 2 + if (axis == "y") 1 else 0
        return (0 until 4).joinToString(" ") { if (it < cur) "●" else if (it == cur) "◉" else "○" }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}

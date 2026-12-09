package com.laserpolice.fokker

import android.graphics.Bitmap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * Порт laser/engraver.py на Android. Держит постоянное USB-соединение между
 * юстировкой и гравировкой (как десктоп держит serial открытым), чтобы голова
 * возвращалась в один и тот же физический ноль. Статус отдаётся через [listener]
 * вместо SSE — Activity перекладывает обновления в главный поток.
 */
object Engraver {

    // ── Конфиг рабочего поля ──
    @Volatile var workW = 300.0
    @Volatile var workH = 300.0

    /** Открыть свежее соединение (Activity уже разрулила права/драйвер). Arduino при этом сбрасывается. */
    @Volatile var openConnection: (() -> GrblConnection)? = null

    /** Колбэк «состояние изменилось». */
    @Volatile var listener: (() -> Unit)? = null
    private fun emit() { listener?.invoke() }

    // ── Состояние ──
    @Volatile var status = "idle"
    @Volatile var message = "Готов"
    @Volatile var progress = 0
    @Volatile var total = 0
    @Volatile var originSet = false
    @Volatile var needsHoming = false
    @Volatile var recalIdx = 0
    @Volatile var recalTotal = 0

    // ── Разметка ──
    @Volatile var marking = false
    @Volatile var markCorner = 0
    @Volatile var markAxis = "x"
    @Volatile var markX = 0.0
    @Volatile var markY = 0.0
    @Volatile var markCorners: List<DoubleArray> = emptyList()

    private var conn: GrblConnection? = null
    private var engraveThread: Thread? = null
    private var markThread: Thread? = null

    private val stopFlag = AtomicBoolean(false)
    private val markStop = AtomicBoolean(false)
    private val markAbort = AtomicBoolean(false)

    private val recalLock = Object()
    @Volatile private var recalAction: String? = null

    private fun sleep(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}

    private fun closeConn() {
        conn?.close(); conn = null
    }

    // ── Юстировка ──────────────────────────────────────────────
    fun calibrate(): Pair<Boolean, String> {
        if (engraveThread?.isAlive == true) return false to "Идёт гравировка, подождите"
        if (markThread?.isAlive == true) return false to "Идёт разметка, подождите"
        val opener = openConnection ?: return false to "Нет USB-подключения"

        closeConn()
        originSet = false
        status = "calibrating"; message = "Подключение для юстировки..."; emit()
        return try {
            val c = opener()
            sleep(2000); c.flushInput()
            c.writeRaw(byteArrayOf(0x18)); sleep(2000); c.flushInput()   // soft-reset
            c.writeLine("\$X"); sleep(500); c.flushInput()               // unlock
            c.writeLine("G92 X0 Y0"); sleep(300); c.flushInput()         // ноль здесь
            conn = c
            originSet = true; needsHoming = false
            status = "idle"; message = "Юстировка выполнена — 0,0 задан"; emit()
            true to "Юстировка выполнена"
        } catch (e: Exception) {
            status = "error"; message = "Порт недоступен: ${e.message}"; emit()
            false to "Порт недоступен: ${e.message}"
        }
    }

    // ── Гравировка ─────────────────────────────────────────────
    fun startEngrave(
        items: List<Pair<Bitmap, LayoutItem>>,
        power: Int, speed: Int, spacing: Double, recalCount: Int
    ): Pair<Boolean, String> {
        if (engraveThread?.isAlive == true) return false to "Уже выполняется"
        if (markThread?.isAlive == true) return false to "Идёт разметка — дождитесь или отмените"
        if (needsHoming && !originSet) return false to "NEEDS_HOMING"
        if (items.isEmpty()) return false to "Нет изображений в макете"
        if (openConnection == null) return false to "Нет USB-подключения"

        stopFlag.set(false)
        progress = 0; total = 0; recalIdx = 0; recalTotal = recalCount
        engraveThread = thread(isDaemon = true) {
            engraveWorker(items, power, speed, spacing, recalCount)
        }
        return true to "Запущено"
    }

    private fun engraveWorker(
        items: List<Pair<Bitmap, LayoutItem>>,
        power: Int, speed: Int, spacing: Double, recalCount: Int
    ) {
        try {
            status = "connecting"; message = "Подключение к граверу..."; emit()
            val existing = conn
            val ser: GrblConnection
            if (originSet && existing != null && existing.isOpen) {
                ser = existing
                status = "homing"; message = "Возврат к началу (0,0)..."; emit()
                ser.writeLine("\$X"); sleep(300); ser.flushInput()
                ser.writeLine("G0 X0 Y0"); ser.readOk({ stopFlag.get() }, 60_000)
            } else {
                ser = openConnection!!()
                conn = ser
                status = "homing"; message = "Сброс и обнуление..."; emit()
                ser.writeRaw(byteArrayOf(0x18)); sleep(2000); ser.flushInput()
                ser.writeLine("\$X"); sleep(1000); ser.flushInput()
                ser.writeLine("G92 X0 Y0"); sleep(500)
            }

            status = "generating"; message = "Генерация G-кода..."; emit()
            val cmds = GcodeGen.forLayout(items, power, speed, spacing)
            total = cmds.size

            val segments: List<List<String>> = if (recalCount > 0) {
                val segSize = max(1, cmds.size / (recalCount + 1))
                val segs = ArrayList<List<String>>()
                for (i in 0 until recalCount) segs.add(cmds.subList(i * segSize, (i + 1) * segSize))
                segs.add(cmds.subList(recalCount * segSize, cmds.size))
                segs
            } else listOf(cmds)

            status = "engraving"; emit()
            var errors = 0
            val t0 = System.currentTimeMillis()
            var done = 0

            for (segI in segments.indices) {
                for (cmd in segments[segI]) {
                    if (stopFlag.get()) {
                        ser.writeRaw(byteArrayOf(0x18)); ser.writeLine("M5")
                        status = "stopped"
                        message = "Остановлено — переместите лазер в 0,0 перед следующим заданием"
                        originSet = false; needsHoming = true; closeConn(); emit()
                        return
                    }
                    ser.writeLine(cmd)
                    if (!ser.readOk({ stopFlag.get() })) {
                        errors++
                        if (errors > 5) {
                            status = "error"; message = "Слишком много ошибок GRBL — переместите лазер в 0,0"
                            needsHoming = true; ser.writeRaw(byteArrayOf(0x18))
                            originSet = false; closeConn(); emit(); return
                        }
                    }
                    done++
                    progress = (100 * done / total)
                    if (done % 50 == 0) {
                        val elapsed = (System.currentTimeMillis() - t0) / 1000.0
                        val eta = (elapsed / done * (total - done)).toInt()
                        message = "Гравировка $progress% — осталось ~${eta}с"; emit()
                    }
                }
                if (segI < segments.size - 1) {
                    if (stopFlag.get()) break
                    doRecalPause(ser, segI, recalCount, t0)
                }
            }

            status = "done"; progress = 100; message = "Готово!"
            originSet = false; needsHoming = false; closeConn(); emit()
        } catch (e: Exception) {
            status = "error"; message = "Ошибка: ${e.message} — переместите лазер в 0,0"
            needsHoming = true; originSet = false; closeConn(); emit()
        }
    }

    private fun doRecalPause(ser: GrblConnection, segI: Int, recalCount: Int, t0: Long) {
        ser.writeLine("M5"); sleep(100)
        ser.writeLine("G0 X0 Y0"); ser.readOk({ stopFlag.get() }, 60_000)

        status = "recalibrating"; recalIdx = segI + 1; recalTotal = recalCount
        message = "Пауза юстировки ${segI + 1}/$recalCount — выставьте 0,0 и нажмите «Продолжить»/«Переюстировать»"
        emit()

        synchronized(recalLock) {
            recalAction = null
            while (recalAction == null && !stopFlag.get()) {
                try { recalLock.wait(200) } catch (_: InterruptedException) {}
            }
        }
        val action = recalAction ?: "continue"
        if (action == "recalibrate") {
            ser.writeLine("G92 X0 Y0"); sleep(300); ser.flushInput()
            originSet = true
        }
        status = "engraving"; emit()
    }

    fun resumeRecal(action: String): Pair<Boolean, String> {
        if (status != "recalibrating") return false to "Нет активной паузы"
        synchronized(recalLock) { recalAction = action; recalLock.notifyAll() }
        return true to "OK"
    }

    // ── Разметка прямоугольника ────────────────────────────────
    private val cornerNames = arrayOf("верхний-левый", "нижний-правый")

    fun markBegin(spacing: Double, cross: Double, power: Int, speed: Int, dwell: Double): Pair<Boolean, String> {
        if (engraveThread?.isAlive == true) return false to "Идёт гравировка, подождите"
        if (markThread?.isAlive == true) return false to "Разметка уже идёт"
        if (openConnection == null) return false to "Нет USB-подключения"

        markAbort.set(false); markStop.set(false)
        markCorners = emptyList(); markCorner = 0; markAxis = "x"; markX = 0.0; markY = 0.0
        marking = true; status = "marking"; message = "Разметка: угол 1 (верхний-левый), ось X"; emit()

        markThread = thread(isDaemon = true) { markWorker(spacing, cross, power, speed, dwell) }
        return true to "Запущено"
    }

    fun markStopAxis(): Pair<Boolean, String> {
        if (!marking) return false to "Разметка не активна"
        markStop.set(true); return true to "OK"
    }

    fun markAbortNow(): Pair<Boolean, String> {
        markAbort.set(true); markStop.set(true); marking = false; return true to "OK"
    }

    private fun markGoto(ser: GrblConnection, x: Double, y: Double) {
        ser.writeLine(fmt("G0 X%.3f Y%.3f", x, y))
        ser.readOk({ markAbort.get() }, 30_000)
    }

    private fun markCross(ser: GrblConnection, x: Double, y: Double, cross: Double, power: Int, speed: Int) {
        val hh = cross / 2.0
        val x0 = max(0.0, x - hh); val x1 = minOf(workW, x + hh)
        val y0 = max(0.0, y - hh); val y1 = minOf(workH, y + hh)
        ser.writeLine(fmt("G0 X%.3f Y%.3f", x0, y)); ser.readOk({ markAbort.get() })
        ser.writeLine("M3 S$power"); ser.readOk({ markAbort.get() })
        ser.writeLine(fmt("G1 F%d X%.3f", speed, x1)); ser.readOk({ markAbort.get() })
        ser.writeLine("M5"); ser.readOk({ markAbort.get() })
        ser.writeLine(fmt("G0 X%.3f Y%.3f", x, y0)); ser.readOk({ markAbort.get() })
        ser.writeLine("M3 S$power"); ser.readOk({ markAbort.get() })
        ser.writeLine(fmt("G1 F%d Y%.3f", speed, y1)); ser.readOk({ markAbort.get() })
        ser.writeLine("M5"); ser.readOk({ markAbort.get() })
    }

    private fun sweepAxis(
        ser: GrblConnection, axis: String, fixedX: Double,
        spacing: Double, cross: Double, power: Int, speed: Int, dwell: Double, cornerI: Int
    ): Double {
        val limit = if (axis == "x") workW else workH
        markAxis = axis; markStop.set(false)
        var pos = 0.0
        while (true) {
            if (markAbort.get()) throw MarkAbortException()
            val x = if (axis == "x") pos else fixedX
            val y = if (axis == "x") 0.0 else pos
            message = "Угол ${cornerI + 1} (${cornerNames[cornerI]}): ось ${axis.uppercase()} = ${pos.toInt()} мм — СТОП чтобы зафиксировать"
            emit()
            markGoto(ser, x, y)
            markCross(ser, x, y, cross, power, speed)
            markX = x; markY = y; emit()

            val end = System.currentTimeMillis() + (dwell * 1000).toLong()
            while (System.currentTimeMillis() < end) {
                if (markStop.get() || markAbort.get()) break
                sleep(20)
            }
            if (markAbort.get()) throw MarkAbortException()
            if (markStop.get()) { markStop.set(false); return pos }

            pos += spacing
            if (pos > limit + 1e-6) return limit
        }
    }

    private fun markWorker(spacing: Double, cross: Double, power: Int, speed: Int, dwell: Double) {
        var ser: GrblConnection? = null
        try {
            val existing = conn
            if (originSet && existing != null && existing.isOpen) {
                ser = existing
                ser.writeLine("\$X"); sleep(300); ser.flushInput()
            } else {
                ser = openConnection!!()
                conn = ser
                ser.writeRaw(byteArrayOf(0x18)); sleep(2000); ser.flushInput()
                ser.writeLine("\$X"); sleep(500); ser.flushInput()
                ser.writeLine("G92 X0 Y0"); sleep(300); ser.flushInput()
                originSet = true; needsHoming = false
            }
            ser.writeLine("G21"); ser.readOk({ markAbort.get() })
            ser.writeLine("G90"); ser.readOk({ markAbort.get() })
            ser.writeLine("M5"); ser.readOk({ markAbort.get() })

            val corners = ArrayList<DoubleArray>()
            for (ci in 0 until 2) {
                markCorner = ci
                val cx = sweepAxis(ser, "x", 0.0, spacing, cross, power, speed, dwell, ci)
                val cy = sweepAxis(ser, "y", cx, spacing, cross, power, speed, dwell, ci)
                corners.add(doubleArrayOf(round2(cx), round2(cy)))
                markCorners = ArrayList(corners); emit()
            }

            ser.writeLine("M5"); ser.readOk({ markAbort.get() })
            ser.writeLine("G0 X0 Y0"); ser.readOk({ markAbort.get() }, 60_000)

            marking = false; status = "mark_done"
            message = "Разметка завершена: ${fmtCorner(corners[0])} → ${fmtCorner(corners[1])}"; emit()
        } catch (e: MarkAbortException) {
            try { ser?.writeLine("M5") } catch (_: Exception) {}
            marking = false; status = "mark_aborted"; message = "Разметка отменена"; emit()
        } catch (e: Exception) {
            marking = false; status = "error"; message = "Ошибка разметки: ${e.message}"; closeConn(); emit()
        }
    }

    // ── Стоп / статус ──────────────────────────────────────────
    fun stop() {
        stopFlag.set(true)
        synchronized(recalLock) { recalAction = "continue"; recalLock.notifyAll() }
    }

    fun resetHoming() { needsHoming = false }

    private class MarkAbortException : Exception()

    private fun round2(v: Double) = Math.round(v * 100.0) / 100.0
    private fun fmtCorner(c: DoubleArray) = "[${c[0]}, ${c[1]}]"
    private fun fmt(f: String, vararg a: Any): String = String.format(java.util.Locale.US, f, *a)
}

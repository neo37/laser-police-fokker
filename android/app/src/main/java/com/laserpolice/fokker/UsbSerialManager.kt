package com.laserpolice.fokker

import android.app.PendingIntent
import android.content.Context
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber

/** Поиск, права и открытие USB-serial. Говорит с GRBL через [GrblConnection]. */
class UsbSerialManager(context: Context) {

    val usbManager: UsbManager =
        context.getSystemService(Context.USB_SERVICE) as UsbManager

    fun findDriver(): UsbSerialDriver? {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        return drivers.firstOrNull()
    }

    fun hasPermission(driver: UsbSerialDriver): Boolean =
        usbManager.hasPermission(driver.device)

    fun requestPermission(driver: UsbSerialDriver, intent: PendingIntent) {
        usbManager.requestPermission(driver.device, intent)
    }

    /** Открыть соединение с GRBL. Бросает исключение, если нет прав/порт занят. */
    fun openGrbl(driver: UsbSerialDriver, baud: Int = 115200): GrblConnection {
        val connection: UsbDeviceConnection = usbManager.openDevice(driver.device)
            ?: throw RuntimeException("Не удалось открыть USB-устройство (нет прав?)")
        val port = driver.ports[0]
        port.open(connection)
        port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        try { port.dtr = true; port.rts = true } catch (_: Exception) {}
        return GrblConnection(port)
    }
}

/** Тонкая обёртка над портом: построчная запись и ожидание 'ok' от GRBL. */
class GrblConnection(private val port: UsbSerialPort) {

    val isOpen: Boolean get() = port.isOpen

    fun writeRaw(bytes: ByteArray) {
        port.write(bytes, WRITE_TIMEOUT)
    }

    fun writeLine(line: String) = writeRaw((line + "\n").toByteArray(Charsets.US_ASCII))

    /** Слить входной буфер (неблокирующе, коротко). */
    fun flushInput() {
        val buf = ByteArray(256)
        val end = System.currentTimeMillis() + 120
        while (System.currentTimeMillis() < end) {
            val n = try { port.read(buf, 30) } catch (_: Exception) { 0 }
            if (n <= 0) break
        }
    }

    /**
     * Читать строки, пока не встретим 'ok' (→true) или 'error' (→false),
     * либо до таймаута (→true, не блокируем поток навечно).
     * stop() прерывает ожидание (→false).
     */
    fun readOk(stop: () -> Boolean, timeoutMs: Long = 30_000): Boolean {
        val start = System.currentTimeMillis()
        val buf = ByteArray(256)
        val sb = StringBuilder()
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (stop()) return false
            val n = try { port.read(buf, 50) } catch (_: Exception) { -1 }
            if (n > 0) {
                for (i in 0 until n) {
                    val ch = buf[i].toInt().toChar()
                    if (ch == '\n') {
                        val line = sb.toString().trim().lowercase()
                        sb.setLength(0)
                        if (line.contains("ok")) return true
                        if (line.contains("error")) return false
                    } else if (ch != '\r') {
                        sb.append(ch)
                    }
                }
            }
        }
        return true
    }

    fun close() {
        try { port.close() } catch (_: Exception) {}
    }

    companion object { const val WRITE_TIMEOUT = 2000 }
}

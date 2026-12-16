package id.bram.bigkeyboard

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Catatan kejadian keyboard (untuk melacak kenapa keyboard kadang tidak muncul).
 * Ditulis ke file di penyimpanan aplikasi, di thread terpisah supaya tidak memperlambat keyboard.
 * Ukuran dibatasi: kalau lewat ~300 KB, yang lama dibuang.
 */
object KeyLog {
    private const val FILE = "keyboard_log.txt"
    private const val MAX_BYTES = 300_000L
    private const val KEEP_BYTES = 150_000

    private val writer = Executors.newSingleThreadExecutor()
    private val fmt = SimpleDateFormat("dd/MM HH:mm:ss.SSS", Locale.US)
    @Volatile private var file: File? = null

    fun init(ctx: Context) {
        if (file == null) file = File(ctx.applicationContext.filesDir, FILE)
    }

    fun d(msg: String) {
        val f = file ?: return
        val line = fmt.format(Date()) + "  " + msg + "\n"
        writer.execute {
            try {
                f.appendText(line)
                if (f.length() > MAX_BYTES) {
                    val t = f.readText()
                    val cut = t.indexOf('\n', t.length - KEEP_BYTES).coerceAtLeast(0)
                    f.writeText("… (log lama dipotong)\n" + t.substring(cut + 1))
                }
            } catch (_: Throwable) { }
        }
    }

    fun read(ctx: Context): String {
        init(ctx)
        return try { file?.takeIf { it.exists() }?.readText() ?: "" } catch (e: Throwable) { "Gagal membaca log: $e" }
    }

    fun clear(ctx: Context) {
        init(ctx)
        val f = file ?: return
        writer.execute { try { f.writeText("") } catch (_: Throwable) { } }
    }

    /** Catat error yang membuat keyboard crash, sebelum Android menutupnya. */
    fun pasangPenangkapCrash() {
        val lama = Thread.getDefaultUncaughtExceptionHandler()
        if (lama is CrashHandler) return
        Thread.setDefaultUncaughtExceptionHandler(CrashHandler(lama))
    }

    private class CrashHandler(val lama: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            try {
                val f = file
                if (f != null) {
                    // Tulis langsung (bukan lewat antrean) karena proses akan segera ditutup.
                    f.appendText(fmt.format(Date()) + "  !!! CRASH di thread ${t.name}: " +
                        e.stackTraceToString().take(4000) + "\n")
                }
            } catch (_: Throwable) { }
            lama?.uncaughtException(t, e)
        }
    }

    // --- Pengawas: catat kalau tampilan keyboard "macet" lebih dari 0,5 detik ---
    private val main = Handler(Looper.getMainLooper())
    private var watchThread: Thread? = null
    @Volatile private var lastPong = 0L

    fun mulaiPengawas() {
        if (watchThread?.isAlive == true) return
        val th = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            var macetSejak = 0L
            while (!Thread.currentThread().isInterrupted) {
                val kirim = SystemClock.uptimeMillis()
                main.post { lastPong = SystemClock.uptimeMillis() }
                try { Thread.sleep(500) } catch (_: InterruptedException) { break }
                if (lastPong < kirim) {
                    if (macetSejak == 0L) macetSejak = kirim
                } else if (macetSejak != 0L) {
                    d("⚠ tampilan keyboard macet ±${lastPong - macetSejak} ms")
                    macetSejak = 0L
                }
            }
        }
        th.name = "KeyLog-pengawas"
        th.isDaemon = true
        watchThread = th
        th.start()
    }

    fun hentikanPengawas() {
        watchThread?.interrupt()
        watchThread = null
    }
}

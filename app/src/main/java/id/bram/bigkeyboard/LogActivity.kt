package id.bram.bigkeyboard

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/** Halaman untuk melihat, menandai, membagikan, dan menghapus log keyboard. */
class LogActivity : Activity() {

    private lateinit var isi: TextView
    private lateinit var scroll: ScrollView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KeyLog.init(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF121212.toInt())
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        root.addView(TextView(this).apply {
            text = "🧾 Log Keyboard"
            textSize = 22f
            setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = "Begitu keyboard tidak muncul, buka halaman ini dan tekan \"Tandai\". " +
                "Lalu tekan \"Bagikan\" dan kirim ke Claude."
            textSize = 14f
            setTextColor(0xFFBBBBBB.toInt())
            setPadding(0, dp(4), 0, dp(10))
        })

        fun tombol(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            textSize = 14f
            setOnClickListener { onClick() }
        }
        val baris1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        baris1.addView(tombol("⚑ Tandai: barusan gagal") {
            KeyLog.d("⚑⚑⚑ DITANDAI OM BRAM: keyboard barusan tidak muncul / telat ⚑⚑⚑")
            Toast.makeText(this, "Sudah ditandai", Toast.LENGTH_SHORT).show()
            isi.postDelayed({ muat() }, 300)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        baris1.addView(tombol("📤 Bagikan") { bagikan() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(baris1)

        val baris2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        baris2.addView(tombol("Salin") {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Log keyboard", KeyLog.read(this).takeLast(60_000)))
            Toast.makeText(this, "Log disalin", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        baris2.addView(tombol("↻ Muat ulang") { muat() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        baris2.addView(tombol("Hapus") {
            KeyLog.clear(this)
            isi.postDelayed({ muat() }, 300)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(baris2)

        isi = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(0xFFDDDDDD.toInt())
            setTextIsSelectable(true)
            setPadding(0, dp(10), dp(10), dp(10))
        }
        val hscroll = HorizontalScrollView(this).apply { addView(isi) }
        scroll = ScrollView(this).apply { addView(hscroll) }
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        muat()
    }

    private fun muat() {
        val t = KeyLog.read(this)
        isi.text = if (t.isBlank()) "(log masih kosong — pakai keyboard dulu)" else t.takeLast(60_000)
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun bagikan() {
        val dir = File(cacheDir, "share").apply { mkdirs() }
        val f = File(dir, "log-bram-keyboard-v3.txt")
        f.writeText(KeyLog.read(this))
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Log Bram Keyboard V3")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(i, "Bagikan log"))
    }
}

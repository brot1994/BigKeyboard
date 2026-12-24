package id.bram.bigkeyboard

import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.inputmethodservice.Keyboard
import android.inputmethodservice.KeyboardView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

class BigKeyboardIME : InputMethodService(), KeyboardView.OnKeyboardActionListener {

    private lateinit var keyboardView: KeyboardView
    private lateinit var lettersKeyboard: Keyboard
    private lateinit var symbolsKeyboard: Keyboard
    private lateinit var altKeyboard: Keyboard

    // --- Shift / caps-lock state ---
    private var isShifted = false          // one-shot shift (kembali normal setelah 1 huruf)
    private var isCapsLocked = false       // caps-lock permanen sampai shift ditekan lagi
    private var lastShiftTapTime = 0L

    // --- Auto-capitalize state ---
    private var autoCapNext = true         // huruf pertama di awal ketik / setelah titik

    private enum class PageMode { LETTERS, SYMBOLS, ALT }
    private var currentPage = PageMode.LETTERS

    // --- Long-press DEL state ---
    private val handler = Handler(Looper.getMainLooper())
    private var isDeleteLongPress = false
    private val clearAllRunnable = Runnable {
        clearAllText()
        isDeleteLongPress = true
    }

    // --- Voice typing (mic) state ---
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false

    companion object {
        private const val KEYCODE_TO_SYMBOLS = -6   // "?123" / "123"
        private const val KEYCODE_TO_LETTERS = -7   // "ABC"
        private const val KEYCODE_TO_ALT = -10      // "ALT"
        private const val KEYCODE_SWITCH_IME = -2
        private const val KEYCODE_MIC = -20
        private const val DOUBLE_TAP_MS = 350L
        private const val LONG_PRESS_DELETE_MS = 1500L
        private const val START_DELAY_MS = 250L   // tunggu keyboard tampil dulu
        private const val TYPE_DELAY_MS = 80L     // gabungkan ketikan beruntun
        private const val BEFORE_LEN = 120
        private const val AFTER_LEN = 30
        private const val MIC_LABEL_IDLE = "🎤"      // 🎤
        private const val MIC_LABEL_LISTENING = "⏹"        // ⏹
    }

    // --- Teks Keren (bar saran) ---
    private var suggestionRow: LinearLayout? = null
    private var suggestionScroll: HorizontalScrollView? = null
    private var teksKeren: List<TeksKeren> = emptyList()
    private var lastSuggestKey = "\u0000"
    // Penggantian terakhir, supaya bisa dibatalkan: (teks yang disisipkan, kata asli)
    private var lastReplacement: Pair<String, String>? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // --- Susunan tombol (5 kolom / 6 kolom / QWERTY) & ciutkan ---
    private var susunan = Susunan.LIMA
    private val keyboardCache = HashMap<Int, Keyboard>()
    private var layoutChip: TextView? = null
    private var collapseChip: TextView? = null
    private var isCollapsed = false

    private fun keyboardUntuk(s: Susunan): Keyboard =
        s.xmlUntuk(resources.configuration).let { x -> keyboardCache.getOrPut(x) { Keyboard(this, x) } }

    /** Pasang susunan huruf sesuai pilihan untuk layar saat ini. */
    private fun terapkanSusunan(s: Susunan) {
        susunan = s
        lettersKeyboard = keyboardUntuk(s)
        if (::keyboardView.isInitialized && currentPage == PageMode.LETTERS) {
            keyboardView.keyboard = lettersKeyboard
            updateShiftVisual()
        }
        if (::keyboardView.isInitialized) {
            setMicKeyLabel(if (isListening) MIC_LABEL_LISTENING else MIC_LABEL_IDLE)
        }
        layoutChip?.text = s.chip
    }

    private fun gantiSusunan() {
        val baru = susunan.berikutnya()
        LayoutPilihan.ingat(this, resources.configuration, baru)
        currentPage = PageMode.LETTERS
        terapkanSusunan(baru)
        Toast.makeText(this, "Layout: " + baru.label, Toast.LENGTH_SHORT).show()
    }

    private fun setCollapsed(c: Boolean) {
        isCollapsed = c
        if (::keyboardView.isInitialized) keyboardView.visibility = if (c) View.GONE else View.VISIBLE
        collapseChip?.text = if (c) "▲" else "▼"
    }

    // ================= Log kejadian =================
    private fun namaApp(info: EditorInfo?) = info?.packageName ?: "?"
    private fun ms(t0: Long) = android.os.SystemClock.uptimeMillis() - t0

    override fun onCreate() {
        super.onCreate()
        KeyLog.init(this)
        KeyLog.pasangPenangkapCrash()
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        val hemat = if (pm.isIgnoringBatteryOptimizations(packageName)) "tidak dibatasi" else "DIBATASI"
        val bucket = if (Build.VERSION.SDK_INT >= 28) {
            val um = getSystemService(USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            when (val b = um.appStandbyBucket) { 5 -> "exempted"; 10 -> "active"; 20 -> "working_set"; 30 -> "frequent"; 40 -> "rare"; 45 -> "restricted"; else -> b.toString() }
        } else "-"
        val c = resources.configuration
        KeyLog.d("=== keyboard DIHIDUPKAN (proses baru) · baterai: $hemat · standby: $bucket · layar ${c.screenWidthDp}×${c.screenHeightDp} dp · versi ${runCatching { packageManager.getPackageInfo(packageName, 0).versionCode }.getOrDefault(0)}")
    }

    override fun onBindInput() {
        super.onBindInput()
        KeyLog.d("bind: terhubung ke ${currentInputBinding?.uid ?: "?"}")
    }

    // --- Pemulih: keyboard tertutup sendiri karena fokus aplikasi "berkedip" ---
    private var waktuFokusBukanTeks = 0L     // terakhir fokus pindah ke bagian yang bukan kolom ketik
    private var waktuStartInputView = 0L     // terakhir keyboard disiapkan untuk kolom ketik
    private var waktuTombolKembali = 0L      // terakhir Om menekan tombol/gesture kembali
    private var waktuPemulihan = 0L

    private fun now() = android.os.SystemClock.uptimeMillis()
    private fun kolomKetik(info: EditorInfo?) =
        info != null && (info.inputType and android.text.InputType.TYPE_MASK_CLASS) != 0

    /**
     * Dipanggil Android saat Om mengetuk kolom ketik. Dari log WA: ketukan pertama kadang
     * hanya membuat kolom aktif tanpa "minta tampil" ke keyboard. Kalau begitu, munculkan sendiri.
     */
    @Deprecated("masih dipanggil sebagian aplikasi")
    override fun onViewClicked(focusChanged: Boolean) {
        @Suppress("DEPRECATION")
        super.onViewClicked(focusChanged)
        val tampil = isInputViewShown
        KeyLog.d("Om mengetuk kolom ketik" + (if (focusChanged) " (baru aktif)" else "") +
            if (tampil) " · keyboard sudah tampil" else " · keyboard belum tampil")
        if (!tampil && kolomKetik(currentInputEditorInfo) && Build.VERSION.SDK_INT >= 28) {
            handler.postDelayed({
                if (!isInputViewShown && kolomKetik(currentInputEditorInfo)) {
                    KeyLog.d("↻ ketukan tidak diteruskan aplikasi → keyboard dimunculkan sendiri")
                    requestShowSelf(0)
                }
            }, 250)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && isInputViewShown) {
            waktuTombolKembali = now()
            KeyLog.d("tombol KEMBALI ditekan (keyboard ditutup oleh Om)")
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        if (!kolomKetik(attribute)) waktuFokusBukanTeks = now()
        KeyLog.d("startInput: ${namaApp(attribute)} · tipe 0x${Integer.toHexString(attribute?.inputType ?: 0)}" + if (restarting) " · restart" else "")
    }

    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean {
        val r = super.onShowInputRequested(flags, configChange)
        KeyLog.d("diminta TAMPIL oleh ${namaApp(currentInputEditorInfo)} · flags=$flags · jawab=${if (r) "ya" else "TIDAK"}")
        return r
    }

    override fun onEvaluateInputViewShown(): Boolean {
        val r = super.onEvaluateInputViewShown()
        if (!r) KeyLog.d("Android menilai keyboard TIDAK perlu tampil (mis. ada keyboard fisik)")
        return r
    }

    // --- Cek: keyboard dinyatakan tampil, tapi benar-benar terlihat atau tidak? ---
    private var rootInput: View? = null
    @Volatile private var menungguGambar = false
    private var waktuTampil = 0L
    private var sudahBuatUlang = false

    private fun infoTampilan(): Pair<Boolean, String> {
        val v = rootInput ?: return false to "tampilan belum ada"
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val r = android.graphics.Rect()
        val terlihat = v.getGlobalVisibleRect(r)
        val decor = window?.window?.decorView
        val dm = resources.displayMetrics
        val ok = v.isAttachedToWindow && v.isShown && terlihat && v.height > 0 &&
            loc[1] < dm.heightPixels && (decor?.alpha ?: 1f) > 0.05f
        val teks = "menempel=${v.isAttachedToWindow} shown=${v.isShown} ukuran=${v.width}×${v.height}px " +
            "posisi=${loc[0]},${loc[1]} area-terlihat=${if (terlihat) r.toShortString() else "TIDAK ADA"} " +
            "jendela=${decor?.width}×${decor?.height} alpha=${decor?.alpha} " +
            "layar#${v.display?.displayId ?: "?"} ${dm.widthPixels}×${dm.heightPixels}px (${resources.configuration.screenWidthDp}×${resources.configuration.screenHeightDp} dp)"
        return ok to teks
    }

    private val cekTerlihat = Runnable {
        if (!isInputViewShown) return@Runnable
        val (ok, teks) = infoTampilan()
        if (ok) {
            KeyLog.d("👁 keyboard terlihat · $teks")
        } else {
            KeyLog.d("⚠ keyboard DINYATAKAN tampil tapi TIDAK TERLIHAT · $teks")
            if (!sudahBuatUlang) {
                sudahBuatUlang = true
                KeyLog.d("↻ membuat ulang tampilan keyboard…")
                try {
                    setInputView(onCreateInputView())
                    mulaiTampil(currentInputEditorInfo)
                    handler.postDelayed(cekTerlihatUlang, 400)
                } catch (e: Throwable) {
                    KeyLog.d("!!! gagal membuat ulang: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
    }

    private val cekTerlihatUlang = Runnable {
        if (!isInputViewShown) return@Runnable
        val (ok, teks) = infoTampilan()
        KeyLog.d((if (ok) "👁 setelah dibuat ulang: terlihat · " else "⚠ setelah dibuat ulang: MASIH tidak terlihat · ") + teks)
    }

    override fun onWindowShown() {
        super.onWindowShown()
        waktuTampil = now()
        menungguGambar = true
        sudahBuatUlang = false
        rootInput?.invalidate()
        KeyLog.d("✔ keyboard TAMPIL di layar (menurut Android)")
        KeyLog.mulaiPengawas()
        handler.removeCallbacks(cekTerlihat)
        handler.postDelayed(cekTerlihat, 350)
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        KeyLog.d("keyboard disembunyikan")
        KeyLog.hentikanPengawas()
        handler.removeCallbacks(cekTerlihat)
        handler.removeCallbacks(cekTerlihatUlang)
        if (menungguGambar) {
            menungguGambar = false
            KeyLog.d("⚠ keyboard disembunyikan SEBELUM sempat digambar (${now() - waktuTampil} ms)")
        }
        // Pola dari log WA: fokus pindah sekejap ke bagian lain lalu balik ke kolom ketik,
        // dan Android menutup keyboard padahal kolom ketik sedang aktif. Munculkan lagi.
        val t = now()
        val info = currentInputEditorInfo
        if (kolomKetik(info) &&
            t - waktuStartInputView < 400 &&
            t - waktuFokusBukanTeks < 800 &&
            t - waktuTombolKembali > 1500 &&
            t - waktuPemulihan > 2000 &&
            Build.VERSION.SDK_INT >= 28
        ) {
            waktuPemulihan = t
            handler.postDelayed({
                if (!isInputViewShown && kolomKetik(currentInputEditorInfo)) {
                    KeyLog.d("↻ keyboard dimunculkan lagi otomatis (tertutup karena fokus ${namaApp(info)} berkedip)")
                    requestShowSelf(0)
                }
            }, 60)
        }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        KeyLog.d("finishInput")
    }

    override fun onUnbindInput() {
        super.onUnbindInput()
        KeyLog.d("unbind")
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        KeyLog.d("layar berubah → ${newConfig.screenWidthDp}×${newConfig.screenHeightDp} dp")
        super.onConfigurationChanged(newConfig)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= 40) KeyLog.d("HP minta hemat memori (level $level) — keyboard bisa ditutup sistem")
    }

    override fun onCreateInputView(): View {
        val t0 = android.os.SystemClock.uptimeMillis()
        KeyLog.d("membuat tampilan keyboard…")
        return try {
            keyboardView = layoutInflater.inflate(R.layout.keyboard_view, null) as KeyboardView
            // Ukuran layar bisa berubah (Fold dilipat/dibuka) -> buat ulang susunan.
            keyboardCache.clear()
            susunan = LayoutPilihan.aktif(this, resources.configuration)
            lettersKeyboard = keyboardUntuk(susunan)
            symbolsKeyboard = Keyboard(this, R.xml.keyboard_symbols)
            altKeyboard = Keyboard(this, R.xml.keyboard_alt)
            keyboardView.keyboard = lettersKeyboard
            keyboardView.setOnKeyboardActionListener(this)

            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xFF0d0d0d.toInt())
                addView(buildSuggestionBar())
                addView(keyboardView)
            }.also { root ->
                rootInput = root
                // Catat kapan tampilan benar-benar digambar ke layar.
                root.viewTreeObserver.addOnDrawListener {
                    if (menungguGambar) {
                        menungguGambar = false
                        val d = now() - waktuTampil
                        handler.post { KeyLog.d("🖌 keyboard digambar ${d} ms setelah tampil") }
                    }
                }
                KeyLog.d("tampilan keyboard dibuat (${ms(t0)} ms, layout ${susunan.label})")
            }
        } catch (e: Throwable) {
            KeyLog.d("!!! GAGAL membuat tampilan: ${e.javaClass.simpleName}: ${e.message}")
            // Kalau ada error, tampilkan pesannya di layar (bukan diam/blank)
            // supaya gampang di-screenshot dan dilacak penyebabnya.
            Log.e("BigKeyboardIME", "Gagal membuat input view", e)
            TextView(this).apply {
                text = "Big Keyboard error:\n${e.javaClass.simpleName}: ${e.message}"
                setPadding(24, 24, 24, 24)
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundColor(0xFF0d0d0d.toInt())
            }
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        val t0 = android.os.SystemClock.uptimeMillis()
        super.onStartInputView(info, restarting)
        try {
            mulaiTampil(info)
        } catch (e: Throwable) {
            KeyLog.d("!!! ERROR saat membuka keyboard: ${e.javaClass.simpleName}: ${e.message}\n" +
                e.stackTraceToString().take(1500))
        }
        if (kolomKetik(info)) waktuStartInputView = now()
        KeyLog.d("startInputView: ${namaApp(info)} siap (${ms(t0)} ms)" + if (restarting) " · restart" else "")
    }

    private fun mulaiTampil(info: EditorInfo?) {
        currentPage = PageMode.LETTERS
        isShifted = false
        isCapsLocked = false
        autoCapNext = true // huruf pertama saat mulai ketik = kapital
        terapkanSusunan(LayoutPilihan.aktif(this, resources.configuration))
        setCollapsed(false)
        keyboardView.keyboard = lettersKeyboard
        updateShiftVisual()
        // Muat ulang kamus hanya kalau memang diubah di halaman pengaturan.
        val rev = TextKerenStore.rev(this)
        if (rev != teksKerenRev) {
            teksKeren = TextKerenStore.load(this)
            teksKerenRev = rev
        }
        lastReplacement = null
        lastSuggestKey = "\u0000"
        textBefore = ""
        textAfter = ""
        // Baca teks dari aplikasi SETELAH keyboard tampil, bukan saat sedang dibuka.
        // Membaca saat dibuka bisa menunggu aplikasi yang sedang sibuk -> keyboard telat/tidak muncul.
        jadwalkanSaran(START_DELAY_MS)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        KeyLog.d("finishInputView" + if (finishingInput) " · kolom selesai" else "")
        handler.removeCallbacks(saranRunnable)
        // Keyboard ditutup / pindah field -> hentikan sesi dengar kalau masih aktif.
        stopListeningAndReset()
    }

    override fun onDestroy() {
        KeyLog.d("=== keyboard DIMATIKAN (onDestroy)")
        KeyLog.hentikanPengawas()
        super.onDestroy()
        speechRecognizer?.destroy()
        speechRecognizer = null
    }

    // Tampilan tombol shift mengikuti kondisi gabungan: shift sekali, caps-lock, atau auto-cap.
    private fun updateShiftVisual() {
        keyboardView.isShifted = isShifted || isCapsLocked || autoCapNext
        keyboardView.invalidateAllKeys()
    }

    private fun clearAllText() {
        val ic = currentInputConnection ?: return
        ic.beginBatchEdit()
        // Trik aman untuk hapus semua isi field: minta hapus jauh lebih banyak
        // dari kemungkinan panjang teks; InputConnection akan berhenti di batas teks yang ada.
        ic.deleteSurroundingText(9999, 9999)
        ic.endBatchEdit()
    }

    // --- Teks Keren: bar saran di atas keyboard ---

    private fun buildSuggestionBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF161616.toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
            )
        }
        // Tombol ✨ di kiri: buka halaman pengaturan Teks Keren.
        val settings = TextView(this).apply {
            text = "✨"
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener {
                startActivity(Intent(this@BigKeyboardIME, TextKerenActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        bar.addView(settings, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        suggestionRow = row
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        suggestionScroll = scroll
        bar.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        // Tombol ganti susunan: 5▦ -> 6▦ -> QW -> 5▦
        val chip = TextView(this).apply {
            text = susunan.chip
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFC94D.toInt())
            setPadding(dp(10), 0, dp(10), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), 0xFF555555.toInt())
            }
            setOnClickListener { gantiSusunan() }
        }
        layoutChip = chip
        bar.addView(chip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginStart = dp(6) })

        // Tombol ciutkan / munculkan keyboard
        val collapse = TextView(this).apply {
            text = "▼"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFC94D.toInt())
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { setCollapsed(!isCollapsed) }
        }
        collapseChip = collapse
        bar.addView(collapse, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return bar
    }

    private fun makeChip(label: String, highlight: Boolean, onTap: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 16f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(260)
            setTextColor(if (highlight) 0xFF111111.toInt() else 0xFFFFFFFF.toInt())
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(if (highlight) 0xFFFFC94D.toInt() else 0xFF333333.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { onTap() }
        }

    // Teks di sekitar kursor, dibaca sekali per pembaruan bar.
    private var textBefore = ""
    private var textAfter = ""
    private var teksKerenRev = -1
    private val saranRunnable = Runnable { updateSuggestions() }

    /** Tunda pembaruan bar; ketikan beruntun cukup dibaca sekali. */
    private fun jadwalkanSaran(delayMs: Long = TYPE_DELAY_MS) {
        handler.removeCallbacks(saranRunnable)
        handler.postDelayed(saranRunnable, delayMs)
    }

    /** Ambil teks sebelum & sesudah kursor dengan sesedikit mungkin panggilan ke aplikasi. */
    private fun bacaSekitarKursor() {
        val t0 = android.os.SystemClock.uptimeMillis()
        try { bacaSekitarKursorInti() } finally {
            val d = ms(t0)
            if (d > 150) KeyLog.d("⚠ membaca teks dari ${namaApp(currentInputEditorInfo)} lambat: $d ms")
        }
    }

    private fun bacaSekitarKursorInti() {
        val ic = currentInputConnection
        if (ic == null) { textBefore = ""; textAfter = ""; return }
        if (Build.VERSION.SDK_INT >= 31) {
            val st = ic.getSurroundingText(BEFORE_LEN, AFTER_LEN, 0)
            if (st != null && st.selectionStart >= 0 && st.selectionEnd >= st.selectionStart) {
                val t = st.text
                textBefore = t.subSequence(0, st.selectionStart.coerceAtMost(t.length)).toString()
                textAfter = t.subSequence(st.selectionEnd.coerceAtMost(t.length), t.length).toString()
                return
            }
        }
        textBefore = ic.getTextBeforeCursor(BEFORE_LEN, 0)?.toString().orEmpty()
        textAfter = ic.getTextAfterCursor(AFTER_LEN, 0)?.toString().orEmpty()
    }

    private fun kataDari(before: String): String {
        var i = before.length
        while (i > 0 && before[i - 1].isLetterOrDigit()) i--
        return before.substring(i)
    }

    /** Kata yang sedang diketik, dibaca langsung (dipakai saat tombol saran diketuk). */
    private fun currentWord(): String =
        kataDari(currentInputConnection?.getTextBeforeCursor(40, 0)?.toString() ?: "")

    private fun updateSuggestions() {
        try {
            updateSuggestionsInti()
        } catch (e: Throwable) {
            KeyLog.d("!!! error di bar ✨ (keyboard tetap jalan): ${e.javaClass.simpleName}: ${e.message}")
            lastSuggestKey = "\u0000"
            try { suggestionRow?.removeAllViews() } catch (_: Throwable) { }
        }
    }

    private fun updateSuggestionsInti() {
        handler.removeCallbacks(saranRunnable)
        val row = suggestionRow ?: return
        bacaSekitarKursor()
        val word = kataDari(textBefore)
        val key = word.lowercase()

        // Tombol batal: tampil selama teks keren yang baru disisipkan masih tepat sebelum kursor.
        val undo = lastReplacement?.takeIf { (inserted, _) -> textBefore.endsWith(inserted) }
        if (undo == null) lastReplacement = null

        if (undo != null) {
            val stateKey = "undo|" + undo.first
            if (stateKey != lastSuggestKey) {
                lastSuggestKey = stateKey
                row.removeAllViews()
                row.addView(makeChip("↩ batal (${undo.second})", false) { undoReplacement() })
            }
            return
        }

        val matches = if (key.length < 2) emptyList() else teksKeren
            .filter { it.singkatan.isNotEmpty() && it.singkatan.startsWith(key) }
            .sortedWith(compareBy({ it.singkatan != key }, { it.singkatan.length }))
            .take(8)

        if (matches.isNotEmpty()) {
            suggestionScroll?.scrollTo(0, 0)
            val stateKey = "match|$key"
            if (stateKey == lastSuggestKey) return
            lastSuggestKey = stateKey
            row.removeAllViews()
            matches.forEach { item ->
                row.addView(makeChip(item.teks, item.singkatan == key) { applyTeksKeren(word, item.teks) })
            }
            return
        }

        // Tidak ada saran -> tampilkan teks yang sedang diketik, supaya tetap terlihat
        // walaupun kolom isian di aplikasi tertutup keyboard (mis. Tokopedia).
        if (lastSuggestKey != "preview") {
            lastSuggestKey = "preview"
            row.removeAllViews()
            // Setelah layar diputar/Fold dibuka, tampilan keyboard dibuat ulang dan bar-nya baru,
            // tapi teks pratinjau masih menempel di bar lama -> lepas dulu (penyebab crash 17/12).
            (previewView.parent as? ViewGroup)?.removeView(previewView)
            row.addView(previewView)
        }
        previewView.text = previewText()
        // Kursor biasanya di akhir -> geser bar ke kanan supaya ketikan terbaru terlihat.
        suggestionScroll?.post { suggestionScroll?.fullScroll(View.FOCUS_RIGHT) }
    }

    private val previewView: TextView by lazy {
        TextView(this).apply {
            textSize = 17f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setTextColor(0xFFDDDDDD.toInt())
            setPadding(dp(4), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun isPasswordField(): Boolean {
        val t = currentInputEditorInfo?.inputType ?: return false
        val v = t and android.text.InputType.TYPE_MASK_VARIATION
        val c = t and android.text.InputType.TYPE_MASK_CLASS
        return (c == android.text.InputType.TYPE_CLASS_TEXT &&
            (v == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
             v == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
             v == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) ||
            (c == android.text.InputType.TYPE_CLASS_NUMBER &&
             v == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    /** Potongan teks di sekitar kursor, ditampilkan di bar atas keyboard. */
    private fun previewText(): CharSequence {
        if (isPasswordField()) return "•••••"
        val before = textBefore.takeLast(80).replace('\n', ' ')
        val after = textAfter.replace('\n', ' ')
        if (before.isEmpty() && after.isEmpty()) return ""
        return android.text.SpannableStringBuilder().apply {
            append(before)
            val c = length
            append("|")
            setSpan(android.text.style.ForegroundColorSpan(0xFFFFC94D.toInt()),
                c, c + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append(after)
        }
    }

    private fun applyTeksKeren(word: String, teks: String) {
        val ic = currentInputConnection ?: return
        // Pastikan kata yang diketik masih ada tepat sebelum kursor.
        if (currentWord() != word) { updateSuggestions(); return }
        val inserted = "$teks "
        ic.beginBatchEdit()
        ic.deleteSurroundingText(word.length, 0)
        ic.commitText(inserted, 1)
        ic.endBatchEdit()
        lastReplacement = inserted to word
        autoCapNext = false
        updateShiftVisual()
        lastSuggestKey = "\u0000"
        updateSuggestions()
    }

    /** Kembalikan teks keren terakhir ke kata aslinya. Return true kalau berhasil. */
    private fun undoReplacement(): Boolean {
        val (inserted, original) = lastReplacement ?: return false
        val ic = currentInputConnection ?: return false
        if (ic.getTextBeforeCursor(inserted.length, 0)?.toString() != inserted) {
            lastReplacement = null
            return false
        }
        ic.beginBatchEdit()
        ic.deleteSurroundingText(inserted.length, 0)
        ic.commitText(original, 1)
        ic.endBatchEdit()
        lastReplacement = null
        lastSuggestKey = "\u0000"
        updateSuggestions()
        return true
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        jadwalkanSaran()
    }

    // --- Voice typing (mic) ---

    private fun setMicKeyLabel(label: String) {
        val key = lettersKeyboard.keys.firstOrNull { it.codes.isNotEmpty() && it.codes[0] == KEYCODE_MIC }
        key?.label = label
        keyboardView.invalidateAllKeys()
    }

    private fun toggleMic() {
        if (isListening) {
            // Tap kedua: berhenti dengar, proses jadi teks.
            speechRecognizer?.stopListening()
            return
        }

        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(
                this,
                "Izinkan akses mikrofon dulu di app Big Keyboard",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(this, SetupActivity::class.java).apply {
                putExtra(SetupActivity.EXTRA_REQUEST_MIC, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition tidak tersedia di HP ini", Toast.LENGTH_LONG).show()
            return
        }

        try {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = recognizer
            recognizer.setRecognitionListener(createRecognitionListener())

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            }
            recognizer.startListening(intent)
            isListening = true
            setMicKeyLabel(MIC_LABEL_LISTENING)
        } catch (e: Exception) {
            Log.e("BigKeyboardIME", "Gagal memulai speech recognizer", e)
            Toast.makeText(this, "Gagal memulai mikrofon", Toast.LENGTH_SHORT).show()
            stopListeningAndReset()
        }
    }

    private fun stopListeningAndReset() {
        isListening = false
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
            // Abaikan; recognizer mungkin sudah dalam keadaan tidak valid.
        }
        speechRecognizer = null
        if (::lettersKeyboard.isInitialized) {
            setMicKeyLabel(MIC_LABEL_IDLE)
        }
    }

    private fun createRecognitionListener(): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onError(error: Int) {
            val message = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH -> "Tidak terdengar jelas, coba lagi"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Tidak ada suara terdeteksi"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Izin mikrofon belum diberikan"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Butuh koneksi internet"
                else -> null
            }
            if (message != null) {
                Toast.makeText(this@BigKeyboardIME, message, Toast.LENGTH_SHORT).show()
            }
            stopListeningAndReset()
        }

        override fun onResults(results: Bundle?) {
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = matches?.firstOrNull()
            if (!text.isNullOrBlank()) {
                val ic = currentInputConnection
                ic?.commitText("$text ", 1)
                // Kalimat baru dari suara -> kapital lagi untuk kata selanjutnya.
                autoCapNext = false
            }
            stopListeningAndReset()
        }

        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    override fun onKey(primaryCode: Int, keyCodes: IntArray?) {
        val ic: InputConnection = currentInputConnection ?: return
        // Tombol apa pun selain DEL membatalkan kesempatan "batal" teks keren.
        if (primaryCode != Keyboard.KEYCODE_DELETE) lastReplacement = null

        when (primaryCode) {
            Keyboard.KEYCODE_DELETE -> {
                // Kalau long-press (3 detik) sudah menghapus semua teks,
                // jangan proses hapus satu-huruf lagi di sini.
                if (isDeleteLongPress) {
                    isDeleteLongPress = false
                } else if (undoReplacement()) {
                    // Backspace tepat setelah memilih teks keren -> kembali ke kata asli.
                } else {
                    val selected = ic.getSelectedText(0)
                    if (selected.isNullOrEmpty()) {
                        ic.deleteSurroundingText(1, 0)
                    } else {
                        ic.commitText("", 1)
                    }
                }
            }

            Keyboard.KEYCODE_SHIFT -> {
                val now = System.currentTimeMillis()
                when {
                    isCapsLocked -> {
                        // Sedang terkunci -> sekali pencet buang kuncian.
                        isCapsLocked = false
                        isShifted = false
                    }
                    now - lastShiftTapTime < DOUBLE_TAP_MS -> {
                        // Double-tap -> kunci huruf besar semua.
                        isCapsLocked = true
                        isShifted = false
                    }
                    else -> {
                        // Single tap -> shift sekali pakai.
                        isShifted = !isShifted
                    }
                }
                lastShiftTapTime = now
                updateShiftVisual()
            }

            Keyboard.KEYCODE_DONE -> {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                autoCapNext = true // baris baru dianggap awal kalimat baru
                updateShiftVisual()
            }

            KEYCODE_TO_SYMBOLS -> {
                currentPage = PageMode.SYMBOLS
                keyboardView.keyboard = symbolsKeyboard
            }

            KEYCODE_TO_LETTERS -> {
                currentPage = PageMode.LETTERS
                keyboardView.keyboard = lettersKeyboard
            }

            KEYCODE_TO_ALT -> {
                currentPage = PageMode.ALT
                keyboardView.keyboard = altKeyboard
            }

            KEYCODE_SWITCH_IME -> {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showInputMethodPicker()
            }

            KEYCODE_MIC -> {
                toggleMic()
            }

            else -> {
                var code = primaryCode.toChar()
                val shouldCapitalize = isCapsLocked || isShifted || autoCapNext
                if (shouldCapitalize && Character.isLetter(code)) {
                    code = Character.toUpperCase(code)
                }
                ic.commitText(code.toString(), 1)

                if (Character.isLetter(code)) {
                    // Huruf sudah dipakai -> shift sekali-pakai & auto-cap nonaktif lagi,
                    // KECUALI kalau sedang caps-lock (tetap besar terus).
                    if (!isCapsLocked) {
                        isShifted = false
                        autoCapNext = false
                    }
                }

                // Setelah tanda titik -> huruf berikutnya otomatis kapital lagi.
                if (code == '.') {
                    autoCapNext = true
                }

                updateShiftVisual()
            }
        }
    }

    override fun onPress(primaryCode: Int) {
        if (primaryCode == Keyboard.KEYCODE_DELETE) {
            isDeleteLongPress = false
            handler.postDelayed(clearAllRunnable, LONG_PRESS_DELETE_MS)
        }
    }

    override fun onRelease(primaryCode: Int) {
        if (primaryCode == Keyboard.KEYCODE_DELETE) {
            handler.removeCallbacks(clearAllRunnable)
        }
    }

    override fun onText(text: CharSequence?) {}
    override fun swipeLeft() {}
    override fun swipeRight() {}
    override fun swipeDown() {}
    override fun swipeUp() {}
}

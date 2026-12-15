package fr.maint.balluff

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.NfcV
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.*
import java.io.IOException

private const val EMPTY = '\u25A1'   // □ = octet non affichable

class MainActivity : Activity(), NfcAdapter.ReaderCallback {
    private class Seg(val start: Int, val base: ByteArray, val box: EditText)

    private var nfc: NfcAdapter? = null
    private lateinit var status: TextView
    private lateinit var idView: TextView
    private lateinit var memView: TextView
    private lateinit var segHost: LinearLayout
    private lateinit var startEt: EditText
    private lateinit var lenEt: EditText
    private var original = ByteArray(0)
    private var work = ByteArray(0)
    private var uid: ByteArray? = null
    private var blockSize = 8
    private var mode = 0                       // 0 ASCII, 1 ISO-8859-1, 2 UTF-8, 3 HEX
    private var segs = listOf<Seg>()
    private var builtStart = ""
    private var builtLen = ""
    private lateinit var readBtn: Button
    private lateinit var writeBtn: Button
    @Volatile private var action = 1           // 1 = mode lecture, 2 = mode écriture (restent actifs)
    private val modeNames = listOf("ASCII", "ISO-8859-1", "UTF-8", "HEX")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun frame(fill: Int = Color.WHITE, r: Float = 24f) = GradientDrawable().apply {
        setColor(fill); cornerRadius = r; setStroke(2, 0xFFBFC8D2.toInt())
    }

    private fun small(t: String) = TextView(this).apply { text = t; textSize = 11f; setTextColor(0xFF5F6B7A.toInt()) }

    private fun field(): TextView = TextView(this).apply {
        typeface = Typeface.MONOSPACE; textSize = 14f; setTextIsSelectable(true)
        background = frame(); setPadding(dp(10), dp(10), dp(10), dp(10)); text = "—"
    }

    private fun pill(label: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setTextColor(Color.WHITE); textSize = 16f
        background = GradientDrawable().apply { setColor(color); cornerRadius = 200f }
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(8), dp(6), dp(8), dp(6)) }
        setOnClickListener { onClick() }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        nfc = NfcAdapter.getDefaultAdapter(this)

        // Barre du haut : mode / Start / Length
        val modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, modeNames)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1.4f)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (pos != mode) { commitEdits(); mode = pos; buildSegs() }
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        fun numberField(hint: String, init: String) = EditText(this).apply {
            this.hint = hint; setText(init); inputType = InputType.TYPE_CLASS_NUMBER; gravity = Gravity.CENTER
            isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_DONE; textSize = 15f
            setOnEditorActionListener { _, _, _ -> commitEdits(); buildSegs(); false }
        }
        startEt = numberField("0", "0")
        lenEt = numberField("max", "")
        fun labeled(l: String, e: EditText) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(small(l).apply { gravity = Gravity.CENTER }); addView(e)
        }
        val topBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; background = frame(0xFFF8FAFD.toInt(), 80f)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            addView(modeSpinner); addView(labeled("Start", startEt)); addView(labeled("Length", lenEt))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(10), dp(10), dp(10), dp(4)) }
        }

        // Infos du tag
        idView = field(); memView = field()
        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(14))
            background = frame(0xFFF3F7FB.toInt())
            addView(TextView(this@MainActivity).apply { text = "ⓘ  Infos du tag"; textSize = 18f; setTextColor(Color.BLACK) })
            addView(small("Tag ID")); addView(idView)
            addView(small("Mémoire utilisateur")); addView(memView)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(10), dp(8), dp(10), dp(4)) }
        }
        segHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            addView(LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; addView(meta); addView(segHost) })
        }

        status = TextView(this).apply {
            textSize = 13f; setPadding(dp(14), dp(6), dp(14), dp(6)); maxLines = 4; setBackgroundColor(0xFFFFF8E1.toInt())
            text = if (nfc == null) "Pas de NFC sur ce téléphone." else "MODE LECTURE : approchez le tag."
        }
        val bottom = LinearLayout(this).apply {
            gravity = Gravity.CENTER; setBackgroundColor(0xFF1E6FB0.toInt()); setPadding(dp(8), dp(6), dp(8), dp(10))
            readBtn = pill("Lecture", 0xFF29A3D8.toInt()) { onReadClick() }
            writeBtn = pill("Écriture", 0xFFF28C00.toInt()) { onWriteClick() }
            addView(readBtn); addView(writeBtn)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFFE8EFF6.toInt()); fitsSystemWindows = true
            addView(topBar); addView(scroll); addView(status); addView(bottom)
        })
        setMode(1)
    }

    // ---------- Codage / décodage ----------
    private fun shown(v: Int) = when (mode) { 0 -> v in 32..126; 1 -> v in 32..126 || v >= 160; else -> v in 32..126 || v >= 128 }

    private fun utf8Text(b: ByteArray): String {
        val sb = StringBuilder(); var i = 0; val n = b.size
        while (i < n) {
            val v = b[i].toInt() and 0xFF
            if (v in 32..126) { sb.append(v.toChar()); i++; continue }
            val len = when (v) { in 0xC2..0xDF -> 2; in 0xE0..0xEF -> 3; in 0xF0..0xF4 -> 4; else -> 1 }
            if (len > 1 && i + len <= n && (1 until len).all { (b[i + it].toInt() and 0xC0) == 0x80 }) {
                val s = String(b, i, len, Charsets.UTF_8)
                if (!s.contains('\uFFFD')) { sb.append(s); i += len; continue }
            }
            sb.append(EMPTY); i++
        }
        return sb.toString()
    }

    // Découpe l'affichage en lignes fixes (purement visuel, les retours à la ligne sont ignorés à l'écriture)
    private fun wrap(s: String, n: Int): String {
        val sb = StringBuilder(); var c = 0; var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i); val k = Character.charCount(cp)
            if (c == n) { sb.append('\n'); c = 0 }
            sb.append(s, i, i + k); c++; i += k
        }
        return sb.toString()
    }

    private fun decode(b: ByteArray): String = when (mode) {
        3 -> b.toList().chunked(8).joinToString("\n") { row -> row.joinToString(" ") { "%02X".format(it) } }
        2 -> wrap(utf8Text(b), 16)
        else -> wrap(b.map { val v = it.toInt() and 0xFF; if (shown(v)) v.toChar() else EMPTY }.joinToString(""), 16)
    }

    // Texte -> octets (même longueur que le segment d'origine) ; null si hexadécimal invalide
    private fun encode(raw: String, base: ByteArray): ByteArray? {
        val text = raw.replace("\n", "").replace("\r", "")
        val n = base.size
        if (mode == 3) {
            val out = base.copyOf()
            val toks = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            for ((i, t) in toks.withIndex()) {
                if (i >= n) break
                val v = t.toIntOrNull(16) ?: return null
                if (v !in 0..255) return null
                out[i] = v.toByte()
            }
            return out
        }
        val out = ByteArray(n)
        var j = 0; var i = 0
        while (i < text.length && j < n) {
            val cp = text.codePointAt(i); i += Character.charCount(cp)
            if (cp == EMPTY.code) { out[j] = if (!shown(base[j].toInt() and 0xFF)) base[j] else 0; j++; continue }
            val bytes = if (mode == 2) String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
                else byteArrayOf(if (cp < 128 || (mode == 1 && cp < 256)) cp.toByte() else 63)
            for (x in bytes) if (j < n) out[j++] = x
        }
        return out
    }

    // ---------- Affichage par blocs de 256 octets ----------
    private fun buildSegs() {
        segHost.removeAllViews(); segs = emptyList()
        if (work.isEmpty()) return
        val total = work.size
        val s = (startEt.text.toString().toIntOrNull() ?: 0).coerceIn(0, total - 1)
        val len = lenEt.text.toString().trim().toIntOrNull() ?: (total - s)
        val e = minOf(total, s + maxOf(1, len))
        builtStart = startEt.text.toString(); builtLen = lenEt.text.toString()
        val list = ArrayList<Seg>()
        var a = s
        while (a < e) {
            val b = minOf(e, a + 256)
            val base = work.copyOfRange(a, b)
            val box = EditText(this).apply {
                typeface = Typeface.MONOSPACE; textSize = 14f; gravity = Gravity.TOP; minLines = 3
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                background = frame(); setPadding(dp(10), dp(10), dp(10), dp(10))
                setText(decode(base))
            }
            segHost.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(14)); background = frame(0xFFF3F7FB.toInt())
                addView(TextView(this@MainActivity).apply { text = "A  Données décodées (${modeNames[mode]})"; textSize = 17f; setTextColor(Color.BLACK) })
                addView(small("$a-${b - 1} Bytes")); addView(box)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(10), dp(8), dp(10), dp(4)) }
            })
            list.add(Seg(a, base, box)); a = b
        }
        segs = list
    }

    // Reconstitue tout le contenu à partir des cases modifiées
    private fun collect(): ByteArray? {
        val out = work.copyOf()
        for (sg in segs) {
            val enc = encode(sg.box.text.toString(), sg.base)
            if (enc == null) { status.text = "Hexadécimal invalide dans ${sg.start}-${sg.start + sg.base.size - 1}."; return null }
            enc.copyInto(out, sg.start)
        }
        return out
    }

    private fun commitEdits() { collect()?.let { work = it } }

    // ---------- Boutons ----------
    private fun setMode(a: Int) {
        action = a
        readBtn.alpha = if (a == 1) 1f else 0.45f
        writeBtn.alpha = if (a == 2) 1f else 0.45f
    }

    private fun onReadClick() {
        val hadEdits = collect()?.let { !it.contentEquals(original) } ?: false
        if (original.isNotEmpty()) { work = original.copyOf(); buildSegs() }
        setMode(1)
        status.text = "MODE LECTURE : approchez le tag, il est lu tout de suite (rien n'est écrit)." +
            if (hadEdits) "\nModifications non écrites annulées." else ""
    }

    private fun onWriteClick() {
        if (original.isEmpty()) { status.text = "Lisez d'abord un tag (mode Lecture)."; return }
        setMode(2)
        status.text = "MODE ÉCRITURE : modifiez le texte, puis approchez le même tag, il est écrit tout de suite."
    }

    // Appelée au moment où le tag est présenté en mode écriture
    private fun prepareWrite(): ByteArray? {
        if (builtStart != startEt.text.toString() || builtLen != lenEt.text.toString()) {
            status.text = "Validez Start / Length avec la touche OK du clavier, puis représentez le tag."; return null
        }
        val d = collect() ?: return null
        if (d.contentEquals(original)) { status.text = "Aucune modification à écrire."; return null }
        return d
    }

    private fun load(id: ByteArray, data: ByteArray, size: Int) {
        uid = id; blockSize = size; original = data; work = data.copyOf()
        idView.text = id.reversedArray().joinToString("") { "%02x".format(it) }
        memView.text = "${data.size} Byte (${data.size / size} blocs de $size)"
        status.text = "Tag lu : ${data.size} octets."
        buildSegs()
    }

    override fun onResume() {
        super.onResume()
        setMode(action)
        if (nfc?.isEnabled == false) status.text = "Activez le NFC dans les réglages."
        nfc?.enableReaderMode(this, this, NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
    }

    override fun onPause() { super.onPause(); nfc?.disableReaderMode(this); action = 1 }

    // ---------- NFC ----------
    override fun onTagDiscovered(tag: Tag) {
        val v = NfcV.get(tag) ?: return show("Tag non ISO 15693.")
        val job: ByteArray?
        if (action == 2) {
            val ft = java.util.concurrent.FutureTask<ByteArray?> { prepareWrite() }
            runOnUiThread(ft)
            job = ft.get() ?: return
        } else {
            val ft = java.util.concurrent.FutureTask<Boolean> { collect()?.let { !it.contentEquals(original) } ?: false }
            runOnUiThread(ft)
            if (ft.get()) return show("Modifications non écrites : touchez Écriture pour les écrire, ou Lecture pour les annuler.")
            job = null
        }
        val orig = original
        try {
            v.connect()
            val id = tag.id
            val info = send(v, 0x2B, id)
            val flags = info[1].toInt()
            var p = 10
            if (flags and 1 != 0) p++
            if (flags and 2 != 0) p++
            if (flags and 4 == 0) throw IOException("Le tag n'indique pas sa taille mémoire")
            val count = (info[p].toInt() and 0xFF) + 1
            val size = (info[p + 1].toInt() and 0x1F) + 1
            val total = count * size
            if (job == null) {
                val data = readRange(v, id, 0, total, size)
                runOnUiThread { load(id, data, size) }
            } else {
                val known = uid
                if (known == null || !known.contentEquals(id)) throw IOException("Ce n'est pas le tag qui a été lu.")
                if (job.size != total || orig.size != total) throw IOException("Taille mémoire différente.")
                var n = 0
                for (b in 0 until count) {
                    val from = b * size
                    val nw = job.copyOfRange(from, from + size)
                    if (!nw.contentEquals(orig.copyOfRange(from, from + size))) {
                        send(v, 0x21, id, byteArrayOf(b.toByte()) + nw); n++
                    }
                }
                val check = readRange(v, id, 0, total, size)
                if (!check.contentEquals(job)) throw IOException("La relecture ne correspond pas.")
                runOnUiThread { setMode(1); load(id, check, size); status.text = "ÉCRITURE OK : $n bloc(s) écrit(s) et vérifié(s). Retour en mode lecture." }
            }
        } catch (e: Exception) {
            show("Erreur : ${e.message}\nReposez le tag." + if (job != null) "\nL'écriture a pu être partielle : le mode écriture reste actif." else "")
        } finally {
            runCatching { v.close() }
        }
    }

    private fun send(v: NfcV, cmd: Int, uid: ByteArray, params: ByteArray = byteArrayOf()): ByteArray {
        val r = v.transceive(byteArrayOf(0x22, cmd.toByte()) + uid + params)
        if (r.isEmpty() || r[0].toInt() and 1 != 0) throw IOException("Refus du tag (commande 0x%02X)".format(cmd))
        return r
    }

    private fun readRange(v: NfcV, uid: ByteArray, start: Int, length: Int, size: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (b in start / size..(start + length - 1) / size) {
            val r = send(v, 0x20, uid, byteArrayOf(b.toByte()))
            if (r.size < size + 1) throw IOException("Bloc $b incomplet")
            out.write(r, 1, size)
        }
        val all = out.toByteArray()
        return all.copyOfRange(start % size, start % size + length)
    }

    private fun show(s: String) = runOnUiThread { status.text = s }
}

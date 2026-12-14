package fr.maint.balluff

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.NfcV
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.*
import java.io.IOException

class MainActivity : Activity(), NfcAdapter.ReaderCallback {
    private val PAGE = 128
    private var nfc: NfcAdapter? = null
    private lateinit var status: TextView
    private lateinit var grid: LinearLayout
    private lateinit var pageLabel: TextView
    private lateinit var readView: TextView
    private lateinit var bankSpinner: Spinner
    private var original = ByteArray(0)
    private var edited = ByteArray(0)
    private var uid: ByteArray? = null
    private var blockSize = 8
    private var page = 0
    private var utf8 = false
    private var syncing = false
    @Volatile private var armed: ByteArray? = null
    @Volatile private var action = 0   // 0 = rien, 1 = lecture, 2 = écriture
    private val hexCells = arrayOfNulls<EditText>(PAGE)
    private val letterCells = arrayOfNulls<EditText>(PAGE)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        nfc = NfcAdapter.getDefaultAdapter(this)
        status = TextView(this).apply { textSize = 13f; typeface = Typeface.MONOSPACE }
        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pageLabel = TextView(this).apply { gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        val prev = Button(this).apply { text = "◀"; setOnClickListener { if (page > 0) { page--; buildPage() } } }
        val next = Button(this).apply { text = "▶"; setOnClickListener { if ((page + 1) * PAGE < edited.size) { page++; buildPage() } } }
        val nav = LinearLayout(this).apply { addView(prev); addView(pageLabel); addView(next) }
        val enc = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("ISO-8859-1", "UTF-8"))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { utf8 = pos == 1; refreshPage(); updateRead() }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        val encRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply { text = "Codage des lettres : " })
            addView(enc)
        }
        readView = TextView(this).apply {
            textSize = 12f; typeface = Typeface.MONOSPACE; setTextIsSelectable(true)
            maxLines = 10; movementMethod = android.text.method.ScrollingMovementMethod()
            setPadding(12, 8, 12, 8); background = frame(false)
            setOnTouchListener { v, _ -> v.parent.requestDisallowInterceptTouchEvent(true); false }
            text = "(aucun tag lu)"
        }
        bankSpinner = Spinner(this).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        val txt = EditText(this).apply { hint = "Texte à écrire"; isSingleLine = true; layoutParams = LinearLayout.LayoutParams(0, -2, 2f) }
        val textRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; addView(bankSpinner); addView(txt) }
        val put = Button(this).apply { text = "Placer dans le tableau"; setOnClickListener { insertText(bankSpinner.selectedItemPosition, txt.text.toString()) } }
        val readTitle = TextView(this).apply { text = "Contenu du tag (texte) :" }
        val writeTitle = TextView(this).apply { text = "Écrire à partir de la bank :" }
        val readBtn = Button(this).apply {
            text = "LECTURE"; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener {
                armed = null; action = 1
                status.text = "MODE LECTURE : approchez le tag (rien ne sera écrit)." +
                    if (edited.isNotEmpty() && !edited.contentEquals(original)) "\nAttention : les modifications non écrites seront remplacées." else ""
            }
        }
        val write = Button(this).apply { text = "ÉCRITURE"; layoutParams = LinearLayout.LayoutParams(0, -2, 1f); setOnClickListener { arm() } }
        val modeRow = LinearLayout(this).apply { addView(readBtn); addView(write) }
        val cancel = Button(this).apply {
            text = "Annuler les modifications"
            setOnClickListener { armed = null; action = 0; edited = original.copyOf(); buildPage(); status.text = "Modifications annulées." }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
            listOf(status, modeRow, readTitle, readView, encRow, writeTitle, textRow, put, cancel, nav, grid).forEach { addView(it) }
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })
        status.text = if (nfc == null) "Pas de NFC sur ce téléphone." else "Approchez le tag pour le lire."
    }

    // Texte affiché pour chaque octet, selon le codage choisi
    private fun letters(src: ByteArray = edited, cont: String = "·"): Array<String> {
        val n = src.size
        val out = Array(n) { "." }
        var i = 0
        while (i < n) {
            val b = src[i].toInt() and 0xFF
            if (!utf8) { out[i] = if (b in 32..126 || b >= 160) b.toChar().toString() else "."; i++; continue }
            if (b in 32..126) { out[i] = b.toChar().toString(); i++; continue }
            val len = when (b) { in 0xC2..0xDF -> 2; in 0xE0..0xEF -> 3; in 0xF0..0xF4 -> 4; else -> 1 }
            if (len > 1 && i + len <= n && (1 until len).all { (src[i + it].toInt() and 0xC0) == 0x80 }) {
                val s = String(src, i, len, Charsets.UTF_8)
                if (!s.contains('\uFFFD')) {
                    out[i] = s
                    for (k in 1 until len) out[i + k] = cont
                    i += len; continue
                }
            }
            i++
        }
        return out
    }

    private fun encode(cp: Int): ByteArray =
        if (utf8) String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
        else byteArrayOf(if (cp < 256) cp.toByte() else 63)

    private fun frame(changed: Boolean) = GradientDrawable().apply {
        setColor(if (changed) 0xFFFFF59D.toInt() else Color.WHITE)
        setStroke(1, 0xFFBBBBBB.toInt())
    }

    private fun label(t: String, w: Float) = TextView(this).apply {
        layoutParams = LinearLayout.LayoutParams(0, -2, w)
        text = t; textSize = 10f; typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER; setTextColor(Color.GRAY)
    }

    private fun cell(): EditText = EditText(this).apply {
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        typeface = Typeface.MONOSPACE; textSize = 13f; gravity = Gravity.CENTER
        minWidth = 0; minimumWidth = 0; setPadding(0, 10, 0, 10)
        isSingleLine = true
        setSelectAllOnFocus(true)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }

    private fun EditText.onChange(f: () -> Unit) = addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { f() }
    })

    // Met à jour les cases affichées sans les recréer (pour garder le focus)
    private fun refreshPage(skipHex: Int = -1) {
        if (edited.isEmpty()) return
        val start = page * PAGE
        val end = minOf(start + PAGE, edited.size)
        val lt = letters()
        syncing = true
        for (idx in start until end) {
            val h = hexCells[idx - start] ?: continue
            val l = letterCells[idx - start] ?: continue
            if (idx != skipHex) {
                val s = "%02X".format(edited[idx].toInt() and 0xFF)
                if (h.text.toString() != s) h.setText(s)
            }
            if (l.text.toString() != lt[idx]) l.setText(lt[idx])
            l.tag = lt[idx]
            val ch = edited[idx] != original[idx]
            h.background = frame(ch); l.background = frame(ch)
        }
        syncing = false
    }

    private fun buildPage() {
        grid.removeAllViews()
        hexCells.fill(null); letterCells.fill(null)
        if (edited.isEmpty()) { pageLabel.text = "—"; return }
        val cols = minOf(8, blockSize)
        val start = page * PAGE
        val end = minOf(start + PAGE, edited.size)
        pageLabel.text = "Octets $start–${end - 1} / ${edited.size}"
        grid.addView(LinearLayout(this).apply {
            addView(label("Bank", 1.8f))
            for (i in 0 until cols) addView(label(i.toString(), 1f))
        })
        var a = start
        while (a < end) {
            val hexLine = LinearLayout(this)
            val letterLine = LinearLayout(this)
            hexLine.addView(label(if (a % blockSize == 0) "Bank ${a / blockSize + 1}" else "", 1.8f))
            letterLine.addView(label("%04d".format(a), 1.8f))
            for (i in 0 until cols) {
                val idx = a + i
                if (idx >= end) { hexLine.addView(label("", 1f)); letterLine.addView(label("", 1f)); continue }
                val hex = cell().apply {
                    filters = arrayOf(InputFilter.AllCaps(), InputFilter.LengthFilter(2),
                        InputFilter { src, s, e, _, _, _ -> if (src.subSequence(s, e).all { it in "0123456789ABCDEFabcdef" }) null else "" })
                }
                val let = cell().apply { filters = arrayOf(InputFilter.LengthFilter(2)) }
                hexCells[idx - start] = hex; letterCells[idx - start] = let
                hex.onChange {
                    if (!syncing) {
                        val n = hex.text.toString().toIntOrNull(16)
                        if (n != null) { edited[idx] = n.toByte(); refreshPage(skipHex = idx) }
                    }
                }
                let.onChange {
                    if (!syncing) {
                        val prev = (let.tag as? String) ?: ""
                        var t = let.text.toString()
                        if (t != prev && t.isNotEmpty()) {
                            if (prev.isNotEmpty() && t.length > prev.length)
                                t = if (t.startsWith(prev)) t.substring(prev.length) else if (t.endsWith(prev)) t.substring(0, t.length - prev.length) else t
                            val bytes = encode(t.codePointAt(0))
                            if (idx + bytes.size > edited.size) status.text = "Pas assez de place pour ce caractère."
                            else { bytes.copyInto(edited, idx); refreshPage() }
                        }
                    }
                }
                hexLine.addView(hex); letterLine.addView(let)
            }
            grid.addView(hexLine); grid.addView(letterLine)
            a += cols
        }
        refreshPage()
    }

    // Place un texte dans le tableau à partir de la bank choisie (avec le codage choisi)
    private fun insertText(bank: Int, text: String): Boolean {
        if (edited.isEmpty()) { status.text = "Lisez d'abord un tag."; return false }
        val a = bank * blockSize
        val bytes = text.toByteArray(if (utf8) Charsets.UTF_8 else Charsets.ISO_8859_1)
        if (bank < 0 || bytes.isEmpty()) { status.text = "Bank ou texte invalide."; return false }
        if (a + bytes.size > edited.size) { status.text = "Dépassement : ${a + bytes.size} octets demandés, ${edited.size} disponibles."; return false }
        bytes.copyInto(edited, a)
        page = a / PAGE
        buildPage()
        status.text = "${bytes.size} octet(s) placés dès la Bank ${bank + 1} (en jaune). Touchez ÉCRITURE puis approchez le tag."
        return true
    }

    private fun updateRead() {
        if (!::readView.isInitialized) return
        if (original.isEmpty()) { readView.text = "(aucun tag lu)"; return }
        val lt = letters(original, "")
        readView.text = (0 until original.size / blockSize).joinToString("\n") { b ->
            "Bank ${b + 1} : " + (b * blockSize until (b + 1) * blockSize).joinToString("") { lt[it] }
        }
    }

    private fun arm() {
        if (edited.isEmpty()) { status.text = "Lisez d'abord un tag."; return }
        if (edited.contentEquals(original)) { status.text = "Aucune modification à écrire."; return }
        armed = edited.copyOf(); action = 2
        status.text = "MODE ÉCRITURE : approchez le même tag et ne bougez plus."
    }

    private fun load(id: ByteArray, data: ByteArray, size: Int) {
        uid = id; blockSize = size; original = data; edited = data.copyOf(); page = 0
        status.text = "UID : ${id.reversedArray().joinToString(" ") { "%02X".format(it) }}\n${data.size} octets, ${data.size / size} banks de $size octets.\nTouchez une case pour modifier (jaune = modifié)."
        bankSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, (1..data.size / size).map { "Bank $it" })
        buildPage()
        updateRead()
    }

    override fun onResume() {
        super.onResume()
        if (nfc?.isEnabled == false) status.text = "Activez le NFC dans les réglages."
        nfc?.enableReaderMode(this, this, NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
    }

    override fun onPause() { super.onPause(); nfc?.disableReaderMode(this); armed = null; action = 0 }

    override fun onTagDiscovered(tag: Tag) {
        val v = NfcV.get(tag) ?: return show("Tag non ISO 15693.")
        if (action == 0) return show("Touchez LECTURE ou ÉCRITURE, puis approchez le tag.")
        val job = armed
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
                action = 0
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
                armed = null; action = 0
                runOnUiThread { load(id, check, size); status.text = "ÉCRITURE OK : $n bank(s) écrit(s) et vérifié(s)." }
            }
        } catch (e: Exception) {
            show("Erreur : ${e.message}\nReposez le tag." + if (job != null) "\nL'écriture a pu être partielle : elle reste armée." else "")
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

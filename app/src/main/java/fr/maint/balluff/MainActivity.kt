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
import android.widget.*
import java.io.IOException

class MainActivity : Activity(), NfcAdapter.ReaderCallback {
    private val PAGE = 128
    private var nfc: NfcAdapter? = null
    private lateinit var status: TextView
    private lateinit var grid: LinearLayout
    private lateinit var pageLabel: TextView
    private var original = ByteArray(0)
    private var edited = ByteArray(0)
    private var uid: ByteArray? = null
    private var blockSize = 8
    private var page = 0
    private var syncing = false
    @Volatile private var armed: ByteArray? = null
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
        val write = Button(this).apply { text = "Écrire les modifications"; setOnClickListener { arm() } }
        val cancel = Button(this).apply {
            text = "Annuler les modifications"
            setOnClickListener { armed = null; edited = original.copyOf(); buildPage(); status.text = "Modifications annulées." }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
            listOf(status, write, cancel, nav, grid).forEach { addView(it) }
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })
        status.text = if (nfc == null) "Pas de NFC sur ce téléphone." else "Approchez le tag pour le lire."
    }

    private fun disp(v: Int) = if (v in 32..126) v.toChar().toString() else "."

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
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }

    private fun EditText.onChange(f: () -> Unit) = addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { f() }
    })

    private fun paint(idx: Int) {
        val rel = idx - page * PAGE
        val changed = edited[idx] != original[idx]
        hexCells[rel]?.background = frame(changed)
        letterCells[rel]?.background = frame(changed)
    }

    private fun buildPage() {
        grid.removeAllViews()
        hexCells.fill(null); letterCells.fill(null)
        if (edited.isEmpty()) { pageLabel.text = "—"; return }
        val start = page * PAGE
        val end = minOf(start + PAGE, edited.size)
        pageLabel.text = "Octets $start–${end - 1} / ${edited.size}"
        val head = LinearLayout(this).apply {
            addView(label("Adr", 1.6f))
            for (i in 0..7) addView(label(i.toString(), 1f))
        }
        grid.addView(head)
        var a = start
        while (a < end) {
            val hexLine = LinearLayout(this)
            val letterLine = LinearLayout(this)
            hexLine.addView(label("%04d".format(a), 1.6f))
            letterLine.addView(label(if (a % blockSize == 0) "Bloc ${a / blockSize}" else "", 1.6f))
            for (i in 0..7) {
                val idx = a + i
                if (idx >= end) {
                    hexLine.addView(label("", 1f)); letterLine.addView(label("", 1f)); continue
                }
                val hex = cell().apply {
                    filters = arrayOf(InputFilter.AllCaps(), InputFilter.LengthFilter(2),
                        InputFilter { src, s, e, _, _, _ -> if (src.subSequence(s, e).all { it in "0123456789ABCDEFabcdef" }) null else "" })
                }
                val let = cell().apply { filters = arrayOf(InputFilter.LengthFilter(1)) }
                val v = edited[idx].toInt() and 0xFF
                hex.setText("%02X".format(v))
                let.setText(disp(v))
                hexCells[idx - start] = hex; letterCells[idx - start] = let
                paint(idx)
                hex.onChange {
                    if (!syncing) {
                        val n = hex.text.toString().toIntOrNull(16)
                        if (n != null) {
                            edited[idx] = n.toByte()
                            syncing = true; let.setText(disp(n)); syncing = false
                        }
                        paint(idx)
                    }
                }
                let.onChange {
                    if (!syncing) {
                        val t = let.text.toString()
                        if (t.isNotEmpty()) {
                            val n = if (t[0].code < 256) t[0].code else 63
                            edited[idx] = n.toByte()
                            syncing = true; hex.setText("%02X".format(n)); syncing = false
                        }
                        paint(idx)
                    }
                }
                hexLine.addView(hex); letterLine.addView(let)
            }
            grid.addView(hexLine); grid.addView(letterLine)
            a += 8
        }
    }

    private fun arm() {
        if (edited.isEmpty()) { status.text = "Lisez d'abord un tag."; return }
        if (edited.contentEquals(original)) { status.text = "Aucune modification à écrire."; return }
        armed = edited.copyOf()
        status.text = "ÉCRITURE PRÊTE. Approchez le même tag et ne bougez plus."
    }

    private fun load(id: ByteArray, data: ByteArray, size: Int) {
        uid = id; blockSize = size; original = data; edited = data.copyOf(); page = 0
        status.text = "UID : ${id.reversedArray().joinToString(" ") { "%02X".format(it) }}\n${data.size} octets, blocs de $size octets.\nTouchez une case pour modifier (jaune = modifié)."
        buildPage()
    }

    override fun onResume() {
        super.onResume()
        if (nfc?.isEnabled == false) status.text = "Activez le NFC dans les réglages."
        nfc?.enableReaderMode(this, this, NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
    }

    override fun onPause() { super.onPause(); nfc?.disableReaderMode(this); armed = null }

    override fun onTagDiscovered(tag: Tag) {
        val v = NfcV.get(tag) ?: return show("Tag non ISO 15693.")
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
                armed = null
                runOnUiThread { load(id, check, size); status.text = "ÉCRITURE OK : $n bloc(s) écrit(s) et vérifié(s)." }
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

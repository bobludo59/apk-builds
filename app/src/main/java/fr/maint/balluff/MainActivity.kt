package fr.maint.balluff

import android.app.Activity
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.NfcV
import android.os.Bundle
import android.text.InputType
import android.widget.*
import java.io.IOException

private class Job(val offset: Int, val data: ByteArray)

class MainActivity : Activity(), NfcAdapter.ReaderCallback {
    private var nfc: NfcAdapter? = null
    @Volatile private var job: Job? = null
    private lateinit var address: EditText
    private lateinit var value: EditText
    private lateinit var hexMode: CheckBox
    private lateinit var status: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        nfc = NfcAdapter.getDefaultAdapter(this)
        address = EditText(this).apply { hint = "Adresse de départ (octet)"; setText("0"); inputType = InputType.TYPE_CLASS_NUMBER }
        value = EditText(this).apply { hint = "Données à écrire" }
        hexMode = CheckBox(this).apply { text = "Saisie en hexadécimal (ex : 01 A4 FF)" }
        status = TextView(this).apply { textSize = 14f; typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true) }
        val write = Button(this).apply { text = "Écrire au prochain contact"; setOnClickListener { arm() } }
        val read = Button(this).apply { text = "Mode lecture"; setOnClickListener { job = null; status.text = "Approchez le tag pour le lire." } }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            listOf(address, value, hexMode, write, read, status).forEach { addView(it) }
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })
        status.text = if (nfc == null) "Pas de NFC sur ce téléphone." else "Approchez le tag pour le lire."
    }

    private fun arm() {
        job = null
        try {
            val offset = address.text.toString().toInt()
            val text = value.text.toString()
            val data = if (hexMode.isChecked) {
                val h = text.replace(" ", "")
                require(h.length % 2 == 0)
                h.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            } else text.toByteArray(Charsets.US_ASCII)
            require(offset >= 0 && data.isNotEmpty())
            job = Job(offset, data)
            status.text = "ÉCRITURE PRÊTE : ${data.size} octet(s) à l'adresse $offset.\nApprochez le tag et ne bougez plus."
        } catch (e: IllegalArgumentException) {
            status.text = "Saisie invalide."
        }
    }

    override fun onResume() {
        super.onResume()
        if (nfc?.isEnabled == false) status.text = "Activez le NFC dans les réglages."
        nfc?.enableReaderMode(this, this, NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
    }

    override fun onPause() { super.onPause(); nfc?.disableReaderMode(this); job = null }

    override fun onTagDiscovered(tag: Tag) {
        val v = NfcV.get(tag) ?: return show("Tag non ISO 15693.")
        val pending = job
        try {
            v.connect()
            val uid = tag.id
            // GET SYSTEM INFO : nombre et taille des blocs
            val info = send(v, 0x2B, uid)
            val flags = info[1].toInt()
            var p = 10
            if (flags and 1 != 0) p++
            if (flags and 2 != 0) p++
            if (flags and 4 == 0) throw IOException("Le tag n'indique pas sa taille mémoire")
            val count = (info[p].toInt() and 0xFF) + 1
            val size = (info[p + 1].toInt() and 0x1F) + 1
            val total = count * size
            val head = "UID : ${hex(uid.reversedArray())}\nMémoire accessible : $total octets ($count blocs de $size)\n"

            if (pending == null) {
                // Lecture : 128 octets à partir de l'adresse saisie
                val start = (address.text.toString().toIntOrNull() ?: 0).coerceIn(0, total - 1)
                val data = readRange(v, uid, start, minOf(128, total - start), size)
                val dump = data.toList().chunked(8).mapIndexed { i, line ->
                    val ascii = line.map { if (it in 32..126) it.toInt().toChar() else '.' }.joinToString("")
                    "%04d  %-23s  %s".format(start + i * 8, hex(line.toByteArray()), ascii)
                }.joinToString("\n")
                show("$head\n$dump")
            } else {
                val end = pending.offset + pending.data.size
                if (end > total) throw IOException("Dépassement mémoire ($end > $total)")
                val first = pending.offset / size
                val last = (end - 1) / size
                // On relit les blocs concernés pour préserver les octets voisins
                val buf = readRange(v, uid, first * size, (last - first + 1) * size, size)
                val before = buf.copyOfRange(pending.offset - first * size, end - first * size)
                pending.data.copyInto(buf, pending.offset - first * size)
                for (b in first..last) {
                    val from = (b - first) * size
                    send(v, 0x21, uid, byteArrayOf(b.toByte()) + buf.copyOfRange(from, from + size))
                }
                val check = readRange(v, uid, pending.offset, pending.data.size, size)
                if (!check.contentEquals(pending.data)) throw IOException("La relecture ne correspond pas")
                job = null
                show("$head\nÉCRITURE OK (vérifiée)\nAvant : ${hex(before)}\nAprès : ${hex(check)}")
            }
        } catch (e: Exception) {
            show("Erreur : ${e.message}\nReposez le tag." + if (pending != null) "\nL'écriture a pu être partielle : elle reste armée." else "")
        } finally {
            runCatching { v.close() }
        }
    }

    // Trame adressée, haut débit : [flags][commande][UID][paramètres]
    private fun send(v: NfcV, cmd: Int, uid: ByteArray, params: ByteArray = byteArrayOf()): ByteArray {
        val r = v.transceive(byteArrayOf(0x22, cmd.toByte()) + uid + params)
        if (r.isEmpty() || r[0].toInt() and 1 != 0) throw IOException("Refus du tag (commande 0x%02X)".format(cmd))
        return r
    }

    private fun readRange(v: NfcV, uid: ByteArray, start: Int, length: Int, size: Int): ByteArray {
        var all = byteArrayOf()
        for (b in start / size..(start + length - 1) / size) {
            val r = send(v, 0x20, uid, byteArrayOf(b.toByte()))
            if (r.size < size + 1) throw IOException("Bloc $b incomplet")
            all += r.copyOfRange(1, size + 1)
        }
        return all.copyOfRange(start % size, start % size + length)
    }

    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }
    private fun show(s: String) = runOnUiThread { status.text = s }
}

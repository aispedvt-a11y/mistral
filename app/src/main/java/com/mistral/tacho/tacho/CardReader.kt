package com.mistral.tacho.tacho

import com.mistral.tacho.ble.TachographLink

class CardReader(private val link: TachographLink) {

    data class CardDump(val files: Map<Int, ByteArray>)

    suspend fun readDriverCard(onProgress: (String) -> Unit = {}): CardDump {
        val files = LinkedHashMap<Int, ByteArray>()
        for ((fid, name) in DRIVER_FILES) {
            onProgress("Читаю $name (${fidHex(fid)})…")
            val data = readFile(fid)
            files[fid] = data
            onProgress("$name: ${data.size} Б")
        }
        return CardDump(files)
    }

    private suspend fun readFile(fid: Int): ByteArray {
        selectFile(fid)
        val out = java.io.ByteArrayOutputStream()
        var record = 1
        val seen = HashSet<ByteArray>()
        while (record <= MAX_RECORDS) {
            val response = link.sendReceive(readRecordApdu(record))
            if (response.size < 2) break
            val sw = ((response[response.size - 2].toInt() and 0xFF) shl 8) or
                (response[response.size - 1].toInt() and 0xFF)
            if (sw != SW_OK) break
            val data = response.copyOfRange(0, response.size - 2)
            if (data.isEmpty()) break
            if (!seen.add(data)) break
            out.write(data)
            record++
        }
        return out.toByteArray()
    }

    private suspend fun selectFile(fid: Int) {
        val response = link.sendReceive(selectApdu(fid))
        checkSw(response, "SELECT ${fidHex(fid)}")
    }

    private fun checkSw(response: ByteArray, what: String) {
        if (response.size < 2) throw IllegalStateException("$what: порожня відповідь")
        val sw = ((response[response.size - 2].toInt() and 0xFF) shl 8) or
            (response[response.size - 1].toInt() and 0xFF)
        if (sw != SW_OK) throw IllegalStateException("$what: статус SW=${sw.toString(16)}")
    }

    private fun selectApdu(fid: Int): ByteArray =
        byteArrayOf(0x00, 0xA4.toByte(), 0x02, 0x0C, (fid ushr 8).toByte(), (fid and 0xFF).toByte())

    private fun readRecordApdu(record: Int): ByteArray =
        byteArrayOf(0x00, 0xB2.toByte(), record.toByte(), 0x04, 0x00)

    companion object {
        const val SW_OK = 0x9000
        const val MAX_RECORDS = 256

        val DRIVER_FILES: List<Pair<Int, String>> = listOf(
            0x0521 to "EFidentification",
            0x0522 to "EFdrivinglicenceinfo",
            0x0523 to "EFcurrentusage",
            0x0524 to "EFplaces",
            0x0525 to "EFvehicles",
            0x0526 to "EFplacesday",
            0x0527 to "EFvehiclesdays"
        )

        fun fidHex(fid: Int) = fid.toString(16).padStart(4, '0')
    }
}

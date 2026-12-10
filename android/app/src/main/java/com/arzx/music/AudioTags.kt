package com.arzx.music

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64

object AudioTags {
    private const val MAX_MOOV_BYTES = 32 * 1024 * 1024
    private const val MAX_TAG_BYTES = 32 * 1024 * 1024
    private const val MAX_PACKET_BYTES = 16 * 1024 * 1024

    fun embed(
        file: File,
        title: String?,
        artist: String?,
        lyrics: String?,
        art: ByteArray?,
        artMime: String?
    ): Boolean {
        if (title == null && artist == null && lyrics == null && art == null) return false
        if (!file.isFile || file.length() == 0L) return false
        val head = ByteArray(12)
        val headLen = try {
            file.inputStream().use { it.read(head) }
        } catch (_: Throwable) {
            return false
        }
        if (headLen < 4) return false
        val tmp = File(file.parentFile, file.name + ".tagtmp")
        val ok = try {
            when {
                headLen >= 8 && String(head, 4, 4, Charsets.US_ASCII) == "ftyp" ->
                    embedMp4(file, tmp, title, artist, lyrics, art, artMime)
                head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() &&
                    head[2] == '3'.code.toByte() ->
                    embedMp3(file, tmp, title, artist, lyrics, art, artMime, 0)
                head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0 ->
                    embedMp3(file, tmp, title, artist, lyrics, art, artMime, -1)
                String(head, 0, 4, Charsets.US_ASCII) == "OggS" ->
                    embedOgg(file, tmp, title, artist, lyrics, art, artMime)
                else -> false
            }
        } catch (_: Throwable) {
            false
        }
        if (!ok || !tmp.isFile || tmp.length() == 0L) {
            tmp.delete()
            return false
        }
        val backup = File(file.parentFile, file.name + ".tagbak")
        backup.delete()
        if (!file.renameTo(backup)) {
            tmp.delete()
            return false
        }
        if (!tmp.renameTo(file)) {
            backup.renameTo(file)
            tmp.delete()
            return false
        }
        backup.delete()
        return true
    }

    private fun u32be(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)

    private fun putU32be(out: ByteArrayOutputStream, v: Long) {
        out.write((v shr 24).toInt() and 0xFF)
        out.write((v shr 16).toInt() and 0xFF)
        out.write((v shr 8).toInt() and 0xFF)
        out.write(v.toInt() and 0xFF)
    }

    private fun putU32le(out: ByteArrayOutputStream, v: Long) {
        out.write(v.toInt() and 0xFF)
        out.write((v shr 8).toInt() and 0xFF)
        out.write((v shr 16).toInt() and 0xFF)
        out.write((v shr 24).toInt() and 0xFF)
    }

    private class Box(val type: String, val start: Int, val size: Int, val header: Int)

    private fun parseBoxes(b: ByteArray, from: Int, to: Int): List<Box>? {
        val out = ArrayList<Box>()
        var pos = from
        while (pos + 8 <= to) {
            var size = u32be(b, pos)
            val type = String(b, pos + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                if (pos + 16 > to) return null
                size = (u32be(b, pos + 8) shl 32) or u32be(b, pos + 12)
                header = 16
            } else if (size == 0L) {
                size = (to - pos).toLong()
            }
            if (size < header || pos + size > to) return null
            out += Box(type, pos, size.toInt(), header)
            pos += size.toInt()
        }
        if (pos != to) return null
        return out
    }

    private fun boxBytes(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        putU32be(out, (payload.size + 8).toLong())
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(payload)
        return out.toByteArray()
    }

    private fun dataAtom(typeFlag: Int, payload: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        putU32be(body, typeFlag.toLong())
        putU32be(body, 0)
        body.write(payload)
        return boxBytes("data", body.toByteArray())
    }

    private fun ilstItem(type: String, data: ByteArray): ByteArray =
        boxBytes(type, data)

    private fun rebuildIlst(
        existing: ByteArray?,
        title: String?,
        artist: String?,
        lyrics: String?,
        art: ByteArray?,
        artMime: String?
    ): ByteArray? {
        val items = ByteArrayOutputStream()
        if (existing != null && existing.isNotEmpty()) {
            val boxes = parseBoxes(existing, 0, existing.size) ?: return null
            val drop = setOf("©nam", "©ART", "aART", "covr", "©lyr")
            for (box in boxes) {
                if (box.type !in drop) {
                    items.write(existing, box.start, box.size)
                }
            }
        }
        if (title != null) {
            items.write(ilstItem("©nam", dataAtom(1, title.toByteArray(Charsets.UTF_8))))
        }
        if (artist != null) {
            items.write(ilstItem("©ART", dataAtom(1, artist.toByteArray(Charsets.UTF_8))))
        }
        if (lyrics != null) {
            items.write(ilstItem("©lyr", dataAtom(1, lyrics.toByteArray(Charsets.UTF_8))))
        }
        if (art != null) {
            val flag = if (artMime == "image/png") 14 else 13
            items.write(ilstItem("covr", dataAtom(flag, art)))
        }
        return boxBytes("ilst", items.toByteArray())
    }

    private fun rebuildMeta(
        existingMeta: ByteArray?,
        title: String?,
        artist: String?,
        lyrics: String?,
        art: ByteArray?,
        artMime: String?
    ): ByteArray? {
        val children = ByteArrayOutputStream()
        var ilst: ByteArray? = null
        var sawHdlr = false
        if (existingMeta != null) {
            if (existingMeta.size < 4) return null
            val boxes = parseBoxes(existingMeta, 4, existingMeta.size) ?: return null
            for (box in boxes) {
                when (box.type) {
                    "ilst" -> ilst = existingMeta.copyOfRange(
                        box.start + box.header, box.start + box.size
                    )
                    "hdlr" -> {
                        sawHdlr = true
                        children.write(existingMeta, box.start, box.size)
                    }
                    else -> children.write(existingMeta, box.start, box.size)
                }
            }
        }
        if (!sawHdlr) {
            val hdlr = ByteArrayOutputStream()
            putU32be(hdlr, 0)
            putU32be(hdlr, 0)
            hdlr.write("mdir".toByteArray(Charsets.US_ASCII))
            hdlr.write(ByteArray(12))
            hdlr.write(0)
            val withHdlr = ByteArrayOutputStream()
            withHdlr.write(boxBytes("hdlr", hdlr.toByteArray()))
            withHdlr.write(children.toByteArray())
            children.reset()
            children.write(withHdlr.toByteArray())
        }
        val newIlst = rebuildIlst(ilst, title, artist, lyrics, art, artMime) ?: return null
        children.write(newIlst)
        val payload = ByteArrayOutputStream()
        putU32be(payload, 0)
        payload.write(children.toByteArray())
        return boxBytes("meta", payload.toByteArray())
    }

    private fun rebuildUdta(
        existingUdta: ByteArray?,
        title: String?,
        artist: String?,
        lyrics: String?,
        art: ByteArray?,
        artMime: String?
    ): ByteArray? {
        val children = ByteArrayOutputStream()
        var meta: ByteArray? = null
        if (existingUdta != null && existingUdta.isNotEmpty()) {
            val boxes = parseBoxes(existingUdta, 0, existingUdta.size) ?: return null
            for (box in boxes) {
                if (box.type == "meta") {
                    meta = existingUdta.copyOfRange(box.start + box.header, box.start + box.size)
                } else {
                    children.write(existingUdta, box.start, box.size)
                }
            }
        }
        val newMeta = rebuildMeta(meta, title, artist, lyrics, art, artMime) ?: return null
        children.write(newMeta)
        return boxBytes("udta", children.toByteArray())
    }

    private fun patchChunkOffsets(moov: ByteArray, delta: Long) {
        fun walk(from: Int, to: Int, depth: Int) {
            if (depth > 8) return
            val boxes = parseBoxes(moov, from, to) ?: return
            for (box in boxes) {
                when (box.type) {
                    "stco" -> {
                        val countOff = box.start + box.header + 4
                        if (countOff + 4 <= box.start + box.size) {
                            val count = u32be(moov, countOff).toInt()
                            var p = countOff + 4
                            repeat(count) {
                                if (p + 4 <= box.start + box.size) {
                                    val v = u32be(moov, p) + delta
                                    moov[p] = (v shr 24).toByte()
                                    moov[p + 1] = (v shr 16).toByte()
                                    moov[p + 2] = (v shr 8).toByte()
                                    moov[p + 3] = v.toByte()
                                }
                                p += 4
                            }
                        }
                    }
                    "co64" -> {
                        val countOff = box.start + box.header + 4
                        if (countOff + 4 <= box.start + box.size) {
                            val count = u32be(moov, countOff).toInt()
                            var p = countOff + 4
                            repeat(count) {
                                if (p + 8 <= box.start + box.size) {
                                    var v = (u32be(moov, p) shl 32) or u32be(moov, p + 4)
                                    v += delta
                                    for (i in 0..7) {
                                        moov[p + i] = (v shr (56 - i * 8)).toByte()
                                    }
                                }
                                p += 8
                            }
                        }
                    }
                    "trak", "mdia", "minf", "stbl", "edts", "dinf" ->
                        walk(box.start + box.header, box.start + box.size, depth + 1)
                }
            }
        }
        walk(8, moov.size, 0)
    }

    private fun embedMp4(
        file: File,
        tmp: File,
        title: String?,
        artist: String?,
        lyrics: String?,
        art: ByteArray?,
        artMime: String?
    ): Boolean {
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            var moovStart = -1L
            var moovSize = -1L
            var mdatStart = -1L
            var pos = 0L
            val header = ByteArray(16)
            while (pos + 8 <= fileLen) {
                raf.seek(pos)
                raf.readFully(header, 0, 8)
                var size = u32be(header, 0)
                val type = String(header, 4, 4, Charsets.ISO_8859_1)
                var headerLen = 8L
                if (size == 1L) {
                    raf.readFully(header, 8, 8)
                    size = (u32be(header, 8) shl 32) or u32be(header, 12)
                    headerLen = 16
                } else if (size == 0L) {
                    size = fileLen - pos
                }
                if (size < headerLen || pos + size > fileLen) return false
                if (type == "moov") {
                    moovStart = pos
                    moovSize = size
                }
                if (type == "mdat" && mdatStart < 0) mdatStart = pos
                pos += size
            }
            if (moovStart < 0 || moovSize > MAX_MOOV_BYTES) return false
            val moov = ByteArray(moovSize.toInt())
            raf.seek(moovStart)
            raf.readFully(moov)
            val moovHeader = if (u32be(moov, 0) == 1L) 16 else 8
            val children = parseBoxes(moov, moovHeader, moov.size) ?: return false
            val rebuilt = ByteArrayOutputStream()
            var udta: ByteArray? = null
            for (box in children) {
                if (box.type == "udta") {
                    udta = moov.copyOfRange(box.start + box.header, box.start + box.size)
                } else {
                    rebuilt.write(moov, box.start, box.size)
                }
            }
            val newUdta = rebuildUdta(udta, title, artist, lyrics, art, artMime) ?: return false
            rebuilt.write(newUdta)
            val newMoov = boxBytes("moov", rebuilt.toByteArray())
            val delta = newMoov.size.toLong() - moovSize
            if (delta != 0L && mdatStart > moovStart) {
                patchChunkOffsets(newMoov, delta)
            }
            tmp.outputStream().buffered().use { out ->
                val buf = ByteArray(256 * 1024)
                fun copyRange(from: Long, length: Long) {
                    raf.seek(from)
                    var left = length
                    while (left > 0) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) throw IllegalStateException("short read")
                        out.write(buf, 0, n)
                        left -= n
                    }
                }
                copyRange(0, moovStart)
                out.write(newMoov)
                copyRange(moovStart + moovSize, fileLen - moovStart - moovSize)
            }
            return true
        }
    }

    private fun synchsafe(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7F) shl 21) or ((b[off + 1].toInt() and 0x7F) shl 14) or
            ((b[off + 2].toInt() and 0x7F) shl 7) or (b[off + 3].toInt() and 0x7F)

    private fun putSynchsafe(out: ByteArrayOutputStream, v: Int) {
        out.write((v shr 21) and 0x7F)
        out.write((v shr 14) and 0x7F)
        out.write((v shr 7) and 0x7F)
        out.write(v and 0x7F)
    }

    private fun id3Frame(id: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.US_ASCII))
        putSynchsafe(out, payload.size)
        out.write(0)
        out.write(0)
        out.write(payload)
        return out.toByteArray()
    }

    private fun embedMp3(
        file: File,
        tmp: File,
        title: String?,
        artist: String?,
        lyrics: String?,
        art: ByteArray?,
        artMime: String?,
        tagHeader: Int
    ): Boolean {
        var audioStart = 0L
        val kept = ByteArrayOutputStream()
        if (tagHeader == 0) {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 10) return false
                val header = ByteArray(10)
                raf.readFully(header)
                val major = header[3].toInt() and 0xFF
                if (major != 3 && major != 4) return false
                val flags = header[5].toInt() and 0xFF
                val tagSize = synchsafe(header, 6)
                if (tagSize > MAX_TAG_BYTES || 10L + tagSize > raf.length()) return false
                var tag = ByteArray(tagSize)
                raf.readFully(tag)
                audioStart = 10L + tagSize + if (flags and 0x10 != 0) 10 else 0
                if (flags and 0x80 != 0) {
                    val clean = ByteArrayOutputStream()
                    var i = 0
                    while (i < tag.size) {
                        clean.write(tag[i].toInt())
                        if (tag[i] == 0xFF.toByte() && i + 1 < tag.size &&
                            tag[i + 1] == 0.toByte()
                        ) {
                            i++
                        }
                        i++
                    }
                    tag = clean.toByteArray()
                }
                var pos = 0
                if (flags and 0x40 != 0) {
                    if (tag.size < 4) return false
                    val extSize = if (major == 4) synchsafe(tag, 0)
                    else u32be(tag, 0).toInt() + 4
                    if (extSize < 0 || extSize > tag.size) return false
                    pos = extSize
                }
                val drop = setOf("APIC", "USLT", "TIT2", "TPE1")
                while (pos + 10 <= tag.size) {
                    val id = String(tag, pos, 4, Charsets.US_ASCII)
                    if (!id.all { it.isLetterOrDigit() }) break
                    val frameSize = if (major == 4) synchsafe(tag, pos + 4)
                    else u32be(tag, pos + 4).toInt()
                    if (frameSize < 0 || pos + 10 + frameSize > tag.size) return false
                    if (id !in drop) {
                        kept.write(id3Frame(id, tag.copyOfRange(pos + 10, pos + 10 + frameSize)))
                    }
                    pos += 10 + frameSize
                }
            }
        }
        val frames = ByteArrayOutputStream()
        frames.write(kept.toByteArray())
        if (title != null) {
            val p = ByteArrayOutputStream()
            p.write(3)
            p.write(title.toByteArray(Charsets.UTF_8))
            frames.write(id3Frame("TIT2", p.toByteArray()))
        }
        if (artist != null) {
            val p = ByteArrayOutputStream()
            p.write(3)
            p.write(artist.toByteArray(Charsets.UTF_8))
            frames.write(id3Frame("TPE1", p.toByteArray()))
        }
        if (art != null) {
            val p = ByteArrayOutputStream()
            p.write(3)
            p.write((artMime ?: "image/jpeg").toByteArray(Charsets.US_ASCII))
            p.write(0)
            p.write(3)
            p.write(0)
            p.write(art)
            frames.write(id3Frame("APIC", p.toByteArray()))
        }
        if (lyrics != null) {
            val p = ByteArrayOutputStream()
            p.write(3)
            p.write("eng".toByteArray(Charsets.US_ASCII))
            p.write(0)
            p.write(lyrics.toByteArray(Charsets.UTF_8))
            frames.write(id3Frame("USLT", p.toByteArray()))
        }
        val frameBytes = frames.toByteArray()
        tmp.outputStream().buffered().use { out ->
            out.write("ID3".toByteArray(Charsets.US_ASCII))
            out.write(4)
            out.write(0)
            out.write(0)
            val sizeOut = ByteArrayOutputStream()
            putSynchsafe(sizeOut, frameBytes.size)
            out.write(sizeOut.toByteArray())
            out.write(frameBytes)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(audioStart)
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = raf.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        return true
    }

    private val oggCrcTable = IntArray(256).also { table ->
        for (i in 0..255) {
            var r = i shl 24
            repeat(8) {
                r = if (r and Int.MIN_VALUE != 0) (r shl 1) xor 0x04c11db7 else r shl 1
            }
            table[i] = r
        }
    }

    private fun oggCrc(data: ByteArray, from: Int, to: Int): Int {
        var crc = 0
        for (i in from until to) {
            crc = (crc shl 8) xor oggCrcTable[((crc shr 24) xor (data[i].toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }

    private class OggPacket(val data: ByteArray, val granule: Long, val bos: Boolean)

    private fun readOggPackets(raf: RandomAccessFile): List<OggPacket>? {
        val packets = ArrayList<OggPacket>()
        val current = ByteArrayOutputStream()
        var currentBos = false
        val header = ByteArray(27)
        while (true) {
            val pageStart = raf.filePointer
            val first = raf.read()
            if (first < 0) break
            header[0] = first.toByte()
            raf.readFully(header, 1, 26)
            if (String(header, 0, 4, Charsets.US_ASCII) != "OggS") return null
            if (header[4].toInt() != 0) return null
            val flags = header[5].toInt() and 0xFF
            var granule = 0L
            for (i in 0..7) {
                granule = granule or ((header[6 + i].toLong() and 0xFF) shl (i * 8))
            }
            val segCount = header[26].toInt() and 0xFF
            val segs = ByteArray(segCount)
            raf.readFully(segs)
            if (current.size() == 0) currentBos = flags and 0x02 != 0
            for (seg in segs) {
                val len = seg.toInt() and 0xFF
                if (len > 0) {
                    val chunk = ByteArray(len)
                    raf.readFully(chunk)
                    current.write(chunk)
                    if (current.size() > MAX_PACKET_BYTES) return null
                }
                if (len < 255) {
                    packets += OggPacket(current.toByteArray(), granule, currentBos)
                    current.reset()
                    currentBos = false
                }
            }
            if (raf.filePointer == pageStart) return null
        }
        if (current.size() > 0) return null
        return packets
    }

    private fun writeOggPackets(
        out: java.io.OutputStream,
        packets: List<OggPacket>,
        serial: Int
    ) {
        var sequence = 0
        var index = 0
        while (index < packets.size) {
            val pagePackets = ArrayList<OggPacket>()
            var segTotal = 0
            var granule = -1L
            while (index < packets.size) {
                val packet = packets[index]
                val segs = packet.data.size / 255 + 1
                if (pagePackets.isNotEmpty() && segTotal + segs > 255) break
                if (segs > 255) break
                pagePackets += packet
                segTotal += segs
                granule = packet.granule
                index++
                if (packet.bos) break
            }
            if (pagePackets.isEmpty()) {
                val packet = packets[index]
                var offset = 0
                var firstChunk = true
                while (true) {
                    val remaining = packet.data.size - offset
                    val pageBytes = minOf(remaining, 255 * 255)
                    val segs = ArrayList<Int>()
                    var left = pageBytes
                    while (left >= 255) {
                        segs += 255
                        left -= 255
                    }
                    if (offset + pageBytes >= packet.data.size) {
                        segs += left
                    } else if (left > 0) {
                        segs += left
                    }
                    val last = offset + pageBytes >= packet.data.size
                    writeOggPage(
                        out, packet.data, offset, pageBytes, segs,
                        if (last) packet.granule else -1L,
                        serial, sequence++,
                        continued = !firstChunk,
                        bos = packet.bos && firstChunk,
                        eos = last && index == packets.size - 1
                    )
                    offset += pageBytes
                    firstChunk = false
                    if (last) break
                }
                index++
                continue
            }
            val body = ByteArrayOutputStream()
            val segs = ArrayList<Int>()
            for (packet in pagePackets) {
                body.write(packet.data)
                var left = packet.data.size
                while (left >= 255) {
                    segs += 255
                    left -= 255
                }
                segs += left
            }
            val bodyBytes = body.toByteArray()
            writeOggPage(
                out, bodyBytes, 0, bodyBytes.size, segs, granule,
                serial, sequence++,
                continued = false,
                bos = pagePackets.first().bos,
                eos = index >= packets.size
            )
        }
    }

    private fun writeOggPage(
        out: java.io.OutputStream,
        body: ByteArray,
        bodyOff: Int,
        bodyLen: Int,
        segs: List<Int>,
        granule: Long,
        serial: Int,
        sequence: Int,
        continued: Boolean,
        bos: Boolean,
        eos: Boolean
    ) {
        val page = ByteArrayOutputStream()
        page.write("OggS".toByteArray(Charsets.US_ASCII))
        page.write(0)
        var flags = 0
        if (continued) flags = flags or 0x01
        if (bos) flags = flags or 0x02
        if (eos) flags = flags or 0x04
        page.write(flags)
        for (i in 0..7) {
            page.write((granule shr (i * 8)).toInt() and 0xFF)
        }
        putU32le(page, serial.toLong() and 0xFFFFFFFFL)
        putU32le(page, sequence.toLong() and 0xFFFFFFFFL)
        putU32le(page, 0)
        page.write(segs.size)
        for (seg in segs) page.write(seg)
        page.write(body, bodyOff, bodyLen)
        val bytes = page.toByteArray()
        val crc = oggCrc(bytes, 0, bytes.size)
        for (i in 0..3) {
            bytes[22 + i] = (crc shr (i * 8)).toByte()
        }
        out.write(bytes)
    }

    private fun flacPicture(art: ByteArray, artMime: String?): ByteArray {
        val out = ByteArrayOutputStream()
        putU32be(out, 3)
        val mime = (artMime ?: "image/jpeg").toByteArray(Charsets.US_ASCII)
        putU32be(out, mime.size.toLong())
        out.write(mime)
        putU32be(out, 0)
        repeat(4) { putU32be(out, 0) }
        putU32be(out, art.size.toLong())
        out.write(art)
        return out.toByteArray()
    }

    private fun embedOgg(
        file: File,
        tmp: File,
        title: String?,
        artist: String?,
        lyrics: String?,
        art: ByteArray?,
        artMime: String?
    ): Boolean {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 58 || raf.length() > 96L * 1024 * 1024) return false
            val firstHeader = ByteArray(27)
            raf.readFully(firstHeader)
            var serial = 0
            for (i in 0..3) {
                serial = serial or ((firstHeader[14 + i].toInt() and 0xFF) shl (i * 8))
            }
            raf.seek(0)
            val packets = readOggPackets(raf) ?: return false
            if (packets.size < 2) return false
            val idPacket = packets[0].data
            val commentPacket = packets[1].data
            val isOpus = idPacket.size >= 8 &&
                String(idPacket, 0, 8, Charsets.US_ASCII) == "OpusHead"
            val isVorbis = idPacket.size >= 7 && idPacket[0].toInt() == 1 &&
                String(idPacket, 1, 6, Charsets.US_ASCII) == "vorbis"
            if (!isOpus && !isVorbis) return false
            val prefixLen = if (isOpus) 8 else 7
            val expectedPrefix = if (isOpus) "OpusTags" else "vorbis"
            if (commentPacket.size < prefixLen + 8) return false
            if (isOpus &&
                String(commentPacket, 0, 8, Charsets.US_ASCII) != expectedPrefix
            ) {
                return false
            }
            if (isVorbis && (commentPacket[0].toInt() != 3 ||
                    String(commentPacket, 1, 6, Charsets.US_ASCII) != expectedPrefix)
            ) {
                return false
            }
            var pos = prefixLen
            fun readLe32(): Int? {
                if (pos + 4 > commentPacket.size) return null
                var v = 0
                for (i in 0..3) {
                    v = v or ((commentPacket[pos + i].toInt() and 0xFF) shl (i * 8))
                }
                pos += 4
                return v
            }
            val vendorLen = readLe32() ?: return false
            if (vendorLen < 0 || pos + vendorLen > commentPacket.size) return false
            val vendor = commentPacket.copyOfRange(pos, pos + vendorLen)
            pos += vendorLen
            val fieldCount = readLe32() ?: return false
            if (fieldCount < 0 || fieldCount > 10000) return false
            val kept = ArrayList<ByteArray>()
            val drop = setOf("TITLE", "ARTIST", "LYRICS", "METADATA_BLOCK_PICTURE")
            repeat(fieldCount) {
                val len = readLe32() ?: return false
                if (len < 0 || pos + len > commentPacket.size) return false
                val field = commentPacket.copyOfRange(pos, pos + len)
                pos += len
                val eq = field.indexOf('='.code.toByte())
                val name = if (eq > 0) {
                    String(field, 0, eq, Charsets.US_ASCII).uppercase()
                } else {
                    ""
                }
                if (name !in drop) kept += field
            }
            val fields = ArrayList<ByteArray>(kept)
            fun addField(name: String, value: String) {
                fields += "$name=$value".toByteArray(Charsets.UTF_8)
            }
            if (title != null) addField("TITLE", title)
            if (artist != null) addField("ARTIST", artist)
            if (lyrics != null) addField("LYRICS", lyrics)
            if (art != null) {
                addField(
                    "METADATA_BLOCK_PICTURE",
                    Base64.getEncoder().encodeToString(flacPicture(art, artMime))
                )
            }
            val comment = ByteArrayOutputStream()
            if (isOpus) {
                comment.write("OpusTags".toByteArray(Charsets.US_ASCII))
            } else {
                comment.write(3)
                comment.write("vorbis".toByteArray(Charsets.US_ASCII))
            }
            putU32le(comment, vendor.size.toLong())
            comment.write(vendor)
            putU32le(comment, fields.size.toLong())
            for (field in fields) {
                putU32le(comment, field.size.toLong())
                comment.write(field)
            }
            if (isVorbis) comment.write(1)
            val rebuilt = ArrayList<OggPacket>(packets.size)
            rebuilt += packets[0]
            rebuilt += OggPacket(comment.toByteArray(), packets[1].granule, false)
            rebuilt.addAll(packets.drop(2))
            tmp.outputStream().buffered().use { out ->
                writeOggPackets(out, rebuilt, serial)
            }
            return true
        }
    }
}

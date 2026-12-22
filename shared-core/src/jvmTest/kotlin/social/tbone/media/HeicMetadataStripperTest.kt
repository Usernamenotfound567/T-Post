package social.tbone.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Verifies [HeicMetadataStripper] against a synthetic HEIC that mirrors the
 * structure of real iPhone files: tiles + grid in mdat, an Exif item, idat
 * grid metadata, Apple `sefd` box. The result is re-parsed with an
 * independent minimal ISO-BMFF reader to prove the rewrite is consistent.
 */
class HeicMetadataStripperTest {

    // ── detection ─────────────────────────────────────────────────────────────

    @Test
    fun detectsHeicByMimeAndExtension() {
        assertTrue(HeicMetadataStripper.isHeic("image/heic", null))
        assertTrue(HeicMetadataStripper.isHeic("image/heif", "photo.png"))
        assertTrue(HeicMetadataStripper.isHeic(null, "photo.heic"))
        assertTrue(HeicMetadataStripper.isHeic(null, "PHOTO.HEIF"))
        assertFalse(HeicMetadataStripper.isHeic("image/jpeg", "photo.jpg"))
        assertFalse(HeicMetadataStripper.isHeic(null, "note.txt"))
        assertFalse(HeicMetadataStripper.isHeic(null, null))
    }

    @Test
    fun returnsNullForGarbage() {
        assertNull(HeicMetadataStripper.stripMetadata(ByteArray(0)))
        assertNull(HeicMetadataStripper.stripMetadata("this is not an ISO-BMFF file".toByteArray()))
        assertNull(HeicMetadataStripper.stripMetadata("ftyp".toByteArray(Charsets.ISO_8859_1) + ByteArray(4)))
    }

    // ── the real work ─────────────────────────────────────────────────────────

    @Test
    fun stripsExifAndSefdWhileKeepingImageBytes() {
        val source = buildSyntheticHeic()
        val stripped = HeicMetadataStripper.stripMetadata(source)
        assertNotNull("stripper must succeed on a well-formed HEIC", stripped)
        requireNotNull(stripped)

        val text = String(stripped, Charsets.ISO_8859_1)
        assertFalse("sefd box must be gone", text.contains("sefd"))
        assertFalse("sefd payload must be gone", text.contains("SECRETCAPTURETIME"))
        assertFalse("Exif item type must be gone", text.contains("Exif"))
        assertFalse("Exif payload bytes must be gone", text.contains("EXIFSECRET"))

        // Top level: ftyp + compacted mdat + meta, nothing else.
        val top = boxes(stripped, 0, stripped.size)
        assertEquals(listOf("ftyp", "mdat", "meta"), top.map { it.type })

        val mdat = top.first { it.type == "mdat" }
        // Only tileA (10) + tileB (12) survive compaction.
        assertEquals(8 + TILE_A.size + TILE_B.size, mdat.size)
        val payload = stripped.copyOfRange(mdat.off + 8, mdat.off + mdat.size)
        assertTrue(payload.copyOfRange(0, TILE_A.size).contentEquals(TILE_A))
        assertTrue(payload.copyOfRange(TILE_A.size, payload.size).contentEquals(TILE_B))

        val meta = top.first { it.type == "meta" }
        val children = boxes(stripped, meta.off + 12, meta.off + meta.size)
        assertEquals(listOf("hdlr", "iinf", "pitm", "iprp", "iloc", "idat", "iref"), children.map { it.type })

        // iinf: three items left (tiles + grid), no Exif.
        val iinf = children.first { it.type == "iinf" }
        val infeEntries = infeEntries(stripped, iinf)
        assertEquals(listOf(1, 2, 4), infeEntries.map { it.first })
        assertEquals(listOf("hvc1", "grid", "hvc1"), infeEntries.map { it.second })

        // pitm still points at the kept grid item.
        val pitm = children.first { it.type == "pitm" }
        assertEquals(2, u16(stripped, pitm.off + 12))

        // iloc: three items, offsets remapped into the compacted mdat.
        val iloc = children.first { it.type == "iloc" }
        val items = ilocItems(stripped, iloc)
        assertEquals(listOf(1, 2, 4), items.map { it.first })
        val mdatPayloadStart = mdat.off + 8
        assertEquals(
            listOf(Pair(mdatPayloadStart.toLong(), TILE_A.size.toLong()),
                   Pair(0L, 8L), // grid: idat-relative
                   Pair((mdatPayloadStart + TILE_A.size).toLong(), TILE_B.size.toLong())),
            items.map { it.second },
        )

        // idat survives because the grid item still references it.
        val idat = children.first { it.type == "idat" }
        assertEquals(8, idat.size - 8)

        // iref: dimg kept, cdsc (derived-from-Exif) dropped.
        val iref = children.first { it.type == "iref" }
        val refs = irefEntries(stripped, iref)
        assertEquals(listOf("dimg"), refs.map { it.first })
        assertEquals(listOf(Pair(2, listOf(1))), refs.map { it.second to it.third })
    }

    @Test
    fun failsWhenPitmPointsAtAMetadataItem() {
        // pitm → item 3 (Exif): the primary image would vanish, so stripping
        // must refuse rather than emit a broken file.
        val source = buildSyntheticHeic(pitmId = 3)
        assertNull(HeicMetadataStripper.stripMetadata(source))
    }

    @Test
    fun failsWhenExtentLeavesMdat() {
        val source = buildSyntheticHeic(corruptExtent = true)
        assertNull(HeicMetadataStripper.stripMetadata(source))
    }

    @Test
    fun stripsJumbC2paManifestItem() {
        // A C2PA/JUMBF content-credentials manifest is carried as an `infe`
        // item of type "jumb" — not Exif, not mime, but still metadata
        // (device/provenance info) that must not survive.
        val source = buildSyntheticHeic(metadataItemType = "jumb")
        val stripped = HeicMetadataStripper.stripMetadata(source)
        assertNotNull("stripper must still succeed", stripped)
        requireNotNull(stripped)
        val meta = boxes(stripped, 0, stripped.size).first { it.type == "meta" }
        val iinf = boxes(stripped, meta.off + 12, meta.off + meta.size).first { it.type == "iinf" }
        assertEquals(listOf(1, 2, 4), infeEntries(stripped, iinf).map { it.first })
    }

    @Test
    fun failsWhenMetaHasAnUnrecognizedChildBox() {
        // A vendor/location box (e.g. `udta`) placed directly under `meta`,
        // outside the `infe` item model entirely. This stripper only
        // understands specific `meta` children, so it must refuse rather than
        // copy an unexamined box through — that box could be carrying GPS
        // coordinates in free-form text for all the parser knows.
        val source = buildSyntheticHeic(
            extraMetaChild = box("udta", "GPS:37.422,-122.084".toByteArray()),
        )
        assertNull(HeicMetadataStripper.stripMetadata(source))
    }

    @Test
    fun dropsHarmlessFreeAndSkipPadding() {
        val source = buildSyntheticHeic(
            extraMetaChild = box("free", ByteArray(16)),
        )
        val stripped = HeicMetadataStripper.stripMetadata(source)
        assertNotNull(stripped)
        requireNotNull(stripped)
        val meta = boxes(stripped, 0, stripped.size).first { it.type == "meta" }
        val children = boxes(stripped, meta.off + 12, meta.off + meta.size)
        assertFalse("free box must not survive", children.any { it.type == "free" })
    }

    // ── synthetic HEIC builder (mirrors iPhone layout) ───────────────────────

    private val TILE_A = "AAAAAAAAAA".toByteArray() // 10 bytes
    private val TILE_B = "BBBBBBBBBBBB".toByteArray() // 12 bytes
    private val EXIF_PAYLOAD = "EXIFSECRETGPSTRAILER!!".toByteArray() // 22 bytes
    private val IDAT_PAYLOAD = byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1) // grid dims

    private fun buildSyntheticHeic(
        pitmId: Int = 2,
        corruptExtent: Boolean = false,
        metadataItemType: String = "Exif",
        extraMetaChild: ByteArray? = null,
    ): ByteArray {
        val ftyp = box("ftyp", "heic".bytes() + intBytes(0) + "mif1".bytes() + "heic".bytes())
        // mdat payload: tileA, exif, tileB
        val mdatPayload = TILE_A + EXIF_PAYLOAD + TILE_B
        val mdat = box("mdat", mdatPayload)
        val mdatPayloadStart = ftyp.size + 8 // mdat is the 2nd box; its payload starts 8 bytes in

        // iinf with four items: tile, grid, a metadata item (Exif/jumb/…), thumbnail-tile.
        val infe1 = infe(1, "hvc1")
        val infe2 = infe(2, "grid")
        val infe3 = infe(3, metadataItemType)
        val infe4 = infe(4, "hvc1")
        val iinf = fullBox("iinf", 0, 0, u16Bytes(4) + infe1 + infe2 + infe3 + infe4)
        val pitm = fullBox("pitm", 0, 0, u16Bytes(pitmId))
        val hdlr = fullBox("hdlr", 0, 0, intBytes(0) + "pict".bytes() + intBytes(0) + intBytes(0) + intBytes(0) + byteArrayOf(0))

        // iprp: one dummy property + four assignments.
        val hvcC = box("hvcC", byteArrayOf(1, 2, 3, 4))
        val ipco = box("ipco", hvcC)
        val ipmaEntries = (1..4).fold(ByteArray(0)) { acc, i -> acc + u16Bytes(i) + byteArrayOf(1, 0x81.toByte()) }
        val ipma = fullBox("ipma", 0, 0, u16Bytes(4) + ipmaEntries)
        val iprp = box("iprp", ipco + ipma)

        // iloc (version 1): 4/4 offsets, u16 count, u32 data-reference index.
        val tileBExtentOffset = if (corruptExtent) mdatPayloadStart + 10_000L else (mdatPayloadStart + TILE_A.size + EXIF_PAYLOAD.size).toLong()
        val ilocBody = ByteArrayOutputStream()
        ilocBody.write(byteArrayOf(0x44, 0x00)) // offset=4, length=4, base=0, index=0
        ilocBody.write(u16Bytes(4))
        ilocItem(ilocBody, 1, 0, mdatPayloadStart.toLong(), TILE_A.size.toLong())
        ilocItem(ilocBody, 2, 65536, 0, IDAT_PAYLOAD.size.toLong()) // idat-relative
        ilocItem(ilocBody, 3, 0, (mdatPayloadStart + TILE_A.size).toLong(), EXIF_PAYLOAD.size.toLong())
        ilocItem(ilocBody, 4, 0, tileBExtentOffset, TILE_B.size.toLong())
        val iloc = fullBox("iloc", 1, 0, ilocBody.toByteArray())

        val idat = box("idat", IDAT_PAYLOAD)

        // iref: dimg grid→tiles, cdsc Exif→grid.
        val dimg = box("dimg", u16Bytes(2) + u16Bytes(1) + u16Bytes(1))
        val cdsc = box("cdsc", u16Bytes(3) + u16Bytes(1) + u16Bytes(2))
        val iref = fullBox("iref", 0, 0, dimg + cdsc)

        val meta = fullBox(
            "meta", 0, 0,
            hdlr + iinf + pitm + iprp + iloc + idat + iref + (extraMetaChild ?: ByteArray(0)),
        )
        val sefd = box("sefd", "SECRETCAPTURETIME=1705858027962".bytes() + byteArrayOf(0))
        return ftyp + mdat + meta + sefd
    }

    private fun infe(id: Int, type: String): ByteArray =
        fullBox("infe", 2, 0, u16Bytes(id) + u16Bytes(0) + type.bytes() + byteArrayOf(0))

    private fun ilocItem(out: ByteArrayOutputStream, id: Int, dri: Long, offset: Long, length: Long) {
        out.write(u16Bytes(id))
        out.write(intBytes(dri))
        out.write(u16Bytes(1))
        out.write(intBytes(offset))
        out.write(intBytes(length))
    }

    // ── independent minimal ISO-BMFF reader used for verification ────────────

    private class B(val type: String, val off: Int, val size: Int)

    private fun boxes(data: ByteArray, from: Int, to: Int): List<B> {
        val out = mutableListOf<B>()
        var p = from
        while (p + 8 <= to) {
            val size = u32(data, p)
            val type = String(data, p + 4, 4, Charsets.ISO_8859_1)
            if (size < 8 || p + size > to) throw IllegalArgumentException("bad box $type")
            out += B(type, p, size)
            p += size
        }
        return out
    }

    private fun infeEntries(data: ByteArray, iinf: B): List<Triple<Int, String, String>> {
        val out = mutableListOf<Triple<Int, String, String>>()
        var p = iinf.off + 12 + 2 // version/flags + u16 count
        val end = iinf.off + iinf.size
        while (p < end) {
            val size = u32(data, p)
            val type = String(data, p + 4, 4, Charsets.ISO_8859_1)
            assertEquals("infe", type)
            val q = p + 12
            val id = u16(data, q)
            val itemType = String(data, q + 4, 4, Charsets.ISO_8859_1)
            out.add(Triple(id, itemType, ""))
            p += size
        }
        return out
    }

    private fun ilocItems(data: ByteArray, iloc: B): List<Pair<Int, Pair<Long, Long>>> {
        // version 1, 4/4 sizes, u16 count, u16 ids, u32 dri — the shape the builder writes.
        var p = iloc.off + 12 + 1 + 1 + 2
        val end = iloc.off + iloc.size
        val out = mutableListOf<Pair<Int, Pair<Long, Long>>>()
        while (p < end) {
            val id = u16(data, p); p += 2
            val dri = u32(data, p).toLong(); p += 4
            val extentCount = u16(data, p); p += 2
            assertEquals(1, extentCount)
            val offset = u32(data, p).toLong(); p += 4
            val length = u32(data, p).toLong(); p += 4
            out.add(id to (offset to length))
        }
        return out
    }

    private fun irefEntries(data: ByteArray, iref: B): List<Triple<String, Int, List<Int>>> {
        val out = mutableListOf<Triple<String, Int, List<Int>>>()
        var p = iref.off + 12 // version/flags
        val end = iref.off + iref.size
        while (p < end) {
            val size = u32(data, p)
            val type = String(data, p + 4, 4, Charsets.ISO_8859_1)
            val from = u16(data, p + 8)
            val count = u16(data, p + 10)
            val tos = (0 until count).map { u16(data, p + 12 + it * 2) }
            out.add(Triple(type, from, tos))
            p += size
        }
        return out
    }

    private fun u16(data: ByteArray, p: Int): Int = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)

    private fun u32(data: ByteArray, p: Int): Int {
        var v = 0
        for (i in 0 until 4) v = (v shl 8) or (data[p + i].toInt() and 0xFF)
        return v
    }

    private fun u16Bytes(v: Int): ByteArray = byteArrayOf(((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun intBytes(v: Long): ByteArray = byteArrayOf(
        ((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte(),
    )

    private fun box(type: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(intBytes((8 + body.size).toLong()))
        out.write(type.bytes())
        out.write(body)
        return out.toByteArray()
    }

    private fun fullBox(type: String, version: Int, flags: Int, body: ByteArray): ByteArray =
        box(type, byteArrayOf(version.toByte(), ((flags shr 16) and 0xFF).toByte(), ((flags shr 8) and 0xFF).toByte(), (flags and 0xFF).toByte()) + body)

    private fun String.bytes(): ByteArray = toByteArray(Charsets.ISO_8859_1)
}
package social.tbone.media

import java.io.ByteArrayOutputStream

/**
 * Privacy-first HEIC/HEIF (ISO-BMFF) metadata stripper.
 *
 * HEIC files carry EXIF/XMP/IPTC/C2PA blocks and Apple-private metadata (the
 * `sefd` box: capture timestamps, camera mode info, carrier codes) next to the
 * image data. Re-encoding to JPEG would drop that metadata but change the
 * format; this stripper instead surgically removes the metadata items from the
 * ISO-BMFF structure and keeps every image byte (tiles, grid, thumbnails)
 * untouched, so the result is still a valid HEIC.
 *
 * The classification is allow-list, not block-list, on both axes that matter:
 *  - an `infe` item is kept only when its item_type is a known coded- or
 *    derived-image type ([KNOWN_IMAGE_ITEM_TYPES]) *and* its content_type (when
 *    present) starts with image/video/audio — everything else (Exif, mime/XMP,
 *    `jumb` C2PA manifests, and any current or future item type this list
 *    doesn't know about) is removed;
 *  - inside `meta`, only the boxes this stripper actually understands and
 *    rewrites or explicitly passes through are allowed
 *    ([REWRITTEN_META_CHILDREN], [PASSTHROUGH_META_CHILDREN]); `free`/`skip`
 *    padding is dropped outright ([DROPPED_META_CHILDREN]); anything else —
 *    `udta`, `grpl`, a vendor box, or any box a future encoder invents — fails
 *    the whole strip rather than being copied through unexamined. A metadata
 *    carrier that isn't wrapped in a recognized `infe` item (which is exactly
 *    how some encoders place vendor/location boxes) would otherwise sail
 *    through untouched.
 *  - the Apple-private top-level `sefd` box and every other top-level box that
 *    is not ftyp/mdat/meta is dropped the same way;
 *  - `iref` references whose source or target is a removed item are dropped;
 *  - the bytes of removed extents — `mdat` and `idat` are compacted.
 *
 * Before returning, the rewritten bytes are re-parsed and re-checked
 * ([verifyStripped]) so a bug in the write path that let a metadata item or an
 * unrecognized box slip into the output fails the upload instead of shipping it.
 *
 * [stripMetadata] returns null when the file cannot be parsed or stripped
 * safely, or when the result doesn't pass its own post-strip check. Callers
 * must treat null as a hard failure and never upload the original bytes.
 */
object HeicMetadataStripper {

    /**
     * `infe` item types that are coded or derived *image* data — the only
     * things this stripper keeps. Everything else (metadata item types like
     * `Exif`, `mime` (XMP), `jumb` (C2PA/JUMBF manifests), `guid`, `text`,
     * `uri`, `xml`, and any item type not on this list at all) is removed.
     * Keeping this as an allow-list means an item type nobody has written a
     * rule for yet still gets stripped, instead of defaulting to "keep".
     */
    private val KNOWN_IMAGE_ITEM_TYPES = setOf(
        "hvc1", "hvc2", "lhv1", "hvt1", // HEVC coded image / tile
        "av01", "avc1", "avc3", // AVIF / AVC coded image
        "grid", "iovl", "iden", // derived image: grid, overlay, identity
        "jpeg", "unci", // legacy JPEG item, uncompressed image item
    )

    /** content_type prefixes that qualify as real media (everything else goes). */
    private val MEDIA_CONTENT_PREFIXES = listOf("image/", "video/", "audio/")

    /**
     * `meta` children this stripper understands. [REWRITTEN_META_CHILDREN] are
     * parsed and rebuilt; [PASSTHROUGH_META_CHILDREN] carry no per-upload data
     * (handler type, data-reference declarations) and are kept byte-for-byte;
     * [DROPPED_META_CHILDREN] are no-op padding and are simply omitted. A
     * `meta` child of any other type — including a vendor metadata box placed
     * directly under `meta` instead of as an `infe` item — fails the strip.
     */
    private val REWRITTEN_META_CHILDREN = setOf("iinf", "iprp", "iloc", "iref", "idat")
    private val PASSTHROUGH_META_CHILDREN = setOf("hdlr", "dinf", "pitm")
    private val DROPPED_META_CHILDREN = setOf("free", "skip")

    fun isHeic(mime: String?, fileName: String?): Boolean {
        val normalizedMime = mime?.trim()?.substringBefore(';')?.trim()?.lowercase()
        if (normalizedMime in setOf("image/heic", "image/heif", "image/heic-sequence", "image/heif-sequence")) {
            return true
        }
        val extension = fileName?.substringAfterLast('.', "")?.lowercase()
        return extension == "heic" || extension == "heif"
    }

    /** Stripped HEIC bytes, or null when stripping failed (upload must fail). */
    fun stripMetadata(bytes: ByteArray): ByteArray? =
        try {
            strip(bytes)
        } catch (_: Exception) {
            null
        }

    // ── parsing primitives ────────────────────────────────────────────────────

    private class Box(val type: String, val start: Int, val size: Int) {
        val end: Int get() = start + size
    }

    private class ItemInfo(
        val id: Int,
        val itemType: String,
        val contentType: String,
        val raw: Box,
        val isMetadata: Boolean,
    )

    private enum class ExtentKind { MDAT, IDAT }

    private class Extent(val offset: Long, val length: Long, val kind: ExtentKind)

    private class IlocItem(
        val id: Int,
        val dataReferenceIndex: Long,
        val baseOffset: Long,
        val extents: List<Extent>,
    )

    private data class ParsedIloc(
        val items: List<IlocItem>,
        val countWidth: Int,
        val idWidth: Int,
        val driWidth: Int,
        val offsetSize: Int,
        val lengthSize: Int,
        val baseSize: Int,
    )

    private fun u16(data: ByteArray, p: Int): Int =
        ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)

    private fun uN(data: ByteArray, p: Int, n: Int): Long {
        var value = 0L
        for (i in 0 until n) value = (value shl 8) or (data[p + i].toLong() and 0xFF)
        return value
    }

    private fun str(data: ByteArray, p: Int, n: Int): String = String(data, p, n, Charsets.ISO_8859_1)

    private fun typeBytes(type: String): ByteArray = type.toByteArray(Charsets.ISO_8859_1)

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Long) {
        out.write(((value ushr 24) and 0xFF).toInt())
        out.write(((value ushr 16) and 0xFF).toInt())
        out.write(((value ushr 8) and 0xFF).toInt())
        out.write((value and 0xFF).toInt())
    }

    private fun writeCount(out: ByteArrayOutputStream, value: Int, width: Int) {
        if (width == 2) writeU16(out, value) else writeU32(out, value.toLong())
    }

    private fun writeN(out: ByteArrayOutputStream, value: Long, n: Int) {
        if (n <= 0) return
        for (i in n - 1 downTo 0) out.write(((value ushr (i * 8)) and 0xFF).toInt())
    }

    private fun parseBoxes(data: ByteArray, from: Int, to: Int): List<Box> {
        val out = mutableListOf<Box>()
        var p = from
        while (p + 8 <= to) {
            val size32 = uN(data, p, 4)
            val type = str(data, p + 4, 4)
            val size = when (size32) {
                0L -> (to - p).toLong()
                1L -> uN(data, p + 8, 8)
                else -> size32
            }
            if (size < 8 || p + size > to) throw IllegalArgumentException("bad box '$type' at $p")
            out += Box(type, p, size.toInt())
            p += size.toInt()
        }
        return out
    }

    /** Length of a null-terminated string starting at from (terminator included), null if unterminated. */
    private fun zLength(data: ByteArray, from: Int, to: Int): Int? {
        var p = from
        while (p < to) {
            if (data[p] == 0.toByte()) return p - from + 1
            p++
        }
        return null
    }

    private fun wrapBox(type: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeU32(out, (8 + body.size).toLong())
        out.write(typeBytes(type))
        out.write(body)
        return out.toByteArray()
    }

    // ── top-level strip ───────────────────────────────────────────────────────

    private fun strip(data: ByteArray): ByteArray? {
        val topLevel = parseBoxes(data, 0, data.size)
        val ftyp = topLevel.firstOrNull { it.type == "ftyp" } ?: return null
        val mdat = topLevel.firstOrNull { it.type == "mdat" }
        val meta = topLevel.firstOrNull { it.type == "meta" } ?: return null
        // `meta` is a FullBox: 8-byte header + 4 bytes version/flags.
        val metaChildren = parseBoxes(data, meta.start + 12, meta.end)
        val iinf = metaChildren.firstOrNull { it.type == "iinf" } ?: return null
        val iloc = metaChildren.firstOrNull { it.type == "iloc" } ?: return null
        val pitm = metaChildren.firstOrNull { it.type == "pitm" }
        val idat = metaChildren.firstOrNull { it.type == "idat" }
        // Fail closed on any `meta` child this stripper doesn't specifically
        // understand — e.g. a vendor `udta`/location box sitting directly
        // under `meta` rather than wrapped in an `infe` item. Silently passing
        // an unrecognized box through would be exactly the kind of leak this
        // class exists to prevent.
        metaChildren.forEach { child ->
            if (child.type !in REWRITTEN_META_CHILDREN &&
                child.type !in PASSTHROUGH_META_CHILDREN &&
                child.type !in DROPPED_META_CHILDREN
            ) {
                return null
            }
        }

        val mdatPayloadStart = mdat?.let { it.start + 8L } ?: -1L
        val mdatPayloadEnd = mdat?.let { it.end.toLong() } ?: -1L
        val idatSize = idat?.let { (it.end - it.start - 8).toLong() } ?: 0L
        val idatPayloadStart = idat?.let { it.start + 8 } ?: 0

        // ── items (iinf) ──
        val items = parseIinf(data, iinf) ?: return null
        val removedIds = items.filter { it.isMetadata }.map { it.id }.toSet()
        if (pitm != null) {
            val pitmId = parsePitm(data, pitm) ?: return null
            if (pitmId in removedIds) return null
        }

        // ── locations (iloc) ──
        val parsedIloc = parseIloc(data, iloc, idatSize, mdatPayloadStart) ?: return null

        // Split kept extents into mdat (file offsets) and idat (idat-relative).
        val keptMdat = mutableListOf<Extent>()
        val keptIdat = mutableListOf<Extent>()
        for (item in parsedIloc.items) {
            if (item.id in removedIds) continue
            for (extent in item.extents) {
                if (extent.length > Int.MAX_VALUE) return null
                when (extent.kind) {
                    ExtentKind.MDAT -> {
                        if (mdat == null) return null
                        if (extent.offset < mdatPayloadStart || extent.offset + extent.length > mdatPayloadEnd) return null
                        keptMdat += extent
                    }
                    ExtentKind.IDAT -> {
                        if (idat == null) return null
                        if (extent.offset + extent.length > idatSize) return null
                        keptIdat += extent
                    }
                }
            }
        }

        // Compact mdat: concatenate kept extents in offset order, remember the
        // old→new offset mapping. iloc mdat extents are ABSOLUTE file offsets,
        // so the remap stores the new absolute position (new mdat payload sits
        // directly after ftyp: ftyp.size + 8).
        val newMdatPayloadStart = (ftyp.size + 8).toLong()
        val mdatRemap = HashMap<Long, Long>()
        val mdatPayload = ByteArrayOutputStream()
        var cursor = 0L
        for (extent in keptMdat.sortedBy { it.offset }) {
            mdatRemap[extent.offset] = newMdatPayloadStart + cursor
            mdatPayload.write(data, extent.offset.toInt(), extent.length.toInt())
            cursor += extent.length
        }
        val mdatOut = mdat?.let { wrapBox("mdat", mdatPayload.toByteArray()) }

        // Rebuild idat from the kept idat-relative extents.
        val idatRemap = HashMap<Long, Long>()
        val idatPayload = ByteArrayOutputStream()
        var idatCursor = 0L
        for (extent in keptIdat.sortedBy { it.offset }) {
            idatRemap[extent.offset] = idatCursor
            idatPayload.write(data, idatPayloadStart + extent.offset.toInt(), extent.length.toInt())
            idatCursor += extent.length
        }
        val idatOut = if (idat != null && keptIdat.isNotEmpty()) wrapBox("idat", idatPayload.toByteArray()) else null

        // ── rewrite meta children, preserving their original order ──
        val childBytes = mutableListOf<ByteArray>()
        for (child in metaChildren) {
            when (child.type) {
                "iinf" -> childBytes += writeIinf(data, child, items, removedIds)
                "iprp" -> childBytes += writeIprp(data, child, removedIds)
                "iloc" -> childBytes += writeIloc(data, child, parsedIloc, removedIds, mdatRemap, idatRemap)
                "iref" -> writeIref(data, child, removedIds)?.let { childBytes += it }
                "idat" -> idatOut?.let { childBytes += it }
                in PASSTHROUGH_META_CHILDREN -> childBytes += data.copyOfRange(child.start, child.end)
                in DROPPED_META_CHILDREN -> Unit // padding, carries no information — omit it
                else -> return null // guarded above; unreachable, but never emit the unknown box
            }
        }

        val metaOut = ByteArrayOutputStream()
        writeU32(metaOut, (12 + childBytes.sumOf { it.size }).toLong())
        metaOut.write(typeBytes("meta"))
        metaOut.write(data, meta.start + 8, 4) // version/flags
        for (child in childBytes) metaOut.write(child)

        val out = ByteArrayOutputStream()
        out.write(data, ftyp.start, ftyp.size)
        mdatOut?.let { out.write(it) }
        out.write(metaOut.toByteArray())
        val result = out.toByteArray()

        // Re-parse the bytes we are about to return and confirm, independently
        // of whatever logic built them, that no metadata item and no
        // unrecognized `meta` box survived. A bug in the write path above
        // fails the upload here instead of shipping a file that looks right.
        if (!verifyStripped(result)) return null
        return result
    }

    /**
     * Re-parses [result] with the same reader used on the input and checks
     * that every surviving `infe` item is a known image item type and that
     * every `meta` child is one this stripper understands. Returns false on
     * anything unexpected, including a parse failure of our own output.
     */
    private fun verifyStripped(result: ByteArray): Boolean = try {
        val top = parseBoxes(result, 0, result.size)
        val ftyp = top.firstOrNull { it.type == "ftyp" }
        val meta = top.firstOrNull { it.type == "meta" }
        if (ftyp == null || meta == null) {
            false
        } else if (top.any { it.type !in setOf("ftyp", "mdat", "meta") }) {
            false
        } else {
            val metaChildren = parseBoxes(result, meta.start + 12, meta.end)
            val knownChild = metaChildren.all {
                it.type in REWRITTEN_META_CHILDREN || it.type in PASSTHROUGH_META_CHILDREN
            }
            val iinf = metaChildren.firstOrNull { it.type == "iinf" }
            val itemsClean = iinf != null && parseIinf(result, iinf)?.none { it.isMetadata } == true
            knownChild && itemsClean
        }
    } catch (_: Exception) {
        false
    }

    // ── iinf / infe ───────────────────────────────────────────────────────────

    private fun parseIinf(data: ByteArray, box: Box): List<ItemInfo>? {
        val version = data[box.start + 8].toInt() and 0xFF
        val preferredWidth = if (version >= 1) 4 else 2
        for (width in listOf(preferredWidth, if (preferredWidth == 2) 4 else 2)) {
            val countPos = box.start + 12
            val count = uN(data, countPos, width).toInt()
            var p = countPos + width
            val entries = mutableListOf<ItemInfo>()
            while (p < box.end) {
                val infe = parseBoxes(data, p, box.end).firstOrNull() ?: return null
                if (infe.type != "infe") return null
                val info = parseInfe(data, infe) ?: return null
                entries += info
                p = infe.end
            }
            if (p == box.end && entries.size == count) return entries
        }
        return null
    }

    private fun parseInfe(data: ByteArray, box: Box): ItemInfo? {
        val version = data[box.start + 8].toInt() and 0xFF
        var p = box.start + 12 // fullbox body (8-byte header + 4 version/flags)
        val id: Int
        when (version) {
            1, 2 -> { id = u16(data, p); p += 2 }
            3 -> { id = uN(data, p, 4).toInt(); p += 4 }
            else -> return null
        }
        p += 2 // item_protection_index
        var itemType = ""
        var contentType = ""
        when (version) {
            1 -> {
                val ctLen = zLength(data, p, box.end) ?: return null
                contentType = str(data, p, ctLen - 1)
                p += ctLen
                if (p + 4 > box.end) return null
                itemType = str(data, p, 4)
                p += 4
            }
            2, 3 -> {
                if (p + 4 > box.end) return null
                itemType = str(data, p, 4)
                p += 4
                val nameLen = zLength(data, p, box.end) ?: return null
                p += nameLen
                if (p < box.end) { // content_type is optional in practice
                    val ctLen = zLength(data, p, box.end) ?: return null
                    contentType = str(data, p, ctLen - 1)
                    p += ctLen
                }
            }
        }
        // Allow-list: an item survives only if its type is a known image/derived-
        // image type AND (when a content_type is actually present) that
        // content_type says image/video/audio. Anything not on the allow-list —
        // a known metadata type, or a type this stripper has simply never heard
        // of — is removed. See the class doc for why this is inverted from a
        // metadata block-list.
        val isMetadata = itemType.lowercase() !in KNOWN_IMAGE_ITEM_TYPES ||
            (contentType.isNotBlank() &&
                MEDIA_CONTENT_PREFIXES.none { contentType.lowercase().startsWith(it) })
        return ItemInfo(id, itemType, contentType, box, isMetadata)
    }

    private fun writeIinf(data: ByteArray, box: Box, items: List<ItemInfo>, removedIds: Set<Int>): ByteArray {
        val version = data[box.start + 8].toInt() and 0xFF
        val preferredWidth = if (version >= 1) 4 else 2
        for (width in listOf(preferredWidth, if (preferredWidth == 2) 4 else 2)) {
            val countPos = box.start + 12
            if (uN(data, countPos, width).toInt() == items.size) {
                val body = ByteArrayOutputStream()
                body.write(data, box.start + 8, countPos - (box.start + 8)) // version/flags
                writeCount(body, items.count { it.id !in removedIds }, width)
                for (item in items) {
                    if (item.id in removedIds) continue
                    body.write(data.copyOfRange(item.raw.start, item.raw.end))
                }
                return wrapBox("iinf", body.toByteArray())
            }
        }
        throw IllegalArgumentException("iinf count width not resolvable")
    }

    private fun parsePitm(data: ByteArray, box: Box): Int? {
        val version = data[box.start + 8].toInt() and 0xFF
        val idPos = box.start + 12
        return if (version >= 1) uN(data, idPos, 4).toInt() else u16(data, idPos)
    }

    // ── iloc ──────────────────────────────────────────────────────────────────

    private fun parseIloc(
        data: ByteArray,
        box: Box,
        idatSize: Long,
        mdatPayloadStart: Long,
    ): ParsedIloc? {
        val version = data[box.start + 8].toInt() and 0xFF
        val countPos = box.start + 12 + sizeBytesLen(version)
        for (width in listOf(2, 4)) {
            tryParseIlocItems(data, box, version, countPos, width, idatSize, mdatPayloadStart)?.let { return it }
        }
        return null
    }

    private fun tryParseIlocItems(
        data: ByteArray,
        box: Box,
        version: Int,
        countPos: Int,
        countWidth: Int,
        idatSize: Long,
        mdatPayloadStart: Long,
    ): ParsedIloc? {
        val b0 = data[box.start + 12].toInt() and 0xFF
        val offsetSize = b0 ushr 4
        val lengthSize = b0 and 0x0F
        var baseSize = 0
        var indexSize = 0
        if (version >= 1) {
            val b1 = data[box.start + 13].toInt() and 0xFF
            baseSize = b1 ushr 4
            indexSize = b1 and 0x0F
        }
        if (offsetSize !in 1..8 || lengthSize !in 1..8) return null
        val idWidth = if (version >= 2) 4 else 2
        val driWidth = if (version >= 1) 4 else 2
        val count = uN(data, countPos, countWidth).toInt()

        var p = countPos + countWidth
        val items = mutableListOf<IlocItem>()
        while (p < box.end) {
            val id = uN(data, p, idWidth).toInt()
            p += idWidth
            val dri = uN(data, p, driWidth)
            p += driWidth
            val base = if (baseSize > 0) uN(data, p, baseSize) else 0L
            p += baseSize
            val extentCount = u16(data, p)
            p += 2
            val extents = mutableListOf<Extent>()
            for (i in 0 until extentCount) {
                val off = uN(data, p, offsetSize)
                p += offsetSize
                val len = uN(data, p, lengthSize)
                p += lengthSize
                p += indexSize
                // Idat-relative extents start near 0 and fit inside the idat
                // payload; everything else is an absolute file offset into mdat.
                val kind = if (idatSize > 0 && off + len <= idatSize && off < mdatPayloadStart) {
                    ExtentKind.IDAT
                } else {
                    ExtentKind.MDAT
                }
                extents += Extent(off, len, kind)
            }
            items += IlocItem(id, dri, base, extents)
        }
        if (p != box.end || items.size != count) return null
        return ParsedIloc(items, countWidth, idWidth, driWidth, offsetSize, lengthSize, baseSize)
    }

    private fun sizeBytesLen(version: Int): Int = if (version == 0) 1 else 2

    private fun writeIloc(
        data: ByteArray,
        box: Box,
        parsed: ParsedIloc,
        removedIds: Set<Int>,
        mdatRemap: Map<Long, Long>,
        idatRemap: Map<Long, Long>,
    ): ByteArray {
        val version = data[box.start + 8].toInt() and 0xFF
        val countPos = box.start + 12 + sizeBytesLen(version)
        val body = ByteArrayOutputStream()
        body.write(data, box.start + 8, countPos - (box.start + 8)) // version/flags + size bytes
        writeCount(body, parsed.items.count { it.id !in removedIds }, parsed.countWidth)
        for (item in parsed.items) {
            if (item.id in removedIds) continue
            writeN(body, item.id.toLong(), parsed.idWidth)
            writeN(body, item.dataReferenceIndex, parsed.driWidth)
            writeN(body, item.baseOffset, parsed.baseSize)
            val keptExtents = item.extents.map { extent ->
                val newOffset = when (extent.kind) {
                    ExtentKind.MDAT -> mdatRemap[extent.offset] ?: throw IllegalArgumentException("mdat extent lost")
                    ExtentKind.IDAT -> idatRemap[extent.offset] ?: throw IllegalArgumentException("idat extent lost")
                }
                Extent(newOffset, extent.length, extent.kind)
            }
            writeU16(body, keptExtents.size)
            for (extent in keptExtents) {
                writeN(body, extent.offset, parsed.offsetSize)
                writeN(body, extent.length, parsed.lengthSize)
            }
        }
        return wrapBox("iloc", body.toByteArray())
    }

    // ── iprp / ipma ───────────────────────────────────────────────────────────

    private fun writeIprp(data: ByteArray, box: Box, removedIds: Set<Int>): ByteArray {
        val children = parseBoxes(data, box.start + 8, box.end)
        val body = ByteArrayOutputStream()
        for (child in children) {
            val bytes = if (child.type == "ipma") writeIpma(data, child, removedIds)
            else data.copyOfRange(child.start, child.end)
            body.write(bytes)
        }
        return wrapBox("iprp", body.toByteArray())
    }

    private fun writeIpma(data: ByteArray, box: Box, removedIds: Set<Int>): ByteArray {
        // Entries are self-delimiting: item_ID(u16) + assignment_count(u8) + mapping bytes.
        for (width in listOf(2, 4)) {
            val countPos = box.start + 12
            val count = uN(data, countPos, width).toInt()
            val entries = mutableListOf<Triple<Int, Int, Int>>() // id, raw start, raw end
            var q = countPos + width
            while (q < box.end) {
                val id = u16(data, q)
                val n = data[q + 2].toInt() and 0xFF
                val entryEnd = q + 3 + n
                if (entryEnd > box.end) break
                entries += Triple(id, q, entryEnd)
                q = entryEnd
            }
            if (q == box.end && entries.size == count) {
                val body = ByteArrayOutputStream()
                body.write(data, box.start + 8, countPos - (box.start + 8)) // version/flags
                writeCount(body, entries.count { it.first !in removedIds }, width)
                for (entry in entries) {
                    if (entry.first in removedIds) continue
                    body.write(data.copyOfRange(entry.second, entry.third))
                }
                return wrapBox("ipma", body.toByteArray())
            }
        }
        throw IllegalArgumentException("ipma count width not resolvable")
    }

    // ── iref ──────────────────────────────────────────────────────────────────

    private fun writeIref(data: ByteArray, box: Box, removedIds: Set<Int>): ByteArray? {
        val version = data[box.start + 8].toInt() and 0xFF
        val width = if (version >= 1) 4 else 2
        val children = parseBoxes(data, box.start + 12, box.end) // iref is a FullBox; children follow version/flags
        val body = ByteArrayOutputStream()
        body.write(data, box.start + 8, 4) // version/flags
        var kept = 0
        for (child in children) {
            var p = child.start + 8
            if (p + width + 2 > child.end) return null
            val from = uN(data, p, width)
            p += width
            val refCount = u16(data, p)
            p += 2
            if (p + refCount * width > child.end) return null
            val toIds = LongArray(refCount) { i -> uN(data, p + i * width, width) }
            if (from.toInt() in removedIds) continue
            val keptTo = toIds.filter { it.toInt() !in removedIds }
            if (keptTo.isEmpty()) continue
            val childBody = ByteArrayOutputStream()
            writeN(childBody, from, width)
            writeU16(childBody, keptTo.size)
            for (id in keptTo) writeN(childBody, id, width)
            body.write(wrapBox(child.type, childBody.toByteArray()))
            kept++
        }
        if (kept == 0) return null
        return wrapBox("iref", body.toByteArray())
    }
}
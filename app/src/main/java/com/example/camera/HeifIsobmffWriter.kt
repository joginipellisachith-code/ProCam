package com.example.camera

import android.os.Build
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Standards-compliant ISO/IEC 23008-12 HEIF (.heic) ISOBMFF container writer.
 *
 * Writes:
 *  - `ftyp`: major brand `heic` + compatible brands `mif1`, `miaf`, `heic`, `heix`
 *  - Primary item (`hvc1`): 10-bit HEVC Main10 (`hvcC`, `ispe`, `pixi` 10-10-10, `irot`)
 *  - Display P3 `colr` (`nclx`: primaries=12, transfer=13, matrix=1, fullRange=1)
 *  - Auxiliary HDR Gain Map item (`hvc1` hidden, `auxC = urn:com:apple:photo:2020:aux:hdrgainmap`, `auxl` ref)
 *  - ISO 21496-1 / HDR Gain Map XMP metadata (`mime` `application/rdf+xml`, `cdsc` ref)
 *  - Complete TIFF EXIF metadata item (`Exif`, `cdsc` ref) with Orientation, ExposureTime, ISO, FocalLength & FNumber
 */
object HeifIsobmffWriter {

    const val BT709_SRGB_PRIMARIES = 1        // Rec. 709 / sRGB (natural accurate color on AMOLED)
    const val DISPLAY_P3_PRIMARIES = 12       // SMPTE EG 432-1 / Display P3
    const val SRGB_P3_TRANSFER = 13           // IEC 61966-2-1 (sRGB)
    const val MATRIX_BT709 = 1                // Rec. 709 matrix
    const val GAINMAP_AUX_URN = "urn:com:apple:photo:2020:aux:hdrgainmap"

    data class EncodedHevcImage(
        val width: Int,
        val height: Int,
        val is10Bit: Boolean,
        val csd0AnnexB: ByteArray,
        val frameAnnexB: ByteArray
    )

    data class HeifBuildInput(
        val primary: EncodedHevcImage,
        val gainmap: EncodedHevcImage?,
        val gainmapMaxLog2: Float,
        val metadata: HdrMultiFrameProcessor.CaptureExifMetadata
    )

    /**
     * Assembles a complete `.heic` byte stream ready to persist to MediaStore.
     * Returns null only if parameter sets (VPS/SPS/PPS) cannot be extracted from the HEVC bitstream.
     */
    fun buildHeicContainer(input: HeifBuildInput): ByteArray? {
        val primaryHvcc = buildHvccBoxPayload(
            csdAnnexB = input.primary.csd0AnnexB,
            frameAnnexB = input.primary.frameAnnexB,
            is10Bit = input.primary.is10Bit
        ) ?: return null
        val primaryVcl = annexBToLengthPrefixedVcl(input.primary.frameAnnexB)
        if (primaryVcl.isEmpty()) return null

        val gainmapHvcc = input.gainmap?.let { gm ->
            buildHvccBoxPayload(gm.csd0AnnexB, gm.frameAnnexB, is10Bit = false)
        }
        val gainmapVcl = input.gainmap?.let { annexBToLengthPrefixedVcl(it.frameAnnexB) }
            ?.takeIf { it.isNotEmpty() && gainmapHvcc != null }

        val exifPayload = buildExifItemPayload(input.metadata)
        val xmpPayload = buildHdrGainmapXmp(input.gainmapMaxLog2)

        val ftypBox = buildFtypBox()

        // Item IDs:
        // 1 = Primary 10-bit HEVC image
        // 2 = Auxiliary HDR Gainmap image (optional)
        // 3 = Exif TIFF metadata item
        // 4 = ISO 21496-1 / HDR Gainmap XMP metadata item
        val hasGainmap = gainmapVcl != null && gainmapHvcc != null && input.gainmap != null
        val itemPayloads = mutableListOf<Pair<Int, ByteArray>>()
        itemPayloads.add(1 to primaryVcl)
        if (hasGainmap) {
            itemPayloads.add(2 to gainmapVcl!!)
        }
        itemPayloads.add(3 to exifPayload)
        itemPayloads.add(4 to xmpPayload)

        // Two-pass iloc resolution so every byte offset into mdat is exact
        val placeholderOffsets = itemPayloads.associate { (id, _) -> id to 0 }
        val metaPass1 = buildMetaBox(
            input = input,
            primaryHvcc = primaryHvcc,
            gainmapHvcc = if (hasGainmap) gainmapHvcc else null,
            itemLengths = itemPayloads.associate { (id, bytes) -> id to bytes.size },
            itemOffsets = placeholderOffsets
        )

        val mdatDataStart = ftypBox.size + metaPass1.size + 8
        val realOffsets = mutableMapOf<Int, Int>()
        var cursor = mdatDataStart
        for ((id, bytes) in itemPayloads) {
            realOffsets[id] = cursor
            cursor += bytes.size
        }

        val metaPass2 = buildMetaBox(
            input = input,
            primaryHvcc = primaryHvcc,
            gainmapHvcc = if (hasGainmap) gainmapHvcc else null,
            itemLengths = itemPayloads.associate { (id, bytes) -> id to bytes.size },
            itemOffsets = realOffsets
        )
        require(metaPass1.size == metaPass2.size) { "HEIF meta box size changed between passes" }

        val mdatContent = ByteArrayOutputStream(cursor - mdatDataStart)
        for ((_, bytes) in itemPayloads) {
            mdatContent.write(bytes)
        }
        val mdatBox = wrapBox("mdat", mdatContent.toByteArray())

        return ByteArrayOutputStream(ftypBox.size + metaPass2.size + mdatBox.size).apply {
            write(ftypBox)
            write(metaPass2)
            write(mdatBox)
        }.toByteArray()
    }

    /**
     * Builds the `ftyp` box with major brand `heic` and compatible brands `mif1`, `miaf`, `heic`, `heix`.
     */
    internal fun buildFtypBox(): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            writeFourCc("heic") // major_brand
            writeUint32(0)      // minor_version
            writeFourCc("mif1")
            writeFourCc("miaf")
            writeFourCc("heic")
            writeFourCc("heix")
        }.toByteArray()
        return wrapBox("ftyp", payload)
    }

    /**
     * Builds Display P3 NCLX `colr` box:
     * colour_primaries = 12 (Display P3 / SMPTE EG 432-1), transfer_characteristics = 13 (sRGB/P3),
     * matrix_coefficients = 1 (BT.709), full_range_flag = 1.
     */
    internal fun buildDisplayP3ColrBox(
        primaries: Int = DISPLAY_P3_PRIMARIES,
        transfer: Int = SRGB_P3_TRANSFER,
        matrix: Int = MATRIX_BT709,
        fullRange: Boolean = true
    ): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            writeFourCc("nclx")
            writeUint16(primaries)
            writeUint16(transfer)
            writeUint16(matrix)
            write(if (fullRange) 0x80 else 0x00)
        }.toByteArray()
        return wrapBox("colr", payload)
    }

    /**
     * Builds a `colr` (`prof`) box containing an embedded, standards-compliant ICC v2.1
     * Apple Display P3 RGB matrix profile (D65 white point, Bradford-adapted Display P3 primaries,
     * sRGB transfer curves) so iOS Photos, Android Gallery, and desktop editors render wide-gamut
     * wood tones and foliage accurately.
     */
    internal fun buildDisplayP3ProfColrBox(): ByteArray {
        val icc = buildDisplayP3IccProfile()
        val payload = ByteArrayOutputStream(4 + icc.size).apply {
            writeFourCc("prof")
            write(icc)
        }.toByteArray()
        return wrapBox("colr", payload)
    }

    /**
     * Generates a compact, valid ICC v2.4.0 Display P3 RGB matrix profile (548 bytes):
     *  - Profile connection space: D50 XYZ
     *  - `wtpt`: D65 media white point (0.95047, 1.00000, 1.08883)
     *  - `rXYZ`: Bradford-adapted Display P3 Red   (0.51512, 0.24120, -0.00105)
     *  - `gXYZ`: Bradford-adapted Display P3 Green (0.29198, 0.69225,  0.04189)
     *  - `bXYZ`: Bradford-adapted Display P3 Blue  (0.15710, 0.06657,  0.78407)
     *  - `rTRC`/`gTRC`/`bTRC`: parametricType (function 3) exact sRGB transfer curve
     */
    internal fun buildDisplayP3IccProfile(): ByteArray {
        fun s15Fixed16(v: Double): Int = (v * 65536.0).roundToInt()

        fun xyzTag(x: Double, y: Double, z: Double): ByteArray {
            return ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
                .put("XYZ ".toByteArray(StandardCharsets.US_ASCII))
                .putInt(0)
                .putInt(s15Fixed16(x))
                .putInt(s15Fixed16(y))
                .putInt(s15Fixed16(z))
                .array()
        }

        // Exact sRGB parametric curve (`para`, function type 3: Y = (aX + b)^g for X >= d else cX)
        fun srgbParaTag(): ByteArray {
            return ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
                .put("para".toByteArray(StandardCharsets.US_ASCII))
                .putInt(0)
                .putShort(3) // function type 3
                .putShort(0)
                .putInt(s15Fixed16(2.4))
                .putInt(s15Fixed16(1.0 / 1.055))
                .putInt(s15Fixed16(0.055 / 1.055))
                .putInt(s15Fixed16(1.0 / 12.92))
                .putInt(s15Fixed16(0.04045))
                .array()
        }

        fun mlucTag(ascii: String): ByteArray {
            val utf16Be = ascii.toByteArray(StandardCharsets.UTF_16BE)
            val total = 16 + 12 + utf16Be.size // header(16) + 1 record(12) + UTF-16BE string
            val padded = (total + 3) and 3.inv()
            return ByteBuffer.allocate(padded).order(ByteOrder.BIG_ENDIAN)
                .put("mluc".toByteArray(StandardCharsets.US_ASCII))
                .putInt(0)
                .putInt(1)             // number of records = 1
                .putInt(12)            // record size = 12
                .put("enUS".toByteArray(StandardCharsets.US_ASCII))
                .putInt(utf16Be.size)  // string length in bytes
                .putInt(28)            // offset from start of tag
                .put(utf16Be)
                .array()
        }

        val descBytes = mlucTag("Display P3")
        val cprtBytes = mlucTag("Optix Raw Display P3")
        val wtptBytes = xyzTag(0.950455, 1.0, 1.089050)
        val rXyzBytes = xyzTag(0.515121, 0.241196, -0.001053)
        val gXyzBytes = xyzTag(0.291977, 0.692245, 0.041885)
        val bXyzBytes = xyzTag(0.157104, 0.066574, 0.784073)
        val trcBytes = srgbParaTag()

        // 9 tags: desc, cprt, wtpt, rXYZ, gXYZ, bXYZ, rTRC, gTRC, bTRC (TRC data shared!)
        val tagCount = 9
        val headerSize = 128
        val tagTableSize = 4 + tagCount * 12
        val dataStart = headerSize + tagTableSize

        val offDesc = dataStart
        val offCprt = offDesc + descBytes.size
        val offWtpt = offCprt + cprtBytes.size
        val offRXyz = offWtpt + wtptBytes.size
        val offGXyz = offRXyz + rXyzBytes.size
        val offBXyz = offGXyz + gXyzBytes.size
        val offTrc = offBXyz + bXyzBytes.size
        val totalSize = offTrc + trcBytes.size

        val bb = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN)
        // ICC Header (128 bytes)
        bb.putInt(totalSize)                                         // 0: profile size
        bb.put("APPL".toByteArray(StandardCharsets.US_ASCII))        // 4: preferred CMM
        bb.putInt(0x04300000)                                        // 8: ICC v4.3.0 (mluc + para TRC)
        bb.put("mntr".toByteArray(StandardCharsets.US_ASCII))        // 12: Display device class
        bb.put("RGB ".toByteArray(StandardCharsets.US_ASCII))        // 16: Color space RGB
        bb.put("XYZ ".toByteArray(StandardCharsets.US_ASCII))        // 20: PCS XYZ
        // 24..35: date/time (2025-01-01 00:00:00)
        bb.putShort(2025); bb.putShort(1); bb.putShort(1)
        bb.putShort(0); bb.putShort(0); bb.putShort(0)
        bb.put("acsp".toByteArray(StandardCharsets.US_ASCII))        // 36: profile file signature
        bb.put("APPL".toByteArray(StandardCharsets.US_ASCII))        // 40: primary platform
        bb.putInt(0)                                                 // 44: profile flags
        bb.putInt(0)                                                 // 48: device manufacturer
        bb.putInt(0)                                                 // 52: device model
        bb.putLong(0L)                                               // 56: device attributes
        bb.putInt(0)                                                 // 64: perceptual rendering intent
        // 68..79: PCS D50 illuminant (0.9642, 1.0000, 0.8249)
        bb.putInt(s15Fixed16(0.964203))
        bb.putInt(s15Fixed16(1.0))
        bb.putInt(s15Fixed16(0.824905))
        bb.put("OPTX".toByteArray(StandardCharsets.US_ASCII))        // 80: creator
        bb.position(headerSize)

        // Tag Table
        bb.putInt(tagCount)
        fun putTag(sig: String, offset: Int, size: Int) {
            bb.put(sig.toByteArray(StandardCharsets.US_ASCII))
            bb.putInt(offset)
            bb.putInt(size)
        }
        putTag("desc", offDesc, descBytes.size)
        putTag("cprt", offCprt, cprtBytes.size)
        putTag("wtpt", offWtpt, wtptBytes.size)
        putTag("rXYZ", offRXyz, rXyzBytes.size)
        putTag("gXYZ", offGXyz, gXyzBytes.size)
        putTag("bXYZ", offBXyz, bXyzBytes.size)
        putTag("rTRC", offTrc, trcBytes.size)
        putTag("gTRC", offTrc, trcBytes.size)
        putTag("bTRC", offTrc, trcBytes.size)

        // Tag Data
        bb.position(offDesc); bb.put(descBytes)
        bb.position(offCprt); bb.put(cprtBytes)
        bb.position(offWtpt); bb.put(wtptBytes)
        bb.position(offRXyz); bb.put(rXyzBytes)
        bb.position(offGXyz); bb.put(gXyzBytes)
        bb.position(offBXyz); bb.put(bXyzBytes)
        bb.position(offTrc); bb.put(trcBytes)

        return bb.array()
    }

    private fun buildMetaBox(
        input: HeifBuildInput,
        primaryHvcc: ByteArray,
        gainmapHvcc: ByteArray?,
        itemLengths: Map<Int, Int>,
        itemOffsets: Map<Int, Int>
    ): ByteArray {
        val hasGainmap = gainmapHvcc != null && input.gainmap != null
        val hdlr = buildHdlrBox()
        val pitm = buildPitmBox(primaryItemId = 1)
        val iinf = buildIinfBox(hasGainmap = hasGainmap)
        val iref = buildIrefBox(hasGainmap = hasGainmap)
        val iprp = buildIprpBox(
            input = input,
            primaryHvcc = primaryHvcc,
            gainmapHvcc = gainmapHvcc
        )
        val iloc = buildIlocBox(itemLengths = itemLengths, itemOffsets = itemOffsets)

        val children = ByteArrayOutputStream().apply {
            write(hdlr)
            write(pitm)
            write(iinf)
            write(iref)
            write(iprp)
            write(iloc)
        }.toByteArray()
        return wrapFullBox("meta", version = 0, flags = 0, payload = children)
    }

    private fun buildHdlrBox(): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            writeUint32(0)      // pre_defined
            writeFourCc("pict") // handler_type
            writeUint32(0); writeUint32(0); writeUint32(0) // reserved[3]
            write(0)            // empty null-terminated name
        }.toByteArray()
        return wrapFullBox("hdlr", version = 0, flags = 0, payload = payload)
    }

    private fun buildPitmBox(primaryItemId: Int): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            writeUint16(primaryItemId)
        }.toByteArray()
        return wrapFullBox("pitm", version = 0, flags = 0, payload = payload)
    }

    private fun buildIinfBox(hasGainmap: Boolean): ByteArray {
        val entries = mutableListOf<ByteArray>()
        entries.add(buildInfeBox(itemId = 1, itemType = "hvc1", itemName = "", hidden = false))
        if (hasGainmap) {
            entries.add(buildInfeBox(itemId = 2, itemType = "hvc1", itemName = "", hidden = true))
        }
        entries.add(buildInfeBox(itemId = 3, itemType = "Exif", itemName = "", hidden = false))
        entries.add(
            buildInfeBox(
                itemId = 4,
                itemType = "mime",
                itemName = "",
                hidden = false,
                contentType = "application/rdf+xml"
            )
        )
        val payload = ByteArrayOutputStream().apply {
            writeUint16(entries.size)
            entries.forEach { write(it) }
        }.toByteArray()
        return wrapFullBox("iinf", version = 0, flags = 0, payload = payload)
    }

    private fun buildInfeBox(
        itemId: Int,
        itemType: String,
        itemName: String,
        hidden: Boolean,
        contentType: String? = null
    ): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            writeUint16(itemId)
            writeUint16(0) // item_protection_index
            writeFourCc(itemType)
            write(itemName.toByteArray(StandardCharsets.UTF_8))
            write(0)
            if (contentType != null) {
                write(contentType.toByteArray(StandardCharsets.UTF_8))
                write(0)
            }
        }.toByteArray()
        return wrapFullBox("infe", version = 2, flags = if (hidden) 1 else 0, payload = payload)
    }

    private fun buildIrefBox(hasGainmap: Boolean): ByteArray {
        val refs = ByteArrayOutputStream().apply {
            if (hasGainmap) {
                write(buildSingleItemRefBox("auxl", fromItemId = 2, toItemId = 1))
            }
            write(buildSingleItemRefBox("cdsc", fromItemId = 3, toItemId = 1)) // Exif -> Primary
            write(buildSingleItemRefBox("cdsc", fromItemId = 4, toItemId = 1)) // XMP -> Primary
        }.toByteArray()
        return wrapFullBox("iref", version = 0, flags = 0, payload = refs)
    }

    private fun buildSingleItemRefBox(refType: String, fromItemId: Int, toItemId: Int): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            writeUint16(fromItemId)
            writeUint16(1) // reference_count
            writeUint16(toItemId)
        }.toByteArray()
        return wrapBox(refType, payload)
    }

    private fun buildIprpBox(
        input: HeifBuildInput,
        primaryHvcc: ByteArray,
        gainmapHvcc: ByteArray?
    ): ByteArray {
        val props = mutableListOf<ByteArray>()
        fun addProp(box: ByteArray): Int {
            props.add(box)
            return props.size // 1-based property index
        }

        // Primary item properties
        val idxPrimaryHvcc = addProp(wrapBox("hvcC", primaryHvcc))
        val idxPrimaryIspe = addProp(buildIspeBox(input.primary.width, input.primary.height))
        val idxPrimaryPixi = addProp(
            buildPixiBox(
                if (input.primary.is10Bit) intArrayOf(10, 10, 10) else intArrayOf(8, 8, 8)
            )
        )
        val idxPrimaryColrNclx = addProp(buildDisplayP3ColrBox(primaries = DISPLAY_P3_PRIMARIES))
        val idxPrimaryColrProf = addProp(buildDisplayP3ProfColrBox())

        // HEIF irot angle is counter-clockwise in 90-degree increments
        val cwNorm = ((input.metadata.orientationDegrees % 360) + 360) % 360
        val ccwQuarterTurns = ((360 - cwNorm) % 360) / 90
        val idxIrot = if (ccwQuarterTurns != 0) addProp(buildIrotBox(ccwQuarterTurns)) else -1

        val primaryAssociations = mutableListOf(
            idxPrimaryHvcc to true,
            idxPrimaryIspe to false,
            idxPrimaryPixi to false,
            idxPrimaryColrNclx to false,
            idxPrimaryColrProf to false
        )
        if (idxIrot > 0) primaryAssociations.add(idxIrot to true)

        val itemAssociations = mutableListOf<Pair<Int, List<Pair<Int, Boolean>>>>()
        itemAssociations.add(1 to primaryAssociations)

        // Optional Auxiliary HDR Gainmap properties
        if (gainmapHvcc != null && input.gainmap != null) {
            val idxGmHvcc = addProp(wrapBox("hvcC", gainmapHvcc))
            val idxGmIspe = addProp(buildIspeBox(input.gainmap.width, input.gainmap.height))
            val idxGmPixi = addProp(buildPixiBox(intArrayOf(8)))
            val idxGmAuxC = addProp(buildAuxCBox(GAINMAP_AUX_URN))
            val gmAssoc = mutableListOf(
                idxGmHvcc to true,
                idxGmIspe to false,
                idxGmPixi to false,
                idxGmAuxC to true
            )
            if (idxIrot > 0) gmAssoc.add(idxIrot to true)
            itemAssociations.add(2 to gmAssoc)
        }

        val ipcoContent = ByteArrayOutputStream().apply {
            props.forEach { write(it) }
        }.toByteArray()
        val ipcoBox = wrapBox("ipco", ipcoContent)

        val ipmaPayload = ByteArrayOutputStream().apply {
            writeUint32(itemAssociations.size)
            for ((itemId, assocs) in itemAssociations) {
                writeUint16(itemId)
                write(assocs.size and 0xFF)
                for ((propIdx, essential) in assocs) {
                    val encoded = (if (essential) 0x80 else 0x00) or (propIdx and 0x7F)
                    write(encoded)
                }
            }
        }.toByteArray()
        val ipmaBox = wrapFullBox("ipma", version = 0, flags = 0, payload = ipmaPayload)

        val iprpContent = ByteArrayOutputStream().apply {
            write(ipcoBox)
            write(ipmaBox)
        }.toByteArray()
        return wrapBox("iprp", iprpContent)
    }

    private fun buildIspeBox(width: Int, height: Int): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            writeUint32(width)
            writeUint32(height)
        }.toByteArray()
        return wrapFullBox("ispe", version = 0, flags = 0, payload = payload)
    }

    private fun buildPixiBox(bitDepths: IntArray): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            write(bitDepths.size and 0xFF)
            for (d in bitDepths) write(d and 0xFF)
        }.toByteArray()
        return wrapFullBox("pixi", version = 0, flags = 0, payload = payload)
    }

    private fun buildIrotBox(ccwQuarterTurns: Int): ByteArray {
        return wrapBox("irot", byteArrayOf((ccwQuarterTurns and 0x03).toByte()))
    }

    private fun buildAuxCBox(urn: String): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            write(urn.toByteArray(StandardCharsets.UTF_8))
            write(0)
        }.toByteArray()
        return wrapFullBox("auxC", version = 0, flags = 0, payload = payload)
    }

    private fun buildIlocBox(
        itemLengths: Map<Int, Int>,
        itemOffsets: Map<Int, Int>
    ): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            write(0x44) // offset_size=4, length_size=4
            write(0x00) // base_offset_size=0, reserved=0
            writeUint16(itemLengths.size)
            for ((itemId, length) in itemLengths) {
                writeUint16(itemId)
                writeUint16(0) // data_reference_index = 0 (this file)
                writeUint16(1) // extent_count = 1
                writeUint32(itemOffsets[itemId] ?: 0)
                writeUint32(length)
            }
        }.toByteArray()
        return wrapFullBox("iloc", version = 0, flags = 0, payload = payload)
    }

    /**
     * Parses Annex-B VPS (32), SPS (33), and PPS (34) NAL units into an ISO/IEC 14496-15
     * `HEVCDecoderConfigurationRecord` (`hvcC` payload).
     */
    internal fun buildHvccBoxPayload(
        csdAnnexB: ByteArray,
        frameAnnexB: ByteArray,
        is10Bit: Boolean
    ): ByteArray? {
        val allNalus = splitAnnexBNalus(csdAnnexB) + splitAnnexBNalus(frameAnnexB)
        val vpsList = allNalus.filter { hevcNalType(it) == 32 }.distinctBy { it.contentHashCode() }
        val spsList = allNalus.filter { hevcNalType(it) == 33 }.distinctBy { it.contentHashCode() }
        val ppsList = allNalus.filter { hevcNalType(it) == 34 }.distinctBy { it.contentHashCode() }
        if (spsList.isEmpty() || ppsList.isEmpty()) return null

        val profileIdc = if (is10Bit) 2 else 1 // 2 = Main10, 1 = Main
        val bitDepthMinus8 = if (is10Bit) 2 else 0
        val levelIdc = if (is10Bit) 156 else 153 // Level 5.2 / 5.1

        val out = ByteArrayOutputStream()
        out.write(1) // configurationVersion = 1
        out.write(profileIdc and 0x1F) // general_profile_space=0, tier=0, profile_idc
        // general_profile_compatibility_flags (32 bits): set bit (31 - profileIdc)
        val compatFlags = 1 shl (31 - profileIdc)
        out.writeUint32(compatFlags)
        // general_constraint_indicator_flags (48 bits)
        out.write(ByteArray(6))
        out.write(levelIdc and 0xFF)
        out.writeUint16(0xF000) // min_spatial_segmentation_idc = 0
        out.write(0xFC)         // parallelismType = 0
        out.write(0xFC or 1)    // chromaFormat = 1 (4:2:0)
        out.write(0xF8 or (bitDepthMinus8 and 0x07)) // bitDepthLumaMinus8
        out.write(0xF8 or (bitDepthMinus8 and 0x07)) // bitDepthChromaMinus8
        out.writeUint16(0)      // avgFrameRate = 0
        out.write(0x0F)         // constantFrameRate=0, numTemporalLayers=1, temporalIdNested=1, lengthSizeMinusOne=3 (4 bytes)

        val arrays = mutableListOf<Pair<Int, List<ByteArray>>>()
        if (vpsList.isNotEmpty()) arrays.add(32 to vpsList)
        arrays.add(33 to spsList)
        arrays.add(34 to ppsList)

        out.write(arrays.size and 0xFF)
        for ((nalType, list) in arrays) {
            out.write(0x80 or (nalType and 0x3F)) // array_completeness = 1
            out.writeUint16(list.size)
            for (nal in list) {
                out.writeUint16(nal.size)
                out.write(nal)
            }
        }
        return out.toByteArray()
    }

    /**
     * Converts Annex-B HEVC frame bytes to 4-byte length-prefixed VCL NAL units for HEIF `mdat`.
     */
    internal fun annexBToLengthPrefixedVcl(annexB: ByteArray): ByteArray {
        val nalus = splitAnnexBNalus(annexB)
        val out = ByteArrayOutputStream(annexB.size)
        for (nal in nalus) {
            val type = hevcNalType(nal)
            // Skip parameter sets already placed inside hvcC
            if (type == 32 || type == 33 || type == 34) continue
            out.writeUint32(nal.size)
            out.write(nal)
        }
        return out.toByteArray()
    }

    internal fun splitAnnexBNalus(data: ByteArray): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        val n = data.size
        var i = 0
        fun findStartCode(from: Int): Pair<Int, Int>? {
            var p = from
            while (p + 2 < n) {
                if (data[p] == 0.toByte() && data[p + 1] == 0.toByte()) {
                    if (data[p + 2] == 1.toByte()) return p to 3
                    if (p + 3 < n && data[p + 2] == 0.toByte() && data[p + 3] == 1.toByte()) return p to 4
                }
                p++
            }
            return null
        }

        val first = findStartCode(0) ?: return emptyList()
        i = first.first + first.second
        while (i < n) {
            val next = findStartCode(i)
            val end = next?.first ?: n
            if (end > i) {
                result.add(data.copyOfRange(i, end))
            }
            if (next == null) break
            i = next.first + next.second
        }
        return result
    }

    private fun hevcNalType(nal: ByteArray): Int {
        if (nal.isEmpty()) return -1
        return (nal[0].toInt() ushr 1) and 0x3F
    }

    /**
     * Generates a complete Big-Endian TIFF EXIF block (prefixed with the 4-byte HEIF
     * `exif_tiff_header_offset = 0`) containing Make, Model, Orientation, DateTimeOriginal,
     * ExposureTime, FNumber, ISO, and FocalLength.
     */
    internal fun buildExifItemPayload(metadata: HdrMultiFrameProcessor.CaptureExifMetadata): ByteArray {
        val make = ((Build.MANUFACTURER ?: "Android").ifBlank { "Android" }) + "\u0000"
        val model = ((Build.MODEL ?: "ProCam").ifBlank { "ProCam" }) + "\u0000"
        val software = "Optix Raw HDR10\u0000"
        val dateStr = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
            .format(Date(metadata.timestampMs)) + "\u0000"

        val exifOrientation = when (((metadata.orientationDegrees % 360) + 360) % 360) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }

        // Big-endian TIFF payload builder
        val tiff = ByteArrayOutputStream()
        val dataArea = ByteArrayOutputStream()

        // Reserve header (8 bytes) + IFD0 (2 + 6*12 + 4 = 78 bytes) + ExifIFD (2 + 8*12 + 4 = 102 bytes)
        val ifd0Offset = 8
        val ifd0Count = 6
        val ifd0Size = 2 + ifd0Count * 12 + 4
        val exifIfdOffset = ifd0Offset + ifd0Size
        val exifIfdCount = 8
        val exifIfdSize = 2 + exifIfdCount * 12 + 4
        val dataStart = exifIfdOffset + exifIfdSize

        fun appendData(bytes: ByteArray): Int {
            val off = dataStart + dataArea.size()
            dataArea.write(bytes)
            if ((bytes.size and 1) == 1) dataArea.write(0) // word-align
            return off
        }

        fun appendRational(num: Long, den: Long): Int {
            val b = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                .putInt(num.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
                .putInt(den.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt())
                .array()
            return appendData(b)
        }

        val makeBytes = make.toByteArray(StandardCharsets.US_ASCII)
        val modelBytes = model.toByteArray(StandardCharsets.US_ASCII)
        val swBytes = software.toByteArray(StandardCharsets.US_ASCII)
        val dtBytes = dateStr.toByteArray(StandardCharsets.US_ASCII)

        val offMake = appendData(makeBytes)
        val offModel = appendData(modelBytes)
        val offSw = appendData(swBytes)
        val offDt = appendData(dtBytes)

        val expNum = if (metadata.exposureTimeNs > 0L) metadata.exposureTimeNs / 1000L else 10_000L
        val expDen = 1_000_000L
        val offExp = appendRational(expNum.coerceAtLeast(1L), expDen)

        val fNum = if (metadata.aperture > 0f) (metadata.aperture * 100f).roundToInt().toLong() else 180L
        val offFNum = appendRational(fNum, 100L)

        val focalNum = if (metadata.focalLengthMm > 0f) (metadata.focalLengthMm * 100f).roundToInt().toLong() else 540L
        val offFocal = appendRational(focalNum, 100L)

        // TIFF Header ("MM", 42, offset to IFD0 = 8)
        tiff.write(byteArrayOf('M'.code.toByte(), 'M'.code.toByte()))
        tiff.writeUint16(42)
        tiff.writeUint32(ifd0Offset)

        // IFD0 (tags sorted strictly ascending per TIFF 6.0 spec)
        tiff.writeUint16(ifd0Count)
        tiff.writeIfdEntry(0x010F, 2, makeBytes.size, offMake)       // Make (ASCII)
        tiff.writeIfdEntry(0x0110, 2, modelBytes.size, offModel)     // Model (ASCII)
        tiff.writeIfdShort(0x0112, exifOrientation)                  // Orientation (SHORT)
        tiff.writeIfdEntry(0x0131, 2, swBytes.size, offSw)           // Software (ASCII)
        tiff.writeIfdEntry(0x0132, 2, dtBytes.size, offDt)           // DateTime (ASCII)
        tiff.writeIfdEntry(0x8769, 4, 1, exifIfdOffset)              // ExifIFDPointer (LONG)
        tiff.writeUint32(0) // next IFD offset = 0

        // Exif SubIFD (tags sorted strictly ascending)
        tiff.writeUint16(exifIfdCount)
        tiff.writeIfdEntry(0x829A, 5, 1, offExp)                     // ExposureTime (RATIONAL)
        tiff.writeIfdEntry(0x829D, 5, 1, offFNum)                    // FNumber (RATIONAL)
        tiff.writeIfdShort(0x8827, metadata.iso.coerceIn(1, 65535))  // ISOSpeedRatings (SHORT)
        tiff.writeIfdEntry(0x9003, 2, dtBytes.size, offDt)           // DateTimeOriginal (ASCII)
        tiff.writeIfdEntry(0x9004, 2, dtBytes.size, offDt)           // DateTimeDigitized (ASCII)
        tiff.writeIfdEntry(0x920A, 5, 1, offFocal)                   // FocalLength (RATIONAL)
        tiff.writeIfdShort(0xA001, 0xFFFF)                           // ColorSpace = Uncalibrated (Display P3 ICC)
        tiff.writeIfdShort(0xA403, if (metadata.isAutoWhiteBalance) 0 else 1) // WhiteBalance
        tiff.writeUint32(0) // next IFD offset = 0

        tiff.write(dataArea.toByteArray())

        // HEIF Exif item format: 4-byte offset to TIFF header (0 = starts immediately after 4 bytes)
        return ByteArrayOutputStream(4 + tiff.size()).apply {
            writeUint32(0)
            write(tiff.toByteArray())
        }.toByteArray()
    }

    /**
     * ISO 21496-1 / Adobe HDR Gain Map XMP packet embedded alongside the auxiliary gainmap item.
     */
    internal fun buildHdrGainmapXmp(gainmapMaxLog2: Float): ByteArray {
        val maxStr = String.format(Locale.US, "%.4f", gainmapMaxLog2.coerceIn(1.0f, 4.0f))
        val xmp = """
            <?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                  xmlns:hdrgm="http://ns.adobe.com/hdr-gain-map/1.0/"
                  hdrgm:Version="1.0"
                  hdrgm:GainMapMin="0.0000"
                  hdrgm:GainMapMax="$maxStr"
                  hdrgm:Gamma="1.0000"
                  hdrgm:OffsetSDR="0.015625"
                  hdrgm:OffsetHDR="0.015625"
                  hdrgm:HDRCapacityMin="0.0000"
                  hdrgm:HDRCapacityMax="$maxStr"
                  hdrgm:BaseRenditionIsHDR="False" />
              </rdf:RDF>
            </x:xmpmeta>
            <?xpacket end="w"?>
        """.trimIndent()
        return xmp.toByteArray(StandardCharsets.UTF_8)
    }

    // --- ISOBMFF & TIFF Byte Helpers ---

    private fun wrapBox(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        return ByteArrayOutputStream(total).apply {
            writeUint32(total)
            writeFourCc(type)
            write(payload)
        }.toByteArray()
    }

    private fun wrapFullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray {
        val total = 12 + payload.size
        return ByteArrayOutputStream(total).apply {
            writeUint32(total)
            writeFourCc(type)
            write(version and 0xFF)
            write((flags ushr 16) and 0xFF)
            write((flags ushr 8) and 0xFF)
            write(flags and 0xFF)
            write(payload)
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeFourCc(cc: String) {
        val b = cc.toByteArray(StandardCharsets.US_ASCII)
        write(b, 0, 4)
    }

    private fun ByteArrayOutputStream.writeUint16(v: Int) {
        write((v ushr 8) and 0xFF)
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.writeUint32(v: Int) {
        write((v ushr 24) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 8) and 0xFF)
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.writeIfdEntry(tag: Int, type: Int, count: Int, valueOrOffset: Int) {
        writeUint16(tag)
        writeUint16(type)
        writeUint32(count)
        writeUint32(valueOrOffset)
    }

    private fun ByteArrayOutputStream.writeIfdShort(tag: Int, shortVal: Int) {
        writeUint16(tag)
        writeUint16(3) // TIFF SHORT
        writeUint32(1)
        writeUint16(shortVal)
        writeUint16(0) // 2-byte pad for 4-byte value field
    }
}

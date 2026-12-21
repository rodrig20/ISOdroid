package com.rodrig20.isodroid

import java.io.File

/**
 * Writes a small partitioned FAT32 disk image for UEFI removable-media boot.
 *
 * The image contains EFI/BOOT/BOOTX64.EFI and, optionally, an autoexec.ipxe
 * script. Everything is written as raw bytes, so no mkfs / loop device / kernel
 * filesystem support is needed on the phone. The image is deliberately tiny
 * (a few MiB); it is meant to hold an iPXE loader, not an OS installer.
 */
internal object Fat32ImageWriter {
    private const val SECTOR = 512
    private const val PART_START = 2048
    private const val RESERVED = 32
    private const val SPC = 1
    private const val END_OF_CHAIN = 0x0FFFFFFF
    private const val ATTR_DIRECTORY = 0x10
    private const val ATTR_ARCHIVE = 0x20
    private const val ATTR_VOLUME = 0x08
    private const val ATTR_LFN = 0x0F
    private val LFN_OFFSETS = intArrayOf(1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30)

    private class Layout(val imageBytes: Int, val fatSectors: Int, val dataClusters: Int) {
        val totalSectors get() = imageBytes / SECTOR
        val partitionSectors get() = totalSectors - PART_START
        val dataStartSector get() = PART_START + RESERVED + 2 * fatSectors
        fun clusterOffset(cluster: Int): Int = (dataStartSector + (cluster - 2) * SPC) * SECTOR
    }

    private fun layoutFor(bytesNeeded: Int): Layout {
        var size = 8 * 1024 * 1024
        repeat(6) {
            val partitionSectors = size / SECTOR - PART_START
            var fatSectors = 1
            var dataClusters = 0
            repeat(10) {
                dataClusters = partitionSectors - RESERVED - 2 * fatSectors
                val need = ((dataClusters + 2) * 4 + SECTOR - 1) / SECTOR
                if (need == fatSectors) return@repeat
                fatSectors = need
            }
            val needed = 3 + (bytesNeeded + SECTOR - 1) / SECTOR + 16
            if (dataClusters >= needed * 1.1) return Layout(size, fatSectors, dataClusters)
            size *= 2
        }
        error(tr("Boot file is too large"))
    }

    /**
     * Size of the image [write] would produce for this payload.
     * Used to check the free space before writing anything to disk.
     */
    fun imageSizeFor(efiBytes: Int, scriptBytes: Int = 0): Int =
        layoutFor(efiBytes + scriptBytes).imageBytes

    private fun put16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun put32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v shr 8) and 0xFF).toByte()
        b[off + 2] = ((v shr 16) and 0xFF).toByte()
        b[off + 3] = ((v shr 24) and 0xFF).toByte()
    }

    private fun shortName(base: String, ext: String = ""): ByteArray {
        val s = base.uppercase().take(8).padEnd(8) + ext.uppercase().take(3).padEnd(3)
        return s.toByteArray(Charsets.US_ASCII)
    }

    private fun dirEntry(name: ByteArray, attr: Int, cluster: Int, size: Int): ByteArray {
        val d = ByteArray(32)
        name.copyInto(d, 0, 0, minOf(11, name.size))
        for (i in name.size until 11) d[i] = ' '.toByte()
        d[11] = attr.toByte()
        put16(d, 20, (cluster shr 16) and 0xFFFF)
        put16(d, 26, cluster and 0xFFFF)
        put32(d, 28, size)
        return d
    }

    private fun lfnEntries(text: String, short: ByteArray): List<ByteArray> {
        var checksum = 0
        for (c in short) checksum = (((checksum and 1) shl 7) + (checksum ushr 1) + (c.toInt() and 0xFF)) and 0xFF
        val count = (text.length + 12) / 13
        val out = ArrayList<ByteArray>(count)
        for (index in count downTo 1) {
            val d = ByteArray(32)
            d[0] = (index or (if (index == count) 0x40 else 0)).toByte()
            d[11] = ATTR_LFN.toByte()
            d[13] = checksum.toByte()
            for ((k, off) in LFN_OFFSETS.withIndex()) {
                val p = (index - 1) * 13 + k
                val c = when {
                    p < text.length -> text[p].code
                    p == text.length -> 0
                    else -> 0xFFFF
                }
                put16(d, off, c)
            }
            out.add(d)
        }
        return out
    }

    /** [efi] is an x86-64 EFI application; [script] is the optional autoexec.ipxe body. */
    fun write(efi: ByteArray, script: ByteArray?, out: File) {
        require(efi.isNotEmpty())
        val scriptSize = script?.size ?: 0
        val layout = layoutFor(efi.size + scriptSize)
        val buf = ByteArray(layout.imageBytes)

        // MBR with one active FAT32 (LBA) partition.
        buf[446] = 0x80.toByte()
        buf[449] = 0x0C.toByte()
        put32(buf, 454, PART_START)
        put32(buf, 458, layout.partitionSectors)
        put16(buf, 510, 0xAA55)

        // FAT32 boot sector at the partition start.
        val b = PART_START * SECTOR
        buf[b] = 0xEB.toByte(); buf[b + 1] = 0x58.toByte(); buf[b + 2] = 0x90.toByte()
        "MSWIN4.1".toByteArray(Charsets.US_ASCII).copyInto(buf, b + 3)
        put16(buf, b + 11, SECTOR)
        buf[b + 13] = SPC.toByte()
        put16(buf, b + 14, RESERVED)
        buf[b + 16] = 2
        buf[b + 21] = 0xF8.toByte()
        put16(buf, b + 24, 63)
        put16(buf, b + 26, 255)
        put32(buf, b + 28, PART_START)
        put32(buf, b + 32, layout.partitionSectors)
        put32(buf, b + 36, layout.fatSectors)
        put32(buf, b + 44, 2)
        put16(buf, b + 48, 1)
        put16(buf, b + 50, 6)
        buf[b + 64] = 0x80.toByte()
        buf[b + 66] = 0x29.toByte()
        put32(buf, b + 67, 0x12345678)
        "NETBOOT    ".toByteArray(Charsets.US_ASCII).copyInto(buf, b + 71)
        "FAT32   ".toByteArray(Charsets.US_ASCII).copyInto(buf, b + 82)
        put16(buf, b + 510, 0xAA55)

        // FSInfo and backup boot sectors.
        val fi = (PART_START + 1) * SECTOR
        put32(buf, fi, 0x41615252)
        put32(buf, fi + 484, 0x61417272)
        // 0xFFFFFFFF = unknown; drivers recompute these hints themselves.
        put32(buf, fi + 488, -1)
        put32(buf, fi + 492, -1)
        put32(buf, fi + 508, 0xAA550000.toInt())
        buf.copyInto(buf, (PART_START + 6) * SECTOR, b, b + SECTOR)
        buf.copyInto(buf, (PART_START + 7) * SECTOR, fi, fi + SECTOR)

        // Cluster allocation: root, EFI, BOOT, EFI file, script.
        var next = 2
        fun take(clusters: Int): Int { val c = next; next += clusters; return c }
        val rootCluster = take(1)
        val efiDirCluster = take(1)
        val bootDirCluster = take(1)
        val efiFileCluster = take((efi.size + SECTOR - 1) / SECTOR)
        val scriptCluster = if (script != null) take((script.size + SECTOR - 1) / SECTOR) else 0

        // FAT (two identical copies).
        val fat = (PART_START + RESERVED) * SECTOR
        put32(buf, fat, 0x0FFFFFF8)
        put32(buf, fat + 4, END_OF_CHAIN)
        fun chain(start: Int, count: Int) {
            for (i in 0 until count) put32(buf, fat + (start + i) * 4, if (i == count - 1) END_OF_CHAIN else start + i + 1)
        }
        chain(rootCluster, 1); chain(efiDirCluster, 1); chain(bootDirCluster, 1)
        chain(efiFileCluster, (efi.size + SECTOR - 1) / SECTOR)
        if (script != null) chain(scriptCluster, (scriptSize + SECTOR - 1) / SECTOR)
        val fatBytes = layout.fatSectors * SECTOR
        buf.copyInto(buf, fat + fatBytes, fat, fat + fatBytes)

        // Directory entries.
        fun writeEntries(cluster: Int, entries: List<ByteArray>) {
            val off = layout.clusterOffset(cluster)
            entries.forEachIndexed { i, e -> e.copyInto(buf, off + i * 32) }
        }
        val label = "NETBOOT    ".toByteArray(Charsets.US_ASCII)
        val root = ArrayList<ByteArray>()
        root.add(dirEntry(label, ATTR_VOLUME, 0, 0))
        root.add(dirEntry(shortName("EFI"), ATTR_DIRECTORY, efiDirCluster, 0))
        val scriptShort = shortName("AUTOEX~1", "IPX")
        if (script != null) {
            root.addAll(lfnEntries("autoexec.ipxe", scriptShort))
            root.add(dirEntry(scriptShort, ATTR_ARCHIVE, scriptCluster, script.size))
        }
        writeEntries(rootCluster, root)
        writeEntries(efiDirCluster, listOf(
            dirEntry(shortName("."), ATTR_DIRECTORY, efiDirCluster, 0),
            dirEntry(shortName(".."), ATTR_DIRECTORY, 0, 0),
            dirEntry(shortName("BOOT"), ATTR_DIRECTORY, bootDirCluster, 0)
        ))
        writeEntries(bootDirCluster, listOf(
            dirEntry(shortName("."), ATTR_DIRECTORY, bootDirCluster, 0),
            dirEntry(shortName(".."), ATTR_DIRECTORY, efiDirCluster, 0),
            dirEntry(shortName("BOOTX64", "EFI"), ATTR_ARCHIVE, efiFileCluster, efi.size)
        ))

        efi.copyInto(buf, layout.clusterOffset(efiFileCluster))
        script?.copyInto(buf, layout.clusterOffset(scriptCluster))

        out.parentFile?.mkdirs()
        out.writeBytes(buf)
    }
}

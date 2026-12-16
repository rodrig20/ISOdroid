package com.rodrig20.isodroid.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRepositoryTest {

    @Test
    fun sanitizeUsbString_trimsAndKeepsNormalText() {
        assertEquals("Samsung", SettingsRepository.sanitizeUsbString("  Samsung  "))
    }

    @Test
    fun sanitizeUsbString_removesSingleQuotesAndControlChars() {
        val input = "A'B\nC\tD\u0001E"
        assertEquals("ABCDE", SettingsRepository.sanitizeUsbString(input))
    }

    @Test
    fun sanitizeUsbString_capsToMaxLength() {
        val long = "x".repeat(SettingsRepository.USB_STRING_MAX_LEN + 20)
        val sanitized = SettingsRepository.sanitizeUsbString(long)
        assertEquals(SettingsRepository.USB_STRING_MAX_LEN, sanitized.length)
    }

    @Test
    fun sanitizeUsbString_blankStaysBlank() {
        assertEquals("", SettingsRepository.sanitizeUsbString("   "))
    }

    @Test
    fun diskFormatLabel_knownFormats() {
        assertEquals("exFAT", SettingsRepository.diskFormatLabel("exfat"))
        assertEquals("FAT32", SettingsRepository.diskFormatLabel("vfat32"))
        assertEquals("NTFS", SettingsRepository.diskFormatLabel("ntfs"))
        assertEquals("ext4", SettingsRepository.diskFormatLabel("ext4"))
        assertEquals("F2FS", SettingsRepository.diskFormatLabel("f2fs"))
        assertEquals("None (raw)", SettingsRepository.diskFormatLabel("none"))
    }

    @Test
    fun diskFormatLabel_unknownFallsBackToValue() {
        assertEquals("weirdfs", SettingsRepository.diskFormatLabel("weirdfs"))
    }

    @Test
    fun fsProbeReason_mapsKnownReasons() {
        assertEquals("no mkfs tool on this kernel", SettingsRepository.fsProbeReason("no-tool"))
        assertEquals("no free loop device", SettingsRepository.fsProbeReason("no-loop"))
        assertEquals("something-else", SettingsRepository.fsProbeReason("something-else"))
    }

    @Test
    fun diskFormats_containsDefault() {
        assertTrue(SettingsRepository.DISK_FORMATS.contains(SettingsRepository.DISK_FORMAT_DEFAULT))
        assertFalse(SettingsRepository.DISK_FORMATS.isEmpty())
    }
}

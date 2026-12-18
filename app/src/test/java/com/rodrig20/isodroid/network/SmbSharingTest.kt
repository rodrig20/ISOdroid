@file:OptIn(InternalSerializationApi::class)

package com.rodrig20.isodroid.network

import com.rodrig20.isodroid.models.DiskItem
import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure SMB rules: no Context, root or daemon needed. */
class SmbSharingTest {

    /** Pass the device name explicitly: the default reads android.os.Build.MODEL. */
    private fun config(vararg shares: SmbShare) = SmbConfig(
        shares = shares.toList(),
        deviceName = "test-phone"
    )

    @Test
    fun sanitizeName_keepsSafeCharsAndCapsLength() {
        assertEquals("My Disk 1img", SmbShare.sanitizeName("My Disk (1).img"))
        assertEquals("a_b-c 1", SmbShare.sanitizeName(" a_b-c 1 "))
        assertEquals("", SmbShare.sanitizeName("///"))
        assertEquals(SmbShare.NAME_MAX_LEN, SmbShare.sanitizeName("x".repeat(40)).length)
    }

    @Test
    fun diskItem_pathsAndTypesFollowMode() {
        val disk = DiskItem(
            mode = "Disk", path = "/sdcard/disks", name = "My disk",
            imageName = "/sdcard/disks/fixed.img"
        )
        assertEquals("/sdcard/disks/fixed.img", disk.smbImagePath())
        assertEquals("/sdcard/disks/fixed.img", disk.smbSharePath())
        assertEquals(SmbShare.TYPE_IMAGE, disk.smbShareType())

        val legacy = DiskItem(mode = "disk", path = "/sdcard/disks", name = "old")
        assertEquals("/sdcard/disks/old.img", legacy.smbImagePath())

        val folder = DiskItem(mode = "Folder", path = "/sdcard/folder", name = "Docs")
        assertEquals("/sdcard/folder", folder.smbSharePath())
        assertEquals(SmbShare.TYPE_FOLDER, folder.smbShareType())

        assertNull(DiskItem(mode = "Folder", path = "  ", name = "Docs").smbSharePath())
    }

    @Test
    fun readOnlyDefaults_areSafeForImagesAndCdrom() {
        assertTrue(DiskItem(mode = "ISO", path = "/sdcard/a.iso").smbDefaultReadOnly())

        val cdrom = DiskItem(
            mode = "Disk", path = "/sdcard/disks", name = "d",
            imageName = "/x.img", cdrom = true
        )
        assertTrue(cdrom.smbDefaultReadOnly())

        val writableDisk = DiskItem(
            mode = "Disk", path = "/sdcard/disks", name = "d",
            imageName = "/x.img", readOnly = false
        )
        assertFalse(writableDisk.smbDefaultReadOnly())

        assertFalse(DiskItem(mode = "Folder", path = "/sdcard/f", readOnly = false).smbDefaultReadOnly())
    }

    @Test
    fun shareLookup_matchesBothPathAndType() {
        val cfg = config(
            SmbShare("Docs", "/sdcard/f", SmbShare.TYPE_FOLDER),
            SmbShare("Disc", "/sdcard/d.img", SmbShare.TYPE_IMAGE)
        )
        assertTrue(cfg.isSharePresent("/sdcard/f", SmbShare.TYPE_FOLDER))
        assertFalse(cfg.isSharePresent("/sdcard/f", SmbShare.TYPE_IMAGE))
        assertTrue(cfg.isImageShared("/sdcard/d.img"))
        assertFalse(cfg.isImageShared("/sdcard/f"))
        assertFalse(cfg.isSharePresent(null, SmbShare.TYPE_FOLDER))
    }

    @Test
    fun guestMode_followsPassword() {
        assertTrue(config().isGuest)
        assertFalse(config(SmbShare("a", "/b")).copy(password = "secret").isGuest)
        assertEquals(445, SmbConfig.DEFAULT_PORT)
        assertEquals("isodroid", SmbConfig.DEFAULT_USER)
    }
}

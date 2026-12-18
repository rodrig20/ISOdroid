package com.rodrig20.isodroid.manager

import org.junit.Assert.assertEquals
import org.junit.Test

class RootManagerParseTest {

    @Test
    fun resultLine_returnsLastNonBlankLine() {
        val out = "debug\n  \nSuccess\n"
        assertEquals("Success", parseResultLine(out))
    }

    @Test
    fun resultLine_prefersStatusOverNoisyLogs() {
        val out = "[isodroid] modprobe usb_f_mass_storage: unavailable\n[isodroid] locate: funcs=ffs.adb\nError: Cannot set up mass_storage at /config/usb_gadget/g1/functions/mass_storage.0 (unbind first, cfg=present funcs=ffs.adb)\n"
        assertEquals(
            "Error: Cannot set up mass_storage at /config/usb_gadget/g1/functions/mass_storage.0 (unbind first, cfg=present funcs=ffs.adb)",
            parseResultLine(out)
        )
    }

    @Test
    fun resultLine_handlesWindowsLineEndings() {
        assertEquals("Success:waiting-host", parseResultLine("info\r\nSuccess:waiting-host\r\n"))
    }

    @Test
    fun resultLine_emptyReturnsEmpty() {
        assertEquals("", parseResultLine(""))
        assertEquals("", parseResultLine("   \n  \n"))
    }

    @Test
    fun resultLine_supportsBooleanStatus() {
        assertEquals("true", parseResultLine("noise\ntrue\n"))
        assertEquals("false", parseResultLine("false"))
    }
}

package de.nyxnord.pocketqmx

import org.junit.Assert.*
import org.junit.Test

class UsbDeviceMatchTest {
    @Test fun sameDeviceDisconnects() = assertTrue(isSameUsbDevice("/dev/bus/usb/001/004", "/dev/bus/usb/001/004"))

    @Test fun otherDeviceIsIgnored() = assertFalse(isSameUsbDevice("/dev/bus/usb/001/004", "/dev/bus/usb/001/007"))

    @Test fun nothingOpenIsNeverAMatch() {
        assertFalse(isSameUsbDevice(null, null))
        assertFalse(isSameUsbDevice(null, "/dev/bus/usb/001/004"))
    }
}

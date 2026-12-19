package com.filesync.serial;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The macOS virtual ports that are hidden from the port list. */
class SerialPortManagerPortFilterTest {

    @Test
    void theFourMacOsVirtualPortsAreIgnored() {
        assertTrue(SerialPortManager.isIgnoredPort("cu.debug-console"));
        assertTrue(SerialPortManager.isIgnoredPort("tty.debug-console"));
        assertTrue(SerialPortManager.isIgnoredPort("cu.Bluetooth-Incoming-Port"));
        assertTrue(SerialPortManager.isIgnoredPort("tty.Bluetooth-Incoming-Port"));
    }

    @Test
    void realSerialPortsAreKept() {
        assertFalse(SerialPortManager.isIgnoredPort("COM3"));
        assertFalse(SerialPortManager.isIgnoredPort("/dev/ttyUSB0"));
        assertFalse(SerialPortManager.isIgnoredPort("cu.usbserial-1420"));
        assertFalse(SerialPortManager.isIgnoredPort("cu.wchusbserial110"));
        assertFalse(SerialPortManager.isIgnoredPort("cu.Bluetooth-Incoming-Port2"));
        assertFalse(SerialPortManager.isIgnoredPort(null));
    }
}

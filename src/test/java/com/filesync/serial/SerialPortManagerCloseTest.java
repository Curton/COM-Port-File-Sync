package com.filesync.serial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fazecast.jSerialComm.SerialPort;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;

/** Ensures {@link SerialPortManager#close()} always releases the port and bumps session epoch. */
class SerialPortManagerCloseTest {

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = SerialPortManager.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    void inputStreamIoExceptionDoesNotSkipOutputStreamOrPortClose() throws Exception {
        SerialPortManager manager = new SerialPortManager();
        SerialPort port = mock(SerialPort.class);
        InputStream in = mock(InputStream.class);
        OutputStream out = mock(OutputStream.class);
        when(port.isOpen()).thenReturn(true);
        doThrow(new IOException("in close failed")).when(in).close();

        setField(manager, "serialPort", port);
        setField(manager, "inputStream", in);
        setField(manager, "outputStream", out);
        long before = manager.currentEpoch();

        manager.close();

        verify(in).close();
        verify(out).close();
        verify(port).closePort();
        assertFalse(manager.isOpen());
        assertEquals(before + 1, manager.currentEpoch());
    }

    @Test
    void outputStreamIoExceptionDoesNotSkipPortClose() throws Exception {
        SerialPortManager manager = new SerialPortManager();
        SerialPort port = mock(SerialPort.class);
        InputStream in = mock(InputStream.class);
        OutputStream out = mock(OutputStream.class);
        when(port.isOpen()).thenReturn(true);
        doThrow(new IOException("out close failed")).when(out).close();

        setField(manager, "serialPort", port);
        setField(manager, "inputStream", in);
        setField(manager, "outputStream", out);
        long before = manager.currentEpoch();

        manager.close();

        verify(in).close();
        verify(out).close();
        verify(port).closePort();
        assertFalse(manager.isOpen());
        assertEquals(before + 1, manager.currentEpoch());
    }

    @Test
    void inputStreamRuntimeExceptionStillClosesPortAndBumpsEpoch() throws Exception {
        SerialPortManager manager = new SerialPortManager();
        SerialPort port = mock(SerialPort.class);
        InputStream in = mock(InputStream.class);
        OutputStream out = mock(OutputStream.class);
        when(port.isOpen()).thenReturn(true);
        doThrow(new RuntimeException("boom")).when(in).close();

        setField(manager, "serialPort", port);
        setField(manager, "inputStream", in);
        setField(manager, "outputStream", out);
        long before = manager.currentEpoch();

        assertThrows(RuntimeException.class, manager::close);

        verify(in).close();
        verify(port).closePort();
        assertFalse(manager.isOpen());
        assertEquals(before + 1, manager.currentEpoch());
    }
}

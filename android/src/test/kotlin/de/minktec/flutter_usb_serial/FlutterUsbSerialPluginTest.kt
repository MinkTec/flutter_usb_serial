package de.minktec.flutter_usb_serial

import android.hardware.usb.UsbDeviceConnection
import android.os.Handler
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.util.SerialInputOutputManager
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.*
import java.io.IOException
import kotlin.test.Test

internal class FlutterUsbSerialPluginTest {
    private val posted = ArrayDeque<Runnable>()
    private val handler = mock(Handler::class.java)
    private val plugin = FlutterUsbSerialPlugin(handler)
    private val port = mock(UsbSerialPort::class.java)
    private val connection = mock(UsbDeviceConnection::class.java)
    private val manager = mock(SerialInputOutputManager::class.java)
    private val channel = mock(EventChannel::class.java)
    private val sink = mock(EventChannel.EventSink::class.java)
    private val listener: SerialInputOutputManager.Listener
    private val stream: EventChannel.StreamHandler

    init {
        doAnswer {
            posted.addLast(it.getArgument(0))
            true
        }.`when`(handler).post(any(Runnable::class.java))
        plugin.startReader(7, port, connection, manager, channel)
        val reader = ArgumentCaptor.forClass(SerialInputOutputManager.Listener::class.java)
        verify(manager).setListener(reader.capture())
        listener = reader.value
        val events = ArgumentCaptor.forClass(EventChannel.StreamHandler::class.java)
        verify(channel).setStreamHandler(events.capture())
        stream = events.value
    }

    private fun drain() {
        while (posted.isNotEmpty()) posted.removeFirst().run()
    }

    private fun call(method: String, portId: Int = 7): MethodChannel.Result {
        val result = mock(MethodChannel.Result::class.java)
        plugin.onMethodCall(MethodCall(method, mapOf("portId" to portId)), result)
        return result
    }

    @Test
    fun readerFailureReleasesOnceAndCloseAcknowledgesOnlyThatPort() {
        stream.onListen(null, sink)
        listener.onRunError(IOException())
        listener.onRunError(IOException())
        listener.onNewData(byteArrayOf(1))
        drain()

        verify(port).close()
        verify(connection).close()
        verify(call("isOpen")).success(false)
        verify(call("closePort", 8)).error(eq("PORT_NOT_FOUND"), anyString(), isNull())
        verify(call("closePort")).success(null)
        verify(call("closePort")).error(eq("PORT_NOT_FOUND"), anyString(), isNull())
        verify(manager).stop()
        verify(sink).endOfStream()
        verify(channel).setStreamHandler(null)
        verifyNoMoreInteractions(sink, port, connection)
    }

    @Test
    fun explicitCloseWinsAgainstQueuedReaderCallbacks() {
        val first = byteArrayOf(0)
        listener.onNewData(first)
        drain()
        stream.onListen(null, sink)
        verify(sink).success(first)
        listener.onNewData(byteArrayOf(1))
        listener.onRunError(IOException())
        verify(call("closePort")).success(null)
        drain()

        verify(manager).stop()
        verify(port).close()
        verify(connection).close()
        verify(sink).endOfStream()
        verifyNoMoreInteractions(sink)
    }

    @Test
    fun unconfirmedReaderCleanupRejectsIoAndCanBeRetried() {
        doThrow(IOException()).doThrow(IOException()).doNothing().`when`(port).close()
        listener.onNewData(byteArrayOf(1))
        listener.onRunError(IOException())
        drain()

        verify(connection).close()
        stream.onListen(null, sink)
        verify(sink).endOfStream()
        verifyNoMoreInteractions(sink)
        verify(call("write")).error(eq("PORT_NOT_FOUND"), anyString(), isNull())
        verify(call("closePort")).error(eq("CLOSE_FAILED"), anyString(), isNull())
        verify(call("closePort")).success(null)
        verify(manager).stop()
        verify(port, times(3)).close()
        verify(connection).close()
        verify(channel).setStreamHandler(null)
    }

    @Test
    fun failedConnectionReleaseRetriesOnlyTheOutstandingHandle() {
        doThrow(IllegalStateException()).doNothing().`when`(connection).close()
        listener.onRunError(IOException())
        verify(call("closePort")).error(eq("CLOSE_FAILED"), anyString(), isNull())
        drain()
        verify(connection).close()
        verify(call("closePort")).success(null)
        verify(port).close()
        verify(connection, times(2)).close()
        verify(manager).stop()
    }

    @Test
    fun streamAndReaderTeardownErrorsDoNotSkipPhysicalClose() {
        stream.onListen(null, sink)
        doThrow(IllegalStateException()).`when`(manager).stop()
        doThrow(IllegalStateException()).`when`(sink).endOfStream()
        verify(call("closePort")).success(null)
        verify(channel).setStreamHandler(null)
        verify(port).close()
        verify(connection).close()
    }
}

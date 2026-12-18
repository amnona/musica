package com.example.musica

import androidx.test.platform.app.InstrumentationRegistry
import com.example.musica.data.DevicePreferences
import com.example.musica.data.DeviceSettings
import com.example.musica.data.DlnaDevice
import com.example.musica.dlna.DlnaClient
import com.example.musica.dlna.DlnaException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.DatagramSocket
import java.net.DatagramPacket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class DlnaClientTest {
    @Test fun descriptionUsesRendererSpecificServiceUrls() {
        val xml = """
          <root xmlns="urn:schemas-upnp-org:device-1-0"><URLBase>http://192.168.1.8:8080/base/</URLBase><device>
          <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
          <friendlyName>Living Room</friendlyName><UDN>uuid:one</UDN><serviceList>
          <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/transport</controlURL></service>
          <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:2</serviceType><controlURL>volume</controlURL></service>
          </serviceList></device></root>
        """.trimIndent()
        val device = DlnaClient.parseDescription(xml.toByteArray(), "http://192.168.1.8/desc").single()
        assertEquals("uuid:one", device.id)
        assertEquals("http://192.168.1.8:8080/transport", device.transportUrl)
        assertEquals("http://192.168.1.8:8080/base/volume", device.renderingUrl)
    }

    @Test fun savedDevicesKeepTheirInclusionAndSelection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("dlna_devices", android.content.Context.MODE_PRIVATE)
        val before = prefs.all.toMap()
        try {
            val store = DevicePreferences(context)
            val device = DlnaDevice("id", "name", "http://host/device", "t", "http://host/t", null, null, true, false)
            assertTrue(store.save(DeviceSettings(listOf(device), device.id)))
            val loaded = store.load()
            assertEquals(device, loaded.devices.single())
            assertEquals(device.id, loaded.selectedId)
        } finally {
            val edit = prefs.edit().clear()
            before.forEach { (key, value) ->
                if (value is String) edit.putString(key, value)
            }
            check(edit.commit())
        }
    }

    @Test fun commandsSendSoapAndExposeDeviceFaults() = runBlocking {
        TestRenderer().use { renderer ->
            val device = renderer.device
            val client = DlnaClient(InstrumentationRegistry.getInstrumentation().targetContext)
            client.play(device, "http://media/audio.mp3?a=1&b=2", "Rock & Roll")
            client.pause(device)
            client.resume(device)
            client.seek(device, 95)
            client.setVolume(device, 43)
            val status = client.status(device)
            assertTrue(status.playing)
            assertEquals(95, status.position)
            assertEquals(3600, status.duration)
            assertEquals(43, status.volume)
            assertTrue(renderer.requests.any { it.contains("SetAVTransportURI") && it.contains("a=1&amp;b=2") && it.contains("Rock &amp;amp; Roll") })
            assertTrue(renderer.requests.any { it.contains("<Target>00:01:35</Target>") })
            renderer.fail = true
            try {
                client.seek(device, 10)
                fail("Expected device error")
            } catch (e: DlnaException) {
                assertTrue(e.message!!.contains("Seek failed"))
                assertTrue(e.message!!.contains("Illegal seek target"))
                assertTrue(e.message!!.contains("711"))
            }

            @Test fun discoveryReceivesSsdpAndLoadsDeviceDescription() = runBlocking {
                TestRenderer().use { renderer ->
                    DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { ssdp ->
                        val worker = thread {
                            repeat(2) {
                                val request = DatagramPacket(ByteArray(4096), 4096)
                                ssdp.receive(request)
                                val reply = "HTTP/1.1 200 OK\r\nLOCATION: ${renderer.device.location}\r\n\r\n".toByteArray()
                                ssdp.send(DatagramPacket(reply, reply.size, request.address, request.port))
                            }
                        }
                        val client = DlnaClient(InstrumentationRegistry.getInstrumentation().targetContext, "127.0.0.1", ssdp.localPort, 300)
                        val found = client.scan()
                        worker.join(3000)
                        assertTrue(found.warnings.toString(), found.warnings.isEmpty())
                        assertEquals("Renderer", found.devices.single().name)
                        assertEquals(renderer.device.transportUrl, found.devices.single().transportUrl)
                    }
                }
            }
        }
    }
}

private class TestRenderer : AutoCloseable {
    private val socket = ServerSocket(0)
    private val base = "http://127.0.0.1:${socket.localPort}"
    val device = DlnaDevice("id", "Renderer", "$base/device", "urn:schemas-upnp-org:service:AVTransport:1", "$base/transport", "urn:schemas-upnp-org:service:RenderingControl:1", "$base/volume")
    val requests = CopyOnWriteArrayList<String>()
    @Volatile var fail = false
    private val worker = thread {
        while (!socket.isClosed) {
            val client = try { socket.accept() } catch (_: java.net.SocketException) { break }
            client.use {
                val input = it.getInputStream()
                val header = StringBuilder()
                while (!header.endsWith("\r\n\r\n")) {
                    val b = input.read()
                    if (b < 0) break
                    header.append(b.toChar())
                }
                val length = Regex("(?i)content-length:\\s*(\\d+)").find(header)?.groupValues?.get(1)?.toInt() ?: 0
                val body = ByteArray(length)
                var read = 0
                while (read < length) {
                    val count = input.read(body, read, length - read)
                    if (count < 0) break
                    read += count
                }
                val message = header.toString() + body.toString(Charsets.UTF_8)
                requests.add(message)
                val content = when {
                    fail -> "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><s:Fault><detail><UPnPError><errorCode>711</errorCode><errorDescription>Illegal seek target</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>"
                    message.startsWith("GET ") -> """
                        <root xmlns="urn:schemas-upnp-org:device-1-0"><device>
                        <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                        <friendlyName>Renderer</friendlyName><UDN>uuid:renderer</UDN><serviceList>
                        <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/transport</controlURL></service>
                        <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>/volume</controlURL></service>
                        </serviceList></device></root>
                    """.trimIndent()
                    message.contains("#GetTransportInfo") -> response("GetTransportInfo", "<CurrentTransportState>PLAYING</CurrentTransportState>")
                    message.contains("#GetPositionInfo") -> response("GetPositionInfo", "<RelTime>00:01:35</RelTime><TrackDuration>01:00:00</TrackDuration><TrackURI>http://media/audio.mp3</TrackURI>")
                    message.contains("#GetVolume") -> response("GetVolume", "<CurrentVolume>43</CurrentVolume>")
                    else -> response("Action", "")
                }.toByteArray()
                val output = it.getOutputStream()
                val status = if (fail) "500 Error" else "200 OK"
                output.write("HTTP/1.1 $status\r\nContent-Length: ${content.size}\r\nConnection: close\r\n\r\n".toByteArray())
                output.write(content)
                output.flush()
            }
        }
    }

    private fun response(action: String, data: String) = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:${action}Response xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">$data</u:${action}Response></s:Body></s:Envelope>"
    override fun close() { socket.close(); worker.join(3000) }
}

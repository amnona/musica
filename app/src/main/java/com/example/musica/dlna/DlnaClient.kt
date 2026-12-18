package com.example.musica.dlna

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Xml
import com.example.musica.data.DlnaDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.HttpURLConnection
import java.util.Locale

data class DeviceStatus(
    val playing: Boolean, val position: Int?, val duration: Int?, val volume: Int?, val uri: String?,
    val volumeError: String? = null
)
data class DiscoveryResult(val devices: List<DlnaDevice>, val warnings: List<String>)

class DlnaException(message: String, cause: Throwable? = null) : IOException(message, cause)

interface DeviceClient {
    suspend fun scan(): DiscoveryResult
    suspend fun play(device: DlnaDevice, url: String, title: String)
    suspend fun pause(device: DlnaDevice)
    suspend fun resume(device: DlnaDevice)
    suspend fun seek(device: DlnaDevice, seconds: Int)
    suspend fun setVolume(device: DlnaDevice, volume: Int)
    suspend fun status(device: DlnaDevice): DeviceStatus
}

class DlnaClient(
    private val context: Context,
    private val discoveryHost: String = "239.255.255.250",
    private val discoveryPort: Int = 1900,
    private val discoveryTimeoutMillis: Long = 4000
) : DeviceClient {
    override suspend fun scan(): DiscoveryResult = withContext(Dispatchers.IO) {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("musica-dlna-discovery")
        val locations = linkedSetOf<String>()
        try {
            lock.acquire()
            DatagramSocket().use { socket ->
                val request = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\nMX: 3\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n").toByteArray(Charsets.UTF_8)
                val packet = DatagramPacket(request, request.size, InetAddress.getByName(discoveryHost), discoveryPort)
                repeat(2) { socket.send(packet) }
                val deadline = SystemClock.elapsedRealtime() + discoveryTimeoutMillis
                while (SystemClock.elapsedRealtime() < deadline) {
                    socket.soTimeout = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1).toInt()
                    val response = DatagramPacket(ByteArray(8192), 8192)
                    try {
                        socket.receive(response)
                        String(response.data, 0, response.length, Charsets.UTF_8).lineSequence()
                            .firstOrNull { it.substringBefore(':').trim().equals("location", true) }
                            ?.substringAfter(':')?.trim()?.takeIf { it.isNotBlank() }?.let(locations::add)
                    } catch (_: SocketTimeoutException) { break }
                }
            }
        } catch (e: IOException) {
            throw DlnaException("Discovery failed: ${e.message}. Check Wi-Fi and multicast support.", e)
        } finally {
            if (lock.isHeld) lock.release()
        }
        val warnings = mutableListOf<String>()
        val devices = locations.flatMap { location ->
            try {
                parseDescription(request(location, "GET", null, null), location)
            } catch (e: Exception) {
                warnings.add("$location: ${e.message ?: "invalid device description"}")
                emptyList()
            }
        }.distinctBy { it.id }
        DiscoveryResult(devices, warnings)
    }

    override suspend fun play(device: DlnaDevice, url: String, title: String) = withContext(Dispatchers.IO) {
        val mime = when (URI(url).path?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)) {
            "mp3" -> "audio/mpeg"
            "m4a", "mp4" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg", "oga" -> "audio/ogg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            else -> "*"
        }
        val metadata = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>${escape(title)}</dc:title>" +
            "<upnp:class>object.item.audioItem.musicTrack</upnp:class>" +
            "<res protocolInfo=\"http-get:*:$mime:*\">${escape(url)}</res></item></DIDL-Lite>"
        action(device, "SetAVTransportURI", mapOf("InstanceID" to "0", "CurrentURI" to url, "CurrentURIMetaData" to metadata))
        action(device, "Play", mapOf("InstanceID" to "0", "Speed" to "1"))
        Unit
    }

    override suspend fun pause(device: DlnaDevice) = withContext(Dispatchers.IO) {
        action(device, "Pause", mapOf("InstanceID" to "0")); Unit
    }
    override suspend fun resume(device: DlnaDevice) = withContext(Dispatchers.IO) {
        action(device, "Play", mapOf("InstanceID" to "0", "Speed" to "1")); Unit
    }
    override suspend fun seek(device: DlnaDevice, seconds: Int) = withContext(Dispatchers.IO) {
        val target = String.format(Locale.US, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        action(device, "Seek", mapOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to target)); Unit
    }
    override suspend fun setVolume(device: DlnaDevice, volume: Int) = withContext(Dispatchers.IO) {
        val type = device.renderingType ?: throw DlnaException("${device.name} does not advertise volume control.")
        val url = device.renderingUrl ?: throw DlnaException("${device.name} does not advertise volume control.")
        soap(url, type, "SetVolume", mapOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to volume.coerceIn(0, 100).toString())); Unit
    }
    override suspend fun status(device: DlnaDevice): DeviceStatus = withContext(Dispatchers.IO) {
        val transport = action(device, "GetTransportInfo", mapOf("InstanceID" to "0"))
        val position = action(device, "GetPositionInfo", mapOf("InstanceID" to "0"))
        var volumeError: String? = null
        val volume = if (device.renderingType != null && device.renderingUrl != null) {
            try {
                soap(device.renderingUrl, device.renderingType, "GetVolume", mapOf("InstanceID" to "0", "Channel" to "Master"))["CurrentVolume"]?.toIntOrNull()
                    ?: throw DlnaException("Device did not report a valid volume.")
            } catch (e: DlnaException) {
                volumeError = e.message
                null
            }
        } else null
        DeviceStatus(
            transport["CurrentTransportState"] == "PLAYING",
            parseTime(position["RelTime"]), parseTime(position["TrackDuration"])?.takeIf { it > 0 },
            volume?.coerceIn(0, 100), position["TrackURI"], volumeError
        )
    }

    private fun action(device: DlnaDevice, name: String, args: Map<String, String>): Map<String, String> =
        soap(device.transportUrl, device.transportType, name, args)

    private fun soap(url: String, type: String, action: String, args: Map<String, String>): Map<String, String> {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"${escape(type)}\">" +
            args.entries.joinToString("") { "<${it.key}>${escape(it.value)}</${it.key}>" } + "</u:$action></s:Body></s:Envelope>"
        val bytes = try {
            request(url, "POST", body.toByteArray(Charsets.UTF_8), "\"$type#$action\"")
        } catch (e: DlnaException) {
            throw DlnaException("$action failed: ${e.message}", e)
        }
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), null)
        val values = mutableMapOf<String, String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.depth >= 4) {
                val name = parser.name.substringAfter(':')
                values[name] = parser.nextText()
            }
        }
        return values
    }

    companion object {
        private fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
        private fun parseTime(value: String?): Int? {
            val parts = value?.split(':') ?: return null
            if (parts.size != 3) return null
            val h = parts[0].toIntOrNull() ?: return null
            val m = parts[1].toIntOrNull() ?: return null
            val s = parts[2].substringBefore('.').toIntOrNull() ?: return null
            return (h.toLong() * 3600 + m * 60L + s).takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
        }

        fun parseDescription(bytes: ByteArray, location: String): List<DlnaDevice> {
            data class DeviceData(
                val depth: Int, var id: String = "", var name: String = "", var type: String = "",
                val services: MutableList<Pair<String, String>> = mutableListOf()
            )
            data class ServiceData(val depth: Int, var type: String = "", var control: String = "")
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(ByteArrayInputStream(bytes), null)
            val stack = mutableListOf<DeviceData>()
            val completed = mutableListOf<DeviceData>()
            var service: ServiceData? = null
            var base = location
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG) {
                    val device = stack.lastOrNull()
                    when {
                        parser.name == "URLBase" && parser.depth == 2 -> base = parser.nextText().trim().ifBlank { location }
                        parser.name == "device" -> stack.add(DeviceData(parser.depth))
                        parser.name == "service" && device != null -> service = ServiceData(parser.depth)
                        service != null && parser.depth == service.depth + 1 && parser.name == "serviceType" -> service.type = parser.nextText().trim()
                        service != null && parser.depth == service.depth + 1 && parser.name == "controlURL" -> service.control = parser.nextText().trim()
                        device != null && parser.depth == device.depth + 1 && parser.name == "UDN" -> device.id = parser.nextText().trim()
                        device != null && parser.depth == device.depth + 1 && parser.name == "friendlyName" -> device.name = parser.nextText().trim()
                        device != null && parser.depth == device.depth + 1 && parser.name == "deviceType" -> device.type = parser.nextText().trim()
                    }
                } else if (parser.eventType == XmlPullParser.END_TAG) {
                    if (parser.name == "service" && service?.depth == parser.depth) {
                        val current = service
                        if (current.type.isNotBlank() && current.control.isNotBlank()) stack.lastOrNull()?.services?.add(current.type to current.control)
                        service = null
                    } else if (parser.name == "device" && stack.lastOrNull()?.depth == parser.depth) {
                        completed.add(stack.removeAt(stack.lastIndex))
                    }
                }
            }
            return completed.mapNotNull { device ->
                if (!device.type.startsWith("urn:schemas-upnp-org:device:MediaRenderer:") || device.id.isBlank()) return@mapNotNull null
                val transport = device.services.firstOrNull { it.first.startsWith("urn:schemas-upnp-org:service:AVTransport:") } ?: return@mapNotNull null
                val rendering = device.services.firstOrNull { it.first.startsWith("urn:schemas-upnp-org:service:RenderingControl:") }
                DlnaDevice(device.id, device.name.ifBlank { device.id }, location, transport.first, URI(base).resolve(transport.second).toString(), rendering?.first, rendering?.second?.let { URI(base).resolve(it).toString() })
            }
        }

        private fun request(url: String, method: String, data: ByteArray?, soapAction: String?): ByteArray {
            val uri = URI(url)
            if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) throw DlnaException("Invalid device address: $url")
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 5000
            connection.readTimeout = 7000
            connection.requestMethod = method
            try {
                if (data != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                    connection.setRequestProperty("SOAPACTION", soapAction)
                    connection.outputStream.use { it.write(data) }
                }
                val code = connection.responseCode
                val input = if (code in 200..299) connection.inputStream else connection.errorStream
                val output = ByteArrayOutputStream()
                input?.use {
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = it.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > 1024 * 1024) throw DlnaException("Device response is too large.")
                        output.write(buffer, 0, count)
                    }
                }
                if (code !in 200..299) {
                    val error = output.toString("UTF-8")
                    val description = Regex("<(?:\\w+:)?errorDescription[^>]*>([^<]+)").find(error)?.groupValues?.get(1)
                    val errorCode = Regex("<(?:\\w+:)?errorCode[^>]*>([^<]+)").find(error)?.groupValues?.get(1)
                    throw DlnaException("Device returned HTTP $code${description?.let { ": $it" } ?: ""}${errorCode?.let { " (UPnP $it)" } ?: ""}.")
                }
                return output.toByteArray()
            } catch (e: DlnaException) {
                throw e
            } catch (e: IOException) {
                throw DlnaException("Device at ${uri.host} is unavailable or not responding: ${e.message ?: e.javaClass.simpleName}.", e)
            } finally {
                connection.disconnect()
            }
        }
    }
}

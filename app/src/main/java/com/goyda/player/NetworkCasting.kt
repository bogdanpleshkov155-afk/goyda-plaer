package com.goyda.player

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.DocumentBuilderFactory

internal data class DlnaDevice(
    val name: String,
    val location: URL,
    val controlUrl: URL,
    val serviceType: String
)

/** Serves the currently selected content URI to renderers on the same LAN. */
internal object LocalMediaHttpServer {
    private const val PORT = 8765
    @Volatile private var currentUri: Uri? = null
    @Volatile private var resolver: ContentResolver? = null
    @Volatile private var server: ServerSocket? = null
    private val started = AtomicBoolean(false)
    private val workers = Executors.newCachedThreadPool { runnable -> Thread(runnable, "GoydaMediaHttpWorker").apply { isDaemon = true } }

    @Synchronized fun url(context: Context, uri: Uri): String {
        currentUri = uri
        resolver = context.applicationContext.contentResolver
        if (started.compareAndSet(false, true)) {
            try {
                val socket = ServerSocket(PORT, 8, InetAddress.getByName("0.0.0.0"))
                server = socket
                Thread({
                    while (!socket.isClosed) {
                        try {
                            val client = socket.accept()
                            // Рендереры часто открывают несколько соединений (HEAD, перемотка), поэтому каждое обслуживается отдельно.
                            workers.execute { try { serve(client) } catch (_: Exception) { } }
                        } catch (_: Exception) { }
                    }
                }, "GoydaMediaHttp").apply { isDaemon = true; start() }
            } catch (e: Exception) {
                started.set(false)
                throw IllegalStateException("Не удалось запустить локальный медиасервер: ${e.message}", e)
            }
        }
        val ip = findLocalIpv4() ?: throw IllegalStateException("Не удалось определить IP-адрес Wi-Fi сети")
        return "http://$ip:$PORT/current"
    }

    private fun findLocalIpv4(): String? {
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            val addresses = interfaces.filter { it.isUp && !it.isLoopback }.flatMap { Collections.list(it.inetAddresses) }
            return (addresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.hostAddress?.startsWith("192.168.") == true }
                ?: addresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress })?.hostAddress
        } catch (_: Exception) { return null }
    }

    private fun serve(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 15000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val requestLine = readLine(input) ?: return
            val requestParts = requestLine.split(' ', limit = 3)
            val method = requestParts.firstOrNull().orEmpty().uppercase()
            val requestPath = requestParts.getOrNull(1).orEmpty().substringBefore('?')
            if (requestPath != "/current") {
                output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                output.flush()
                return
            }
            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val split = line.indexOf(':')
                if (split > 0) headers[line.substring(0, split).trim().lowercase()] = line.substring(split + 1).trim()
            }
            if (method != "GET" && method != "HEAD") {
                output.write("HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n".toByteArray())
                output.flush(); return
            }
            val uri = currentUri
            val contentResolver = resolver
            if (uri == null || contentResolver == null) {
                output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray()); output.flush(); return
            }
            val afd = contentResolver.openAssetFileDescriptor(uri, "r")
            if (afd == null) {
                output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray()); output.flush(); return
            }
            afd.use { asset ->
                val total = asset.length
                // Если длина файла неизвестна, Range выполнить нельзя — отдаём файл целиком (200), а не 416.
                val rangeHeader = if (total > 0L) headers["range"] else null
                var start = 0L
                var end = if (total > 0L) total - 1L else -1L
                var invalidRange = false
                if (rangeHeader != null) {
                    val match = Regex("bytes=(\\d*)-(\\d*)", RegexOption.IGNORE_CASE).matchEntire(rangeHeader.trim())
                    val first = match?.groupValues?.get(1).orEmpty()
                    val last = match?.groupValues?.get(2).orEmpty()
                    if (match == null || (first.isEmpty() && last.isEmpty()) || total <= 0L) {
                        invalidRange = true
                    } else if (first.isEmpty()) {
                        val suffixLength = last.toLongOrNull()
                        if (suffixLength == null || suffixLength <= 0L) invalidRange = true
                        else start = (total - suffixLength).coerceAtLeast(0L)
                    } else {
                        start = first.toLongOrNull() ?: -1L
                        end = if (last.isEmpty()) total - 1L else (last.toLongOrNull() ?: -1L)
                    }
                    if (start < 0L || end < start || start >= total) invalidRange = true
                    if (!invalidRange) end = end.coerceAtMost(total - 1L)
                }
                if (invalidRange) {
                    output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nConnection: close\r\n\r\n".toByteArray()); output.flush(); return
                }
                val length = if (total > 0L) end - start + 1 else -1L
                val mime = contentResolver.getType(uri) ?: "audio/mpeg"
                val partial = rangeHeader != null
                val status = if (partial) "206 Partial Content" else "200 OK"
                val response = buildString {
                    append("HTTP/1.1 $status\r\n")
                    append("Content-Type: $mime\r\nConnection: close\r\n")
                    if (total > 0L) append("Accept-Ranges: bytes\r\n")
                    if (length >= 0) append("Content-Length: $length\r\n")
                    if (partial) append("Content-Range: bytes $start-$end/$total\r\n")
                    append("\r\n")
                }
                output.write(response.toByteArray(StandardCharsets.US_ASCII)); output.flush()
                if (method == "HEAD") return
                FileInputStream(asset.fileDescriptor).use { stream ->
                    val channel = stream.channel
                    // Content providers may expose a pipe with unknown length.
                    // Such descriptors are readable but not seekable; only seek
                    // when the provider supplied a real length or a non-zero range.
                    if (total >= 0L || asset.startOffset > 0L || start > 0L) {
                        channel.position(asset.startOffset + start)
                    }
                    val buffer = ByteArray(64 * 1024)
                    var remaining = length
                    while (remaining != 0L) {
                        val wanted = if (remaining > 0) minOf(buffer.size.toLong(), remaining).toInt() else buffer.size
                        val count = stream.read(buffer, 0, wanted)
                        if (count <= 0) break
                        output.write(buffer, 0, count)
                        if (remaining > 0) remaining -= count
                    }
                    output.flush()
                }
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = ArrayList<Byte>()
        while (bytes.size < 8192) {
            val b = input.read()
            if (b < 0) return if (bytes.isEmpty()) null else String(bytes.toByteArray(), StandardCharsets.US_ASCII)
            if (b == 10) break
            if (b != 13) bytes.add(b.toByte())
        }
        return String(bytes.toByteArray(), StandardCharsets.US_ASCII)
    }
}

internal object DlnaDiscovery {
    private val executor = Executors.newSingleThreadExecutor()

    fun scan(context: Context, callback: (List<DlnaDevice>, String?) -> Unit) {
        executor.execute {
            var lock: WifiManager.MulticastLock? = null
            try {
                val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                lock = wifi?.createMulticastLock("GoydaDlnaDiscovery")?.apply { setReferenceCounted(false); acquire() }
                val found = linkedMapOf<String, DlnaDevice>()
                DatagramSocket().use { socket ->
                    socket.soTimeout = 350
                    val query = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
                    socket.send(DatagramPacket(query, query.size, InetAddress.getByName("239.255.255.250"), 1900))
                    val deadline = System.currentTimeMillis() + 2800
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            val buffer = ByteArray(8192)
                            val packet = DatagramPacket(buffer, buffer.size)
                            socket.receive(packet)
                            val response = String(packet.data, 0, packet.length, StandardCharsets.ISO_8859_1)
                            val location = response.lineSequence().firstOrNull { it.startsWith("LOCATION:", true) }?.substringAfter(':')?.trim() ?: continue
                            if (found.containsKey(location)) continue
                            val device = loadDevice(URL(location)) ?: continue
                            found[location] = device
                        } catch (_: java.net.SocketTimeoutException) { }
                    }
                }
                callback(found.values.toList(), null)
            } catch (e: Exception) {
                callback(emptyList(), e.message ?: "Ошибка поиска DLNA")
            } finally { try { lock?.release() } catch (_: Exception) { } }
        }
    }

    private fun loadDevice(location: URL): DlnaDevice? {
        val connection = location.openConnection() as HttpURLConnection
        connection.connectTimeout = 3000; connection.readTimeout = 3000
        val xml = connection.inputStream.use { it.readBytes() }
        connection.disconnect()
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }
        val document = factory.newDocumentBuilder().parse(xml.inputStream())
        val name = document.getElementsByTagName("friendlyName").item(0)?.textContent?.trim().orEmpty().ifBlank { "DLNA устройство" }
        val services = document.getElementsByTagName("service")
        for (i in 0 until services.length) {
            val node = services.item(i)
            val type = node.childNodes.let { children -> (0 until children.length).mapNotNull { children.item(it) }.firstOrNull { it.nodeName.endsWith("serviceType") }?.textContent }.orEmpty()
            if (!type.contains("AVTransport", true)) continue
            val control = node.childNodes.let { children -> (0 until children.length).mapNotNull { children.item(it) }.firstOrNull { it.nodeName.endsWith("controlURL") }?.textContent } ?: continue
            return DlnaDevice(name, location, URL(location, control), type)
        }
        return null
    }

    fun play(device: DlnaDevice, mediaUrl: String, title: String, artist: String, mime: String, callback: (String?) -> Unit) {
        executor.execute {
            try {
                val didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"0\" parentID=\"0\" restricted=\"1\"><dc:title>${xmlEscape(title)}</dc:title><upnp:artist>${xmlEscape(artist)}</upnp:artist><upnp:class>object.item.audioItem.musicTrack</upnp:class><res protocolInfo=\"http-get:*:$mime:*\">$mediaUrl</res></item></DIDL-Lite>"
                sendSoap(device, "SetAVTransportURI", "<CurrentURI>${xmlEscape(mediaUrl)}</CurrentURI><CurrentURIMetaData>${xmlEscape(didl)}</CurrentURIMetaData>")
                sendSoap(device, "Play", "<Speed>1</Speed>")
                callback(null)
            } catch (e: Exception) {
                callback(e.message ?: "Ошибка отправки на DLNA устройство")
            }
        }
    }

    fun transport(device: DlnaDevice, action: String, callback: (String?) -> Unit) {
        require(action in setOf("Play", "Pause", "Stop")) { "Неподдерживаемая команда DLNA" }
        executor.execute {
            try {
                val args = if (action == "Play") "<Speed>1</Speed>" else ""
                sendSoap(device, action, args)
                callback(null)
            } catch (e: Exception) {
                callback(e.message ?: "Ошибка команды DLNA")
            }
        }
    }

    fun seek(device: DlnaDevice, positionMs: Long, callback: (String?) -> Unit) {
        executor.execute {
            try {
                val seconds = (positionMs.coerceAtLeast(0L) / 1000L).toInt()
                val target = String.format(java.util.Locale.US, "%02d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60)
                sendSoap(device, "Seek", "<Unit>REL_TIME</Unit><Target>$target</Target>")
                callback(null)
            } catch (e: Exception) {
                callback(e.message ?: "Ошибка перемотки DLNA")
            }
        }
    }

    /** Опрашивает рендерер: текущая позиция и длительность трека в миллисекундах. */
    fun positionInfo(device: DlnaDevice, callback: (Long, Long, String?) -> Unit) {
        executor.execute {
            try {
                val xml = sendSoap(device, "GetPositionInfo", "")
                val position = parseDlnaTime(Regex("<RelTime>([^<]*)</RelTime>").find(xml)?.groupValues?.get(1))
                val duration = parseDlnaTime(Regex("<TrackDuration>([^<]*)</TrackDuration>").find(xml)?.groupValues?.get(1))
                callback(position, duration, null)
            } catch (e: Exception) {
                callback(0L, 0L, e.message ?: "Ошибка опроса DLNA")
            }
        }
    }

    private fun parseDlnaTime(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        val parts = value.trim().split(':')
        if (parts.size != 3) return 0L
        val hours = parts[0].toLongOrNull() ?: return 0L
        val minutes = parts[1].toLongOrNull() ?: return 0L
        val seconds = parts[2].substringBefore('.').toLongOrNull() ?: return 0L
        return ((hours * 60L + minutes) * 60L + seconds) * 1000L
    }

    private fun sendSoap(device: DlnaDevice, action: String, arguments: String): String {
        val connection = device.controlUrl.openConnection() as HttpURLConnection
        connection.requestMethod = "POST"; connection.doOutput = true
        connection.connectTimeout = 5000; connection.readTimeout = 5000
        connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        connection.setRequestProperty("SOAPAction", "\"${device.serviceType}#$action\"")
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"${device.serviceType}\"><InstanceID>0</InstanceID>$arguments</u:$action></s:Body></s:Envelope>"
        connection.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
        val code = connection.responseCode
        if (code !in 200..299) throw IllegalStateException("DLNA вернул HTTP $code")
        val response = try { String(connection.inputStream.use { it.readBytes() }, StandardCharsets.UTF_8) } catch (_: Exception) { "" }
        connection.disconnect()
        return response
    }

    private fun xmlEscape(value: String): String = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
}

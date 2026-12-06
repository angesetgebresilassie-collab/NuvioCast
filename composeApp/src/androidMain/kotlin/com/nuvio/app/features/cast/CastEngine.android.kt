package com.nuvio.app.features.cast

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

private const val SSDP_ADDRESS = "239.255.255.250"
private const val SSDP_PORT = 1900
private const val DISCOVERY_WINDOW_MS = 12_000L
private const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:"
private const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:"
private const val DEFAULT_DLNA_FEATURES =
    "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
private val INSTANCE = listOf("InstanceID" to "0")
private val AUDIO_ACTION = Regex("(?i)audio[_]?(track|stream)|^(set|select)audio$")

/** Status polls use short timeouts so one slow answer never freezes the whole session. */
private const val POLL_TIMEOUT_MS = 4_000
private const val SEEK_HOLD_MS = 2_500L

/** A burst of seek-bar releases becomes one restart of the remuxed stream. */
private const val REMUX_SEEK_DEBOUNCE_MS = 200L

/** Waiting between status polls once the renderer has stopped answering. */
private const val POLL_RETRY_MS = 2_000L

/** Network-level poll failures in a row before "Reconnecting…" is shown. */
private const val RECONNECT_AFTER_FAILURES = 3

/** Network-level poll failures in a row before the session is given up. */
private const val LOST_AFTER_FAILURES = 30

/** Play right after a new URI is refused by many renderers until they settle. */
private const val PLAY_ATTEMPTS = 6

private class UpnpService(val type: String, val controlUrl: String, val scpdUrl: String?)

/**
 * The renderer answered, but with an HTTP/UPnP error (many receivers fault status queries while idle or
 * while switching media). It is alive: only network-level failures mean it is unreachable.
 */
private class SoapFaultException(message: String) : IOException(message)

private class AudioAction(
    val service: UpnpService,
    val action: String,
    val valueArgument: String,
    val hasInstanceId: Boolean,
    val base: Int,
)

private class UpnpDevice(
    val renderer: CastRenderer,
    val host: String,
    val avTransport: UpnpService,
    val rendering: UpnpService?,
) {
    @Volatile
    var audioAction: AudioAction? = null

    @Volatile
    var capabilitiesLoaded = false

    /** A media URI was accepted before: later loads (seek, audio change) can skip the slow Stop. */
    @Volatile
    var hasLoaded = false
}

@Composable
actual fun rememberCastEngine(): CastEngine {
    val context = LocalContext.current
    return remember(context) { UpnpCastEngine.get(context) }
}

/**
 * UPnP/DLNA sender: SSDP discovery, AVTransport/RenderingControl SOAP control, and a phone-side relay
 * ([CastProxyServer]) for streams a renderer can't fetch on its own.
 *
 * Audio track switching: if the renderer exposes a UPnP audio action it is used; otherwise the phone
 * remuxes the source to MKV with the chosen audio track ([MkvAudioRemuxer]) and recasts it from the
 * current position. When the caller asks for a preferred audio track (e.g. English) the cast starts as
 * that remux straight away, so the renderer never plays the wrong track first.
 *
 * Renderers are fragile, so every SOAP call goes through [control], which runs one call at a time.
 */
internal class UpnpCastEngine private constructor(private val appContext: Context) : CastEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val devices = ConcurrentHashMap<String, UpnpDevice>()

    // One SOAP call at a time: status polls, seeks and volume changes never interleave on the renderer.
    private val soapLock = Any()

    @Volatile
    private var proxy = newProxy()

    private val rendererState = MutableStateFlow<List<CastRenderer>>(emptyList())
    private val sessionState = MutableStateFlow(CastSessionState())
    private val discoveringState = MutableStateFlow(false)

    override val renderers: StateFlow<List<CastRenderer>> = rendererState.asStateFlow()
    override val session: StateFlow<CastSessionState> = sessionState.asStateFlow()
    override val isDiscovering: StateFlow<Boolean> = discoveringState.asStateFlow()

    private var discoveryJob: Job? = null
    private var castJob: Job? = null
    private var pollJob: Job? = null
    private var seekJob: Job? = null

    @Volatile
    private var activeDevice: UpnpDevice? = null

    // What is being cast, and whether the renderer currently plays a phone-side MKV remux of it.
    @Volatile
    private var lastMedia: CastMedia? = null

    @Volatile
    private var remuxActive = false

    @Volatile
    private var remuxOffsetMs = 0L

    @Volatile
    private var remuxAudioIndex = 0

    // Phone-side clock for the playback position. Many renderers never report RelTime (especially for a
    // live remuxed MKV), so the position is tracked here and only corrected by the renderer when it
    // reports something real.
    private var estimateMs = 0L
    private var estimateAt = 0L
    private var estimatePlaying = false

    @Volatile
    private var seekHoldUntil = 0L

    private fun newProxy(): CastProxyServer =
        CastProxyServer().also { it.streamStartListener = ::onRemuxStreamStart }

    /**
     * The relay says where in the video the current remux stream really began. A seek lands on the keyframe
     * at or before the wanted spot, so the renderer's clock (which counts from there) is offset by that.
     */
    private fun onRemuxStreamStart(mediaMs: Long) {
        if (remuxActive) remuxOffsetMs = mediaMs
    }

    @Synchronized
    private fun anchorPosition(ms: Long, playing: Boolean = false) {
        estimateMs = ms.coerceAtLeast(0L)
        estimateAt = SystemClock.elapsedRealtime()
        estimatePlaying = playing
    }

    @Synchronized
    private fun tickPosition(playing: Boolean, reportedMs: Long?): Long {
        val now = SystemClock.elapsedRealtime()
        val estimate = reportedMs ?: if (estimatePlaying) estimateMs + (now - estimateAt) else estimateMs
        estimateMs = estimate.coerceAtLeast(0L)
        estimateAt = now
        estimatePlaying = playing
        return estimateMs
    }

    // ---------------------------------------------------------------- discovery

    override fun startDiscovery() {
        if (discoveryJob?.isActive == true) return
        discoveringState.value = true
        discoveryJob = scope.launch {
            val lock = runCatching {
                (appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                    ?.createMulticastLock("nuvio-cast")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }.getOrNull()
            val seenLocations = HashSet<String>()
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1_000
                    bind(InetSocketAddress(0))
                }
                val end = System.currentTimeMillis() + DISCOVERY_WINDOW_MS
                var lastSend = 0L
                val buffer = ByteArray(4096)
                while (isActive && System.currentTimeMillis() < end) {
                    val now = System.currentTimeMillis()
                    if (now - lastSend >= 3_000L) {
                        sendSearch(socket)
                        lastSend = now
                    }
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val location = headerValue(text, "LOCATION")
                        if (location != null && seenLocations.add(location)) {
                            launch { runCatching { loadDevice(location) } }
                        }
                    } catch (e: SocketTimeoutException) {
                        // keep listening until the window closes
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // discovery is best effort; the list simply stays as it is
            } finally {
                runCatching { socket?.close() }
                runCatching { lock?.release() }
                discoveringState.value = false
            }
        }
    }

    override fun stopDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = null
        discoveringState.value = false
    }

    private fun sendSearch(socket: DatagramSocket) {
        val group = InetAddress.getByName(SSDP_ADDRESS)
        listOf(
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "urn:schemas-upnp-org:service:AVTransport:1",
            "upnp:rootdevice",
        ).forEach { target ->
            val message = "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 2\r\n" +
                "ST: $target\r\n" +
                "USER-AGENT: Android UPnP/1.1 NuvioCast/1.0\r\n\r\n"
            val data = message.toByteArray()
            runCatching { socket.send(DatagramPacket(data, data.size, group, SSDP_PORT)) }
        }
    }

    private fun headerValue(response: String, name: String): String? =
        response.lineSequence()
            .firstOrNull { it.startsWith("$name:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun loadDevice(location: String) {
        val xml = httpGet(location, 4_000) ?: return
        val udn = tag(xml, "UDN") ?: location
        if (devices.containsKey(udn)) return
        val base = tag(xml, "URLBase") ?: location
        val services = Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml)
            .mapNotNull { match ->
                val block = match.groupValues[1]
                val type = tag(block, "serviceType") ?: return@mapNotNull null
                val control = tag(block, "controlURL") ?: return@mapNotNull null
                UpnpService(type, resolve(base, control), tag(block, "SCPDURL")?.let { resolve(base, it) })
            }
            .toList()
        val avTransport = services.firstOrNull { it.type.startsWith(AV_TRANSPORT) } ?: return
        val rendering = services.firstOrNull { it.type.startsWith(RENDERING_CONTROL) }
        val host = runCatching { URL(location).host }.getOrNull() ?: return
        val renderer = CastRenderer(
            id = udn,
            name = tag(xml, "friendlyName") ?: host,
            manufacturer = tag(xml, "manufacturer"),
            model = tag(xml, "modelName"),
            address = host,
        )
        devices[udn] = UpnpDevice(renderer, host, avTransport, rendering)
        rendererState.value = devices.values.map { it.renderer }.sortedBy { it.name.lowercase() }
    }

    // ---------------------------------------------------------------- casting

    override fun cast(renderer: CastRenderer, media: CastMedia) {
        val device = devices[renderer.id] ?: return
        castJob?.cancel()
        pollJob?.cancel()
        seekJob?.cancel()
        castJob = scope.launch {
            val previous = activeDevice
            if (previous != null && previous !== device) {
                runCatching { control(previous.avTransport, "Stop", INSTANCE, 3_000) }
            }
            activeDevice = device
            lastMedia = media
            remuxActive = false
            remuxOffsetMs = 0L
            remuxAudioIndex = 0
            seekHoldUntil = 0L
            // A brand-new cast always stops the renderer first; only restarts of the same cast skip it.
            device.hasLoaded = false
            anchorPosition(media.startPositionMs)
            sessionState.value = CastSessionState(
                renderer = device.renderer,
                status = CastStatus.Connecting,
                positionMs = media.startPositionMs,
                durationMs = media.durationMs,
            )
            try {
                var started = false
                val preferred = media.preferredAudioPosition
                if (preferred != null && preferred >= 0 && !isHls(media.url)) {
                    // Force the wanted audio track (English) as if it were the file's default: the renderer
                    // is handed an MKV that carries only that track, from the very first frame.
                    try {
                        playRemux(device, media, preferred, media.startPositionMs, verify = true)
                        started = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        remuxActive = false
                        remuxOffsetMs = 0L
                        remuxAudioIndex = 0
                        sessionState.update {
                            it.copy(notice = "Couldn't force that audio track, so the renderer plays its default one.")
                        }
                    }
                }
                if (!started) {
                    val (playUrl, mime) = prepare(media, device)
                    loadUri(device, playUrl, buildDidl(media.title, playUrl, mime))
                    retrying { control(device.avTransport, "Play", listOf("InstanceID" to "0", "Speed" to "1")) }
                    // Always switchable: a UPnP audio action when the renderer has one, otherwise the MKV remux.
                    sessionState.update { it.copy(status = CastStatus.Buffering, audioSwitchSupported = true) }
                    startPolling(device, media.startPositionMs)
                    scope.launch { runCatching { loadCapabilities(device) } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sessionState.value = CastSessionState(
                    renderer = device.renderer,
                    status = CastStatus.Error,
                    notice = e.message ?: "Couldn't start casting",
                )
            }
        }
    }

    private fun isHls(url: String): Boolean = guessMimeFromUrl(url) == "application/vnd.apple.mpegurl"

    private fun prepare(media: CastMedia, device: UpnpDevice): Pair<String, String> {
        val uri = runCatching { URI(media.url) }.getOrNull()
        val host = uri?.host.orEmpty()
        val isLoopback = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
        val needsRelay = media.headers.isNotEmpty() || uri?.scheme?.lowercase() != "http" || isLoopback
        val mime = guessMimeFromUrl(media.url) ?: probeMime(media) ?: "video/mp4"
        if (!needsRelay) return media.url to mime
        val ip = localAddressFor(device.host)
            ?: throw IOException("Couldn't find this phone's Wi-Fi address. Are you on the same network?")
        return proxy.register(media.url, media.headers, ip, mime) to mime
    }

    private fun probeMime(media: CastMedia): String? = runCatching {
        val c = URL(media.url).openConnection() as HttpURLConnection
        c.connectTimeout = 4_000
        c.readTimeout = 4_000
        c.requestMethod = "HEAD"
        media.headers.forEach { (name, value) -> c.setRequestProperty(name, value) }
        val type = c.contentType?.substringBefore(';')?.trim()?.lowercase()
        c.disconnect()
        type?.takeIf { it.startsWith("video/") || it.startsWith("audio/") }
    }.getOrNull()

    private fun buildDidl(
        title: String,
        url: String,
        mime: String,
        features: String = DEFAULT_DLNA_FEATURES,
    ): String =
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>${xmlEscape(title)}</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:$mime:$features\">${xmlEscape(url)}</res>" +
            "</item></DIDL-Lite>"

    private fun localAddressFor(remoteHost: String): String? {
        val remote = remoteHost.split(".")
        var fallback: String? = null
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (network in Collections.list(interfaces)) {
            if (!network.isUp || network.isLoopback) continue
            for (address in Collections.list(network.inetAddresses)) {
                if (address !is Inet4Address || address.isLoopbackAddress) continue
                val ip = address.hostAddress ?: continue
                if (fallback == null) fallback = ip
                val local = ip.split(".")
                if (local.size == 4 && remote.size == 4 && local.take(3) == remote.take(3)) return ip
            }
        }
        return fallback
    }

    // ---------------------------------------------------------------- transport controls

    override fun play() = act { device ->
        control(device.avTransport, "Play", listOf("InstanceID" to "0", "Speed" to "1"))
    }

    override fun pause() = act { device ->
        control(device.avTransport, "Pause", INSTANCE)
    }

    override fun seekTo(positionMs: Long) {
        val device = activeDevice ?: return
        val media = lastMedia
        val knownDuration = media?.durationMs ?: 0L
        var target = positionMs.coerceAtLeast(0L)
        if (knownDuration > 0L) target = target.coerceAtMost(knownDuration)
        // Show the new spot immediately and ignore stale renderer positions until it has really moved.
        anchorPosition(target, playing = sessionState.value.status == CastStatus.Playing)
        seekHoldUntil = SystemClock.elapsedRealtime() + SEEK_HOLD_MS
        sessionState.update { it.copy(positionMs = target) }
        seekJob?.cancel()
        seekJob = scope.launch {
            try {
                if (remuxActive && media != null) {
                    // The remuxed MKV is a live stream with no byte ranges, so seeking restarts it at the new
                    // spot. A short wait lets quick repeated taps collapse into one restart.
                    delay(REMUX_SEEK_DEBOUNCE_MS)
                    remuxCast(device, media, remuxAudioIndex, target)
                } else if (!trySeek(device, target) && media != null) {
                    // The renderer ignored or refused the seek: restart the stream from the phone at the new spot.
                    val audio = sessionState.value.audioTrackPosition ?: media.preferredAudioPosition ?: 0
                    remuxCast(device, media, audio, target)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sessionState.update { it.copy(notice = e.message) }
            }
        }
    }

    /** Tries a UPnP seek (relative, then absolute time) and checks the renderer really moved. */
    private suspend fun trySeek(device: UpnpDevice, targetMs: Long): Boolean {
        for (unit in listOf("REL_TIME", "ABS_TIME")) {
            val accepted = runCatching {
                control(
                    device.avTransport,
                    "Seek",
                    listOf("InstanceID" to "0", "Unit" to unit, "Target" to formatTime(targetMs)),
                    POLL_TIMEOUT_MS,
                )
            }.isSuccess
            if (!accepted) continue
            delay(1_500L)
            val actual = readPositionMs(device) ?: return true // position not reported: trust the renderer
            if (abs(actual - targetMs) <= 8_000L) return true
        }
        return false
    }

    private fun readPositionMs(device: UpnpDevice): Long? = runCatching {
        val rel = tag(control(device.avTransport, "GetPositionInfo", INSTANCE, POLL_TIMEOUT_MS), "RelTime")
        if (rel.isNullOrBlank() || rel == "NOT_IMPLEMENTED") null else parseTime(rel).takeIf { it > 0L }
    }.getOrNull()

    override fun setVolume(percent: Int) = act { device ->
        val rendering = device.rendering ?: return@act
        val value = percent.coerceIn(0, 100)
        control(
            rendering,
            "SetVolume",
            listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to value.toString()),
        )
        sessionState.update { it.copy(volume = value) }
    }

    override fun selectAudioTrack(position: Int) {
        val device = activeDevice ?: return
        val action = device.audioAction
        if (action == null || remuxActive) {
            // No UPnP audio action (or the renderer is playing a single-track remux): remux to MKV with the
            // chosen track and continue from the current position.
            val media = lastMedia ?: return
            val resumeAt = sessionState.value.positionMs.coerceAtLeast(0L)
            remuxCast(device, media, position, resumeAt)
            return
        }
        scope.launch {
            try {
                val args = buildList {
                    if (action.hasInstanceId) add("InstanceID" to "0")
                    add(action.valueArgument to (position + action.base).toString())
                }
                control(action.service, action.action, args)
                sessionState.update { it.copy(audioTrackPosition = position, notice = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sessionState.update { it.copy(notice = "The renderer rejected the audio track change.") }
            }
        }
    }

    /**
     * Recasts [media] as an MKV that carries only the [audioIndex]-th audio track, starting at [startMs].
     * The remux is produced on demand by [CastProxyServer] when the renderer fetches the URL.
     */
    private fun remuxCast(device: UpnpDevice, media: CastMedia, audioIndex: Int, startMs: Long) {
        if (isHls(media.url)) {
            sessionState.update { it.copy(notice = "Audio switching isn't available for HLS streams.") }
            return
        }
        castJob?.cancel()
        pollJob?.cancel()
        castJob = scope.launch {
            anchorPosition(startMs)
            seekHoldUntil = SystemClock.elapsedRealtime() + SEEK_HOLD_MS
            sessionState.update {
                it.copy(
                    status = CastStatus.Buffering,
                    positionMs = startMs,
                    audioTrackPosition = audioIndex,
                    notice = null,
                )
            }
            try {
                playRemux(device, media, audioIndex, startMs, verify = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sessionState.update {
                    it.copy(status = CastStatus.Error, notice = e.message ?: "Couldn't switch the audio track")
                }
            }
        }
    }

    /** Loads the remuxed MKV on the renderer and starts polling it. Throws if it can't be started. */
    private suspend fun playRemux(
        device: UpnpDevice,
        media: CastMedia,
        audioIndex: Int,
        startMs: Long,
        verify: Boolean,
    ) {
        val ip = localAddressFor(device.host)
            ?: throw IOException("Couldn't find this phone's Wi-Fi address. Are you on the same network?")
        if (verify) {
            // Make sure the source can really be remuxed before the renderer is pointed at it.
            withContext(Dispatchers.IO) {
                val probe = MkvAudioRemuxer(media.url, media.headers, audioIndex, startMs)
                try {
                    probe.open()
                } finally {
                    runCatching { probe.close() }
                }
            }
        }
        val playUrl = proxy.registerRemux(media.url, media.headers, ip, audioIndex, startMs)
        // Set before the renderer can fetch the stream: the relay reports the stream's real first
        // keyframe through onRemuxStreamStart as soon as that happens, and that must not be overwritten.
        remuxActive = true
        remuxOffsetMs = startMs
        remuxAudioIndex = audioIndex
        loadUri(device, playUrl, buildDidl(media.title, playUrl, REMUX_MIME, DLNA_REMUX_FEATURES))
        retrying(attempts = PLAY_ATTEMPTS) {
            control(device.avTransport, "Play", listOf("InstanceID" to "0", "Speed" to "1"))
        }
        sessionState.update {
            it.copy(
                status = CastStatus.Buffering,
                audioSwitchSupported = true,
                audioTrackPosition = audioIndex,
                positionMs = startMs,
            )
        }
        startPolling(device, 0L)
    }

    /**
     * Points the renderer at a new URI. The first load of a cast stops the renderer first. After that the
     * new URI is sent straight away, so a seek or audio change costs no Stop and no wait; only if the
     * renderer refuses it does this fall back to Stop and retry.
     */
    private suspend fun loadUri(device: UpnpDevice, uri: String, metadata: String) {
        val args = listOf(
            "InstanceID" to "0",
            "CurrentURI" to uri,
            "CurrentURIMetaData" to metadata,
        )
        if (device.hasLoaded) {
            val direct = try {
                control(device.avTransport, "SetAVTransportURI", args)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (direct) {
                device.hasLoaded = true
                return
            }
        }
        stopAndWait(device)
        retrying { control(device.avTransport, "SetAVTransportURI", args) }
        device.hasLoaded = true
    }

    /**
     * Disconnects and rebuilds the whole engine: ends the session, drops every cached renderer and the
     * relay, then starts discovery again from scratch so the next cast begins clean.
     */
    override fun stop() {
        val device = activeDevice
        castJob?.cancel()
        pollJob?.cancel()
        seekJob?.cancel()
        activeDevice = null
        lastMedia = null
        remuxActive = false
        remuxOffsetMs = 0L
        remuxAudioIndex = 0
        seekHoldUntil = 0L
        anchorPosition(0L)
        sessionState.value = CastSessionState()
        val oldProxy = proxy
        proxy = newProxy()
        val oldDiscovery = discoveryJob
        discoveryJob = null
        scope.launch {
            if (device != null) runCatching { control(device.avTransport, "Stop", INSTANCE, 3_000) }
            runCatching { oldProxy.clear() }
            runCatching { oldDiscovery?.cancelAndJoin() }
            devices.clear()
            rendererState.value = emptyList()
            discoveringState.value = false
            startDiscovery()
        }
    }

    private fun act(block: suspend (UpnpDevice) -> Unit) {
        val device = activeDevice ?: return
        scope.launch {
            try {
                block(device)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sessionState.update { it.copy(notice = e.message) }
            }
        }
    }

    /** Renderers often refuse a command while still switching state, so retry a few times. */
    private suspend fun <T> retrying(attempts: Int = 4, delayMs: Long = 700L, block: () -> T): T {
        var last: Exception? = null
        for (attempt in 1..attempts) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                if (attempt < attempts) delay(delayMs)
            }
        }
        throw last ?: IOException("The renderer didn't respond.")
    }

    /**
     * Stops playback and waits (briefly) until the renderer reports it is idle before loading new media.
     * Capped at a few seconds in total so a renderer that answers slowly can't keep "Connecting" up.
     */
    private suspend fun stopAndWait(device: UpnpDevice) {
        runCatching { control(device.avTransport, "Stop", INSTANCE, 3_000) }
        val deadline = SystemClock.elapsedRealtime() + 4_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val state = runCatching {
                tag(
                    control(device.avTransport, "GetTransportInfo", INSTANCE, 2_000),
                    "CurrentTransportState",
                )?.uppercase()
            }.getOrNull()
            if (state == null || state == "STOPPED" || state == "NO_MEDIA_PRESENT") return
            delay(300L)
        }
    }

    private fun seekInternal(device: UpnpDevice, positionMs: Long) {
        control(
            device.avTransport,
            "Seek",
            listOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to formatTime(positionMs)),
            POLL_TIMEOUT_MS,
        )
    }

    private fun startPolling(device: UpnpDevice, startPositionMs: Long) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var failures = 0
            var reconnecting = false
            var pendingSeek: Long? = if (remuxActive) null else startPositionMs.takeIf { it > 3_000L }

            fun clearReconnectNotice() {
                reconnecting = false
                sessionState.update {
                    if (it.notice?.startsWith("Reconnecting") == true) it.copy(notice = null) else it
                }
            }

            // The volume read must never hold up the first status poll.
            launch {
                val volume = readVolume(device)
                if (volume != null) sessionState.update { it.copy(volume = volume) }
            }
            while (isActive) {
                // Only an unanswered transport query means the renderer is unreachable. A failed position read
                // (common while a renderer is busy pulling a stream) is simply skipped, and so is an error
                // reply: many renderers fault status queries while idle or switching media, but they are there.
                val transport = runCatching { control(device.avTransport, "GetTransportInfo", INSTANCE, POLL_TIMEOUT_MS) }
                if (!isActive) break
                if (transport.isFailure) {
                    val error = transport.exceptionOrNull()
                    if (error is SoapFaultException) {
                        failures = 0
                        if (reconnecting) clearReconnectNotice()
                        delay(POLL_RETRY_MS)
                        continue
                    }
                    failures++
                    if (failures >= RECONNECT_AFTER_FAILURES && !reconnecting) {
                        reconnecting = true
                        val why = error?.message?.take(80)
                        sessionState.update {
                            it.copy(
                                status = CastStatus.Buffering,
                                notice = "Reconnecting to the renderer…" + (why?.let { w -> " ($w)" } ?: ""),
                            )
                        }
                    }
                    if (failures >= LOST_AFTER_FAILURES) {
                        sessionState.update {
                            it.copy(status = CastStatus.Error, notice = "Lost connection to the renderer.")
                        }
                        break
                    }
                    delay(POLL_RETRY_MS)
                    continue
                }
                failures = 0
                if (reconnecting) clearReconnectNotice()
                val status = when (tag(transport.getOrThrow(), "CurrentTransportState")?.uppercase()) {
                    "PLAYING" -> CastStatus.Playing
                    "PAUSED_PLAYBACK", "PAUSED_RECORDING" -> CastStatus.Paused
                    "STOPPED", "NO_MEDIA_PRESENT" -> CastStatus.Stopped
                    else -> CastStatus.Buffering
                }
                val target = pendingSeek
                if (target != null && status == CastStatus.Playing) {
                    runCatching { seekInternal(device, target) }
                    anchorPosition(target, playing = true)
                    seekHoldUntil = SystemClock.elapsedRealtime() + SEEK_HOLD_MS
                    pendingSeek = null
                }
                val position = runCatching {
                    control(device.avTransport, "GetPositionInfo", INSTANCE, POLL_TIMEOUT_MS)
                }.getOrNull()

                // A remux restarts its timeline at 0, so add back where in the video it began.
                val offset = if (remuxActive) remuxOffsetMs else 0L
                val rel = position?.let { parseTime(tag(it, "RelTime")) } ?: 0L
                val held = SystemClock.elapsedRealtime() < seekHoldUntil
                val reported = if (rel > 0L && !held) rel + offset else null
                val knownDuration = lastMedia?.durationMs ?: 0L
                val reportedDuration = position?.let { parseTime(tag(it, "TrackDuration")) } ?: 0L
                val durationMs = when {
                    knownDuration > 0L -> knownDuration
                    reportedDuration > 0L -> reportedDuration + offset
                    else -> 0L
                }
                var positionMs = tickPosition(status == CastStatus.Playing, reported)
                if (durationMs > 0L && positionMs > durationMs) positionMs = durationMs
                sessionState.update { current ->
                    if (current.renderer?.id == device.renderer.id) {
                        current.copy(status = status, positionMs = positionMs, durationMs = durationMs)
                    } else {
                        current
                    }
                }
                delay(1_000L)
            }
        }
    }

    private fun readVolume(device: UpnpDevice): Int? {
        val rendering = device.rendering ?: return null
        return runCatching {
            tag(
                control(rendering, "GetVolume", listOf("InstanceID" to "0", "Channel" to "Master"), POLL_TIMEOUT_MS),
                "CurrentVolume",
            )?.toIntOrNull()
        }.getOrNull()
    }

    // ---------------------------------------------------------------- audio track capability

    /**
     * UPnP has no standard audio-track action, so look through the renderer's service descriptions for a
     * vendor/optional action (e.g. SetAudioTrack) and remember how to call it.
     */
    private fun loadCapabilities(device: UpnpDevice) {
        if (device.capabilitiesLoaded) return
        device.capabilitiesLoaded = true
        for (service in listOfNotNull(device.avTransport, device.rendering)) {
            val scpd = service.scpdUrl?.let { httpGet(it, 4_000) } ?: continue
            for (match in Regex("<action>(.*?)</action>", RegexOption.DOT_MATCHES_ALL).findAll(scpd)) {
                val block = match.groupValues[1]
                val name = tag(block, "name") ?: continue
                if (name.startsWith("Get", ignoreCase = true) || name.startsWith("List", ignoreCase = true)) continue
                if (!AUDIO_ACTION.containsMatchIn(name)) continue
                val inArguments = Regex("<argument>(.*?)</argument>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(block)
                    .map { it.groupValues[1] }
                    .filter { tag(it, "direction")?.lowercase() == "in" }
                    .toList()
                val valueArgument = inArguments.firstOrNull { tag(it, "name") != "InstanceID" } ?: continue
                val valueName = tag(valueArgument, "name") ?: continue
                val related = tag(valueArgument, "relatedStateVariable")
                val base = related?.let { stateVariableMinimum(scpd, it) } ?: 0
                device.audioAction = AudioAction(
                    service = service,
                    action = name,
                    valueArgument = valueName,
                    hasInstanceId = inArguments.any { tag(it, "name") == "InstanceID" },
                    base = base,
                )
                return
            }
        }
    }

    private fun stateVariableMinimum(scpd: String, name: String): Int? =
        Regex("<stateVariable[^>]*>(.*?)</stateVariable>", RegexOption.DOT_MATCHES_ALL)
            .findAll(scpd)
            .map { it.groupValues[1] }
            .firstOrNull { tag(it, "name") == name }
            ?.let { tag(it, "minimum")?.toIntOrNull() }

    // ---------------------------------------------------------------- SOAP / XML helpers

    /** One SOAP call at a time (see [soapLock]). An HTTP error reply is a [SoapFaultException]. */
    private fun control(
        service: UpnpService,
        action: String,
        args: List<Pair<String, String>>,
        timeoutMs: Int = 8_000,
    ): String = synchronized(soapLock) {
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
            append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>")
            append("<u:$action xmlns:u=\"${service.type}\">")
            args.forEach { (name, value) -> append("<$name>${xmlEscape(value)}</$name>") }
            append("</u:$action></s:Body></s:Envelope>")
        }
        val connection = URL(service.controlUrl).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = minOf(5_000, timeoutMs)
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            connection.setRequestProperty("SOAPACTION", "\"${service.type}#$action\"")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val reason = tag(text, "errorDescription") ?: text.take(120)
                throw SoapFaultException("Renderer refused $action ($code): $reason")
            }
            text
        } finally {
            connection.disconnect()
        }
    }

    private fun httpGet(url: String, timeoutMs: Int): String? = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            if (c.responseCode in 200..299) c.inputStream.bufferedReader().use { it.readText() } else null
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    private fun resolve(base: String, relative: String): String =
        runCatching { URL(URL(base), relative).toString() }.getOrDefault(relative)

    private fun tag(xml: String, name: String): String? =
        Regex("<(?:\\w+:)?$name(?:\\s[^>]*)?>(.*?)</(?:\\w+:)?$name>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)
            ?.groupValues
            ?.get(1)
            ?.trim()
            ?.let { xmlUnescape(it) }
            ?.takeIf { it.isNotEmpty() }

    private fun xmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun xmlUnescape(value: String): String = value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")

    private fun parseTime(value: String?): Long {
        if (value.isNullOrBlank() || value == "NOT_IMPLEMENTED") return 0L
        val parts = value.trim().split(":")
        if (parts.size < 3) return 0L
        val hours = parts[0].toLongOrNull() ?: return 0L
        val minutes = parts[1].toLongOrNull() ?: return 0L
        val seconds = parts[2].toDoubleOrNull() ?: return 0L
        return (hours * 3_600_000L) + (minutes * 60_000L) + (seconds * 1000).toLong()
    }

    private fun formatTime(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0L)
        return String.format(Locale.US, "%d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
    }

    companion object {
        @Volatile
        private var instance: UpnpCastEngine? = null

        fun get(context: Context): UpnpCastEngine =
            instance ?: synchronized(this) {
                instance ?: UpnpCastEngine(context.applicationContext).also { instance = it }
            }
    }
}

package dev.imirror.receiver.service

import android.content.Context
import android.os.Build
import dev.imirror.receiver.BuildConfig
import dev.imirror.receiver.util.DiagLog
import dev.imirror.receiver.util.DiagState
import dev.imirror.receiver.util.Logger
import dev.imirror.receiver.util.NetworkUtils
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AURA Mirror (iQ 5 build) - built-in diagnostics web page.
 *
 * WHY: When the app runs on the iQ 5 head unit in a car there is no ADB. If the iPhone lists
 * "AURA Mirror" in Screen Mirroring but cannot connect, this tiny HTTP page shows - from the
 * unit itself - its IP address, whether the RTSP server is listening and on which port,
 * how many clients connected, and the last log lines. Opening the page from the iPhone's
 * Safari also proves whether the iPhone can reach the unit over TCP at all.
 *
 * Listens on the first free port in 8080-8099 on all interfaces, e.g.
 *   http://172.20.10.2:8080/            (HTML, auto-refresh)
 *   http://172.20.10.2:8080/diagnostics.txt  (plain text)
 */
class DiagHttpServer(private val context: Context) {

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile var port: Int = 0
        private set

    fun start() {
        if (running) return
        running = true
        acceptThread = Thread({ acceptLoop() }, "aura-diag-http").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        if (port != 0) {
            Logger.i("Diagnostics page stopped")
            port = 0
            DiagState.diagHttpPort = 0
        }
    }

    private fun acceptLoop() {
        var bound: ServerSocket? = null
        for (candidate in 8080..8099) {
            try {
                bound = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(candidate), 32)
                    soTimeout = 1000
                }
                port = candidate
                break
            } catch (_: Exception) {
                // Port busy - try the next one.
            }
        }
        if (bound == null) {
            Logger.w("Diagnostics page: no free port in 8080-8099")
            running = false
            return
        }
        serverSocket = bound
        DiagState.diagHttpPort = port
        Logger.i("Diagnostics page listening on http://0.0.0.0:$port/ (open http://<unit-ip>:$port/ on the iPhone)")

        while (running) {
            try {
                val socket = bound.accept()
                Thread({ handle(socket) }, "aura-diag-http-req").apply {
                    isDaemon = true
                    start()
                }
            } catch (_: SocketTimeoutException) {
                // Periodically re-check `running`.
            } catch (e: Exception) {
                if (running) Logger.d("Diagnostics page accept ended: ${e.message}")
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 3000
            val remote = socket.inetAddress?.hostAddress ?: "?"
            val requestLine = readRequestLine(socket.getInputStream())
            val path = requestLine.split(" ").getOrNull(1) ?: "/"

            DiagState.diagRequests += 1
            DiagState.diagLastClient = remote
            Logger.i("Diagnostics page: $remote requested $path")

            val pathOnly = path.substringBefore("?")
            val wantsDownload = pathOnly == "/download" || path.contains("download=1")

            val out = BufferedOutputStream(socket.getOutputStream())
            when {
                pathOnly == "/favicon.ico" -> respond(out, "204 No Content", "text/plain", ByteArray(0))
                wantsDownload -> {
                    // "Download diagnostics & log" button: one .txt attachment with the full
                    // summary and the complete in-memory log (including any previous-run tail).
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    val filename = "aura-mirror-diagnostics-$stamp.txt"
                    val body = buildText(requestedBy = remote, maxLogLines = 500, download = true)
                        .toByteArray(Charsets.UTF_8)
                    respond(out, "200 OK", "text/plain; charset=utf-8", body,
                        extraHeaders = "Content-Disposition: attachment; filename=\"$filename\"\r\n")
                }
                pathOnly == "/diagnostics.txt" || pathOnly == "/status" -> {
                    respond(out, "200 OK", "text/plain; charset=utf-8",
                        buildText(requestedBy = remote).toByteArray(Charsets.UTF_8))
                }
                else -> respond(out, "200 OK", "text/html; charset=utf-8",
                    buildHtml(requestedBy = remote).toByteArray(Charsets.UTF_8))
            }
            out.flush()
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun readRequestLine(input: InputStream): String {
        val buf = StringBuilder()
        var total = 0
        while (total < 16384) {
            val b = input.read()
            if (b < 0) break
            total++
            buf.append(b.toChar())
            if (buf.endsWith("\r\n\r\n")) break
        }
        return buf.lineSequence().firstOrNull()?.trim() ?: ""
    }

    private fun respond(out: BufferedOutputStream, status: String, contentType: String, body: ByteArray,
                        extraHeaders: String = "") {
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            if (extraHeaders.isNotEmpty()) append(extraHeaders)
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
    }

    // ---- report builders ----------------------------------------------------

    private fun ipList(): List<Pair<String, String>> {
        // Prefer wlan0 first, then other interfaces.
        return NetworkUtils.getIPv4Addresses().sortedBy { if (it.first.startsWith("wlan")) 0 else 1 }
    }

    private fun primaryUrl(ips: List<Pair<String, String>>, scheme: String = "http"): String {
        val ip = ips.firstOrNull()?.second ?: return ""
        return "$scheme://$ip:$port/"
    }

    private fun buildText(requestedBy: String, maxLogLines: Int = 250, download: Boolean = false): String {
        val sb = StringBuilder()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val ips = ipList()
        val dm = context.resources.displayMetrics
        val ssid = NetworkUtils.getWifiSsid(context)

        sb.append("AURA Mirror v").append(BuildConfig.VERSION_NAME).append(" - device diagnostics\n")
        sb.append("time: ").append(now).append('\n')
        sb.append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        sb.append("android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")   abi: ")
            .append(Build.SUPPORTED_ABIS.joinToString(", ")).append('\n')
        sb.append("display: ").append(dm.widthPixels).append('x').append(dm.heightPixels)
            .append(" @ ").append(dm.densityDpi).append(" dpi\n")
        sb.append('\n')

        sb.append("== NETWORK ==\n")
        if (ips.isEmpty()) sb.append("no IPv4 address on any active interface\n")
        for ((iface, ip) in ips) sb.append(iface).append(": ").append(ip).append('\n')
        if (ssid.isNotEmpty()) sb.append("wifi ssid: ").append(ssid).append('\n')
        sb.append("this page was loaded from: ").append(requestedBy)
            .append(" (if you see this on the iPhone, the iPhone CAN reach this device over TCP)\n")
        val urls = ips.joinToString(", ") { "http://${it.second}:$port/" }
        if (urls.isNotEmpty()) sb.append("diagnostics page URL(s): ").append(urls).append('\n')
        sb.append('\n')

        sb.append("== AIRPLAY RECEIVER ==\n")
        sb.append("advertising mode: ").append(if (DiagState.bridgeMode) "bridge mode (PC bridge advertises on the LAN; in-app NsdManager skipped)" else "normal (Android NsdManager)").append('\n')
        sb.append("mdns: ").append(DiagState.mdnsMode).append('\n')
        sb.append("advertised name: ").append(DiagState.advertisedName).append('\n')
        sb.append("mdns / RTSP port: ").append(DiagState.mdnsPort).append('\n')
        sb.append("TCP 7000 listener at startup: ").append(DiagState.port7000Owner).append('\n')
        sb.append("rtsp listening: ").append(if (DiagState.rtspListening) "YES on ${DiagState.rtspBindHost}:${DiagState.rtspPort}" else "NO").append('\n')
        DiagState.rtspError?.let { sb.append("rtsp error: ").append(it).append('\n') }
        sb.append("rtsp clients accepted (since launch): ").append(DiagState.clientsAccepted).append('\n')
        sb.append("current client: ").append(DiagState.activeClient ?: "(none)").append('\n')
        sb.append("last client connected: ").append(DiagState.lastClientAt ?: "(never)").append('\n')
        sb.append("last RTSP request: ").append(DiagState.lastRequest ?: "(none)").append('\n')
        DiagState.lastError?.let { sb.append("last error: ").append(it).append('\n') }
        sb.append('\n')

        sb.append("== DIAGNOSTICS PAGE ==\n")
        sb.append("port: ").append(DiagState.diagHttpPort).append('\n')
        sb.append("requests: ").append(DiagState.diagRequests).append("   last client: ").append(DiagState.diagLastClient ?: "-").append('\n')
        sb.append('\n')

        sb.append("== RECENT LOG (last ").append(maxLogLines).append(" lines")
        if (download) sb.append("; downloaded diagnostics + log")
        sb.append(") ==\n")
        for (line in DiagLog.tail(maxLogLines)) sb.append(line).append('\n')
        return sb.toString()
    }

    private fun buildHtml(requestedBy: String): String {
        val ips = ipList()
        val text = buildText(requestedBy)
        val logStart = text.indexOf("== RECENT LOG")
        val bodyText = if (logStart >= 0) text.substring(0, logStart) else text
        val logText = if (logStart >= 0) text.substring(logStart) else ""
        val safeLog = logText.lines().drop(1).joinToString("\n") { esc(it) }

        val urlsHtml = if (ips.isEmpty()) {
            "<p class=\"warn\">No IPv4 address yet - connect the unit to Wi-Fi first.</p>"
        } else {
            ips.joinToString("") { (iface, ip) ->
                "<p class=\"url\">$iface: <a href=\"http://$ip:$port/\">http://$ip:$port/</a></p>"
            }
        }
        val rtspBadge = if (DiagState.rtspListening) {
            "<span class=\"ok\">LISTENING on ${esc(DiagState.rtspBindHost)}:${DiagState.rtspPort}</span>"
        } else {
            "<span class=\"bad\">NOT LISTENING</span>"
        }

        return buildString {
            append("<!doctype html><html><head><meta charset=\"utf-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
            append("<meta http-equiv=\"refresh\" content=\"4\">")
            append("<title>AURA Mirror diagnostics</title>")
            append("<style>")
            append("body{font-family:-apple-system,system-ui,Segoe UI,Roboto,sans-serif;background:#0e0e10;color:#f2f2f4;margin:0;padding:14px;line-height:1.38}")
            append("h1{font-size:20px;margin:0 0 2px}h2{font-size:14px;margin:18px 0 6px;color:#ff5a63;letter-spacing:.04em;text-transform:uppercase}")
            append(".sub{color:#a0a0aa;font-size:13px;margin-bottom:10px}")
            append(".card{background:#1c1c1f;border-radius:12px;padding:10px 12px;margin:8px 0;font-size:13px}")
            append(".url{font-family:ui-monospace,Menlo,Consolas,monospace;font-size:14px;margin:4px 0;word-break:break-all}")
            append("a{color:#7cc4ff}.ok{color:#34c759;font-weight:600}.bad{color:#ff453a;font-weight:600}.warn{color:#ffd60a;font-weight:600}")
            append("pre{background:#08080a;border:1px solid #2c2c2e;border-radius:10px;padding:10px;font-size:11px;line-height:1.35;white-space:pre-wrap;word-break:break-word;overflow-wrap:anywhere;color:#d7d7dc}")
            append("code{color:#ffd9dc}.hint{color:#a0a0aa;font-size:12px;margin-top:6px}")
            append(".btn{display:inline-block;background:#e50914;color:#fff;text-decoration:none;font-weight:700;font-size:15px;padding:11px 18px;border-radius:11px;margin:8px 10px 4px 0}")
            append(".btn2{display:inline-block;color:#7cc4ff;text-decoration:none;font-size:14px;padding:10px 4px}")
            append(".actions{margin:6px 0 10px}")
            append("</style></head><body>")
            append("<h1>AURA Mirror diagnostics</h1>")
            append("<div class=\"sub\">v").append(esc(BuildConfig.VERSION_NAME))
            append(" · ").append(esc("${Build.MANUFACTURER} ${Build.MODEL}"))
            append(" · Android ").append(esc(Build.VERSION.RELEASE)).append(" (API ").append(Build.VERSION.SDK_INT).append(")")
            append(" · ").append(esc(Build.SUPPORTED_ABIS.joinToString(", "))).append("</div>")
            append("<div class=\"actions\"><a class=\"btn\" href=\"/download\">⬇ Download diagnostics &amp; log</a>")
            append("<a class=\"btn2\" href=\"/diagnostics.txt\">View plain text</a></div>")

            append("<h2>Network</h2><div class=\"card\">")
            append(urlsHtml)
            val ssid = NetworkUtils.getWifiSsid(context)
            if (ssid.isNotEmpty()) append("<div>Wi-Fi SSID: <b>").append(esc(ssid)).append("</b></div>")
            append("<div>Loaded from <b>").append(esc(requestedBy)).append("</b>")
            append("<div class=\"hint\">If this page opens in iPhone Safari, the iPhone can reach the head unit over TCP. ")
            append("If Safari cannot open it, the network (hotspot / router isolation) blocks the connection.</div></div>")

            append("<h2>AirPlay receiver</h2><div class=\"card\">")
            append("<div>Advertising: <b>").append(esc(if (DiagState.bridgeMode) "bridge mode (PC bridge on LAN)" else "normal (Android NsdManager)")).append("</b></div>")
            append("<div>mDNS status: <b>").append(esc(DiagState.mdnsMode)).append("</b></div>")
            append("<div>Advertised name: <b>").append(esc(DiagState.advertisedName.ifEmpty { "-" })).append("</b> · port <b>").append(DiagState.mdnsPort).append("</b></div>")
            append("<div>TCP 7000 listener at startup: <b>").append(esc(DiagState.port7000Owner)).append("</b></div>")
            append("<div>RTSP server: ").append(rtspBadge).append("</div>")
            DiagState.rtspError?.let { append("<div class=\"bad\">RTSP error: ").append(esc(it)).append("</div>") }
            append("<div>Clients accepted (since launch): <b>").append(DiagState.clientsAccepted).append("</b> · active: ")
                .append(esc(DiagState.activeClient ?: "(none)")).append("</div>")
            append("<div>Last client: ").append(esc(DiagState.lastClientAt ?: "(never)"))
                .append(" · last request: <code>").append(esc(DiagState.lastRequest ?: "(none)")).append("</code></div>")
            DiagState.lastError?.let { append("<div class=\"bad\">Last error: ").append(esc(it)).append("</div>") }
            append("</div>")

            append("<h2>What to check</h2><div class=\"card\">")
            append("<div>1. If Safari cannot open this page from the iPhone: the iPhone/hotspot/router cannot reach this unit over TCP ")
            append("(use a normal Wi-Fi router, another phone's hotspot, or enable “Maximize Compatibility” on the iPhone hotspot and reconnect the unit).</div>")
            append("<div>2. If Safari opens this page but RTSP says NOT LISTENING: the unit blocked the RTSP port - see the log below for the busy port / error.</div>")
            append("<div>3. If Safari opens and RTSP is LISTENING, try Screen Mirroring → AURA Mirror, then watch “Clients accepted / last client / last request” and the log below.</div>")
            append("<div>4. If the app closed by itself when the iPhone tried to connect, reload this page: the log starts with the “previous run tail”, ending at the last step reached before it died.</div>")
            append("</div>")

            append("<h2>Live summary (<a href=\"/diagnostics.txt\">view plain text</a> · <a href=\"/download\">download .txt</a>)</h2>")
            append("<pre>").append(esc(bodyText.trim())).append("</pre>")
            append("<h2>Recent log</h2><pre>").append(safeLog).append("</pre>")
            append("<div class=\"actions\" style=\"margin-top:14px\"><a class=\"btn\" href=\"/download\">⬇ Download diagnostics &amp; log</a></div>")
            append("<div class=\"hint\">Refreshes every 4 seconds. Keep the AURA Mirror app running on the unit.</div>")
            append("</body></html>")
        }
    }

    private fun esc(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}

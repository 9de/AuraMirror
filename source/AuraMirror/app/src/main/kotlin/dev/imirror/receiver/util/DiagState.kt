package dev.imirror.receiver.util

/**
 * AURA Mirror (iQ 5 build): live receiver state shared between the AirPlay components
 * and the built-in diagnostics page / home-screen status line.
 */
object DiagState {
    // AirPlay advertisement
    @Volatile var bridgeMode: Boolean = false
    @Volatile var mdnsMode: String = "not started"
    @Volatile var advertisedName: String = ""
    @Volatile var mdnsPort: Int = 0

    // RTSP listener
    @Volatile var rtspListening: Boolean = false
    @Volatile var rtspPort: Int = 0
    @Volatile var rtspBindHost: String = "0.0.0.0"
    @Volatile var rtspError: String? = null
    /** Result of checking who listens on TCP 7000 at service startup (unit diagnostics). */
    @Volatile var port7000Owner: String = "(not checked)"
    @Volatile var clientsAccepted: Int = 0
    @Volatile var activeClient: String? = null
    @Volatile var lastClientAt: String? = null
    @Volatile var lastRequest: String? = null
    @Volatile var lastError: String? = null

    // Built-in HTTP diagnostics page
    @Volatile var diagHttpPort: Int = 0
    @Volatile var diagRequests: Int = 0
    @Volatile var diagLastClient: String? = null

    fun resetReceiver() {
        mdnsMode = "starting..."
        advertisedName = ""
        mdnsPort = 0
        rtspListening = false
        rtspPort = 0
        rtspBindHost = "0.0.0.0"
        rtspError = null
        activeClient = null
        lastRequest = null
    }
}

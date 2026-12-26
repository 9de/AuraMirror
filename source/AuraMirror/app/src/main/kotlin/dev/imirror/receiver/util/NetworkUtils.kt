package dev.imirror.receiver.util

import android.content.Context
import android.net.wifi.WifiManager
import android.provider.Settings
import timber.log.Timber
import java.net.NetworkInterface
import java.util.UUID

/**
 * NetworkUtils — Helper functions for reading network interface information.
 *
 * WHY: The AirPlay protocol requires the receiver to advertise its MAC address
 * and device name via mDNS TXT records. This class provides clean, safe methods
 * to read this information from the Android system.
 *
 * HOW: All methods are static (on the companion object) — no instance needed.
 * Read the device name and MAC address once at startup and pass them to MdnsService.
 *
 * Example:
 *   val name = NetworkUtils.getDeviceName(context)   // "My Android TV"
 *   val mac  = NetworkUtils.getMacAddress()           // "aa:bb:cc:dd:ee:ff"
 *   val uuid = NetworkUtils.getPersistentUuid(context) // stable UUID per device
 */
object NetworkUtils {

    /**
     * Returns the user-visible device name as configured in Android settings.
     *
     * This is the name that will appear in the macOS AirPlay picker, so it's
     * important that it matches what the user set in their TV's settings.
     *
     * Sources tried in order:
     * 1. Settings.Global.DEVICE_NAME (Android 5+, most TVs)
     * 2. Settings.Secure.BLUETOOTH_NAME (Bluetooth device name, often same as device name)
     * 3. Fallback: "iMirror" (if neither source is available)
     *
     * SECURITY: The returned value is sanitized — mDNS service names must not contain
     * certain special characters. We strip any character outside [A-Za-z0-9 _-].
     *
     * @param context Android context (needed to read system settings)
     * @return The sanitized device name, never null or empty.
     */
    fun getDeviceName(context: Context): String {
        val rawName = Settings.Global.getString(context.contentResolver, "device_name")
            ?: Settings.Secure.getString(context.contentResolver, "bluetooth_name")
            ?: DEFAULT_DEVICE_NAME

        // Sanitize: keep only safe characters for mDNS service names
        val sanitized = rawName.replace(Regex("[^A-Za-z0-9 _\\-]"), "").trim()

        return sanitized.ifEmpty { DEFAULT_DEVICE_NAME }
    }

    /**
     * Returns the device's Wi-Fi or Ethernet MAC address.
     *
     * The MAC address is used as the `deviceid` in AirPlay mDNS TXT records.
     * It uniquely identifies this receiver to macOS senders.
     *
     * Tries Wi-Fi first (most TVs are Wi-Fi), then falls back to any available
     * non-loopback interface, then uses a fake address as last resort.
     *
     * NOTE: On Android 10+, direct MAC access is restricted. We use NetworkInterface
     * instead of WifiManager.getConnectionInfo() which is deprecated.
     *
     * @return MAC address in "aa:bb:cc:dd:ee:ff" format (lowercase, colon-separated).
     */
    fun getMacAddress(): String {
        return try {
            // Iterate all network interfaces to find the Wi-Fi or Ethernet interface
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()

            val mac = interfaces
                .filter { !it.isLoopback && it.isUp && it.hardwareAddress != null }
                .mapNotNull { iface ->
                    iface.hardwareAddress?.let { hwAddr ->
                        hwAddr.joinToString(":") { byte -> "%02x".format(byte) }
                    }
                }
                .firstOrNull()

            mac ?: FALLBACK_MAC_ADDRESS
        } catch (e: Exception) {
            Timber.w(e, "Could not read MAC address — using fallback")
            FALLBACK_MAC_ADDRESS
        }
    }

    /**
     * Returns a stable, device-specific UUID for use in AirPlay's `pi` TXT record.
     *
     * WHY: macOS uses the `pi` (persistent identifier) to recognize a receiver
     * across app restarts. If we generate a new UUID every time, macOS may show
     * duplicate entries in the AirPlay menu.
     *
     * This UUID is generated once and stored in Android's secure settings,
     * so it persists across app restarts and even reinstalls (as long as the
     * app's data is not cleared).
     *
     * SECURITY: This UUID is not a secret — it's transmitted in plaintext via mDNS.
     * It does not contain any sensitive device information.
     *
     * @param context Android context (needed to read/write secure settings)
     * @return A stable UUID string in standard "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx" format.
     */
    fun getPersistentUuid(context: Context): String {
        // Persist the UUID in the app's own private SharedPreferences.
        // (Originally this used Settings.Secure, which requires the privileged
        // WRITE_SECURE_SETTINGS permission and threw a SecurityException on normal
        // installs, aborting AirPlay receiver startup. App-private storage needs no
        // permission and still persists across restarts.)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val storedUuid = prefs.getString(PREF_KEY_DEVICE_UUID, null)
        if (!storedUuid.isNullOrBlank()) {
            return storedUuid
        }

        // Generate a new UUID and store it for future use
        val newUuid = UUID.randomUUID().toString()
        prefs.edit().putString(PREF_KEY_DEVICE_UUID, newUuid).apply()
        return newUuid
    }

    /**
     * AURA Mirror (iQ 5 build): non-loopback IPv4 addresses of this device (interface name + IP).
     * Shown on the diagnostics page and home-screen status line so the user can tell the unit's
     * actual LAN / hotspot IP (e.g. 192.168.9.131 or 172.20.10.x while sharing an iPhone hotspot).
     */
    fun getIPv4Addresses(): List<Pair<String, String>> {
        val result = ArrayList<Pair<String, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is java.net.Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        result.add(iface.name to ip)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    /** Best-effort Wi-Fi SSID for the diagnostics page (may be empty on newer Android without location). */
    @Suppress("DEPRECATION")
    fun getWifiSsid(context: Context): String {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo
            val ssid = info?.ssid?.trim('"') ?: ""
            if (ssid.isEmpty() || ssid == "<unknown ssid>") "" else ssid
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * AURA Mirror (iQ 5 build): best-effort lookup of which UID/package is LISTENing on a TCP port.
     * Reads /proc/net/tcp and /proc/net/tcp6 (world-readable on Android 6) and maps the socket UID
     * to package name(s). Used to report who holds port 7000 on a device where it is already busy.
     */
    fun describeTcpPortOwner(context: Context, port: Int): String {
        val uid: Int?
        var readable = false
        try {
            var found: Int? = null
            for (file in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
                val lines = try {
                    java.io.File(file).readLines()
                } catch (_: Exception) {
                    continue
                }
                readable = true
                for (line in lines.drop(1)) {
                    val f = line.trim().split(Regex("\\s+"))
                    if (f.size < 8 || f[3] != "0A") continue
                    val localPort = f[1].substringAfterLast(':').toIntOrNull(16) ?: continue
                    if (localPort == port) {
                        found = f[7].toIntOrNull()
                        if (found != null) break
                    }
                }
                if (found != null) break
            }
            uid = found
        } catch (_: Exception) {
            return "unknown (port-owner check failed)"
        }
        if (!readable) return "unknown (/proc/net/tcp not readable)"
        if (uid == null) return "free (nobody listening at check time)"
        if (uid == 0) return "UID 0 (root)"
        if (uid == 1000) return "UID 1000 (system / android.uid.system)"
        val names = try {
            context.applicationContext.packageManager.getPackagesForUid(uid)?.joinToString(", ") ?: ""
        } catch (_: Exception) {
            ""
        }
        return if (names.isNotEmpty()) "$names (UID $uid)" else "UID $uid"
    }

    // Constants
    private const val DEFAULT_DEVICE_NAME = "AURA Mirror"
    private const val FALLBACK_MAC_ADDRESS = "aa:bb:cc:dd:ee:ff"
    private const val PREFS_NAME = "imirror_prefs"
    private const val PREF_KEY_DEVICE_UUID = "imirror_device_uuid"
}

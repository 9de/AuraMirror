package dev.imirror.receiver.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.imirror.receiver.util.Logger

/**
 * AURA Mirror (iQ 5 build) - "bridge mode" switch.
 *
 * When the Android emulator runs behind QEMU's NAT, the PC-side AURA Mirror Bridge
 * announces the receiver on the real LAN. The app must then NOT advertise through
 * Android's NsdManager as well: those packets carry the emulator's unreachable
 * 10.0.2.x addresses and leak onto the LAN, where they can collide with the bridge's
 * records and make the iPhone resolve the wrong address.
 *
 * The bridge launches MainActivity with `--ez bridge_mode true`; MainActivity calls
 * [setEnabled] before starting MirrorService (and a normal launch clears the flag).
 * The broadcast receiver below lets the flag be changed while the app is running.
 */
class BridgeModeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val enabled = intent.getBooleanExtra(EXTRA_ENABLED, false)
        setEnabled(context, enabled)
        Logger.i("Bridge mode ${if (enabled) "enabled" else "disabled"} (in-app mDNS ${if (enabled) "OFF" else "ON"})")
    }

    companion object {
        const val ACTION_SET_BRIDGE_MODE = "com.iq5.mirror.action.SET_BRIDGE_MODE"
        const val EXTRA_ENABLED = "enabled"

        private const val PREFS = "aura_mirror_bridge"
        private const val KEY_ENABLED = "enabled"

        @Volatile
        private var cached: Boolean? = null

        /** True when the PC bridge is responsible for the LAN mDNS advertisement. */
        @JvmStatic
        fun isEnabled(context: Context): Boolean {
            cached?.let { return it }
            val value = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)
            cached = value
            return value
        }

        /** Persist the flag synchronously so a following force-stop cannot lose it. */
        @JvmStatic
        fun setEnabled(context: Context, enabled: Boolean) {
            cached = enabled
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENABLED, enabled)
                .commit()
        }
    }
}

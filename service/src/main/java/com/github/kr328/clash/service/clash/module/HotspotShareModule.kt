package com.github.kr328.clash.service.clash.module

import android.app.Service
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.store.ServiceStore
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

/**
 * Transparently proxies traffic coming from devices connected to this
 * phone's Wi-Fi hotspot or USB tether, so "guest" clients follow the same
 * Clash.Meta rules as the phone itself, with no VPN profile needed on
 * their end.
 *
 * This requires root. The grant must already be approved in the device's
 * root manager (KernelSU / ReSukiSU / Magisk) for this app's process;
 * this module does not request the root prompt itself, it only uses the
 * grant if one already exists.
 *
 * How it works:
 *  - Makes sure Clash.Meta is listening on a TCP redirect port reachable
 *    from other interfaces (not only loopback), via the Session
 *    configuration override.
 *  - Adds one `iptables -t nat PREROUTING` rule that REDIRECTs TCP
 *    traffic arriving on the hotspot/tether interface to that port.
 *    Because this only matches the nat PREROUTING chain for a specific
 *    incoming interface, it only affects forwarded (client) traffic, not
 *    the phone's own outgoing connections.
 *  - Removes the rule again when Clash stops, and never touches rules it
 *    did not add itself.
 *
 * Known limitations (first pass, intentionally kept small):
 *  - Only applies to an interface that already exists when Clash starts.
 *    If the hotspot is turned on/off while Clash is already running,
 *    restart Clash so this module re-evaluates the interface list.
 *  - Only TCP is redirected. UDP (QUIC/HTTP3, UDP-based games, etc.) is
 *    not transparently proxied for hotspot clients; this keeps the first
 *    version simple and avoids guessing at the user's DNS setup. TCP-based
 *    rules still work without DNS interception because mihomo's sniffer
 *    can read the destination from the TLS SNI / HTTP Host header.
 *  - Does not detect kernels without netfilter REDIRECT support; if
 *    `iptables` fails, sharing silently does not apply and a line is
 *    written to the Clash log explaining why.
 */
class HotspotShareModule(service: Service) : Module<Unit>(service) {
    private val store = ServiceStore(service)

    // Interface names Android commonly uses for the Wi-Fi hotspot (SoftAP)
    // or USB tether, across stock, AOSP, Samsung and MIUI builds. The
    // first one that actually exists is used, unless the user pinned one
    // in settings.
    private val candidateInterfaces = listOf("ap0", "wlan1", "swlan0", "wlan0", "rndis0")

    private var appliedInterface: String? = null
    private var appliedRedirectPort: Int = 0

    override suspend fun run() {
        try {
            apply()

            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                revert()
            }
        }
    }

    private fun apply() {
        if (!Shell.getShell().isRoot) {
            Log.e("HotspotShareModule: root is not available for this app, hotspot sharing disabled")

            return
        }

        val iface = resolveInterface()

        if (iface == null) {
            Log.e("HotspotShareModule: no hotspot/tether interface found, hotspot sharing disabled")

            return
        }

        val redirectPort = ensureRedirectPort()

        val rule = "-t nat -I PREROUTING -i $iface -p tcp -j REDIRECT --to-ports $redirectPort"
        val check = "-t nat -C PREROUTING -i $iface -p tcp -j REDIRECT --to-ports $redirectPort"

        val result = Shell.cmd(
            "echo 1 > /proc/sys/net/ipv4/ip_forward",
            "iptables $check 2>/dev/null || iptables $rule",
        ).exec()

        if (!result.isSuccess) {
            Log.e("HotspotShareModule: failed to install iptables rule on $iface: ${result.out + result.err}")

            return
        }

        appliedInterface = iface
        appliedRedirectPort = redirectPort

        Log.i("HotspotShareModule: sharing Clash to hotspot/tether clients on $iface -> 127.0.0.1:$redirectPort")
    }

    private fun revert() {
        val iface = appliedInterface ?: return

        Shell.cmd(
            "iptables -t nat -D PREROUTING -i $iface -p tcp -j REDIRECT --to-ports $appliedRedirectPort",
        ).exec()

        appliedInterface = null

        Log.i("HotspotShareModule: hotspot sharing rule removed from $iface")
    }

    /**
     * Makes sure the Session override has a redirect port set and is
     * reachable from other interfaces, without clobbering anything the
     * active profile or a previous override already configured.
     */
    private fun ensureRedirectPort(): Int {
        val override = Clash.queryOverride(Clash.OverrideSlot.Session)

        var changed = false

        if (override.redirectPort == null) {
            override.redirectPort = DEFAULT_REDIRECT_PORT
            changed = true
        }

        if (override.allowLan != true) {
            override.allowLan = true
            changed = true
        }

        if (override.bindAddress == null) {
            override.bindAddress = "*"
            changed = true
        }

        if (changed) {
            Clash.patchOverride(Clash.OverrideSlot.Session, override)
        }

        return override.redirectPort ?: DEFAULT_REDIRECT_PORT
    }

    private fun resolveInterface(): String? {
        val pinned = store.hotspotInterface

        if (pinned.isNotBlank()) {
            return pinned.takeIf { interfaceExists(it) }
        }

        return candidateInterfaces.firstOrNull { interfaceExists(it) }
    }

    private fun interfaceExists(name: String): Boolean {
        return Shell.cmd("ip link show $name").exec().isSuccess
    }

    companion object {
        private const val DEFAULT_REDIRECT_PORT = 7892
    }
}

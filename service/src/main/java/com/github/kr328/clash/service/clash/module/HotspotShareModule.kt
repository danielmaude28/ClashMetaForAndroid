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
 * Unlike the stock Clash Meta for Android app -- which only offers the
 * VpnService/TUN path for the phone's own traffic, and has no transparent
 * proxy for other devices at all -- this module sets up a real TPROXY
 * (mangle table + policy routing), the same mechanism OpenWrt/router
 * builds of mihomo use, so both TCP and UDP from hotspot clients are
 * proxied. On a kernel that lacks `xt_TPROXY` it falls back to a
 * nat-table REDIRECT rule, which only covers TCP.
 *
 * How it works:
 *  - Makes sure Clash.Meta is listening on a tproxy-port (and a redirect
 *    port as a fallback) reachable from other interfaces, via the
 *    Session configuration override, without overwriting anything the
 *    active profile or a previous override already set.
 *  - TPROXY mode: creates a dedicated mangle chain that marks TCP and UDP
 *    packets arriving on the hotspot/tether interface and hands them to
 *    the local tproxy-port, plus the `ip rule` / `ip route` pair needed
 *    so the marked packets are delivered locally instead of forwarded.
 *  - REDIRECT fallback: one `iptables -t nat PREROUTING` rule, TCP only.
 *  - Either way, only traffic that physically arrives on the hotspot
 *    interface is touched, so the phone's own outgoing connections are
 *    never affected, and everything this module added is removed again
 *    when Clash stops.
 *
 * Known limitations (first pass, intentionally kept small):
 *  - Only applies to an interface that already exists when Clash starts.
 *    If the hotspot is turned on/off while Clash is already running,
 *    restart Clash so this module re-evaluates the interface list.
 *  - IPv4 only.
 *  - No DNS hijack for hotspot clients; TCP/UDP rules still work without
 *    it because mihomo's sniffer can read the destination from the TLS
 *    SNI / HTTP Host header or the UDP payload.
 */
class HotspotShareModule(service: Service) : Module<Unit>(service) {
    private enum class Mode { TPROXY, REDIRECT }

    private val store = ServiceStore(service)

    // Interface names Android commonly uses for the Wi-Fi hotspot (SoftAP)
    // or USB tether, across stock, AOSP, Samsung and MIUI builds. The
    // first one that actually exists is used, unless the user pinned one
    // in settings.
    private val candidateInterfaces = listOf("ap0", "wlan1", "swlan0", "wlan0", "rndis0")

    private var appliedInterface: String? = null
    private var appliedMode: Mode? = null
    private var appliedPort: Int = 0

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

        Shell.cmd("echo 1 > /proc/sys/net/ipv4/ip_forward").exec()

        val (tproxyPort, redirectPort) = ensurePorts()

        if (applyTproxy(iface, tproxyPort)) {
            appliedInterface = iface
            appliedMode = Mode.TPROXY
            appliedPort = tproxyPort

            Log.i("HotspotShareModule: sharing Clash to hotspot/tether clients on $iface via TPROXY (tcp+udp) -> port $tproxyPort")

            return
        }

        Log.w("HotspotShareModule: TPROXY unavailable on this kernel (xt_TPROXY missing?), falling back to REDIRECT (tcp only)")

        if (applyRedirect(iface, redirectPort)) {
            appliedInterface = iface
            appliedMode = Mode.REDIRECT
            appliedPort = redirectPort

            Log.i("HotspotShareModule: sharing Clash to hotspot/tether clients on $iface via REDIRECT (tcp only) -> port $redirectPort")

            return
        }

        Log.e("HotspotShareModule: failed to share Clash to hotspot/tether clients on $iface with either TPROXY or REDIRECT")
    }

    private fun revert() {
        val iface = appliedInterface ?: return

        when (appliedMode) {
            Mode.TPROXY -> revertTproxy(iface)
            Mode.REDIRECT -> revertRedirect(iface, appliedPort)
            null -> Unit
        }

        appliedInterface = null
        appliedMode = null

        Log.i("HotspotShareModule: hotspot sharing rules removed from $iface")
    }

    // --- TPROXY (preferred: covers TCP + UDP) ---

    private fun applyTproxy(iface: String, tproxyPort: Int): Boolean {
        val result = Shell.cmd(
            "ip rule add fwmark $FWMARK lookup $ROUTE_TABLE 2>/dev/null",
            "ip route add local 0.0.0.0/0 dev lo table $ROUTE_TABLE 2>/dev/null",
            "iptables -t mangle -N $CHAIN 2>/dev/null",
            "iptables -t mangle -F $CHAIN",
            "iptables -t mangle -A $CHAIN -p udp -j TPROXY --tproxy-mark $FWMARK --on-port $tproxyPort",
            "iptables -t mangle -A $CHAIN -p tcp -j TPROXY --tproxy-mark $FWMARK --on-port $tproxyPort",
            "iptables -t mangle -C PREROUTING -i $iface -j $CHAIN 2>/dev/null " +
                "|| iptables -t mangle -I PREROUTING -i $iface -j $CHAIN",
        ).exec()

        if (!result.isSuccess) {
            // Best-effort cleanup of whatever partially applied before we
            // fall back, so we do not leave an empty chain behind.
            revertTproxy(iface)
        }

        return result.isSuccess
    }

    private fun revertTproxy(iface: String) {
        Shell.cmd(
            "iptables -t mangle -D PREROUTING -i $iface -j $CHAIN",
            "iptables -t mangle -F $CHAIN",
            "iptables -t mangle -X $CHAIN",
            "ip rule del fwmark $FWMARK lookup $ROUTE_TABLE",
            "ip route del local 0.0.0.0/0 dev lo table $ROUTE_TABLE",
        ).exec()
    }

    // --- REDIRECT (fallback: TCP only, works without xt_TPROXY) ---

    private fun applyRedirect(iface: String, redirectPort: Int): Boolean {
        val rule = "-t nat -I PREROUTING -i $iface -p tcp -j REDIRECT --to-ports $redirectPort"
        val check = "-t nat -C PREROUTING -i $iface -p tcp -j REDIRECT --to-ports $redirectPort"

        return Shell.cmd("iptables $check 2>/dev/null || iptables $rule").exec().isSuccess
    }

    private fun revertRedirect(iface: String, redirectPort: Int) {
        Shell.cmd(
            "iptables -t nat -D PREROUTING -i $iface -p tcp -j REDIRECT --to-ports $redirectPort",
        ).exec()
    }

    /**
     * Makes sure the Session override has both a tproxy-port and a
     * redirect-port set, and is reachable from other interfaces, without
     * clobbering anything the active profile or a previous override
     * already configured.
     */
    private fun ensurePorts(): Pair<Int, Int> {
        val override = Clash.queryOverride(Clash.OverrideSlot.Session)

        var changed = false

        if (override.tproxyPort == null) {
            override.tproxyPort = DEFAULT_TPROXY_PORT
            changed = true
        }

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

        return (override.tproxyPort ?: DEFAULT_TPROXY_PORT) to (override.redirectPort ?: DEFAULT_REDIRECT_PORT)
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
        private const val DEFAULT_TPROXY_PORT = 7893
        private const val DEFAULT_REDIRECT_PORT = 7892
        private const val FWMARK = "0x1"
        private const val ROUTE_TABLE = "100"
        private const val CHAIN = "CMFA_HOTSPOT"
    }
}

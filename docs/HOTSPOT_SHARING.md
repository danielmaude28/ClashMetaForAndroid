# Hotspot / tether client sharing (root)

This fork adds an opt-in feature that shares the active Clash.Meta profile
with devices connected to this phone's Wi-Fi hotspot or USB tether, so
those clients follow the same rules without needing a VPN profile of
their own.

**This is a gap the stock Clash Meta for Android app does not fill**: it
only proxies the phone's own traffic through `VpnService`/TUN and has no
transparent-proxy path for other devices at all. This module adds a real
**TPROXY** setup — the same mangle-table + policy-routing approach mihomo
and other Clash.Meta-based router/OpenWrt builds use — so both TCP and
UDP from hotspot clients are covered, with a TCP-only `REDIRECT` fallback
for kernels that lack `xt_TPROXY`.

## Requirements

- The phone is rooted (KernelSU, ReSukiSU, Magisk, ...).
- Root is granted to this app in your root manager. If you use temporary
  root, enable it there yourself before starting Clash; this app never
  shows its own root prompt and never tries to obtain root on its own.
- The hotspot or USB tether is already turned on before you start Clash.
- For full TCP+UDP coverage, the kernel needs `xt_TPROXY` /
  `CONFIG_NF_TARGET_TPROXY` (present on most mainline/GKI Android
  kernels; this is the same requirement other root-based transparent
  proxy / firewall apps have). If it is missing, the module automatically
  falls back to a TCP-only `REDIRECT` rule instead.

## Enabling it

There is no settings-screen toggle in this first version. Enable it by
setting the `hotspot_sharing` boolean preference to `true` in this app's
shared preferences (the same store the rest of the app's network
settings live in), for example by calling
`ServiceStore(context).hotspotSharing = true` from any in-app entry point
you add (the natural next step is wiring a checkbox into
`NetworkSettingsActivity` / `NetworkSettingsDesign`, which this patch
intentionally leaves alone to keep the first version small and
low-risk).

Optionally pin the hotspot interface name with `hotspotInterface` (e.g.
`"ap0"`) if auto-detection (`ap0`, `wlan1`, `swlan0`, `wlan0`, `rndis0`,
in that order) picks the wrong one on your device. Find your device's
real interface name with `ip addr` while the hotspot is on and look for
the one carrying the hotspot's gateway address (often `192.168.43.1` or
similar).

Then (re)start Clash. Check Logs in-app for a line from
`HotspotShareModule` confirming which mode (TPROXY or REDIRECT),
interface and port it applied, or explaining why it did not apply at
all.

## What it actually does

- Ensures Clash.Meta has both a `tproxy-port` and a `redir-port` set, and
  is reachable from other interfaces (`allow-lan`, `bind-address`),
  without overwriting any of these if your profile or a previous override
  already set them.
- **TPROXY mode (preferred):**
  - `ip rule add fwmark 0x1 lookup 100` and
    `ip route add local 0.0.0.0/0 dev lo table 100`, so marked packets
    are delivered locally instead of forwarded onward.
  - A dedicated `CMFA_HOTSPOT` chain in the `mangle` table that marks
    both TCP and UDP packets and hands them to the local `tproxy-port`,
    hooked into `PREROUTING` only for the hotspot/tether interface.
- **REDIRECT fallback (TCP only):** one
  `iptables -t nat -I PREROUTING -i <iface> -p tcp -j REDIRECT --to-ports <port>`
  rule, used automatically if the TPROXY rules fail to apply.
- Either way, only traffic that physically arrives on the hotspot
  interface is touched, so the phone's own outgoing connections are
  never affected — and everything this module added (the chain, the
  `ip rule`/`ip route`, or the REDIRECT rule) is removed again when Clash
  stops.

## Known limitations

- IPv4 only.
- If the hotspot is toggled on/off while Clash is already running, this
  module will not notice; restart Clash afterwards.
- No DNS hijack for hotspot clients; this is not required for TCP/UDP
  rules to work, since mihomo's sniffer can read the destination from
  the TLS SNI / HTTP Host header or UDP payload, but domain-based rules
  that rely on fake-ip DNS specifically will behave like they do for any
  client that isn't using Clash's DNS.
- This has not been built or run on a device as part of this change; test
  it on your own hardware before relying on it, and watch `logcat` for
  `HotspotShareModule` on first run to confirm which mode applied.

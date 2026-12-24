# Hotspot / tether client sharing (root)

This fork adds an opt-in feature that shares the active Clash.Meta profile
with devices connected to this phone's Wi-Fi hotspot or USB tether, so
those clients follow the same rules without needing a VPN profile of
their own.

## Requirements

- The phone is rooted (KernelSU, ReSukiSU, Magisk, ...).
- Root is granted to this app in your root manager. If you use temporary
  root, enable it there yourself before starting Clash; this app never
  shows its own root prompt and never tries to obtain root on its own.
- The hotspot or USB tether is already turned on before you start Clash.

## Enabling it

There is no settings-screen toggle in this first version. Enable it by
setting the `hotspot_sharing` boolean preference to `true` in this app's
shared preferences (the same store the rest of the app's network
settings live in), for example from an adb shell with root:

```
adb shell su -c "run-as com.github.metacubex.clash.meta sh -c 'cat /data/data/com.github.metacubex.clash.meta/shared_prefs/*service*.xml'"
```

or, more simply, call `ServiceStore(context).hotspotSharing = true` from
any in-app entry point you add (the natural next step is wiring a
checkbox into `NetworkSettingsActivity` / `NetworkSettingsDesign`, which
this patch intentionally leaves alone to keep the first version small and
low-risk).

Optionally pin the hotspot interface name with `hotspotInterface` (e.g.
`"ap0"`) if auto-detection (`ap0`, `wlan1`, `swlan0`, `wlan0`, `rndis0`,
in that order) picks the wrong one on your device. Find your device's
real interface name with `ip addr` while the hotspot is on and look for
the one carrying the hotspot's gateway address (often `192.168.43.1` or
similar).

Then (re)start Clash. Check Logs in-app for a line from
`HotspotShareModule` confirming the interface and port it applied, or
explaining why it did not.

## What it actually does

- Ensures Clash.Meta's redirect port is reachable from other interfaces
  (`allow-lan`, `bind-address`), without overwriting any of these if your
  profile or a previous override already set them.
- Adds one rule: `iptables -t nat -I PREROUTING -i <iface> -p tcp -j REDIRECT --to-ports <port>`.
  Because this only matches traffic physically arriving on the hotspot
  interface, it only affects hotspot/tether clients, never the phone's
  own outgoing connections (which never pass back through PREROUTING on
  that interface).
- Removes that exact rule again when Clash stops.

## Known limitations

- TCP only. UDP traffic from hotspot clients (QUIC/HTTP3, UDP games,
  etc.) is not transparently proxied in this version.
- If the hotspot is toggled on/off while Clash is already running, this
  module will not notice; restart Clash afterwards.
- No automatic detection of kernels lacking netfilter `REDIRECT` support;
  check the Clash log if the feature does not seem to apply.
- This has not been built or run on a device as part of this change; test
  it on your own hardware before relying on it, and watch `logcat` for
  `HotspotShareModule` on first run.

# Shadow War — source starter

Native Kotlin Android project. Minimum Android 9 (API 28). Landscape command-style UI.

## Current implemented scope
- Lightweight network snapshot using Android ConnectivityManager.
- DNS UDP latency probe with transaction-ID and response-bit checks.
- TCP connection reachability timing.
- No packet capture, no per-packet logging, no fake tunnel status.

## Important
This is the first source foundation, **not the finished game tunnel**.
A transparent VPN tunnel cannot be made by merely creating a `VpnService` TUN interface.
The selected `hev-socks5-tunnel` engine converts TUN packets into SOCKS5 TCP/UDP flows, so it
requires a SOCKS5 endpoint. To keep the project server-free, Shadow War still needs a local
SOCKS5 router that forwards through protected Android sockets, plus correct TCP handling.
Do not enable a TUN interface until that data path is complete, otherwise game traffic can
be black-holed.

MTU currently is not automatically changed. `VpnService.Builder.setMtu()` changes only
the app's TUN interface MTU, not the carrier/Wi-Fi physical interface or game server route.

## Build
Open in Android Studio with Android SDK 35 and JDK 17, or configure a Gradle 8.9 wrapper.

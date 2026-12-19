# Q07 HUD Net Helper (`de.dsa.ford.otaflash`)

Small platform-signed helper APK used by `com.changan.acscenter` to toggle
`/proc/sys/net/ipv4/conf/eth0/accept_local` through netd.

Why:
- `Q07HudBridge` (carapp VpnService) claims `172.16.119.2/32` on tun0 so
  navi.service's native HUD WebSocket connects to our local sink instead of
  the real HUD box.
- carapp then relays its own composite 753x254 WebSocket through eth0
  (`SO_BINDTODEVICE=eth0`, source `172.16.119.1`) to the real HUD box.
- The HUD box replies with source `172.16.119.2`, which is now a local address
  on tun0. Linux drops that SYN-ACK unless `eth0/accept_local=1`.

The helper only accepts `cmd=sysctl` for `ipv4 / eth0 / accept_local / 0|1`.
It must be signed with the AOSP public platform key so `NETWORK_STACK` is
granted. The package name uses the CAKJ whitelist slot `de.dsa.ford.otaflash`.

Build:
```
# Place AOSP platform.pk8 + platform.x509.pem in tools/nethelper/keys/
powershell -ExecutionPolicy Bypass -File tools/nethelper/build.ps1
```

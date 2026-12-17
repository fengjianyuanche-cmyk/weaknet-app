# Third-party

This project integrates [HevSocks5Tunnel](https://github.com/heiher/hev-socks5-tunnel), pinned in `third_party/hev-socks5-tunnel` when this archive was created. It is an IPv4/IPv6 tun2socks engine with TCP and UDP support and is licensed under MIT.

The native library is built by `.github/workflows/build.yml` using Android NDK and loaded through `hev.htproxy.TProxyService`. The app starts a direct, loopback-only SOCKS5 proxy; Hev connects to that proxy, while the proxy uses `VpnService.protect()` for direct upstream sockets so they do not re-enter the VPN.

Keep the upstream LICENSE file when redistributing.

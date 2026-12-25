# USB Tether

[![CI](https://github.com/alihanagus1-ops/usb-tether/actions/workflows/ci.yml/badge.svg)](https://github.com/alihanagus1-ops/usb-tether/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)
![Platform](https://img.shields.io/badge/Platform-Android%20%7C%20Windows-blue)
![Root](https://img.shields.io/badge/Root-Not%20Required-brightgreen)

[Türkçe Dokümantasyon (README.tr.md)](README.tr.md)

Share your Android phone's cellular internet connection with a Windows PC over a USB cable — no root required (open-source, PdaNet+-style personal utility).

Built with a **Kotlin + Jetpack Compose** Android foreground service running a loopback-only SOCKS5 server (`127.0.0.1:1080`) and a **Python (Tkinter) + `sing-box` v1.14+ TUN** Windows client with full TCP, DNS-over-TCP, and **UDP-over-TCP v2 (UoT)** support.

---

## Screenshots

<p align="center">
  <img src="docs/screenshots/windows-client.png" alt="USB Tether Windows Client" width="520" />
</p>

> *Android screenshots will be added once captured from an unlocked device.*

---

## Architecture

```mermaid
flowchart LR
    A["Windows Apps<br/>(Browser, Games, CLI)"] --> B["sing-box TUN<br/>(USBTetherTun)"]
    B -->|"TCP + DNS over TCP<br/>+ UDP-over-TCP v2"| C["adb forward<br/>tcp:1080 → tcp:1080"]
    C -->|"USB Cable"| D["Android App<br/>SOCKS5 @ 127.0.0.1:1080"]
    D --> E["Phone Cellular /<br/>Default Network"]
```

Why **UDP-over-TCP v2**? Standard `adb forward` only tunnels TCP sockets. To support UDP traffic (QUIC/HTTP3, NTP, VoIP, games) over USB without root, the Windows client configures `sing-box` with `udp_over_tcp` v2 (`sp.v2.udp-over-tcp.arpa`), and the Android server decodes both packet mode (`isConnect = 0`) and connected mode (`isConnect = 1`) before relaying datagrams through `DatagramSocket`.

---

## Features

### Android App (`android-app/`)
- Pure Kotlin **SOCKS5 (RFC 1928)** server (`CONNECT`: IPv4, domain name, IPv6).
- **sing-box UDP-over-TCP v2 (UoT)** server implementation (`sp.v2.udp-over-tcp.arpa`).
- **Loopback-only security invariant:** strictly binds to `127.0.0.1:1080` and refuses non-loopback addresses (`0.0.0.0` throws `IllegalArgumentException`).
- Runs as a resilient **Foreground Service** (`specialUse` + partial `WakeLock`) with a live notification showing upload/download/total bytes, active connections, and a **Stop** action.
- Material 3 (Jetpack Compose) UI displaying status, active network transport (`Cellular` / `Wi-Fi`), connection counts, and resettable data counters.
- Performance tuning (v1.1.1): `64 KB` TCP relay buffer (preserving Linux kernel TCP auto-tuning), `64 KB` buffered UoT reads with reusable frame buffers, `60s` in-memory DNS cache (plus literal IPv4 fast path), and `512` max concurrent connections.
- No root required (`minSdk 26`, `targetSdk 36`).

### Windows Client (`windows-app/`)
- Zero external runtime dependencies (Python standard library + `tkinter`).
- Modern **`sing-box` v1.14+** configuration generator (uses typed DNS servers, `action: "sniff"`, `action: "hijack-dns"`, and `default_domain_resolver`; no deprecated `address` URIs or legacy special outbounds).
- **DNS over TCP** routed through `detour: "socks-out"` to prevent DNS leaks (`cache_capacity: 4096`).
- Lightweight default logging (`warn`, with optional verbose `info` checkbox) and batched Tkinter log inserts so heavy browsing never stalls the UI.
- **Toggleable UDP-over-TCP v2** support (enabled by default; when disabled, rejects non-DNS UDP immediately so browsers fall back to TCP cleanly).
- Automatic `adb` detection, device authorization checks, `adb forward tcp:1080 tcp:1080`, and SOCKS5 readiness verification before starting TUN.
- **Clean network restoration:** gracefully stops `sing-box` (`CTRL_BREAK_EVENT` with fallback to `terminate`/`kill`), removes `adb forward`, deletes temporary config files, and flushes Windows DNS cache on **Disconnect**, window close, or exit.
- Reproducible single-file **`USB-Tether.exe`** build script (`build_exe.ps1`) with embedded `sing-box.exe`, custom icon, no console window, and automatic UAC elevation manifest.

---

## Prerequisites

- **Android phone** with USB Debugging enabled (Android 8.0 / API 26+)
- **USB data cable**
- **Windows 10/11 PC**
- **Android `platform-tools` (`adb`)** — included with Android Studio or downloadable standalone from [developer.android.com](https://developer.android.com/tools/releases/platform-tools)
- *(Optional, only if running/building from source)* **Python 3.11+**, **JDK 17**, and **`sing-box` v1.14+**

---

## Quick Start (End Users)

1. Download **`app-debug.apk`** and **`USB-Tether.exe`** from the [Releases](https://github.com/alihanagus1-ops/usb-tether/releases) page (or build them from source below).
2. Enable **USB Debugging** on your phone (*Settings → About phone → tap Build number 7× → Developer options → USB debugging*).
3. Install the APK on your phone:
   ```powershell
   adb install -r app-debug.apk
   ```
4. Turn off Wi-Fi and enable **Mobile Data** on your phone, open **USB Tether**, and tap **Başlat**.
5. Double-click **`USB-Tether.exe`** on Windows, accept the Administrator (UAC) prompt, and click **Bağlan**.
6. When done, click **Kes** (or close the window) — Windows routes, TUN adapter, and `adb forward` are restored automatically.

---

## Building from Source

### 1. Android APK
```powershell
cd android-app
.\gradlew.bat testDebugUnitTest assembleDebug
```
Output APK: `android-app/app/build/outputs/apk/debug/app-debug.apk`

### 2. Windows App (Run directly with Python)
Download `sing-box-1.14.11-windows-amd64.zip` from [SagerNet/sing-box Releases](https://github.com/SagerNet/sing-box/releases) and place `sing-box.exe` in `windows-app/bin/sing-box.exe`.

```powershell
cd windows-app
py -m unittest -v test_phase2.py
py app.py
```

### 3. Windows Standalone `.exe`
```powershell
cd windows-app
.\build_exe.ps1
```
Output: `USB-Tether.exe` in the repository root (bundles `sing-box.exe`, requests UAC automatically, runs without a console window).

---

## Verification

- **Check external IP** (should match your phone's cellular IP):
  ```powershell
  curl.exe https://api.ipify.org
  ```
- **Test real UDP forwarding** (NTP query over UDP port 123):
  ```powershell
  py -c "import socket; s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.settimeout(5); s.sendto(b'\x1b'+47*b'\0',('pool.ntp.org',123)); d,a=s.recvfrom(1024); print('UDP OK:', a, len(d), 'bytes')"
  ```

---

## Security Notes

- The Android SOCKS5 server **only binds to `127.0.0.1`**. It is never reachable from Wi-Fi, mobile networks, or other devices.
- Traffic enters the phone strictly via `adb forward` over the physical USB cable.
- The Windows app requires Administrator privileges solely to create the ephemeral Wintun virtual network interface and temporary routes.
- No telemetry, no analytics, no hardcoded credentials.

---

## Project Structure

```text
usb-tether/
├── android-app/              # Kotlin + Jetpack Compose SOCKS5 & UoT v2 server
│   └── app/src/
│       ├── main/kotlin/com/usbtether/proxy/
│       │   ├── proxy/        # Socks5Server, ProxyStats, ProxyStateHolder
│       │   ├── service/      # ProxyService (Foreground Service)
│       │   └── ui/           # Compose UI & theme
│       └── test/             # JUnit tests (TCP, domain, UoT v2, loopback enforcement)
├── windows-app/              # Python + Tkinter client & sing-box v1.14 config generator
│   ├── app.py                # GUI entrypoint
│   ├── config_generator.py   # sing-box v1.14+ JSON generator
│   ├── network_manager.py    # adb, UAC, process & cleanup lifecycle
│   ├── test_phase2.py        # Unit tests
│   ├── build_exe.ps1         # Standalone .exe build script
│   └── usb_tether.ico        # Multi-size app icon
├── .github/workflows/ci.yml  # GitHub Actions CI (Android + Windows + sing-box check)
├── LICENSE                   # MIT
└── README.tr.md              # Turkish documentation
```

---

## Credits & License

- Powered by [**sing-box**](https://github.com/SagerNet/sing-box) (SagerNet) for TUN routing and the UDP-over-TCP v2 protocol specification.
- Released under the [MIT License](LICENSE).

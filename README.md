[🇬🇧 English](README.md) | [🇹🇷 Türkçe](README.tr.md)

# System Monitor & Build Notifier (`v1.1.1`)

A unified monitoring, remote-control, and build-notification ecosystem connecting your **Linux PC** (CachyOS / Arch Linux), **Android Companion App**, and **Wear OS Smartwatch** over **Bluetooth RFCOMM/SPP** and **Wi-Fi (HTTP / WebSocket)**.

---

## ✨ Overview & Key Features

- **Real-Time Hardware Telemetry (PC, Phone & Watch)**
  - Live PC metrics: **CPU usage & temperature**, **CPU history sparkline**, **RAM usage**, **Multi-GPU telemetry** (Intel iGPU RC6 busy + NVIDIA/AMD dGPU utilization, temperature, and VRAM), **disk usage**, **network throughput**, and **top processes**.
  - Phone battery level, charging state, and battery temperature relayed to the PC daemon and Wear OS watch.
- **Remote Process Management**
  - Inspect top resource-consuming processes and terminate user processes remotely (`POST /api/kill`) from the watch or API.
- **Media, Audio & Desktop Control**
  - **MPRIS media playback** (`play/pause`, `next`, `previous`) and **PipeWire (`wpctl`) volume/mute** control via `/api/mixer`.
  - **KDE Plasma / KWin workspace actions** (`next_desktop`, `prev_desktop`, `show_desktop`), session **lock / suspend** (`/api/remote-control`), and **live desktop screenshots** (`/api/screenshot` via `spectacle` or `grim`).
- **Bluetooth Proximity Auto-Lock**
  - Monitors watch Bluetooth RSSI (`CACHY_WATCH_MAC`) to automatically **lock the PC and pause active media** when you step away, and **unlock & resume media** when you return.
  - Supports HMAC-SHA256 authenticated manual lock, unlock, and suspend requests from the watch (`PROXIMITY_SECRET`).
- **Terminal Build & Long-Task Notifications**
  - Wraps long commands with `cachy-watch-notify` or tracks them automatically via `desktop/shell-hook.sh` (Zsh/Bash), delivering completion alerts and **haptic feedback** to your watch and phone.
- **Built-in Web Dashboard & API**
  - Live browser dashboard served at `http://localhost:8765` (or `http://<PC_IP>:8765`) backed by WebSockets (`/ws`) and REST endpoints.
- **Wear OS Native Experience**
  - **3-page Wear OS app**: PC Hardware Monitor (with Ongoing **Now Bar** toggle), Proximity Lock & Remote Controls, and Process Killer.
  - **Wear OS Tile** (`System Monitor & Phone`) for quick-glance PC CPU/temp/RAM and phone battery status.
  - **Watch Face Complication** (`SHORT_TEXT`, `RANGED_VALUE`, `LONG_TEXT`) showing live PC CPU% and temperature directly on your watch face.

---

## 🏗️ Architecture

```text
[Linux PC Daemon (desktop/cachy-monitor-daemon.py)]
   │
   ├──► Bluetooth RFCOMM / SPP (Channel 4) ──► [Android Companion (:mobile)] ──► Wearable DataLayer ──► [Wear OS (:wear)]
   │
   └──► HTTP / WebSocket (Port 8765) ────────► [Web Dashboard] / [Wear OS Direct Wi-Fi] / [Android Wi-Fi]
```

### Repository Structure

| Module / Path | Description |
| :--- | :--- |
| `desktop/cachy-monitor-daemon.py` | Python 3 dual-bridge daemon (Bluetooth SPP + HTTP/WebSocket + Proximity Watcher + Web Dashboard) |
| `desktop/install.sh` | Installs `cachy-watch-notify` CLI symlink and enables `cachy-monitor.service` |
| `desktop/cachy-monitor.service` | `systemd --user` service unit for automatic startup |
| `desktop/cachy-watch-notify.sh` | CLI wrapper & manual notification sender |
| `desktop/shell-hook.sh` | Zsh/Bash hook for automatic notifications on commands exceeding a duration threshold |
| `mobile/` | Android Companion App (`com.systemmonitor.mobile`, `v1.1.1`) |
| `wear/` | Wear OS App, Tile, Ongoing Service & Complication (`com.systemmonitor.wear`, `v1.1.1`) |

---

## 📋 Requirements

### Linux PC
- **OS**: Linux (tested on CachyOS / Arch Linux; KDE Plasma 6 recommended for KWin & Spectacle integration)
- **Python**: Python 3.10+ with `psutil` (`sudo pacman -S python-psutil` or `pip install psutil`)
- **Optional (Recommended)**:
  - `python-dbus` & `bluez` (`bluetoothctl`, `hcitool` / BlueZ D-Bus) for Bluetooth SPP SDP registration, MPRIS media info, and proximity RSSI
  - `wireplumber` (`wpctl`) for audio/stream volume control
  - `playerctl` for media toggle
  - `spectacle` or `grim` for `/api/screenshot`
  - `nvidia-smi` / `lspci` for GPU detection and telemetry

### Android & Wear OS
- **Android Companion (`:mobile`)**: Android 11+ (`minSdk = 30`, `targetSdk = 36`)
- **Wear OS (`:wear`)**: Wear OS 3+ (`minSdk = 30`, `targetSdk = 36`)
- **Build Toolchain**: JDK 17, Android SDK (Compile SDK 36), `adb`

---

## 🖥️ PC Daemon Setup

### 1. Install and Start the Service

Clone the repository and run the desktop installer:

```bash
git clone <REPO_URL>
cd system-monitor
./desktop/install.sh
```

> **Note:** Check the `ExecStart` path in `desktop/cachy-monitor.service` and ensure it points to the directory where you cloned the repository before starting the service.

Verify the `systemd` user service:

```bash
systemctl --user status cachy-monitor.service
journalctl --user -u cachy-monitor.service -f
```

Open the Web Dashboard in your browser:
- Local: `http://localhost:8765`
- LAN: `http://<PC_IP>:8765`

### 2. Environment Variables

You can customize daemon behavior via `systemctl --user edit cachy-monitor.service` or shell exports:

| Variable | Default | Description |
| :--- | :--- | :--- |
| `CACHY_MONITOR_PORT` | `8765` | HTTP & WebSocket server port |
| `CACHY_MONITOR_HOST` | `0.0.0.0` | HTTP & WebSocket bind address |
| `CACHY_BT_CHANNEL` | `4` | Bluetooth RFCOMM / SPP channel |
| `CACHY_WATCH_MAC` | Auto-detected / placeholder | Target watch Bluetooth MAC (`<WATCH_BT_MAC>`) for proximity lock (`WATCH_BT_MAC` is also accepted) |
| `PROXIMITY_SECRET` | Built-in default (change in production) | Shared HMAC-SHA256 secret for watch lock/unlock/suspend commands |
| `CACHY_WATCH_MIN_SECONDS` | `15` | Minimum command duration (seconds) before `desktop/shell-hook.sh` sends a notification |

Example `systemd` override (`systemctl --user edit cachy-monitor.service`):

```ini
[Service]
Environment="CACHY_WATCH_MAC=<WATCH_BT_MAC>"
Environment="PROXIMITY_SECRET=<YOUR_STRONG_SECRET>"
Environment="CACHY_MONITOR_PORT=8765"
```

### 3. Terminal Notifications & Shell Hook

Wrap any command directly:

```bash
cachy-watch-notify make -j16
cachy-watch-notify ./gradlew assembleDebug
cachy-watch-notify "Backup completed"
```

Or enable automatic notifications in `~/.zshrc` by sourcing `desktop/shell-hook.sh`:

```bash
source "/path/to/system-monitor/desktop/shell-hook.sh"
```

---

## 📱 Mobile & Wear OS Build / Installation

### 1. Configure PC Host & Secret (Optional for Wi-Fi Mode)

Before building for your local network, update the host list (`<PC_IP>`, `<PC_HOSTNAME>.local`) and matching `PROXIMITY_SECRET` in:
- `mobile/src/main/java/com/systemmonitor/mobile/WifiPcClient.kt`
- `wear/src/main/java/com/systemmonitor/wear/WifiPcPoller.kt`
- `wear/src/main/java/com/systemmonitor/wear/ProximityClient.kt`

### 2. Build APKs

```bash
./gradlew assembleDebug
```

Generated APK paths:
- **Mobile**: `mobile/build/outputs/apk/debug/mobile-debug.apk`
- **Wear OS**: `wear/build/outputs/apk/debug/wear-debug.apk`

### 3. Install via ADB

**Android Phone (USB / ADB):**
```bash
adb -d install -r mobile/build/outputs/apk/debug/mobile-debug.apk
```

**Wear OS Watch (Wi-Fi Debugging):**
1. Enable **Developer Options → ADB debugging → Debug over Wi-Fi** on your watch.
2. Connect and install:
   ```bash
   adb connect <WATCH_IP>:5555
   adb -s <WATCH_IP>:5555 install -r wear/build/outputs/apk/debug/wear-debug.apk
   ```
3. Swipe on your watch face to add the **System Monitor & Phone** Tile, or customize a watch face slot to attach the **PC CPU & Temperature** Complication.

---

## 🔖 Version

- Current release: **`v1.1.1`** (`versionCode = 3` in `:mobile` and `:wear`)

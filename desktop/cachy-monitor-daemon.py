#!/usr/bin/env python3
"""
CachyOS / Linux System Monitor & Build Notifier Daemon
Broadcasting live system metrics and terminal build alerts to Galaxy Watch & Android Phone.

Transports:
1. Bluetooth RFCOMM (SPP - Serial Port Profile, Channel 4, UUID 00001101-0000-1000-8000-00805F9B34FB)
   - Zero Wi-Fi battery drain for Galaxy Watch & Phone
   - Works fully offline / no IP setup needed
2. WebSocket & HTTP REST (Port 8765)
   - For Wi-Fi connection, web dashboard, and local CLI notifications

Zero-dependency core: uses python3 standard library + psutil + dbus.
"""

import sys
import os
import json
import time
import signal
import getpass
import socket
import struct
import hashlib
import hmac
import base64
import asyncio
import threading
import subprocess

try:
    import psutil
except ImportError:
    print("[ERROR] 'psutil' is required. Please install it with: sudo pacman -S python-psutil")
    sys.exit(1)

# Check for dbus (optional but recommended for BlueZ SDP registration)
try:
    import dbus
    import dbus.service
    HAS_DBUS = True
except ImportError:
    HAS_DBUS = False

HTTP_PORT = int(os.environ.get("CACHY_MONITOR_PORT", 8765))
HTTP_HOST = os.environ.get("CACHY_MONITOR_HOST", "0.0.0.0")
BT_RFCOMM_CHANNEL = int(os.environ.get("CACHY_BT_CHANNEL", 4))
SPP_UUID = "00001101-0000-1000-8000-00805F9B34FB"
PROFILE_PATH = "/org/cachy/monitor/spp_profile"

# Connected clients
ws_clients = set()
bt_clients = set()
clients_lock = threading.Lock()

# Latest known stats
latest_pc_stats = {}
latest_phone_stats = {}
last_build_event = None

main_async_loop = None

def get_cpu_temp():
    """Reads CPU temperature from psutil or sysfs."""
    try:
        temps = psutil.sensors_temperatures() if hasattr(psutil, 'sensors_temperatures') else {}
        if temps:
            for key in ['coretemp', 'k10temp', 'zenpower', 'cpu_thermal', 'acpitz']:
                if key in temps and temps[key]:
                    for entry in temps[key]:
                        if 'Package' in entry.label or 'Tctl' in entry.label or 'Tdie' in entry.label:
                            return round(entry.current, 1)
                    return round(temps[key][0].current, 1)
            for name, entries in temps.items():
                if entries:
                    return round(entries[0].current, 1)
    except Exception:
        pass

    try:
        thermal_path = "/sys/class/thermal/thermal_zone0/temp"
        if os.path.exists(thermal_path):
            with open(thermal_path, "r") as f:
                return round(int(f.read().strip()) / 1000.0, 1)
    except Exception:
        pass

    return 0.0

# ---------------------------------------------------------------------------
# Multi-GPU Detection (Intel iGPU + NVIDIA/AMD dGPU, hybrid laptops vb.)
# ---------------------------------------------------------------------------

_rc6_prev = {}      # Intel kartları için önceki RC6 ölçümü: slot -> (rc6_ms, monotonic_ms)
_gpu_name_cache = {}


def _read_sysfs(path, default=None):
    try:
        with open(path, "r") as f:
            return f.read().strip()
    except Exception:
        return default


def _pci_short_name(slot, vendor):
    """lspci çıktısından kısa GPU adı üretir (ör. 'UHD Graphics', 'RTX 3050')."""
    if slot in _gpu_name_cache:
        return _gpu_name_cache[slot]
    name = {"0x8086": "Intel GPU", "0x10de": "NVIDIA GPU", "0x1002": "AMD GPU"}.get(vendor, "GPU")
    try:
        out = subprocess.run(["lspci", "-s", slot], stdout=subprocess.PIPE,
                             stderr=subprocess.DEVNULL, text=True, timeout=2).stdout
        if "[" in out and "]" in out:
            name = out[out.rindex("[") + 1:out.rindex("]")]
            name = name.replace("GeForce ", "").replace(" Mobile", "").replace(" Laptop GPU", "")
    except Exception:
        pass
    _gpu_name_cache[slot] = name
    return name


def _hwmon_temp(device_path):
    hw = os.path.join(device_path, "hwmon")
    try:
        for h in os.listdir(hw):
            t = _read_sysfs(os.path.join(hw, h, "temp1_input"))
            if t:
                return round(int(t) / 1000.0, 1)
    except Exception:
        pass
    return 0.0


def _query_nvidia():
    """nvidia-smi ile tüm NVIDIA kartlarını sorgular: bus_id(son 7 karakter) -> dict."""
    result = {}
    try:
        r = subprocess.run(
            ["nvidia-smi", "--query-gpu=pci.bus_id,name,utilization.gpu,temperature.gpu,memory.used,memory.total",
             "--format=csv,noheader,nounits"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=3)
        if r.returncode == 0:
            for line in r.stdout.strip().splitlines():
                p = [x.strip() for x in line.split(",")]
                if len(p) >= 6:
                    def num(v):
                        try:
                            return float(v)
                        except ValueError:
                            return 0.0
                    result[p[0].lower()[-7:]] = {
                        "name": p[1].replace("NVIDIA ", "").replace("GeForce ", "").replace(" Laptop GPU", ""),
                        "percent": num(p[2]), "temp": num(p[3]),
                        "vram_used_mb": num(p[4]), "vram_total_mb": num(p[5]),
                    }
    except Exception:
        pass
    return result


def _intel_busy(slot, card_path):
    """Intel iGPU yükünü RC6 (boşta kalma) süresinden hesaplar: meşgul% = 100 - rc6%."""
    rc6 = None
    for rel in ("gt/gt0/rc6_residency_ms", "power/rc6_residency_ms"):
        v = _read_sysfs(os.path.join(card_path, rel))
        if v is not None:
            rc6 = int(v)
            break
    if rc6 is None:
        return 0.0
    now = time.monotonic() * 1000.0
    prev = _rc6_prev.get(slot)
    _rc6_prev[slot] = (rc6, now)
    if not prev or now - prev[1] <= 0:
        return 0.0
    idle = (rc6 - prev[0]) / (now - prev[1])
    return round(max(0.0, min(100.0, 100.0 * (1.0 - idle))), 1)


def get_gpu_list():
    """Sistemdeki tüm GPU'ları listeler. Uyuyan dGPU uyandırılmaz (nvidia-smi çağrılmaz)."""
    gpus = []
    seen = set()
    nvidia_data = None
    for card in sorted(os.listdir("/sys/class/drm")):
        if not card.startswith("card") or "-" in card:
            continue
        card_path = os.path.join("/sys/class/drm", card)
        dev = os.path.realpath(os.path.join(card_path, "device"))
        slot = os.path.basename(dev)
        vendor = _read_sysfs(os.path.join(dev, "vendor"), "")
        if slot in seen or vendor not in ("0x8086", "0x10de", "0x1002"):
            continue
        seen.add(slot)
        runtime = _read_sysfs(os.path.join(dev, "power", "runtime_status"), "active")
        sleeping = runtime == "suspended"
        g = {"name": _pci_short_name(slot, vendor), "slot": slot, "percent": 0.0, "temp": 0.0,
             "vram_used_mb": 0.0, "vram_total_mb": 0.0, "sleeping": sleeping}

        if vendor == "0x10de":
            g["kind"] = "discrete"
            if not sleeping:
                if nvidia_data is None:
                    nvidia_data = _query_nvidia()
                g.update(nvidia_data.get(slot.lower()[-7:], {}))
        elif vendor == "0x8086":
            g["kind"] = "integrated"
            g["percent"] = _intel_busy(slot, card_path)
        else:  # AMD
            busy = _read_sysfs(os.path.join(dev, "gpu_busy_percent"))
            g["percent"] = float(busy) if busy else 0.0
            g["temp"] = _hwmon_temp(dev)
            used = _read_sysfs(os.path.join(dev, "mem_info_vram_used"))
            total = _read_sysfs(os.path.join(dev, "mem_info_vram_total"))
            if used and total:
                g["vram_used_mb"] = round(int(used) / 1048576, 1)
                g["vram_total_mb"] = round(int(total) / 1048576, 1)
            g["kind"] = "discrete" if g["vram_total_mb"] > 2048 else "integrated"
        gpus.append(g)

    # Önce harici (discrete) kartlar gelsin
    gpus.sort(key=lambda x: 0 if x["kind"] == "discrete" else 1)
    return gpus


def get_gpu_stats():
    """Geriye dönük uyumluluk: tek GPU özetini (en yüksek yük/sıcaklık) döndürür."""
    gpus = get_gpu_list()
    if not gpus:
        return {"available": False, "name": "N/A", "utilization_percent": 0.0, "temperature": 0.0,
                "vram_used_mb": 0.0, "vram_total_mb": 0.0, "gpus": []}
    main = max(gpus, key=lambda x: x["percent"])
    return {
        "available": True,
        "name": main["name"],
        "utilization_percent": max(x["percent"] for x in gpus),
        "temperature": max(x["temp"] for x in gpus),
        "vram_used_mb": sum(x["vram_used_mb"] for x in gpus),
        "vram_total_mb": sum(x["vram_total_mb"] for x in gpus),
        "gpus": gpus,
    }


# ---------------------------------------------------------------------------
# Network Speed, Disk Usage & Top Processes (Feature 1 & 3)
# ---------------------------------------------------------------------------

_net_prev = None   # (recv_bytes, sent_bytes, monotonic_s)
_cpu_history = []  # son 30 ölçüm
_cached_stats = None
_cached_stats_ts = 0.0


def get_net_rates():
    global _net_prev
    try:
        io = psutil.net_io_counters()
        now = time.monotonic()
        if _net_prev is None or now <= _net_prev[2]:
            _net_prev = (io.bytes_recv, io.bytes_sent, now)
            return 0.0, 0.0
        dt = now - _net_prev[2]
        down_mbps = max(0.0, (io.bytes_recv - _net_prev[0]) / dt / (1024 * 1024))
        up_mbps = max(0.0, (io.bytes_sent - _net_prev[1]) / dt / (1024 * 1024))
        _net_prev = (io.bytes_recv, io.bytes_sent, now)
        return round(down_mbps, 2), round(up_mbps, 2)
    except Exception:
        return 0.0, 0.0


def get_top_processes(limit=4):
    """En çok CPU/RAM tüketen kullanıcı süreçlerini döndürür."""
    procs = []
    cores = max(1, psutil.cpu_count(logical=True) or 1)
    my_uid = os.getuid()
    my_pid = os.getpid()
    try:
        for p in psutil.process_iter(['pid', 'name', 'cpu_percent', 'memory_percent', 'uids']):
            try:
                info = p.info
                if info['pid'] == my_pid:
                    continue
                uids = info.get('uids')
                if uids and uids.real != my_uid:
                    continue
                raw_cpu = info.get('cpu_percent') or 0.0
                # normalize to 0-100% of total CPU or keep raw if <=100
                cpu_norm = round(min(100.0, raw_cpu / cores if raw_cpu > 100.0 else raw_cpu), 1)
                mem_pct = round(info.get('memory_percent') or 0.0, 1)
                procs.append({
                    "pid": info['pid'],
                    "name": (info.get('name') or "proc")[:22],
                    "cpu_percent": cpu_norm,
                    "mem_percent": mem_pct,
                })
            except Exception:
                continue
        procs.sort(key=lambda x: (x["cpu_percent"], x["mem_percent"]), reverse=True)
    except Exception:
        pass
    return procs[:limit]


def kill_user_process(pid: int) -> dict:
    """Kullanıcıya ait bir süreci veya tüm Gradle daemon'larını güvenli şekilde sonlandırır."""
    import signal
    if pid == -999:
        # Özel kod: Tüm Gradle daemon'larını öldür
        killed = 0
        for p in psutil.process_iter(['pid', 'name', 'cmdline']):
            try:
                cmd = " ".join(p.info.get('cmdline') or [])
                if "GradleDaemon" in cmd or "kotlin-compiler" in cmd:
                    os.kill(p.info['pid'], signal.SIGTERM)
                    killed += 1
            except Exception:
                pass
        return {"status": "ok", "killed": killed, "message": f"{killed} Gradle süreci sonlandırıldı"}

    if pid <= 100 or pid == os.getpid():
        return {"status": "error", "message": "Geçersiz PID"}
    try:
        proc = psutil.Process(pid)
        if proc.uids().real != os.getuid():
            return {"status": "error", "message": "Sadece kullanıcı süreçleri kapatılabilir"}
        name = proc.name()
        proc.terminate()
        return {"status": "ok", "pid": pid, "name": name, "message": f"{name} ({pid}) sonlandırıldı"}
    except Exception as e:
        return {"status": "error", "message": str(e)}


# ---------------------------------------------------------------------------
# Proximity Lock & KDE Session Control (Project 6 Integration)
# ---------------------------------------------------------------------------

import fcntl

def _detect_default_watch_mac() -> str:
    env_mac = (os.environ.get("CACHY_WATCH_MAC") or os.environ.get("WATCH_BT_MAC") or "").strip()
    if env_mac:
        return env_mac
    try:
        r = subprocess.run(
            ["bluetoothctl", "devices", "Paired"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=1.5
        )
        if r.returncode == 0:
            for line in r.stdout.splitlines():
                if any(k in line.lower() for k in ("watch", "galaxy watch", "pixel watch", "wear")):
                    parts = line.split()
                    if len(parts) >= 2 and ":" in parts[1]:
                        return parts[1].strip()
    except Exception:
        pass
    return os.environ.get("CACHY_WATCH_MAC", "A0:B0:BD:85:77:6B")


PROXIMITY_SECRET = os.environ.get("PROXIMITY_SECRET", "cachyos-galaxy-watch7-hmac-secret-2026").encode("utf-8")
WATCH_BT_MAC = _detect_default_watch_mac()
PROXIMITY_CONFIG_PATH = os.path.expanduser("~/.config/cachy-proximity.json")
_auto_lock_enabled = True
_pause_media_on_lock = True
_rssi_threshold = -76
_current_rssi = -42
_filtered_rssi = -45.0
_last_nonce = None
_locked_by_proximity = False
_away_lock_triggered = False
_players_paused_by_lock = []
_is_shutting_down = False
_shutdown_event = None


def handle_shutdown_signal(signum, frame):
    global _is_shutting_down
    if _is_shutting_down:
        return
    _is_shutting_down = True
    if main_async_loop and _shutdown_event:
        try:
            main_async_loop.call_soon_threadsafe(_shutdown_event.set)
        except Exception:
            pass


try:
    signal.signal(signal.SIGTERM, handle_shutdown_signal)
    signal.signal(signal.SIGINT, handle_shutdown_signal)
except Exception:
    pass


def _load_proximity_config():
    global _auto_lock_enabled, _pause_media_on_lock, _rssi_threshold, WATCH_BT_MAC
    try:
        if os.path.exists(PROXIMITY_CONFIG_PATH):
            with open(PROXIMITY_CONFIG_PATH, "r", encoding="utf-8") as f:
                cfg = json.load(f)
                _auto_lock_enabled = bool(cfg.get("auto_lock", True))
                _pause_media_on_lock = bool(cfg.get("pause_media", True))
                _rssi_threshold = int(cfg.get("threshold", -68))
                if cfg.get("watch_mac"):
                    WATCH_BT_MAC = str(cfg["watch_mac"]).strip()
    except Exception:
        pass


def _save_proximity_config():
    try:
        os.makedirs(os.path.dirname(PROXIMITY_CONFIG_PATH), exist_ok=True)
        with open(PROXIMITY_CONFIG_PATH, "w", encoding="utf-8") as f:
            json.dump({
                "auto_lock": _auto_lock_enabled,
                "pause_media": _pause_media_on_lock,
                "threshold": _rssi_threshold,
                "watch_mac": WATCH_BT_MAC
            }, f, indent=2)
    except Exception:
        pass


_load_proximity_config()


def _lock_session():
    """KDE Plasma oturumunu kilitler ve aktif medyaları duraklatır."""
    _pause_all_media()
    locked_via_dbus = False
    try:
        r = subprocess.run(
            ["qdbus6", "org.freedesktop.ScreenSaver", "/ScreenSaver", "org.freedesktop.ScreenSaver.Lock"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=1.5
        )
        locked_via_dbus = (r.returncode == 0)
    except Exception:
        pass
    if not locked_via_dbus:
        try:
            subprocess.Popen(["loginctl", "lock-session"])
        except Exception:
            pass


def _unlock_session():
    """KDE Plasma oturumunun kilidini açar."""
    try:
        subprocess.Popen(["loginctl", "unlock-sessions", "--no-ask-password"])
    except Exception:
        pass
    try:
        out = subprocess.run(["loginctl", "list-sessions", "--no-legend"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=1).stdout
        curr_user = os.environ.get("USER") or getpass.getuser()
        for line in out.splitlines():
            parts = line.split()
            # Yalnızca bir koltuğa (seat0 vb.) bağlı gerçek grafik oturumunu aç, manager oturumunu atla
            if len(parts) >= 4 and parts[2] == curr_user and parts[3] != "-":
                subprocess.Popen(["loginctl", "unlock-session", parts[0], "--no-ask-password"])
    except Exception:
        pass


_last_bt_reconnect_try = 0.0


def ensure_watch_connected(min_interval: float = 15.0):
    """Saat Bluetooth bağlantısı kopmuşsa periyodik olarak arka planda yeniden bağlar.
    BlueZ 5.87'de tüm profilleri (özellikle HID ve Hands-Free) zorlayan Device1.Connect
    yerine yalnızca AVRCP profilini bağlar. Bu sayede hem ACL radyo bağlantısı kurulup
    RSSI takibi yapılır hem de input profile segfault çökmesi engellenir.
    """
    global _last_bt_reconnect_try
    now = time.time()
    if now - _last_bt_reconnect_try < min_interval:
        return
    _last_bt_reconnect_try = now
    try:
        dev_path = "/org/bluez/hci0/dev_" + WATCH_BT_MAC.replace(":", "_")
        chk = subprocess.run(
            ["qdbus6", "--system", "org.bluez", dev_path, "org.freedesktop.DBus.Properties.Get", "org.bluez.Device1", "Connected"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=0.8
        )
        if chk.returncode == 0 and chk.stdout.strip().lower() == "true":
            return
        # bluetoothd son 60 saniye icinde yeniden basladiysa zorla baglama (crash dongusunu onle)
        bt_ts = subprocess.run(
            ["systemctl", "show", "-p", "ActiveEnterTimestampMonotonic", "--value", "bluetooth.service"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=0.8
        )
        if bt_ts.returncode == 0 and bt_ts.stdout.strip().isdigit():
            uptime_sec = time.monotonic() - (int(bt_ts.stdout.strip()) / 1_000_000.0)
            if 0 <= uptime_sec < 60.0:
                return
        # Sadece AVRCP (0000110e) profilini bağla, ses/HID profil yarışlarını ve çökmeyi önle
        subprocess.Popen(
            ["qdbus6", "--system", "org.bluez", dev_path, "org.bluez.Device1.ConnectProfile", "0000110e-0000-1000-8000-00805f9b34fb"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
        )
    except Exception:
        pass


def _pause_all_media():
    """Tüm aktif MPRIS medya oynatıcılarını duraklatır ve kilit açıldığında devam ettirmek üzere kaydeder."""
    global _players_paused_by_lock
    if not _pause_media_on_lock:
        return
    try:
        r = subprocess.run(["qdbus6"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=1.0)
        players = [line.strip() for line in r.stdout.splitlines() if "org.mpris.MediaPlayer2." in line]
        playing_now = []
        for p in players:
            try:
                st = subprocess.run(
                    ["qdbus6", p, "/org/mpris/MediaPlayer2", "org.freedesktop.DBus.Properties.Get",
                     "org.mpris.MediaPlayer2.Player", "PlaybackStatus"],
                    stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=0.8
                )
                if "playing" in st.stdout.strip().lower():
                    playing_now.append(p)
            except Exception:
                pass
        # Eğer Properties.Get desteklemeyen bir tarayıcı çalıyorsa ama ses akışı varsa tüm MPRIS oyuncularını kaydet
        if not playing_now and players and len(_get_audio_streams()) > 0:
            playing_now = list(players)
        if playing_now:
            _players_paused_by_lock = playing_now
            for p in players:
                subprocess.Popen(["qdbus6", p, "/org/mpris/MediaPlayer2", "org.mpris.MediaPlayer2.Player.Pause"])
    except Exception:
        pass


def _resume_paused_media():
    """Kilitlenirken duraklatılmış olan medya oynatıcılarını otomatik devam ettirir (Play)."""
    global _players_paused_by_lock
    if not _pause_media_on_lock or not _players_paused_by_lock:
        return
    to_resume = list(_players_paused_by_lock)
    _players_paused_by_lock = []
    for p in to_resume:
        try:
            subprocess.Popen(["qdbus6", p, "/org/mpris/MediaPlayer2", "org.mpris.MediaPlayer2.Player.Play"])
        except Exception:
            pass


def get_session_locked() -> bool:
    try:
        r = subprocess.run(
            ["qdbus6", "org.freedesktop.ScreenSaver", "/ScreenSaver", "org.freedesktop.ScreenSaver.GetActive"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=1.5
        )
        if r.returncode == 0:
            return r.stdout.strip().lower() == "true"
    except Exception:
        pass
    return False


def probe_watch_rssi(active_probe: bool = False) -> int:
    """
    Gerçek zamanlı Bluetooth RSSI ölçümü:
    - Pasif HCI okuması yapar; saatin donanım bağlantı handle'ı üzerinden yerel radyo RSSI değerini anında alır.
    - Saate sürekli L2CAP paketleri gönderip saatin pilini tüketmez ve uykusunu bölmez.
    - Ani sinyal dalgalanmalarını (el hareketi, vücut engellemesi) Exponential Moving Average (EMA) ile yumuşatır.
    """
    global _current_rssi, _filtered_rssi
    HCIGETCONNINFO = 0x800448d5
    bdaddr = bytes(int(x, 16) for x in reversed(WATCH_BT_MAC.split(":")))
    req = struct.pack("<6sBB24s", bdaddr, 1, 0, b"\x00" * 24)
    s = None
    try:
        s = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_RAW, socket.BTPROTO_HCI)
        s.settimeout(0.6)
        s.bind((0,))
        res = fcntl.ioctl(s.fileno(), HCIGETCONNINFO, req)
        handle = struct.unpack("<H", res[8:10])[0]
        if handle == 0:
            _current_rssi = -99
            _filtered_rssi = -99.0
            return _current_rssi

        flt = struct.pack("<IIIH2s", 1 << 4, 1 << 14, 0, 0x1405, b"\x00\x00")
        s.setsockopt(socket.SOL_HCI, 2, flt)
        pkt = struct.pack("<BHBH", 0x01, 0x1405, 2, handle)
        s.send(pkt)
        data = s.recv(64)
        if len(data) >= 10 and data[1] == 0x0e:
            raw_rssi = struct.unpack("<b", data[9:10])[0]
            if raw_rssi >= 0:
                # Masa başı / Yakın: -48 ile -35 dBm arası
                dbm = -48 + min(13, raw_rssi * 2)
            else:
                # Masa çevresi / Uzaklaşma eğrisi (abartısız): -60, -62, -64, ...
                dbm = -58 + (raw_rssi * 2)

            # Asimetrik EMA filtresi: uzaklaşırken ani dalgalanmaları yumuşat (%70/%30),
            # masaya dönerken kilit açma gecikmesini önlemek için hızlı toparlan (%25/%75).
            if _filtered_rssi <= -90.0:
                _filtered_rssi = float(dbm)
            elif dbm > _filtered_rssi:
                _filtered_rssi = (0.25 * _filtered_rssi) + (0.75 * dbm)
            else:
                _filtered_rssi = (0.70 * _filtered_rssi) + (0.30 * dbm)

            _current_rssi = int(round(max(-99.0, min(-30.0, _filtered_rssi))))
            return _current_rssi
    except socket.timeout:
        # Geçici HCI yanıt gecikmesinde sinyali -99'a çakma, son değeri koru
        return _current_rssi
    except Exception:
        _current_rssi = -99
        _filtered_rssi = -99.0
        return _current_rssi
    finally:
        if s is not None:
            try:
                s.close()
            except Exception:
                pass
    return _current_rssi


def get_watch_rssi() -> int:
    return _current_rssi


def proximity_watcher_worker():
    """Arka planda saat mesafesini (RSSI) izler; uzaklasinca PC'yi kilitler, yaklasinca acar."""
    global _locked_by_proximity, _away_lock_triggered
    away_strikes = 0
    near_strikes = 0
    print(f"[Proximity] Watcher active for {WATCH_BT_MAC} (auto_lock={_auto_lock_enabled}, threshold={_rssi_threshold} dBm)", flush=True)
    while True:
        try:
            # Otomatik Bluetooth baglanti kontrolü (yakınlık kilidi aktifken daha sık yeniden bağlan)
            ensure_watch_connected(min_interval=5.0 if _locked_by_proximity else 15.0)

            rssi = probe_watch_rssi(active_probe=False)
            is_locked = get_session_locked()

            if not is_locked:
                _locked_by_proximity = False
                _away_lock_triggered = False
                near_strikes = 0
                if _players_paused_by_lock:
                    _resume_paused_media()

            unlock_threshold = max(-62, _rssi_threshold + 16)
            if _auto_lock_enabled:
                if rssi <= _rssi_threshold:
                    near_strikes = 0
                    if not _away_lock_triggered:
                        away_strikes += 1
                        if is_locked:
                            # Ekran zaten elle kilitlenmişse uzaklaşmayı tetiklenmiş say,
                            # ancak kullanıcının kendi kilitleme iradesini ezmemek için
                            # _locked_by_proximity bayrağını True yapma.
                            _away_lock_triggered = True
                        elif away_strikes >= 6:
                            # 6 arka arkaya örnek (~15 saniye) boyunca sinyal zayıfsa veya bağlantı kopmuşsa kilitle
                            print(f"[Proximity] Watch away (RSSI {rssi} <= {_rssi_threshold} dBm) -> Locking PC & Pausing Media", flush=True)
                            _lock_session()
                            _locked_by_proximity = True
                            _away_lock_triggered = True
                elif rssi >= unlock_threshold:
                    near_strikes += 1
                    away_strikes = 0
                    # Kilit açma masa başına gelindiğinde (>= -62 dBm, 2 örnek ~5 sn)
                    if near_strikes >= 2:
                        _away_lock_triggered = False
                        if _locked_by_proximity and is_locked:
                            print(f"[Proximity] Watch returned (RSSI {rssi} dBm >= {unlock_threshold} dBm) -> Unlocking PC & Resuming Media", flush=True)
                            _unlock_session()
                            _locked_by_proximity = False
                            _resume_paused_media()
                else:
                    away_strikes = 0
                    near_strikes = max(0, near_strikes - 1)
            else:
                away_strikes = 0
                near_strikes = 0
                _away_lock_triggered = False
        except Exception as e:
            print(f"[Proximity Watcher Error]: {e}", flush=True)
        time.sleep(2.5)


def handle_proximity_action(data: dict) -> dict:
    global _auto_lock_enabled, _pause_media_on_lock, _rssi_threshold, _last_nonce, _locked_by_proximity
    action = data.get("action", "status")

    if action == "challenge":
        _last_nonce = hashlib.sha256(f"{time.time()}-{os.urandom(8).hex()}".encode()).hexdigest()[:24]
        return {"status": "ok", "nonce": _last_nonce}

    if action in ("lock", "unlock", "suspend"):
        nonce = str(data.get("nonce") or "").strip()
        sig = str(data.get("signature") or "").strip()
        if not nonce or not sig:
            return {"status": "error", "message": "Eksik nonce veya HMAC imzası"}
        if not _last_nonce or not hmac.compare_digest(nonce, _last_nonce):
            return {"status": "error", "message": "Geçersiz veya tekrar kullanılan nonce"}
        expected = hmac.new(PROXIMITY_SECRET, f"{action}:{nonce}".encode(), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(sig.lower(), expected.lower()):
            return {"status": "error", "message": "HMAC imza doğrulaması başarısız"}
        _last_nonce = None

        if action == "lock":
            _lock_session()
            return {"status": "ok", "locked": True, "message": "PC kilitlendi & medya durduruldu"}
        elif action == "unlock":
            _locked_by_proximity = False
            _unlock_session()
            _resume_paused_media()
            return {"status": "ok", "locked": False, "message": "PC kilidi açıldı & medya başlatıldı"}
        elif action == "suspend":
            _pause_all_media()
            subprocess.Popen(["systemctl", "suspend"])
            return {"status": "ok", "locked": True, "message": "PC uykuya alındı"}

    if action == "config":
        if "auto_lock" in data:
            _auto_lock_enabled = bool(data["auto_lock"])
        if "pause_media" in data:
            _pause_media_on_lock = bool(data["pause_media"])
        if "threshold" in data:
            _rssi_threshold = int(data["threshold"])
        _save_proximity_config()

    locked = get_session_locked()
    rssi = get_watch_rssi()
    return {
        "status": "shutting_down" if _is_shutting_down else "ok",
        "shutting_down": _is_shutting_down,
        "locked": locked,
        "rssi": rssi,
        "threshold": _rssi_threshold,
        "auto_lock": _auto_lock_enabled,
        "pause_media": _pause_media_on_lock,
        "watch_mac": WATCH_BT_MAC,
        "hostname": socket.gethostname()
    }


# ---------------------------------------------------------------------------
# Rotary Audio, App Mixer, Media & KDE Window Control (Project 7 Integration)
# ---------------------------------------------------------------------------

def _parse_wpctl_vol(target: str):
    """Returns (percent_int, muted_bool) for a wpctl target."""
    try:
        r = subprocess.run(["wpctl", "get-volume", target],
                           stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=1.0)
        if r.returncode == 0 and "Volume:" in r.stdout:
            out = r.stdout.strip()
            muted = "MUTED" in out
            num_str = out.split("Volume:")[1].split()[0]
            pct = int(round(float(num_str) * 100))
            return max(0, min(150, pct)), muted
    except Exception:
        pass
    return 50, False


def _get_audio_streams():
    """Parses active PipeWire audio streams from `wpctl status`."""
    streams = []
    try:
        r = subprocess.run(["wpctl", "status"],
                           stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=1.5)
        if r.returncode != 0:
            return streams
        in_audio = False
        in_streams = False
        for line in r.stdout.splitlines():
            stripped = line.strip()
            if stripped.startswith("Audio"):
                in_audio = True
            elif stripped.startswith("Video") or stripped.startswith("Settings"):
                in_audio = False
                in_streams = False
            elif in_audio and "Streams:" in line:
                in_streams = True
            elif in_streams:
                # Match top-level stream lines like "92. Brave" (ignore channel lines with '>')
                if ">" in line or not stripped:
                    continue
                clean = stripped.lstrip("└├│─ ").strip()
                if "." in clean:
                    id_part, name_part = clean.split(".", 1)
                    if id_part.isdigit():
                        sid = int(id_part)
                        name = name_part.split("[")[0].strip()[:20]
                        vol, muted = _parse_wpctl_vol(str(sid))
                        streams.append({"id": sid, "name": name or f"Stream {sid}", "volume": vol, "muted": muted})
    except Exception:
        pass
    return streams[:5]


def _get_mpris_info() -> dict:
    """Returns active MPRIS media metadata (title, artist, playing, app) via dbus."""
    best = {"media_title": "", "media_artist": "", "media_playing": False, "media_app": ""}
    if not HAS_DBUS:
        return best
    try:
        bus = dbus.SessionBus()
        names = [n for n in bus.list_names() if n.startswith("org.mpris.MediaPlayer2.")]
        # Prefer plasma-browser-integration or spotify/vlc for richer metadata
        names.sort(key=lambda n: 0 if "plasma-browser-integration" in n else 1)
        for name in names:
            try:
                obj = bus.get_object(name, "/org/mpris/MediaPlayer2")
                props = dbus.Interface(obj, "org.freedesktop.DBus.Properties")
                status = str(props.Get("org.mpris.MediaPlayer2.Player", "PlaybackStatus"))
                playing = status.lower() == "playing"
                meta = props.Get("org.mpris.MediaPlayer2.Player", "Metadata")
                title = str(meta.get("xesam:title", "")).strip()
                artists = meta.get("xesam:artist", [])
                artist = str(artists[0]).strip() if artists else ""
                app_short = name.replace("org.mpris.MediaPlayer2.", "").split(".")[0].capitalize()
                cand = {
                    "media_title": title,
                    "media_artist": artist,
                    "media_playing": playing,
                    "media_app": app_short
                }
                if playing and title:
                    return cand
                if title and not best["media_title"]:
                    best = cand
            except Exception:
                continue
    except Exception:
        pass
    return best


def _mpris_cmd(method: str):
    """Calls PlayPause / Next / Previous on the first active MPRIS player via qdbus6."""
    try:
        r = subprocess.run(["qdbus6"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=1.0)
        players = [line.strip() for line in r.stdout.splitlines() if "org.mpris.MediaPlayer2." in line]
        for p in players:
            subprocess.Popen(["qdbus6", p, "/org/mpris/MediaPlayer2", f"org.mpris.MediaPlayer2.Player.{method}"])
            break
    except Exception:
        pass


def handle_mixer_action(data: dict) -> dict:
    action = data.get("action", "status")
    target = str(data.get("target", "@DEFAULT_AUDIO_SINK@"))

    if action == "set_volume":
        pct = max(0, min(150, int(data.get("volume", 50))))
        subprocess.run(["wpctl", "set-volume", target, f"{pct}%"], timeout=1.0)
    elif action == "step_volume":
        delta = int(data.get("delta", 5))
        op = f"{abs(delta)}%+" if delta >= 0 else f"{abs(delta)}%-"
        subprocess.run(["wpctl", "set-volume", "-l", "1.5", target, op], timeout=1.0)
    elif action == "toggle_mute":
        subprocess.run(["wpctl", "set-mute", target, "toggle"], timeout=1.0)
    elif action == "media_play_pause":
        _mpris_cmd("PlayPause")
    elif action == "media_next":
        _mpris_cmd("Next")
    elif action == "media_prev":
        _mpris_cmd("Previous")
    elif action == "next_desktop":
        subprocess.Popen(["qdbus6", "org.kde.KWin", "/KWin", "org.kde.KWin.nextDesktop"])
    elif action == "prev_desktop":
        subprocess.Popen(["qdbus6", "org.kde.KWin", "/KWin", "org.kde.KWin.previousDesktop"])
    elif action == "show_desktop":
        try:
            r = subprocess.run(["qdbus6", "org.kde.KWin", "/KWin", "org.kde.KWin.showingDesktop"],
                               stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=1.0)
            cur = r.stdout.strip().lower() == "true"
            subprocess.Popen(["qdbus6", "org.kde.KWin", "/KWin", "org.kde.KWin.showDesktop", "false" if cur else "true"])
        except Exception:
            pass

    master_vol, master_muted = _parse_wpctl_vol("@DEFAULT_AUDIO_SINK@")
    streams = _get_audio_streams()
    mpris = _get_mpris_info()
    return {
        "status": "ok",
        "hostname": socket.gethostname(),
        "master_volume": master_vol,
        "master_muted": master_muted,
        "streams": streams,
        "media_title": mpris["media_title"],
        "media_artist": mpris["media_artist"],
        "media_playing": mpris["media_playing"],
        "media_app": mpris["media_app"]
    }


def collect_pc_stats():
    """Collects current system metrics (cached for 1.5s to avoid redundant process scans)."""
    global latest_pc_stats, _cpu_history, _cached_stats, _cached_stats_ts
    now_mono = time.monotonic()
    if _cached_stats is not None and (now_mono - _cached_stats_ts) < 1.5:
        return _cached_stats
    _cached_stats_ts = now_mono
    vm = psutil.virtual_memory()
    gpu = get_gpu_stats()
    cpu_temp = get_cpu_temp()
    cpu_pct = round(psutil.cpu_percent(interval=None), 1)
    _cpu_history.append(cpu_pct)
    if len(_cpu_history) > 30:
        _cpu_history = _cpu_history[-30:]

    down_mbps, up_mbps = get_net_rates()
    try:
        du = psutil.disk_usage("/")
        disk_pct = round(du.percent, 1)
        disk_free_gb = round(du.free / (1024**3), 1)
    except Exception:
        disk_pct, disk_free_gb = 0.0, 0.0

    top_procs = get_top_processes(4)

    total_clients = len(ws_clients) + len(bt_clients)
    stats = {
        "type": "pc_stats",
        "hostname": socket.gethostname(),
        "cpu_percent": cpu_pct,
        "cpu_temp": cpu_temp,
        "cpu_cores": psutil.cpu_count(logical=True),
        "cpu_history": list(_cpu_history),
        "ram_percent": round(vm.percent, 1),
        "ram_used_gb": round((vm.total - vm.available) / (1024**3), 2),
        "ram_total_gb": round(vm.total / (1024**3), 2),
        "gpu_available": gpu["available"],
        "gpu_percent": gpu["utilization_percent"],
        "gpu_temp": gpu["temperature"],
        "gpu_vram_used_mb": gpu["vram_used_mb"],
        "gpu_vram_total_mb": gpu["vram_total_mb"],
        "gpus": gpu["gpus"],
        "net_down_mbps": down_mbps,
        "net_up_mbps": up_mbps,
        "disk_percent": disk_pct,
        "disk_free_gb": disk_free_gb,
        "top_processes": top_procs,
        "timestamp": int(time.time()),
        "connected_clients": total_clients,
        "bluetooth_clients": len(bt_clients),
        "websocket_clients": len(ws_clients)
    }
    latest_pc_stats = stats
    _cached_stats = stats
    return stats


# ---------------------------------------------------------------------------
# Unified Broadcast (Both Bluetooth & WebSocket)
# ---------------------------------------------------------------------------

def broadcast_to_bluetooth(message_dict: dict):
    """Sends JSON line over all active Bluetooth RFCOMM sockets."""
    if not bt_clients:
        return
    raw_data = (json.dumps(message_dict) + "\n").encode('utf-8')
    with clients_lock:
        dead = []
        for sock in list(bt_clients):
            try:
                sock.sendall(raw_data)
            except Exception:
                dead.append(sock)
        for sock in dead:
            bt_clients.discard(sock)
            try:
                sock.close()
            except Exception:
                pass

async def broadcast_to_websocket(message_dict: dict):
    """Sends JSON message to all connected WebSocket clients."""
    if not ws_clients:
        return
    text = json.dumps(message_dict)
    dead = []
    for client in list(ws_clients):
        try:
            await client.send_text(text)
        except Exception:
            dead.append(client)
    for client in dead:
        ws_clients.discard(client)

def broadcast_sync(message_dict: dict):
    """Broadcasts to Bluetooth synchronously and schedules WebSocket broadcast."""
    broadcast_to_bluetooth(message_dict)
    if main_async_loop and main_async_loop.is_running():
        asyncio.run_coroutine_threadsafe(broadcast_to_websocket(message_dict), main_async_loop)


# ---------------------------------------------------------------------------
# Bluetooth RFCOMM Server Thread
# ---------------------------------------------------------------------------

def register_bluez_spp():
    """Registers the SPP Profile with BlueZ via D-Bus."""
    if not HAS_DBUS:
        print("[Bluetooth] dbus module not found, relying on raw RFCOMM channel 4")
        return None
    try:
        bus = dbus.SystemBus()
        manager = dbus.Interface(bus.get_object('org.bluez', '/org/bluez'), 'org.bluez.ProfileManager1')
        opts = {
            'Name': 'CachyOS System Monitor SPP',
            'Role': 'server',
            'Channel': dbus.UInt16(BT_RFCOMM_CHANNEL),
            'AutoConnect': dbus.Boolean(True)
        }
        manager.RegisterProfile(PROFILE_PATH, SPP_UUID, opts)
        print(f"[Bluetooth] BlueZ SPP Profile registered on Channel {BT_RFCOMM_CHANNEL} (UUID: {SPP_UUID})")
        return manager
    except Exception as e:
        print(f"[Bluetooth] Notice: BlueZ profile registration info: {e}")
        return None

def handle_bluetooth_client(client_sock, client_info):
    """Handles an active Bluetooth RFCOMM client connection."""
    global latest_phone_stats
    print(f"[Bluetooth] 📱 Client connected: {client_info}")
    with clients_lock:
        bt_clients.add(client_sock)

    try:
        # Send initial stats immediately
        init_stats = collect_pc_stats()
        client_sock.sendall((json.dumps(init_stats) + "\n").encode('utf-8'))
        if latest_phone_stats:
            client_sock.sendall((json.dumps(latest_phone_stats) + "\n").encode('utf-8'))
        if last_build_event:
            client_sock.sendall((json.dumps(last_build_event) + "\n").encode('utf-8'))

        # Buffer for incoming JSON lines from phone/watch
        buffer = ""
        while True:
            data = client_sock.recv(1024)
            if not data:
                break
            buffer += data.decode('utf-8', errors='ignore')
            while "\n" in buffer:
                line, buffer = buffer.split("\n", 1)
                line = line.strip()
                if not line:
                    continue
                try:
                    msg = json.loads(line)
                    msg_type = msg.get("type")
                    if msg_type == "phone_stats":
                        latest_phone_stats = msg
                        print(f"[Bluetooth Phone] 🔋 Battery: {msg.get('battery_level')}% ({'Charging' if msg.get('is_charging') else 'Battery'}) Temp: {msg.get('battery_temperature')}°C")
                        # Broadcast phone stats to all other clients (e.g. watch or web dashboard)
                        broadcast_sync(msg)
                except Exception as e:
                    print(f"[Bluetooth Recv Error]: {e}")
    except Exception as e:
        print(f"[Bluetooth Client {client_info} closed]: {e}")
    finally:
        with clients_lock:
            bt_clients.discard(client_sock)
        try:
            client_sock.close()
        except Exception:
            pass
        print(f"[Bluetooth] Client disconnected: {client_info}. Total BT clients: {len(bt_clients)}")

def bluetooth_server_worker():
    """Background thread running the Bluetooth RFCOMM server."""
    if not hasattr(socket, 'AF_BLUETOOTH'):
        print("[Bluetooth] AF_BLUETOOTH not supported by this OS.")
        return

    bluez_mgr = register_bluez_spp()

    server_sock = None
    try:
        server_sock = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)
        server_sock.bind(("00:00:00:00:00:00", BT_RFCOMM_CHANNEL))
        server_sock.listen(4)
        print(f"[Bluetooth] 🚀 RFCOMM Server listening on Channel {BT_RFCOMM_CHANNEL}...")

        while True:
            client_sock, client_info = server_sock.accept()
            t = threading.Thread(target=handle_bluetooth_client, args=(client_sock, client_info), daemon=True)
            t.start()
    except Exception as e:
        print(f"[Bluetooth Server Error]: {e}")
    finally:
        if server_sock:
            try:
                server_sock.close()
            except Exception:
                pass
        if bluez_mgr:
            try:
                bluez_mgr.UnregisterProfile(PROFILE_PATH)
            except Exception:
                pass


# ---------------------------------------------------------------------------
# WebSocket Client Wrapper
# ---------------------------------------------------------------------------

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

class WebSocketClient:
    def __init__(self, reader, writer):
        self.reader = reader
        self.writer = writer
        self.is_open = True

    async def send_text(self, text: str):
        if not self.is_open:
            return
        try:
            payload = text.encode('utf-8')
            length = len(payload)
            header = bytearray([0x81])

            if length <= 125:
                header.append(length)
            elif length <= 65535:
                header.append(126)
                header.extend(struct.pack("!H", length))
            else:
                header.append(127)
                header.extend(struct.pack("!Q", length))

            self.writer.write(header + payload)
            await self.writer.drain()
        except Exception:
            self.is_open = False

    async def read_frame(self):
        try:
            header = await self.reader.readexactly(2)
            if not header or len(header) < 2:
                return None
            b1, b2 = header[0], header[1]
            opcode = b1 & 0x0F
            is_masked = bool(b2 & 0x80)
            payload_len = b2 & 0x7F

            if opcode == 0x8:
                return None

            if payload_len == 126:
                ext = await self.reader.readexactly(2)
                payload_len = struct.unpack("!H", ext)[0]
            elif payload_len == 127:
                ext = await self.reader.readexactly(8)
                payload_len = struct.unpack("!Q", ext)[0]

            mask_key = None
            if is_masked:
                mask_key = await self.reader.readexactly(4)

            payload_data = await self.reader.readexactly(payload_len)
            if is_masked and mask_key:
                unmasked = bytearray(payload_len)
                for i in range(payload_len):
                    unmasked[i] = payload_data[i] ^ mask_key[i % 4]
                payload_data = bytes(unmasked)

            return opcode, payload_data
        except Exception:
            return None


HTML_DASHBOARD = """<!DOCTYPE html>
<html lang="tr">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>CachyOS System Monitor</title>
    <style>
        * { box-sizing: border-box; margin: 0; padding: 0; font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; }
        body { background: #0b0d14; color: #f0f0f5; padding: 2rem; display: flex; flex-direction: column; align-items: center; }
        .container { max-width: 900px; width: 100%; }
        h1 { font-size: 1.8rem; margin-bottom: 0.5rem; color: #00f0ff; display: flex; align-items: center; gap: 0.5rem; }
        .subtitle { color: #8892b0; margin-bottom: 1.5rem; }
        .badge-bar { display: flex; gap: 0.75rem; margin-bottom: 2rem; flex-wrap: wrap; }
        .badge { display: flex; align-items: center; gap: 6px; padding: 6px 14px; border-radius: 20px; font-size: 0.82rem; font-weight: 600; }
        .badge-bt { background: #0f2c42; color: #38bdf8; border: 1px solid #38bdf844; }
        .badge-wifi { background: #132d20; color: #4ade80; border: 1px solid #4ade8044; }
        .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(250px, 1fr)); gap: 1.5rem; margin-bottom: 2rem; }
        .card { background: #141724; border: 1px solid #23293d; border-radius: 16px; padding: 1.5rem; position: relative; overflow: hidden; }
        .card::before { content: ""; position: absolute; top: 0; left: 0; right: 0; height: 4px; background: linear-gradient(90deg, #00f0ff, #7928ca); }
        .card-title { font-size: 0.85rem; text-transform: uppercase; letter-spacing: 1px; color: #8892b0; margin-bottom: 0.5rem; }
        .card-value { font-size: 2.2rem; font-weight: 700; color: #ffffff; }
        .card-sub { font-size: 0.85rem; color: #00f0ff; margin-top: 0.5rem; }
        .terminal-box { background: #06070a; border: 1px solid #23293d; border-radius: 12px; padding: 1.2rem; font-family: monospace; font-size: 0.9rem; }
        .live-dot { width: 10px; height: 10px; background: #00ffaa; border-radius: 50%; display: inline-block; animation: pulse 1.5s infinite; }
        @keyframes pulse { 0% { opacity: 0.3; } 50% { opacity: 1; } 100% { opacity: 0.3; } }
    </style>
</head>
<body>
    <div class="container">
        <h1><span class="live-dot"></span> CachyOS System Monitor Daemon</h1>
        <p class="subtitle">Galaxy Watch & Android Phone Unified Bridge</p>

        <div class="badge-bar">
            <div class="badge badge-bt"><span>🔵</span> Bluetooth RFCOMM: Kanal 4 Aktif</div>
            <div class="badge badge-wifi"><span>🟢</span> WebSocket / HTTP: Port 8765 Aktif</div>
            <div class="badge" style="background:#261833; color:#d8b4fe; border:1px solid #c084fc44;" id="client-count">👥 0 İstemci Bağlı</div>
        </div>

        <div class="grid">
            <div class="card">
                <div class="card-title">İşlemci (CPU)</div>
                <div class="card-value" id="cpu-pct">-- %</div>
                <div class="card-sub" id="cpu-temp">Sıcaklık: -- °C</div>
            </div>
            <div class="card">
                <div class="card-title">Bellek (RAM)</div>
                <div class="card-value" id="ram-pct">-- %</div>
                <div class="card-sub" id="ram-gb">-- / -- GB</div>
            </div>
            <div class="card">
                <div class="card-title">Ekran Kartı (GPU)</div>
                <div class="card-value" id="gpu-pct">-- %</div>
                <div class="card-sub" id="gpu-temp">Sıcaklık: -- °C</div>
            </div>
            <div class="card">
                <div class="card-title">Bağlı Telefon (S21 FE)</div>
                <div class="card-value" id="phone-batt">-- %</div>
                <div class="card-sub" id="phone-sub">Bluetooth / Wi-Fi bekleniyor...</div>
            </div>
        </div>

        <div class="card">
            <div class="card-title" style="margin-bottom: 1rem;">Son Terminal Derleme Bildirimi</div>
            <div class="terminal-box" id="build-box">Henüz derleme bildirimi alınmadı.<br>Test etmek için terminalde: <code>cachy-watch-notify "make"</code></div>
        </div>
    </div>

    <script>
        const ws = new WebSocket(`ws://${location.host}/ws`);
        ws.onmessage = (e) => {
            const data = JSON.parse(e.data);
            if (data.type === 'pc_stats') {
                document.getElementById('cpu-pct').innerText = `${data.cpu_percent}%`;
                document.getElementById('cpu-temp').innerText = `Sıcaklık: ${data.cpu_temp}°C`;
                document.getElementById('ram-pct').innerText = `${data.ram_percent}%`;
                document.getElementById('ram-gb').innerText = `${data.ram_used_gb} / ${data.ram_total_gb} GB`;
                document.getElementById('gpu-pct').innerText = `${data.gpu_percent}%`;
                document.getElementById('gpu-temp').innerText = `Sıcaklık: ${data.gpu_temp}°C`;
                document.getElementById('client-count').innerText = `👥 ${data.bluetooth_clients} BT, ${data.websocket_clients} WS Bağlı`;
            } else if (data.type === 'phone_stats') {
                document.getElementById('phone-batt').innerText = `${data.battery_level}% 🔋`;
                document.getElementById('phone-sub').innerText = `${data.is_charging ? '⚡ ' + (data.charge_type || 'Şarj Oluyor') : 'Pilde'} • ${data.battery_temperature}°C`;
            } else if (data.type === 'build_event') {
                const box = document.getElementById('build-box');
                const timeStr = new Date(data.timestamp * 1000).toLocaleTimeString();
                box.textContent = '';
                const tsSpan = document.createElement('span');
                tsSpan.style.color = '#00ffaa';
                tsSpan.textContent = `[${timeStr}] `;
                const cmdStrong = document.createElement('strong');
                cmdStrong.textContent = String(data.command ?? '');
                const arrowText = document.createTextNode(' → ');
                const statusSpan = document.createElement('span');
                statusSpan.style.color = data.status === 'success' ? '#00ffaa' : '#ff5555';
                statusSpan.textContent = String(data.status ?? '').toUpperCase();
                const durText = document.createTextNode(` (${data.duration_seconds ?? 0} sn)`);
                box.append(tsSpan, cmdStrong, arrowText, statusSpan, durText);
            }
        };
    </script>
</body>
</html>
"""

async def handle_connection(reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
    global last_build_event, latest_phone_stats
    try:
        request_line = await reader.readline()
        if not request_line:
            writer.close()
            return

        req_parts = request_line.decode('utf-8', errors='ignore').strip().split()
        if len(req_parts) < 2:
            writer.close()
            return

        method, path = req_parts[0], req_parts[1]
        headers = {}
        while True:
            line = await reader.readline()
            if not line or line == b'\r\n' or line == b'\n':
                break
            line_str = line.decode('utf-8', errors='ignore').strip()
            if ":" in line_str:
                k, v = line_str.split(":", 1)
                headers[k.strip().lower()] = v.strip()

        # WebSocket Upgrade
        if headers.get("upgrade", "").lower() == "websocket" and "sec-websocket-key" in headers:
            key = headers["sec-websocket-key"]
            accept_hash = hashlib.sha1((key + WS_GUID).encode('utf-8')).digest()
            accept_key = base64.b64encode(accept_hash).decode('utf-8')

            response = (
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                f"Sec-WebSocket-Accept: {accept_key}\r\n\r\n"
            )
            writer.write(response.encode('utf-8'))
            await writer.drain()

            ws_client = WebSocketClient(reader, writer)
            ws_clients.add(ws_client)
            print(f"[WS] Client connected. Total WS clients: {len(ws_clients)}")

            stats = collect_pc_stats()
            await ws_client.send_text(json.dumps(stats))
            if latest_phone_stats:
                await ws_client.send_text(json.dumps(latest_phone_stats))
            if last_build_event:
                await ws_client.send_text(json.dumps(last_build_event))

            while ws_client.is_open:
                frame = await ws_client.read_frame()
                if frame is None:
                    break
                opcode, data = frame
                if opcode == 0x1:
                    try:
                        msg = json.loads(data.decode('utf-8'))
                        msg_type = msg.get("type")
                        if msg_type == "phone_stats":
                            latest_phone_stats = msg
                            broadcast_sync(msg)
                        elif msg_type == "ping":
                            await ws_client.send_text(json.dumps({"type": "pong", "time": time.time()}))
                    except Exception as e:
                        print(f"[WS Recv Error]: {e}")

            ws_clients.discard(ws_client)
            print(f"[WS] Client disconnected. Total WS clients: {len(ws_clients)}")
            return

        # HTTP REST Endpoints
        content_length = int(headers.get("content-length", 0))
        body = b""
        if content_length > 0:
            body = await reader.readexactly(content_length)

        if path.startswith("/api/stats"):
            stats = collect_pc_stats()
            payload = json.dumps({
                "pc": stats,
                "phone": latest_phone_stats,
                "last_build": last_build_event
            }).encode('utf-8')
            res = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/json; charset=utf-8\r\n"
                "Access-Control-Allow-Origin: *\r\n"
                f"Content-Length: {len(payload)}\r\n\r\n"
            ).encode('utf-8') + payload
            writer.write(res)
            await writer.drain()

        elif path.startswith("/api/notify") and method == "POST":
            try:
                data = json.loads(body.decode('utf-8'))
                build_event = {
                    "type": "build_event",
                    "command": data.get("command", "Process"),
                    "duration_seconds": data.get("duration_seconds", 0),
                    "exit_code": data.get("exit_code", 0),
                    "status": "success" if data.get("exit_code", 0) == 0 else "error",
                    "timestamp": int(time.time()),
                    "message": data.get("message", "")
                }
                last_build_event = build_event
                print(f"[NOTIFY] Build: {build_event['command']} ({build_event['status']}) - {build_event['duration_seconds']}s")
                broadcast_sync(build_event)
                res_body = b'{"status":"ok","broadcasted":true}'
            except Exception as e:
                res_body = json.dumps({"error": str(e)}).encode('utf-8')

            res = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/json\r\n"
                "Access-Control-Allow-Origin: *\r\n"
                f"Content-Length: {len(res_body)}\r\n\r\n"
            ).encode('utf-8') + res_body
            writer.write(res)
            await writer.drain()

        elif path.startswith("/api/phone-status") and method == "POST":
            try:
                data = json.loads(body.decode('utf-8'))
                data["type"] = "phone_stats"
                data["timestamp"] = int(time.time())
                latest_phone_stats = data
                broadcast_sync(data)
                res_body = b'{"status":"ok"}'
            except Exception as e:
                res_body = json.dumps({"error": str(e)}).encode('utf-8')
            res = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/json\r\n"
                "Access-Control-Allow-Origin: *\r\n"
                f"Content-Length: {len(res_body)}\r\n\r\n"
            ).encode('utf-8') + res_body
            writer.write(res)
            await writer.drain()

        elif path.startswith("/api/kill") and method == "POST":
            try:
                data = json.loads(body.decode('utf-8'))
                pid = int(data.get("pid", 0))
                result = kill_user_process(pid)
                res_body = json.dumps(result).encode('utf-8')
            except Exception as e:
                res_body = json.dumps({"status": "error", "message": str(e)}).encode('utf-8')
            res = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/json; charset=utf-8\r\n"
                "Access-Control-Allow-Origin: *\r\n"
                f"Content-Length: {len(res_body)}\r\n\r\n"
            ).encode('utf-8') + res_body
            writer.write(res)
            await writer.drain()

        elif path.startswith("/api/proximity"):
            try:
                data = json.loads(body.decode('utf-8')) if body else {}
                result = handle_proximity_action(data)
                res_body = json.dumps(result).encode('utf-8')
            except Exception as e:
                res_body = json.dumps({"status": "error", "message": str(e)}).encode('utf-8')
            res = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/json; charset=utf-8\r\n"
                "Access-Control-Allow-Origin: *\r\n"
                f"Content-Length: {len(res_body)}\r\n\r\n"
            ).encode('utf-8') + res_body
            writer.write(res)
            await writer.drain()

        elif path.startswith("/api/mixer"):
            try:
                data = json.loads(body.decode('utf-8')) if body else {}
                result = handle_mixer_action(data)
                res_body = json.dumps(result).encode('utf-8')
            except Exception as e:
                res_body = json.dumps({"status": "error", "message": str(e)}).encode('utf-8')
            res = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/json; charset=utf-8\r\n"
                "Access-Control-Allow-Origin: *\r\n"
                f"Content-Length: {len(res_body)}\r\n\r\n"
            ).encode('utf-8') + res_body
            writer.write(res)
            await writer.drain()

        elif path.startswith("/api/batteries"):
            try:
                import urllib.request as _ur
                with _ur.urlopen("http://127.0.0.1:8799/api/batteries", timeout=2) as _r:
                    res_body = _r.read()
            except Exception as e:
                res_body = json.dumps({"batteries": [], "error": str(e)}).encode('utf-8')
            res = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/json; charset=utf-8\r\n"
                "Access-Control-Allow-Origin: *\r\n"
                f"Content-Length: {len(res_body)}\r\n\r\n"
            ).encode('utf-8') + res_body
            writer.write(res)
            await writer.drain()

        elif path.startswith("/api/watch-battery") and method == "POST":
            try:
                data = json.loads(body.decode('utf-8')) if body else {}
                pct = max(0, min(100, int(data.get("pct", -1))))
                charging = bool(data.get("charging", False))
                cache_p = os.path.expanduser("~/.cache/nova-watch-bat.json")
                os.makedirs(os.path.dirname(cache_p), exist_ok=True)
                with open(cache_p, "w", encoding="utf-8") as _f:
                    json.dump({"pct": pct, "charging": charging, "ts": time.time(), "source": "watch-relay"}, _f)
                result = {"status": "ok", "pct": pct, "charging": charging}
                res_body = json.dumps(result).encode('utf-8')
            except Exception as e:
                res_body = json.dumps({"status": "error", "message": str(e)}).encode('utf-8')
            res = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/json; charset=utf-8\r\n"
                "Access-Control-Allow-Origin: *\r\n"
                f"Content-Length: {len(res_body)}\r\n\r\n"
            ).encode('utf-8') + res_body
            writer.write(res)
            await writer.drain()

        elif path.startswith("/api/remote-control") and method == "POST":
            try:
                data = json.loads(body.decode('utf-8')) if body else {}
                act = (data.get("action") or "").strip()
                if act == "lock":
                    subprocess.Popen(["loginctl", "lock-session"])
                    result = {"status": "ok", "message": "Ekran kilitlendi."}
                elif act == "suspend":
                    subprocess.Popen(["systemctl", "suspend"])
                    result = {"status": "ok", "message": "Uyku moduna geçiliyor."}
                elif act == "media_toggle":
                    subprocess.Popen(["playerctl", "-a", "play-pause"])
                    result = {"status": "ok", "message": "Medya oynat/duraklat gönderildi."}
                else:
                    result = {"status": "error", "message": "Geçersiz komut."}
                res_body = json.dumps(result, ensure_ascii=False).encode('utf-8')
            except Exception as e:
                res_body = json.dumps({"status": "error", "message": str(e)}).encode('utf-8')
            res = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/json; charset=utf-8\r\n"
                "Access-Control-Allow-Origin: *\r\n"
                f"Content-Length: {len(res_body)}\r\n\r\n"
            ).encode('utf-8') + res_body
            writer.write(res)
            await writer.drain()

        elif path.startswith("/api/screenshot"):
            shot_path = f"/tmp/cachy_shot_{os.getpid()}.png"
            img_bytes = None
            err_msg = "Ekran görüntüsü alınamadı."
            try:
                if os.path.exists(shot_path):
                    os.remove(shot_path)
                for shot_cmd in (["spectacle", "-b", "-n", "-o", shot_path], ["grim", shot_path]):
                    try:
                        p = subprocess.run(shot_cmd, capture_output=True, text=True, timeout=8)
                        if p.returncode == 0 and os.path.exists(shot_path) and os.path.getsize(shot_path) > 0:
                            with open(shot_path, "rb") as _sf:
                                img_bytes = _sf.read()
                            break
                        err_msg = (p.stderr or p.stdout or err_msg).strip()[:200]
                    except FileNotFoundError:
                        continue
            except Exception as e:
                err_msg = str(e)
            finally:
                try:
                    if os.path.exists(shot_path):
                        os.remove(shot_path)
                except Exception:
                    pass
            if img_bytes:
                res = (
                    "HTTP/1.1 200 OK\r\n"
                    "Content-Type: image/png\r\n"
                    "Access-Control-Allow-Origin: *\r\n"
                    f"Content-Length: {len(img_bytes)}\r\n\r\n"
                ).encode('utf-8') + img_bytes
            else:
                res_body = json.dumps({"status": "error", "message": err_msg}, ensure_ascii=False).encode('utf-8')
                res = (
                    "HTTP/1.1 500 Internal Server Error\r\n"
                    "Content-Type: application/json; charset=utf-8\r\n"
                    "Access-Control-Allow-Origin: *\r\n"
                    f"Content-Length: {len(res_body)}\r\n\r\n"
                ).encode('utf-8') + res_body
            writer.write(res)
            await writer.drain()

        else:
            page = HTML_DASHBOARD.encode('utf-8')
            res = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: text/html; charset=utf-8\r\n"
                f"Content-Length: {len(page)}\r\n\r\n"
            ).encode('utf-8') + page
            writer.write(res)
            await writer.drain()

    except Exception:
        pass
    finally:
        try:
            writer.close()
            await writer.wait_closed()
        except Exception:
            pass


async def background_poller():
    """Periodically broadcasts PC stats to all connected Bluetooth & WebSocket clients."""
    while not _is_shutting_down:
        try:
            has_clients = len(ws_clients) > 0 or len(bt_clients) > 0
            if has_clients:
                stats = collect_pc_stats()
                broadcast_sync(stats)
            await asyncio.sleep(2.0)
        except asyncio.CancelledError:
            break
        except Exception as e:
            print(f"[Poller Error]: {e}")
            await asyncio.sleep(2.0)


async def main():
    global main_async_loop, _shutdown_event
    main_async_loop = asyncio.get_running_loop()
    _shutdown_event = asyncio.Event()
    if _is_shutting_down:
        _shutdown_event.set()

    print("=" * 65)
    print(f"🚀 CachyOS System Monitor Dual-Bridge Daemon")
    print(f"🔵 Bluetooth: RFCOMM Channel {BT_RFCOMM_CHANNEL} (SPP Profile Active)")
    print(f"🟢 Wi-Fi/HTTP: http://{HTTP_HOST}:{HTTP_PORT} (WebSocket on /ws)")
    print("=" * 65)

    # Start Bluetooth RFCOMM server thread
    bt_thread = threading.Thread(target=bluetooth_server_worker, daemon=True)
    bt_thread.start()

    # Start Proximity Auto-Lock & RSSI Watcher thread
    prox_thread = threading.Thread(target=proximity_watcher_worker, daemon=True)
    prox_thread.start()

    # Start Asyncio HTTP & WebSocket server
    server = await asyncio.start_server(handle_connection, HTTP_HOST, HTTP_PORT)
    poller_task = asyncio.create_task(background_poller())

    async with server:
        await _shutdown_event.wait()
        print("[Daemon] Shutdown signal received! Broadcasting shutdown...", flush=True)
        try:
            broadcast_sync({"type": "system_event", "event": "shutdown", "shutting_down": True})
        except Exception:
            pass
        # Saatin kapanma durumunu algılayıp arka plan servisini kapatması için 2.5 saniye bekle
        await asyncio.sleep(2.5)
        poller_task.cancel()
        try:
            await poller_task
        except asyncio.CancelledError:
            pass


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        print("\n[INFO] Daemon stopped.")

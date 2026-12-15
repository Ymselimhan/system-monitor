[🇬🇧 English](README.md) | [🇹🇷 Türkçe](README.tr.md)

# System Monitor & Build Notifier (`v1.1.1`)

**Linux PC** (CachyOS / Arch Linux), **Android Companion Uygulaması** ve **Wear OS Akıllı Saati** **Bluetooth RFCOMM/SPP** ve **Wi-Fi (HTTP / WebSocket)** üzerinden birbirine bağlayan gerçek zamanlı sistem izleme, uzaktan kontrol ve derleme bildirim ekosistemi.

---

## ✨ Proje Özeti ve Temel Özellikler

- **Gerçek Zamanlı Donanım Telemetrisi (PC, Telefon ve Saat)**
  - Canlı PC metrikleri: **CPU kullanımı ve sıcaklığı**, **CPU geçmiş grafiği (sparkline)**, **RAM kullanımı**, **çoklu GPU desteği** (Intel iGPU RC6 yükü + NVIDIA/AMD dGPU kullanımı, sıcaklığı ve VRAM), **disk kullanımı**, **ağ hızları** ve **en çok kaynak tüketen süreçler**.
  - Bağlı Android telefonun pil seviyesi, şarj durumu ve pil sıcaklığı PC daemon'ına ve Wear OS saate canlı olarak aktarılır.
- **Uzaktan Süreç Durdurma**
  - En yüksek CPU/RAM tüketen süreçleri görüntüleyin ve saat veya API üzerinden kullanıcı süreçlerini uzaktan sonlandırın (`POST /api/kill`).
- **Medya, Ses ve Ekran / Masaüstü Kontrolü**
  - `/api/mixer` üzerinden **MPRIS medya kontrolü** (oynat/duraklat, sonraki, önceki) ve **PipeWire (`wpctl`) ses/sessiz** yönetimi.
  - `/api/remote-control` ve KWin ile **sanal masaüstü geçişleri**, **masaüstünü göster**, **ekran kilitleme / uyku modu** ve `/api/screenshot` üzerinden (`spectacle` veya `grim`) **anlık ekran görüntüsü**.
- **Bluetooth Yakınlık Kilidi (Proximity Auto-Lock)**
  - Saatin Bluetooth RSSI sinyalini (`CACHY_WATCH_MAC`) takip ederek PC'den uzaklaştığınızda **oturumu kilitler ve çalan medyayı duraklatır**, yaklaştığınızda **kilidi açıp medyayı devam ettirir**.
  - Saatten gönderilen manuel kilitleme, kilit açma ve uyku komutlarını `PROXIMITY_SECRET` ile HMAC-SHA256 imzasıyla doğrular.
- **Terminal Derleme ve Uzun Görev Bildirimleri**
  - `cachy-watch-notify` komutuyla veya `desktop/shell-hook.sh` (Zsh/Bash) kancasıyla uzun süren derleme/komutlar tamamlandığında saate ve telefona bildirim ile **haptik titreşim uyarısı** gönderir.
- **Dahili Web Dashboard ve API**
  - WebSocket (`/ws`) ve REST uç noktalarıyla `http://localhost:8765` (veya `http://<PC_IP>:8765`) adresinde canlı web izleme paneli sunar.
- **Yerel Wear OS Deneyimi**
  - **3 sayfalı Wear OS arayüzü**: PC Donanım Monitörü (Ongoing **Now Bar** aç/kapat), Yakınlık Kilidi & Uzaktan Kontroller ve Süreç Sonlandırıcı.
  - **Wear OS Tile** (`System Monitor & Phone`): Tek kaydırmayla PC CPU/sıcaklık/RAM ve telefon pil özeti.
  - **Saat Kadranı Komplikasyonu (Complication)**: `SHORT_TEXT`, `RANGED_VALUE` ve `LONG_TEXT` desteğiyle kadran üzerinde canlı PC CPU % ve sıcaklık gösterimi.

---

## 🏗️ Mimari

```text
[Linux PC Daemon (desktop/cachy-monitor-daemon.py)]
   │
   ├──► Bluetooth RFCOMM / SPP (Kanal 4) ──► [Android Companion (:mobile)] ──► Wearable DataLayer ──► [Wear OS (:wear)]
   │
   └──► HTTP / WebSocket (Port 8765) ──────► [Web Dashboard] / [Wear OS Doğrudan Wi-Fi] / [Android Wi-Fi]
```

### Dizin Yapısı

| Modül / Yol | Açıklama |
| :--- | :--- |
| `desktop/cachy-monitor-daemon.py` | Python 3 çift köprülü daemon (Bluetooth SPP + HTTP/WebSocket + Yakınlık Kilidi + Web Dashboard) |
| `desktop/install.sh` | `cachy-watch-notify` CLI kısayolunu kurar ve `cachy-monitor.service` servisini etkinleştirir |
| `desktop/cachy-monitor.service` | Otomatik başlatma için `systemd --user` servis tanımı |
| `desktop/cachy-watch-notify.sh` | Komut sarmalayıcı ve manuel bildirim CLI aracı |
| `desktop/shell-hook.sh` | Belirlenen süreyi aşan komutlar için otomatik Zsh/Bash bildirim kancası |
| `mobile/` | Android Companion Uygulaması (`com.systemmonitor.mobile`, `v1.1.1`) |
| `wear/` | Wear OS Uygulaması, Tile, Ongoing Servis ve Complication (`com.systemmonitor.wear`, `v1.1.1`) |

---

## 📋 Gereksinimler

### Linux PC
- **İşletim Sistemi**: Linux (CachyOS / Arch Linux üzerinde test edilmiştir; KWin ve Spectacle entegrasyonu için KDE Plasma 6 önerilir)
- **Python**: Python 3.10+ ve `psutil` (`sudo pacman -S python-psutil` veya `pip install psutil`)
- **İsteğe Bağlı (Önerilen)**:
  - Bluetooth SPP SDP kaydı, MPRIS medya bilgisi ve yakınlık RSSI takibi için `python-dbus` ve `bluez`
  - Ses/akış kontrolü için `wireplumber` (`wpctl`)
  - Medya oynat/duraklat için `playerctl`
  - `/api/screenshot` için `spectacle` veya `grim`
  - GPU tespiti ve telemetrisi için `nvidia-smi` / `lspci`

### Android ve Wear OS
- **Android Telefon (`:mobile`)**: Android 11+ (`minSdk = 30`, `targetSdk = 36`)
- **Wear OS Saat (`:wear`)**: Wear OS 3+ (`minSdk = 30`, `targetSdk = 36`)
- **Derleme Araçları**: JDK 17, Android SDK (Compile SDK 36), `adb`

---

## 🖥️ PC Daemon Kurulumu

### 1. Kurulum Scripti ve Systemd Servisi

Depoyu klonlayın ve masaüstü kurulum scriptini çalıştırın:

```bash
git clone <REPO_URL>
cd system-monitor
./desktop/install.sh
```

> **Not:** Servisi başlatmadan önce `desktop/cachy-monitor.service` içindeki `ExecStart` yolunun deponun bulunduğu dizini doğru gösterdiğinden emin olun.

`systemd` kullanıcı servisini doğrulayın:

```bash
systemctl --user status cachy-monitor.service
journalctl --user -u cachy-monitor.service -f
```

Web Dashboard'a tarayıcıdan erişin:
- Yerel: `http://localhost:8765`
- Ağ üzerinden: `http://<PC_IP>:8765`

### 2. Ortam Değişkenleri

Daemon davranışını `systemctl --user edit cachy-monitor.service` veya ortam değişkenleriyle özelleştirebilirsiniz:

| Değişken | Varsayılan | Açıklama |
| :--- | :--- | :--- |
| `CACHY_MONITOR_PORT` | `8765` | HTTP ve WebSocket dinleme portu |
| `CACHY_MONITOR_HOST` | `0.0.0.0` | HTTP ve WebSocket bağlanma adresi |
| `CACHY_BT_CHANNEL` | `4` | Bluetooth RFCOMM / SPP kanalı |
| `CACHY_WATCH_MAC` | Otomatik algılama / yer tutucu | Yakınlık kilidi için hedef saat Bluetooth MAC adresi (`<WATCH_BT_MAC>`) (`WATCH_BT_MAC` de desteklenir) |
| `PROXIMITY_SECRET` | Dahili varsayılan (üretimde değiştirin) | Saatten gelen kilit/açma/uyku komutları için HMAC-SHA256 paylaşılan gizli anahtarı |
| `CACHY_WATCH_MIN_SECONDS` | `15` | `desktop/shell-hook.sh` tarafından bildirim gönderilecek minimum komut süresi (saniye) |

Örnek `systemd` yapılandırması (`systemctl --user edit cachy-monitor.service`):

```ini
[Service]
Environment="CACHY_WATCH_MAC=<WATCH_BT_MAC>"
Environment="PROXIMITY_SECRET=<GUCLU_GIZLI_ANAHTAR>"
Environment="CACHY_MONITOR_PORT=8765"
```

### 3. Terminal Bildirimleri ve Shell Hook

Herhangi bir komutu doğrudan sararak çalıştırın:

```bash
cachy-watch-notify make -j16
cachy-watch-notify ./gradlew assembleDebug
cachy-watch-notify "Yedekleme tamamlandı"
```

Veya `~/.zshrc` dosyanıza `desktop/shell-hook.sh` ekleyerek uzun komutlar için otomatik bildirim alın:

```bash
source "/path/to/system-monitor/desktop/shell-hook.sh"
```

---

## 📱 Mobil ve Saat Derleme / Kurulum

### 1. PC Adresi ve Gizli Anahtarı Yapılandırma (Wi-Fi Modu İçin)

Yerel ağınız için derlemeden önce `<PC_IP>`, `<PC_HOSTNAME>.local` ve eşleşen `PROXIMITY_SECRET` değerlerini şu dosyalarda güncelleyin:
- `mobile/src/main/java/com/systemmonitor/mobile/WifiPcClient.kt`
- `wear/src/main/java/com/systemmonitor/wear/WifiPcPoller.kt`
- `wear/src/main/java/com/systemmonitor/wear/ProximityClient.kt`

### 2. APK Derleme

```bash
./gradlew assembleDebug
```

Oluşturulan APK dosyaları:
- **Mobil**: `mobile/build/outputs/apk/debug/mobile-debug.apk`
- **Wear OS**: `wear/build/outputs/apk/debug/wear-debug.apk`

### 3. ADB ile Cihazlara Yükleme

**Android Telefon (USB / ADB):**
```bash
adb -d install -r mobile/build/outputs/apk/debug/mobile-debug.apk
```

**Wear OS Saat (Wi-Fi ADB):**
1. Saatte **Geliştirici Seçenekleri → ADB hata ayıklama → Wi-Fi üzerinden hata ayıklama** ayarını açın.
2. Bağlanıp yükleyin:
   ```bash
   adb connect <WATCH_IP>:5555
   adb -s <WATCH_IP>:5555 install -r wear/build/outputs/apk/debug/wear-debug.apk
   ```
3. Kurulumdan sonra saat kadranını kaydırarak **System Monitor & Phone** Tile'ını ekleyebilir veya kadran özelleştirmeden **PC CPU & Sıcaklık** Komplikasyonunu seçebilirsiniz.

---

## 🔖 Sürüm

- Güncel sürüm: **`v1.1.1`** (`:mobile` ve `:wear` modüllerinde `versionCode = 3`)

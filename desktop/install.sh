#!/bin/bash
set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BIN_DEST="$HOME/.local/bin/cachy-watch-notify"
SYSTEMD_USER_DIR="$HOME/.config/systemd/user"

echo "🔧 CachyOS System Monitor Masaüstü Kurulumu Başlatılıyor..."

# 1. CLI scriptini ~/.local/bin dizinine bağla
mkdir -p "$HOME/.local/bin"
chmod +x "$SCRIPT_DIR/cachy-watch-notify.sh"
chmod +x "$SCRIPT_DIR/cachy-monitor-daemon.py"
ln -sf "$SCRIPT_DIR/cachy-watch-notify.sh" "$BIN_DEST"
echo "✅ CLI kısayolu oluşturuldu: $BIN_DEST"

# 2. Systemd servisini kur
mkdir -p "$SYSTEMD_USER_DIR"
cp "$SCRIPT_DIR/cachy-monitor.service" "$SYSTEMD_USER_DIR/cachy-monitor.service"
systemctl --user daemon-reload
systemctl --user enable --now cachy-monitor.service
echo "✅ Systemd servisi başlatıldı (cachy-monitor.service)"

echo ""
echo "🎉 Kurulum Tamamlandı!"
echo "• Bluetooth SPP Kanalı 4 ve Wi-Fi Port 8765 dinlemede."
echo "• Durumu kontrol etmek için: systemctl --user status cachy-monitor.service"
echo "• Test için terminalde: cachy-watch-notify 'Test Bildirimi'"

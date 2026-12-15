#!/bin/bash
# =============================================================================
# cachy-watch-notify — Build & Long Task Notifier for Galaxy Watch & Phone
# =============================================================================

DAEMON_URL="http://127.0.0.1:8765/api/notify"

show_help() {
    cat << EOF
Kullanım:
  1. Komutu sararak çalıştırma (Süreyi ve başarıyı otomatik ölçer):
     cachy-watch-notify make -j16
     cachy-watch-notify cargo build --release
     cachy-watch-notify ./gradlew assembleDebug

  2. Manuel sinyal gönderme:
     cachy-watch-notify --cmd "Docker Build" --code 0 --time 45
     cachy-watch-notify "Yedekleme tamamlandı"

  3. Shell (Bash/Zsh) Otomatik Hook Kurulumu:
     cachy-watch-notify --hook-setup
EOF
}

if [ "$1" == "--help" ] || [ "$1" == "-h" ]; then
    show_help
    exit 0
fi

if [ "$1" == "--hook-setup" ]; then
    cat << 'EOF'
# ~/.bashrc veya ~/.zshrc dosyanıza ekleyin:
__cachy_start_time=0
__cachy_preexec() {
    __cachy_start_time=$SECONDS
    __cachy_last_cmd="$1"
}
__cachy_precmd() {
    local exit_code=$?
    if [ $__cachy_start_time -ne 0 ]; then
        local duration=$((SECONDS - __cachy_start_time))
        # Yalnızca 15 saniyeden uzun süren komutlar için bildirim gönder:
        if [ $duration -ge 15 ]; then
            cachy-watch-notify --cmd "$__cachy_last_cmd" --code $exit_code --time $duration >/dev/null 2>&1 &
        fi
        __cachy_start_time=0
    fi
}
EOF
    exit 0
fi

# Manuel parametreler
if [ "$1" == "--cmd" ]; then
    CMD_NAME="$2"
    EXIT_CODE="${4:-0}"
    DURATION="${6:-0}"
    curl -s -X POST "$DAEMON_URL" \
        -H "Content-Type: application/json" \
        -d "{\"command\":\"$CMD_NAME\",\"duration_seconds\":$DURATION,\"exit_code\":$EXIT_CODE}" >/dev/null 2>&1
    exit 0
fi

# Tek argümanlı bildirim: cachy-watch-notify "Mesaj"
if [ $# -eq 1 ] && [[ ! "$1" =~ ^- ]]; then
    curl -s -X POST "$DAEMON_URL" \
        -H "Content-Type: application/json" \
        -d "{\"command\":\"$1\",\"duration_seconds\":0,\"exit_code\":0}" >/dev/null 2>&1
    exit 0
fi

# Komutu çalıştırıp süresini ölçme modu
START_TIME=$(date +%s)
"$@"
EXIT_CODE=$?
END_TIME=$(date +%s)
DURATION=$((END_TIME - START_TIME))
CMD_NAME="$*"

# Daemon'a bildirim yolla
curl -s -X POST "$DAEMON_URL" \
    -H "Content-Type: application/json" \
    -d "{\"command\":\"$CMD_NAME\",\"duration_seconds\":$DURATION,\"exit_code\":$EXIT_CODE}" >/dev/null 2>&1

exit $EXIT_CODE

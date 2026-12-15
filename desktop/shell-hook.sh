# CachyOS System Monitor — Otomatik Terminal Bildirim Kancası (Zsh & Bash)
# 15 saniyeden uzun süren komutlar tamamlandığında saate ve telefona bildirim yollar.

CACHY_WATCH_MIN_SECONDS="${CACHY_WATCH_MIN_SECONDS:-15}"
CACHY_WATCH_IGNORE="^(vim|nvim|nano|less|more|man|top|htop|btop|watch|ssh|tmux|zellij|agy|ax|agyc|fg|bg|lazygit)$"

if [ -n "$ZSH_VERSION" ]; then
    autoload -Uz add-zsh-hook
    _cachy_watch_preexec() {
        _cachy_cmd_start=$EPOCHSECONDS
        _cachy_cmd_text="$1"
    }
    _cachy_watch_precmd() {
        local rc=$?
        if [ -n "$_cachy_cmd_start" ] && [ -n "$_cachy_cmd_text" ]; then
            local dur=$(( EPOCHSECONDS - _cachy_cmd_start ))
            local first_word="${_cachy_cmd_text%% *}"
            unset _cachy_cmd_start
            if [ "$dur" -ge "$CACHY_WATCH_MIN_SECONDS" ] && ! [[ "$first_word" =~ $CACHY_WATCH_IGNORE ]]; then
                local safe_cmd="${_cachy_cmd_text//\"/\\\"}"
                safe_cmd="${safe_cmd:0:60}"
                (curl -s -m 2 -X POST "http://127.0.0.1:8765/api/notify" \
                    -H "Content-Type: application/json" \
                    -d "{\"command\":\"$safe_cmd\",\"duration_seconds\":$dur,\"exit_code\":$rc}" >/dev/null 2>&1 &)
            fi
            unset _cachy_cmd_text
        fi
    }
    add-zsh-hook preexec _cachy_watch_preexec
    add-zsh-hook precmd _cachy_watch_precmd
fi

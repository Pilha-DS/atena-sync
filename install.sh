#!/usr/bin/env bash
#
# Installs Atena Sync as a user daemon (Arch + KDE) + desktop GUI.
#
#   ./install.sh            build + install + autostart
#   ./install.sh uninstall  remove binary/autostart (keeps config + DB)
#   ./install.sh uninstall --purge  also delete config/data
#
set -euo pipefail

APP_ID="atena-sync"
UI_APP_ID="atena-sync-ui"
PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
UI_DIR="$PROJECT_DIR/linux-arch-kde"
DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"
CONFIG_HOME="${XDG_CONFIG_HOME:-$HOME/.config}"
OPT_DIR="$HOME/.local/opt/$APP_ID"
UI_OPT_DIR="$HOME/.local/opt/$UI_APP_ID"
BIN_DIR="$HOME/.local/bin"
AUTOSTART_DIR="$CONFIG_HOME/autostart"
APP_DATA_DIR="$DATA_HOME/$APP_ID"
APP_CONFIG_DIR="$CONFIG_HOME/$APP_ID"
LOOPBACK_PORT="${ATENA_SYNC_LOOPBACK_PORT:-18765}"
LAN_PORT="${ATENA_SYNC_LAN_PORT:-18766}"
BUILDS_DIR="${ATENA_BUILDS_DIR:-$HOME/Downloads/atena-builds}"

usage() {
    cat <<EOF
Usage: ./install.sh [--check | uninstall [--purge]]

  (nenhum)   build + install + autostart
  --check    confere dependências e o daemon; não instala nada
  uninstall  remove binário/autostart (preserva config + DB)

Installs $APP_ID daemon to ~/.local/opt/$APP_ID and GUI to ~/.local/opt/$UI_APP_ID.

A rede privada (SSID derivado do pareamento) usa hostapd + dnsmasq e root:
  sudo pacman -S --needed hostapd dnsmasq iw iptables

O clipboard PC <-> celular usa wl-clipboard (Wayland) ou xclip (X11):
  sudo pacman -S --needed wl-clipboard   # Wayland
  sudo pacman -S --needed xclip         # X11
  sudo "\$HOME/.local/bin/$APP_ID" ap up --peer <deviceId>
EOF
}

# Read-only environment report. Missing mandatory item exits non-zero; missing
# AP tools only warn, because plain sync still works without them.
check_env() {
    local fail=0
    local c v major

    echo "==> Obrigatório"
    if command -v java >/dev/null 2>&1; then
        v="$(java -version 2>&1 | awk -F'"' '/version/ {print $2; exit}')"
        major="${v%%.*}"
        if [[ "$major" =~ ^[0-9]+$ ]] && (( major >= 21 )); then
            echo "  ok    java $v"
        else
            echo "  falha java ${v:-desconhecido} (precisa 21+)"
            fail=1
        fi
    else
        echo "  falha java (sudo pacman -S --needed jdk-openjdk)"
        fail=1
    fi

    echo
    echo "==> Opcional: rede privada (AP do PC)"
    for c in hostapd dnsmasq iw iptables; do
        if command -v "$c" >/dev/null 2>&1; then
            echo "  ok    $c"
        else
            echo "  falta $c (só 'ap up' precisa)"
        fi
    done
    if command -v nmcli >/dev/null 2>&1; then
        echo "  ok    nmcli"
    else
        echo "  aviso nmcli ausente (regras do NetworkManager são puladas)"
    fi

    echo
    echo "==> Clipboard (PC <-> celular)"
    if [[ -n "${WAYLAND_DISPLAY:-}" ]]; then
        if command -v wl-paste >/dev/null 2>&1 && command -v wl-copy >/dev/null 2>&1; then
            echo "  ok    wl-clipboard (Wayland)"
        else
            echo "  aviso wl-clipboard ausente (sudo pacman -S --needed wl-clipboard)"
        fi
    elif [[ -n "${DISPLAY:-}" ]]; then
        if command -v xclip >/dev/null 2>&1; then
            echo "  ok    xclip (X11)"
        else
            echo "  aviso xclip ausente (sudo pacman -S --needed xclip)"
        fi
    else
        echo "  aviso sem display: clipboard inerte neste ambiente"
    fi

    echo
    echo "==> Desktop"
    for c in gtk-update-icon-cache update-desktop-database; do
        if command -v "$c" >/dev/null 2>&1; then
            echo "  ok    $c"
        else
            echo "  aviso $c ausente (ícone/menu podem não atualizar)"
        fi
    done

    echo
    echo "==> Daemon"
    if curl -fsS "http://127.0.0.1:${LOOPBACK_PORT}/health" >/dev/null 2>&1; then
        echo "  ok    http://127.0.0.1:${LOOPBACK_PORT}/health"
    else
        echo "  parado (normal antes do primeiro ./install.sh)"
    fi

    echo
    echo "==> Comandos do Jarvis (opcional)"
    local pubkey="${ATENA_SYNC_COMMANDS_PUBKEY:-$APP_CONFIG_DIR/commands.pub}"
    if [[ -f "$pubkey" ]]; then
        echo "  ok    chave pública: $pubkey"
    else
        echo "  ausente $pubkey (copie do atena-mcp: atena-mcp --gen-keys)"
    fi

    echo
    if (( fail == 0 )); then
        echo "Ambiente OK."
    else
        echo "Falta requisito obrigatório acima." >&2
    fi
    return "$fail"
}

# The private AP is optional: the daemon runs fine without hostapd. Check and
# explain, never sudo behind the user's back.
check_ap_tools() {
    local missing=()
    command -v hostapd >/dev/null 2>&1 || missing+=("hostapd")
    command -v dnsmasq >/dev/null 2>&1 || missing+=("dnsmasq")
    command -v iw >/dev/null 2>&1 || missing+=("iw")
    if (( ${#missing[@]} > 0 )); then
        echo "warn: opcional para a rede privada (AP): falta ${missing[*]}" >&2
        echo "      instale com: sudo pacman -S ${missing[*]}" >&2
        echo "      sem isso: sync normal funciona; só o 'ap up' falha com aviso." >&2
    fi
}

uninstall() {
    local purge=0
    if [[ "${1:-}" == "--purge" ]]; then
        purge=1
    fi
    echo "==> Stopping $APP_ID (if running)"
    stop_daemon
    if [[ -f "$APP_DATA_DIR/hostapd.pid" ]]; then
        echo "warn: a rede privada (AP) pode estar ativa; derrube antes de remover:" >&2
        echo "      sudo \"$OPT_DIR/bin/$APP_ID\" ap down" >&2
    fi
    echo "==> Removing $APP_ID install"
    rm -rf "$OPT_DIR" "$UI_OPT_DIR"
    rm -f "$BIN_DIR/$APP_ID" "$BIN_DIR/$UI_APP_ID" "$AUTOSTART_DIR/$APP_ID.desktop"
    rm -f "${XDG_DATA_HOME:-$HOME/.local/share}/applications/$APP_ID-status.desktop"
    rm -f "${XDG_DATA_HOME:-$HOME/.local/share}/applications/$UI_APP_ID.desktop"
    rm -f \
        "$DATA_HOME/icons/hicolor/512x512/apps/$APP_ID.png" \
        "$DATA_HOME/icons/hicolor/256x256/apps/$APP_ID.png" \
        "$DATA_HOME/icons/hicolor/128x128/apps/$APP_ID.png" \
        "$DATA_HOME/icons/hicolor/48x48/apps/$APP_ID.png"
    if [[ "$purge" -eq 1 ]]; then
        echo "==> Purging user data ($APP_DATA_DIR, $APP_CONFIG_DIR)"
        rm -rf "$APP_DATA_DIR" "$APP_CONFIG_DIR"
    else
        echo "Preserved: $APP_DATA_DIR and $APP_CONFIG_DIR (use --purge to delete)"
    fi
    echo "Done."
}

install_app() {
    echo "==> Building $APP_ID"
    (cd "$PROJECT_DIR" && ./gradlew installDist --console=plain)

    local built="$PROJECT_DIR/build/install/$APP_ID"
    if [[ ! -x "$built/bin/$APP_ID" ]]; then
        echo "error: launcher not found at $built/bin/$APP_ID" >&2
        exit 1
    fi

    echo "==> Installing to $OPT_DIR"
    rm -rf "$OPT_DIR"
    mkdir -p "$OPT_DIR"
    cp -a "$built/." "$OPT_DIR/"

    mkdir -p "$BIN_DIR"
    ln -sfn "$OPT_DIR/bin/$APP_ID" "$BIN_DIR/$APP_ID"
}

install_ui() {
    if [[ ! -x "$UI_DIR/gradlew" ]]; then
        echo "error: GUI project missing at $UI_DIR" >&2
        exit 1
    fi
    echo "==> Building $UI_APP_ID (createDistributable)"
    (cd "$UI_DIR" && ./gradlew :app:createDistributable --console=plain)

    local built="$UI_DIR/app/build/compose/binaries/main/app/$UI_APP_ID"
    if [[ ! -x "$built/bin/$UI_APP_ID" ]]; then
        echo "error: GUI launcher not found at $built/bin/$UI_APP_ID" >&2
        exit 1
    fi

    echo "==> Installing GUI to $UI_OPT_DIR"
    rm -rf "$UI_OPT_DIR"
    mkdir -p "$UI_OPT_DIR"
    cp -a "$built/." "$UI_OPT_DIR/"
    ln -sfn "$UI_OPT_DIR/bin/$UI_APP_ID" "$BIN_DIR/$UI_APP_ID"

    mkdir -p "$BUILDS_DIR"
    if [[ -d "$built" ]]; then
        rm -rf "$BUILDS_DIR/$UI_APP_ID"
        cp -a "$built" "$BUILDS_DIR/$UI_APP_ID"
        echo "==> Copied GUI build to $BUILDS_DIR/$UI_APP_ID"
    fi
}

install_icon() {
    local icon_src="$UI_DIR/app/src/main/resources/icons/atena-sync.png"
    local icon_dir="$DATA_HOME/icons/hicolor"
    if [[ ! -f "$icon_src" ]]; then
        echo "warn: GUI icon missing at $icon_src" >&2
        return 0
    fi
    echo "==> Installing app icon"
    mkdir -p \
        "$icon_dir/512x512/apps" \
        "$icon_dir/256x256/apps" \
        "$icon_dir/128x128/apps" \
        "$icon_dir/48x48/apps"
    # Prefer sized renders when present; fall back to the master PNG.
    if [[ -f "$UI_DIR/app/src/main/resources/icons/atena-sync-256.png" ]]; then
        cp -f "$UI_DIR/app/src/main/resources/icons/atena-sync-256.png" "$icon_dir/256x256/apps/$APP_ID.png"
        cp -f "$UI_DIR/app/src/main/resources/icons/atena-sync-128.png" "$icon_dir/128x128/apps/$APP_ID.png"
    else
        cp -f "$icon_src" "$icon_dir/256x256/apps/$APP_ID.png"
        cp -f "$icon_src" "$icon_dir/128x128/apps/$APP_ID.png"
    fi
    cp -f "$icon_src" "$icon_dir/512x512/apps/$APP_ID.png"
    cp -f "$icon_src" "$icon_dir/48x48/apps/$APP_ID.png"
    if command -v gtk-update-icon-cache >/dev/null 2>&1; then
        gtk-update-icon-cache -f -t "$icon_dir" >/dev/null 2>&1 || true
    fi
}

install_autostart() {
    echo "==> Autostart desktop entry"
    mkdir -p "$AUTOSTART_DIR" "$APP_DATA_DIR" "$APP_CONFIG_DIR"
    install_icon
    cat > "$AUTOSTART_DIR/$APP_ID.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Atena Sync
Comment=Local-first sync daemon (LAN + hub fallback)
Exec=$OPT_DIR/bin/$APP_ID
Icon=$APP_ID
Terminal=false
Categories=Network;
X-GNOME-Autostart-enabled=true
X-KDE-autostart-phase=2
EOF

    local apps_dir="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
    mkdir -p "$apps_dir"
    # Keep legacy name so existing menu entries / monorepo --check keep working.
    cat > "$apps_dir/$APP_ID-status.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Atena Sync — console
Comment=Dashboard, sync e apps
Exec=$UI_OPT_DIR/bin/$UI_APP_ID
Icon=$APP_ID
Terminal=false
Categories=Network;Monitor;
StartupNotify=true
StartupWMClass=$UI_APP_ID
EOF
    cat > "$apps_dir/$UI_APP_ID.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Atena Sync
Comment=Dashboard, sync e apps
Exec=$UI_OPT_DIR/bin/$UI_APP_ID
Icon=$APP_ID
Terminal=false
Categories=Network;Monitor;
StartupNotify=true
StartupWMClass=$UI_APP_ID
EOF

    if command -v update-desktop-database >/dev/null 2>&1; then
        update-desktop-database "$apps_dir" >/dev/null 2>&1 || true
    fi
}

stop_daemon() {
    if command -v pkill >/dev/null 2>&1; then
        # Match the installed launcher and any leftover JVM with MainKt.
        pkill -f "$OPT_DIR/bin/$APP_ID" >/dev/null 2>&1 || true
        pkill -f "com.openappslabs.sync.MainKt" >/dev/null 2>&1 || true
        local i
        for i in 1 2 3 4 5 6 7 8 9 10; do
            if ! pgrep -f "com.openappslabs.sync.MainKt" >/dev/null 2>&1; then
                break
            fi
            sleep 0.2
        done
        pkill -9 -f "com.openappslabs.sync.MainKt" >/dev/null 2>&1 || true
    fi
}

start_now() {
    echo "==> Stopping previous $APP_ID (if any)"
    stop_daemon
    sleep 0.3
    echo "==> Starting $APP_ID"
    : >"$APP_DATA_DIR/daemon.log"
    nohup "$OPT_DIR/bin/$APP_ID" >"$APP_DATA_DIR/daemon.log" 2>&1 &
    disown || true
    local ready=0
    local i
    for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
        sleep 0.4
        if curl -fsS "http://127.0.0.1:${LOOPBACK_PORT}/health" >/dev/null 2>&1; then
            ready=1
            break
        fi
    done
    if [[ "$ready" -eq 1 ]]; then
        echo "OK: health on 127.0.0.1:${LOOPBACK_PORT}/health"
    else
        echo "warn: daemon started but health not ready yet (see $APP_DATA_DIR/daemon.log)" >&2
    fi
}

# Aborts when the pacman package is installed: both ship the same daemon and
# would fight for the loopback/LAN ports.
refuse_if_packaged() {
    local pkg
    for pkg in atena-sync atena-sync-bin; do
        if pacman -Qq "$pkg" >/dev/null 2>&1; then
            echo "Atena Sync já está instalado como pacote ($pkg)." >&2
            echo "  ativar:  atena-sync-setup" >&2
            echo "  remover: sudo pacman -R $pkg" >&2
            return 1
        fi
    done
    return 0
}

main() {
    case "${1:-}" in
        -h|--help) usage; exit 0 ;;
        --check)
            if ! check_env; then
                exit 1
            fi
            exit 0
            ;;
        uninstall)
            uninstall "${2:-}"
            exit 0
            ;;
        "")
            ;;
        *)
            echo "unknown argument: $1" >&2
            usage >&2
            exit 1
            ;;
    esac

    if ! refuse_if_packaged; then
        exit 1
    fi

    install_app
    install_ui
    install_autostart
    check_ap_tools
    start_now
    echo
    echo "Atena Sync installed."
    echo "  loopback: http://127.0.0.1:${LOOPBACK_PORT}"
    echo "  GUI:      $UI_OPT_DIR/bin/$UI_APP_ID"
    echo "  lan port: ${LAN_PORT}"
    echo "  setup:    curl -s http://127.0.0.1:${LOOPBACK_PORT}/v1/setup"
    echo "  log:      $APP_DATA_DIR/daemon.log"
}

main "$@"

#!/usr/bin/env bash
#
# Gera os assets de release que alimentam os pacotes AUR.
#
#   ./packaging/release.sh            tarball do atena-sync-bin
#   ./packaging/release.sh --cache    + cache offline do Gradle (pacote fonte)
#   ./packaging/release.sh --check    so valida o ambiente
#
# Saida em $ATENA_BUILDS_DIR (padrao ~/Downloads/atena-builds):
#   atena-sync-<ver>-x86_64.tar.zst    -> atena-sync-bin
#   atena-sync-gradle-<ver>.tar.zst    -> atena-sync (build offline)
#   SHA256SUMS
#
# Depois: criar o release v<ver> no GitHub, subir os arquivos e colar os
# sha256 nos PKGBUILDs. O pacote fonte aponta para o tag v<ver>.
#
set -euo pipefail

HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT="$(cd -- "$HERE/.." && pwd)"
REPO_ROOT="$(cd -- "$PROJECT/.." && pwd)"
OUT_DIR="${ATENA_BUILDS_DIR:-$HOME/Downloads/atena-builds}"
GUI_DIR="$PROJECT/linux-arch-kde"
ICON_DIR="$GUI_DIR/app/src/main/resources/icons"
COMMON="$HERE/common"

WITH_CACHE=0
CHECK_ONLY=0
TMP_DIR=""

usage() {
    cat <<'EOF'
Gera os assets de release que alimentam os pacotes AUR.

  ./packaging/release.sh            tarball do atena-sync-bin
  ./packaging/release.sh --cache    + cache offline do Gradle (pacote fonte)
  ./packaging/release.sh --check    so valida o ambiente

Saida em $ATENA_BUILDS_DIR (padrao ~/Downloads/atena-builds):
  atena-sync-<ver>-x86_64.tar.zst    -> atena-sync-bin
  atena-sync-gradle-<ver>.tar.zst    -> atena-sync (build offline)
  SHA256SUMS
EOF
}

for arg in "$@"; do
    case "$arg" in
        --cache) WITH_CACHE=1 ;;
        --check) CHECK_ONLY=1 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "argumento desconhecido: $arg (use --help)" >&2; exit 2 ;;
    esac
done

log() { printf '==> %s\n' "$*"; }
die() { printf 'erro: %s\n' "$*" >&2; exit 1; }

read_version() {
    sed -n 's/.*const val VERSION *= *"\([^"]*\)".*/\1/p' \
        "$PROJECT/src/main/kotlin/com/openappslabs/sync/BuildInfo.kt" | head -1
}

check_env() {
    command -v java >/dev/null 2>&1 || die "java nao encontrado (jdk-openjdk 21+)"
    command -v zstd >/dev/null 2>&1 || die "zstd nao encontrado: sudo pacman -S --needed zstd"
    command -v tar >/dev/null 2>&1 || die "tar nao encontrado"
    [[ -x "$PROJECT/gradlew" ]] || die "gradlew nao encontrado em $PROJECT"
    [[ -d "$ICON_DIR" ]] || die "icones nao encontrados em $ICON_DIR"
    [[ -f "$REPO_ROOT/LICENSE" ]] || die "LICENSE nao encontrada em $REPO_ROOT"
    for f in atena-sync.service atena-sync.desktop atena-sync-console.desktop \
             atena-sync-setup atena-sync-console atena-sync-ui \
             99-atena-ap.conf atena-sync.install; do
        [[ -f "$COMMON/$f" ]] || die "faltando $COMMON/$f"
    done
    local v
    v="$(read_version)"
    [[ -n "$v" ]] || die "nao achei VERSION em BuildInfo.kt"
    log "versao do codigo: $v"
}

build_daemon() {
    log "build do daemon (installDist)"
    ( cd "$PROJECT" && ./gradlew --console=plain installDist )
}

build_gui() {
    log "build da GUI (createDistributable)"
    ( cd "$GUI_DIR" && ./gradlew --console=plain :app:createDistributable )
}

stage_bin() {
    local version="$1" stage="$2"
    local daemon="$PROJECT/build/install/atena-sync"
    local gui="$GUI_DIR/app/build/compose/binaries/main/app/atena-sync-ui"

    [[ -x "$daemon/bin/atena-sync" ]] || die "daemon nao encontrado em $daemon"
    [[ -x "$gui/bin/atena-sync-ui" ]] || die "GUI nao encontrada em $gui"

    local got
    got="$(timeout 60 "$daemon/bin/atena-sync" --version 2>/dev/null || true)"
    [[ "$got" == "atena-sync $version" ]] \
        || die "build esta em '${got:-vazio}', esperado 'atena-sync $version'"

    install -d "$stage"
    cp -a "$daemon" "$stage/daemon"
    cp -a "$gui" "$stage/gui"
    install -d "$stage/icons"
    cp -a "$ICON_DIR/atena-sync.png" "$ICON_DIR/atena-sync-128.png" \
          "$ICON_DIR/atena-sync-256.png" "$stage/icons/"
    cp -a "$COMMON/atena-sync.service" "$COMMON/atena-sync.desktop" \
          "$COMMON/atena-sync-console.desktop" "$COMMON/atena-sync-setup" \
          "$COMMON/atena-sync-console" "$COMMON/atena-sync-ui" \
          "$COMMON/99-atena-ap.conf" "$stage/"
    chmod 755 "$stage/atena-sync-setup" "$stage/atena-sync-console" "$stage/atena-sync-ui"
    cp -a "$REPO_ROOT/LICENSE" "$stage/LICENSE"
    printf '%s\n' "$version" >"$stage/VERSION"
}

export_gradle_cache() {
    local version="$1" stage="$2"
    local home="$HOME/.gradle"

    log "exportando cache offline do Gradle (pacote fonte)"
    [[ -d "$home/caches/modules-2" ]] || die "rode um build antes: cache do Gradle ausente"
    [[ -d "$home/wrapper/dists" ]] || die "wrapper do Gradle ausente em $home/wrapper/dists"

    install -d "$stage/gradle-home/caches" "$stage/gradle-home/wrapper"
    cp -a "$home/caches/modules-2" "$stage/gradle-home/caches/modules-2"
    cp -a "$home/wrapper/dists" "$stage/gradle-home/wrapper/dists"
    printf '%s\n' "$version" >"$stage/VERSION"
}

# Prova que o cache exportado basta: compila uma copia limpa, com rede cortada
# pelo --offline. Evita publicar um cache incompleto.
verify_cache() {
    local stage="$1"
    local work="$TMP_DIR/verify"
    log "validando o cache com um build --offline em copia limpa"

    mkdir -p "$work"
    ( cd "$PROJECT" && tar -c --exclude=build --exclude=.gradle --exclude=.kotlin . ) \
        | tar -x -C "$work"

    ( cd "$work"
      GRADLE_USER_HOME="$stage/gradle-home" ./gradlew --offline --no-daemon --console=plain installDist
      cd linux-arch-kde
      GRADLE_USER_HOME="$stage/gradle-home" ./gradlew --offline --no-daemon --console=plain :app:createDistributable
    ) || die "o cache exportado nao sustenta um build offline"
}

main() {
    check_env
    if (( CHECK_ONLY == 1 )); then
        log "ambiente OK"
        exit 0
    fi

    local version
    version="$(read_version)"
    mkdir -p "$OUT_DIR"
    TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/atena-release.XXXXXX")"
    trap 'rm -rf "$TMP_DIR"' EXIT

    build_daemon
    build_gui

    local bin_stage="$TMP_DIR/atena-sync-$version"
    stage_bin "$version" "$bin_stage"

    local bin_tar="$OUT_DIR/atena-sync-$version-x86_64.tar.zst"
    log "empacotando $bin_tar"
    tar -C "$TMP_DIR" --zstd -cf "$bin_tar" "atena-sync-$version"

    local files=("atena-sync-$version-x86_64.tar.zst")

    if (( WITH_CACHE == 1 )); then
        local cache_stage="$TMP_DIR/cache"
        export_gradle_cache "$version" "$cache_stage"
        verify_cache "$cache_stage"

        local cache_tar="$OUT_DIR/atena-sync-gradle-$version.tar.zst"
        log "empacotando $cache_tar"
        tar -C "$cache_stage" --zstd -cf "$cache_tar" .
        files+=("atena-sync-gradle-$version.tar.zst")
    fi

    log "somando checksums"
    ( cd "$OUT_DIR" && sha256sum "${files[@]}" >SHA256SUMS )

    echo
    cat "$OUT_DIR/SHA256SUMS"
    echo
    log "pronto. Suba esses arquivos no release v$version e cole os sha256 nos PKGBUILDs."
}

main "$@"

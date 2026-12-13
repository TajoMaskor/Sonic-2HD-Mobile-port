#!/usr/bin/env bash
# Import the original Sonic 2 HD PC game files (data/*.dat, shaders/,
# mods/) into the Android build or directly into the app's files folder.
#
# No graphics are generated: only original IntelOrca/SonicOrca/S2HD files
# are copied, validated and (optionally) packed with the engine's own
# ResourceFile writer.
#
# Usage:
#   android/import-game-files.sh [options]
#
# Options:
#   --from PATH     PC release folder, or archive (.zip/.7z/.rar)
#                   (default: auto-detect in Termux/shared storage)
#   --target DIR    Destination root (default: the Android app files dir,
#                   or android/assets/game when it is not writable)
#   --stage         Force staging into android/assets/game (packed into APK)
#   --force         Overwrite existing files in the destination
#   --pack-loose    Pack loose asset trees (dirs containing a "sonicorca"
#                   subdir) into <name>.dat with the SonicOrca packer
#   --list          Only search and report, copy nothing
#   -h, --help      This help
#
# Environment:
#   S2HD_PC_DIR         PC release folder (same as --from)
#   S2HD_TARGET         destination root (same as --target)
#   S2HD_SONICORCA_SRC  local SonicOrca source checkout to take shaders from
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_TARGET="/storage/emulated/0/Android/data/com.sonicorca.s2hd/files/S2HD"
STAGE_DIR="$ROOT/android/assets/game"
FROM="${S2HD_PC_DIR:-}"
TARGET="${S2HD_TARGET:-}"
FORCE=0
PACK_LOOSE=0
LIST_ONLY=0

while [ $# -gt 0 ]; do
  case "$1" in
    --from) FROM="$2"; shift 2 ;;
    --target) TARGET="$2"; shift 2 ;;
    --stage) TARGET="$STAGE_DIR"; shift ;;
    --force) FORCE=1; shift ;;
    --pack-loose) PACK_LOOSE=1; shift ;;
    --list) LIST_ONLY=1; shift ;;
    -h|--help) sed -n '2,35p' "$0"; exit 0 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

TMP="$(mktemp -d "$PREFIX/tmp/s2hd-import.XXXXXX" 2>/dev/null || mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

log() { echo "[import] $*"; }

# --- locate a source -------------------------------------------------------
search_sources() {
  local d
  for d in \
    "$HOME/storage/downloads" "$HOME/storage/shared/Download" \
    "$HOME/storage/shared/Downloads" "$HOME/Downloads" "$HOME/Download" \
    "$HOME/tmp" "$HOME" "$ROOT"; do
    [ -d "$d" ] && printf '%s\n' "$d"
  done
}

extract_archive() {
  local archive="$1" out="$2"
  mkdir -p "$out"
  case "$archive" in
    *.zip) unzip -q -o "$archive" -d "$out" ;;
    *.7z)  7z x -y -o"$out" "$archive" >/dev/null ;;
    *.rar)
      if command -v unrar >/dev/null 2>&1; then unrar x -o+ "$archive" "$out/" >/dev/null
      elif command -v 7z >/dev/null 2>&1; then 7z x -y -o"$out" "$archive" >/dev/null
      else echo "ERROR: need unrar or 7z to extract $archive" >&2; return 1; fi ;;
    *) echo "ERROR: unsupported archive: $archive" >&2; return 1 ;;
  esac
}

SEARCH_ROOT=""
if [ -n "$FROM" ]; then
  if [ ! -e "$FROM" ]; then echo "ERROR: --from not found: $FROM" >&2; exit 1; fi
  case "$FROM" in
    *.zip|*.7z|*.rar) extract_archive "$FROM" "$TMP/src"; SEARCH_ROOT="$TMP/src" ;;
    *) SEARCH_ROOT="$FROM" ;;
  esac
else
  while IFS= read -r cand; do
    if find "$cand" -maxdepth 6 -type f \( -name '*.dat' -o -name '*.shader' \) \
         2>/dev/null | grep -q .; then SEARCH_ROOT="$cand"; break; fi
  done < <(search_sources)
fi

if [ -z "$SEARCH_ROOT" ]; then
  log "No original S2HD files found locally."
  log "Point the script at a PC release folder or archive:"
  log "  android/import-game-files.sh --from /path/to/Sonic2HD"
  exit 1
fi
log "Source: $SEARCH_ROOT"

# --- collect data/*.dat (validate the SORF magic) --------------------------
DAT_FILES=()
while IFS= read -r f; do
  if [ "$(head -c 4 "$f" 2>/dev/null)" = "SORF" ]; then DAT_FILES+=("$f")
  else log "skip (not a SORF resource archive): $f"; fi
done < <(find "$SEARCH_ROOT" -maxdepth 6 -type f -name '*.dat' ! -path '*/mods/*' 2>/dev/null | sort)

# --- collect shaders (also from a local SonicOrca checkout if available) ---
SHADER_ROOT=""
if find "$SEARCH_ROOT" -maxdepth 6 -type f -name '*.shader' 2>/dev/null | grep -q .; then
  SHADER_ROOT="$SEARCH_ROOT"
else
  for cand in "${S2HD_SONICORCA_SRC:-}" "$HOME/tmp/IntelOrca-SonicOrca" "$HOME/tmp/SonicOrca"; do
    if [ -n "$cand" ] && [ -d "$cand" ] && \
       find "$cand" -maxdepth 6 -type f -name '*.shader' 2>/dev/null | grep -q .; then
      SHADER_ROOT="$cand"; break
    fi
  done
fi
SHADER_COUNT=0
if [ -n "$SHADER_ROOT" ]; then
  SHADER_COUNT=$(find "$SHADER_ROOT" -maxdepth 6 -type f -name '*.shader' | wc -l | tr -d ' ')
fi

MOD_FILES=()
while IFS= read -r f; do
  [ "$(head -c 4 "$f" 2>/dev/null)" = "SORF" ] && MOD_FILES+=("$f")
done < <(find "$SEARCH_ROOT" -maxdepth 7 -type f -path '*/mods/*.dat' 2>/dev/null | sort)

log "Found: ${#DAT_FILES[@]} data .dat, ${#MOD_FILES[@]} mod .dat, $SHADER_COUNT shader(s)"
if [ "${#DAT_FILES[@]}" -gt 0 ]; then
  for f in "${DAT_FILES[@]}"; do
    printf '  data/%s (%s)\n' "$(basename "$f")" "$(du -h "$f" | cut -f1)"
  done
else
  log "MISSING: data/*.dat - they are not part of the SonicOrca git repositories;"
  log "         they ship only with the PC release of Sonic 2 HD."
fi
[ "$SHADER_COUNT" -gt 0 ] || log "MISSING: shaders/*.shader - not present in the source repositories."

if [ "$LIST_ONLY" = "1" ]; then exit 0; fi

# --- choose the destination ------------------------------------------------
if [ -z "$TARGET" ]; then
  if mkdir -p "$ANDROID_TARGET" 2>/dev/null && [ -w "$ANDROID_TARGET" ]; then
    TARGET="$ANDROID_TARGET"
  else
    log "App files folder is not writable from this shell (Android scoped storage)."
    log "Staging into the APK instead: android/assets/game (auto-copied on first launch)."
    TARGET="$STAGE_DIR"
  fi
fi
mkdir -p "$TARGET/data" "$TARGET/shaders" "$TARGET/mods"

copy_file() {
  local src="$1" dst="$2"
  if [ -e "$dst" ] && [ "$FORCE" != "1" ]; then log "keep existing: $dst"; return; fi
  cp -f "$src" "$dst"
  log "installed: $dst"
}

for f in "${DAT_FILES[@]}"; do copy_file "$f" "$TARGET/data/$(basename "$f")"; done
for f in "${MOD_FILES[@]}"; do copy_file "$f" "$TARGET/mods/$(basename "$f")"; done
if [ -n "$SHADER_ROOT" ]; then
  while IFS= read -r s; do
    rel="${s#$SHADER_ROOT/}"
    # Keep the path relative to the deepest "shaders"/"Shaders" component:
    # release trees look like S2HD_2.0.1012-rc2/Shaders/halfpipe/x.shader,
    # while the engine loads "shaders/halfpipe/x.shader". Matching is
    # case-insensitive so the capitalised "Shaders" folder is flattened too
    # (no duplicated nested folders).
    lower="$(printf '%s' "$rel" | tr '[:upper:]' '[:lower:]')"
    tail="${lower##*shaders/}"
    if [ "$tail" != "$lower" ]; then
      rel="${rel:${#lower}-${#tail}}"
    fi
    mkdir -p "$TARGET/shaders/$(dirname "$rel")"
    copy_file "$s" "$TARGET/shaders/$rel"
  done < <(find "$SHADER_ROOT" -maxdepth 6 -type f -name '*.shader' | sort)
  # Desktop GLSL -> valid GLSL ES 300 (int literals in float contexts,
  # illegal uniform initializers); value-preserving, no visual change.
  if [ -d "$TARGET/shaders" ] && command -v python3 >/dev/null 2>&1; then
    python3 "$ROOT/android/tools/normalise_shaders.py" --quiet "$TARGET/shaders"
  fi
fi

# --- optional: pack loose asset trees with the SonicOrca packer ------------
if [ "$PACK_LOOSE" = "1" ]; then
  LOOSE=""
  while IFS= read -r d; do
    if [ -d "$d/sonicorca" ]; then LOOSE="$d"; break; fi
  done < <(find "$SEARCH_ROOT" -maxdepth 4 -type d 2>/dev/null | sort)
  if [ -n "$LOOSE" ]; then
    log "Packing loose assets from $LOOSE with the SonicOrca ResourceFile writer"
    dotnet run --project "$ROOT/android/tools/PackData/PackData.csproj" -c Release -- "$LOOSE" "$TARGET/data"
  else
    log "No loose asset tree (a folder containing 'sonicorca') found; nothing to pack."
  fi
fi

log "Done. Destination: $TARGET"
if [ "$TARGET" = "$STAGE_DIR" ]; then
  log "Rebuild the APK (bash android/build-apk.sh): staged files are packaged and"
  log "copied to the app files folder on first launch."
fi

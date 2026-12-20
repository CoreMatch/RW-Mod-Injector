#!/usr/bin/env bash
# Real build 176 JVM probe for isolated online preferences and identity hooks.
#
# Usage: bash scripts/probe-preferences.sh <Rusted Warfare Linux installation>
set -euo pipefail

if [[ $# != 1 ]]; then
  echo "Usage: bash $0 <Rusted Warfare Linux installation>" >&2
  exit 2
fi
game="$(realpath -- "$1")"
root="$(cd "$(dirname "$0")/.." && pwd)"
expected=8a550a37e2d8a5430866090d4e7d5892f9010b47f52a5a09350fc66c620deec9
if ! printf '%s  %s\n' "$expected" "$game/game-lib.jar" | sha256sum --check --status; then
  echo "Unsupported or missing game-lib.jar" >&2
  exit 2
fi

work="$(mktemp -d)"
if [[ "${PROBE_KEEP:-0}" != "1" ]]; then
  trap 'rm -rf -- "$work"' EXIT
else
  echo "Keeping probe directory: $work" >&2
fi
asm="${ASM_JAR:-$HOME/.m2/repository/org/ow2/asm/asm/9.7/asm-9.7.jar}"
bash "$root/injector/build.sh" "$game" "$asm"
agent="$root/injector/build/rw-mod-injector.jar"
classpath="$game/game-lib.jar:$game/libs/*"

mkdir -p "$work/classes" "$work/game" "$work/home"
javac --release 8 -Xlint:-options -cp "$agent:$classpath" -d "$work/classes" \
  "$root/injector/src/test/java/com/corematch/rwmodinjector/ArmorialPreferencesProbe.java"
printf 'Premain-Class: com.corematch.rwmodinjector.ArmorialPreferencesProbe\nCan-Retransform-Classes: true\n' > "$work/manifest"
jar cfm "$work/probe.jar" "$work/manifest" -C "$work/classes" .

cp -a -- "$game/assets" "$game/font" "$game/res" "$game/"*.so* "$work/game/"
cat > "$work/game/preferences.ini" <<'EOF'
[settings]
autosaving:false
enableSounds:false
lastNetworkPlayerName:Original
networkClientId:11111111-1111-1111-1111-111111111111
networkClientIdMachineKey:stale-machine-key
networkServerId:probe-server-id
EOF
cp "$work/game/preferences.ini" "$work/original.ini"

(
  cd "$work/game"
  export LD_LIBRARY_PATH="$PWD"
  timeout 90s "$game/jvm-linux/bin/java" "-javaagent:$work/probe.jar" \
    "-Darmorial.probe.result=$work/result" "-Duser.home=$work/home" \
    -Dfile.encoding=UTF-8 -Djava.library.path=. \
    -cp "$classpath:$agent:$work/classes" com.corrodinggames.rts.java.Main \
    -nologfile -nosound -nomusic -nomods -allowsoftwarerender -lang en -width 900 -height 720
)
if [[ ! -f "$work/result" ]] || ! grep -q '^PASS:' "$work/result"; then
  cat "$work/result" 2>/dev/null || true
  echo "Game exited before the preferences probe completed" >&2
  exit 1
fi
cat "$work/result"
cmp -- "$work/original.ini" "$work/game/preferences.ini"

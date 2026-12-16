#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 && ( $# != 2 || ( $2 != --ui && $2 != --launch ) ) ]]; then
  echo "Usage: bash $0 <Rusted Warfare Linux installation> [--ui|--launch]" >&2
  exit 2
fi

game="$(realpath -- "$1")"
root="$(dirname "$(dirname "$(realpath -- "$0")")")"
expected=8a550a37e2d8a5430866090d4e7d5892f9010b47f52a5a09350fc66c620deec9
if ! printf '%s  %s\n' "$expected" "$game/game-lib.jar" | sha256sum --check --status; then
  echo "Unsupported or missing game-lib.jar" >&2
  exit 2
fi

work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
classpath="$game/game-lib.jar:$game/libs/*"
sources="$root/injector/src/test/java/com/corematch/rwmodinjector"
main="$root/injector/src/main/java/com/corematch/rwmodinjector"
if [[ $# == 1 ]]; then
  javac --release 8 -Xlint:-options -cp "$classpath" -d "$work" \
    "$sources/ArenaListProbe.java"
  "$game/jvm-linux/bin/java" -cp "$work:$classpath" com.corematch.rwmodinjector.ArenaListProbe
  exit
fi

asm="${ASM_JAR:-$HOME/.m2/repository/org/ow2/asm/asm/9.7/asm-9.7.jar}"
asm="$(realpath -- "$asm")"
if [[ $2 == --launch ]]; then
  bash "$root/injector/build.sh" "$game" "$asm"
  agent="$root/injector/build/rw-mod-injector.jar"
  javac --release 8 -Xlint:-options -cp "$agent" -d "$work" "$sources/ArenaLaunchProbe.java"
  "$game/jvm-linux/bin/java" -cp "$work:$classpath:$agent" \
    com.corematch.rwmodinjector.ArenaLaunchProbe "$agent" "$work/entered-main"
  exit
fi
mkdir -p "$work/classes" "$work/game" "$work/home"
javac --release 8 -Xlint:-options -cp "$classpath:$asm" -d "$work/classes" \
  "$sources/ArenaNativeUiProbe.java" "$main/NativeLobbyRefresh.java" "$main/NativeLobbyRows.java" \
  "$main/NativeLobbyJoin.java" "$main/LobbySnapshot.java" \
  "$main/LaunchChannel.java" "$main/LaunchChannelClient.java" "$main/Json.java"
printf 'Premain-Class: com.corematch.rwmodinjector.ArenaNativeUiProbe\n' > "$work/manifest"
jar cfm "$work/probe.jar" "$work/manifest" -C "$work/classes" .

# Use a disposable copy so the display run cannot change the installed files.
cp -a -- "$game/assets" "$game/font" "$game/res" "$game/"*.so* "$work/game/"
(
  cd "$work/game"
  export LD_LIBRARY_PATH="$PWD"
  timeout 60s "$game/jvm-linux/bin/java" "-javaagent:$work/probe.jar" \
    "-Darena.probe.result=$work/pass" "-Duser.home=$work/home" -Dfile.encoding=UTF-8 -Djava.library.path=. \
    -cp "$classpath:$asm" com.corrodinggames.rts.java.Main \
    -nologfile -nosound -nomusic -nomods -allowsoftwarerender -lang en -width 900 -height 720
)
if [[ ! -f "$work/pass" ]]; then
  echo "Game exited before the native list assertions completed" >&2
  exit 1
fi

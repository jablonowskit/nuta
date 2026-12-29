#!/usr/bin/env bash
# Szybkie sprawdzenie w Dockerze (np. dockerd w WSL2) przed pushem: przyrostowa kompilacja i testy.
#   scripts/check-wsl.sh           kod wspólny i desktop + testy
#   scripts/check-wsl.sh android   kompilacja :androidApp
#   scripts/check-wsl.sh apk       „Nuta test” (app.nuta.test) do build/nuta-test.apk
# Źródła idą przez stdin, bo Docker w WSL nie widzi dysków sieciowych Windows. Wolumeny trzymają
# cache Gradle i poprzedni wynik kompilacji. APK właściwej Nuty buduje CI: tylko ono ma klucz podpisu.
set -euo pipefail
export MSYS_NO_PATHCONV=1
cd "$(dirname "$0")/.."
case "${1:-desktop}" in
  desktop) image=nuta-check:local; tasks=":composeApp:desktopTest" ;;
  android) image=ghcr.io/cirruslabs/android-sdk:36; tasks=":androidApp:compileDebugKotlin" ;;
  apk) image=ghcr.io/cirruslabs/android-sdk:36; tasks=":androidApp:assembleDebug" ;;
  *) echo "Użycie: $0 [desktop|android|apk]" >&2; exit 2 ;;
esac
name="nuta-check-${1:-desktop}"
[ "$name" != nuta-check-apk ] || name=nuta-check-android # wspólny cache kompilacji
# Testy ekranów rysują przez Skia, która potrzebuje bibliotek graficznych systemu.
if [ "$image" = nuta-check:local ] && ! docker image inspect "$image" >/dev/null 2>&1; then
  printf '%s\n' 'FROM gradle:9.6.1-jdk25' 'RUN apt-get update && apt-get install -y --no-install-recommends libgl1 libfontconfig1 fonts-dejavu-core && rm -rf /var/lib/apt/lists/*' \
    | docker build -q -t "$image" - >/dev/null
fi
# Odczyt całego drzewa z dysku sieciowego trwa ponad minutę, dlatego na dysku lokalnym jest
# lustrzana kopia i robocopy przenosi do niej tylko zmienione pliki (kody 0-7 to sukces).
mirror="$LOCALAPPDATA/nuta-check-src"
code=0
robocopy "$(cygpath -w "$PWD")" "$(cygpath -w "$mirror")" /MIR /MT:32 /R:1 /W:1 /NFL /NDL /NJH /NJS /NP \
  /XD .git .git.broken-backup .gradle .kotlin .claude .idea build artifacts docs bin obj /XF '*.jks' '*.log' local.properties >/dev/null || code=$?
[ "$code" -lt 8 ] || { echo "robocopy: błąd $code" >&2; exit 1; }
tar -C "$(cygpath -u "$mirror")" -cf - . \
  | docker run --rm -i --name "$name" --user root \
      -v "$name-src:/workspace" -v "$name-gradle:/gradle-home" -e GRADLE_USER_HOME=/gradle-home -e ANDROID_USER_HOME=/gradle-home/android \
      -w /workspace --entrypoint bash "$image" -c "
        find . -type f -not -path '*/build/*' -not -path './.gradle/*' -not -path './.kotlin/*' -delete
        tar -xf - && sed -i 's/\r\$//' gradlew && chmod +x gradlew && ./gradlew --no-daemon --console=plain $tasks"
# Klucz testowy leży w wolumenie (ANDROID_USER_HOME), więc kolejne wersje aktualizują poprzednią.
if [ "${1:-}" = apk ]; then
  mkdir -p build
  docker run --rm -v "$name-src:/workspace" --entrypoint cat "$image" \
    /workspace/androidApp/build/outputs/apk/debug/androidApp-debug.apk > build/nuta-test.apk
fi

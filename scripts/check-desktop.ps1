<#
.SYNOPSIS
Szybkie, lokalne sprawdzenie błędów kompilacji kodu wspólnego i desktopowego.

.DESCRIPTION
Wstępna weryfikacja PRZED wypchnięciem na CI — łapie literówki, brakujące importy i
błędy typów w commonMain/desktopMain w ~20 s zamiast ~7 minut pełnego cyklu CI.

To NIE zastępuje CI ani Dockera:
- Nie kompiluje :androidApp (brak lokalnego Android SDK) — pliki androidowe nadal
  weryfikuje wyłącznie CI.
- Nie buduje APK ani nie tworzy artefaktów do wydania.
- Nie uruchamia aplikacji (lokalne okno Windows: scripts/run-windows.ps1, Linux w Dockerze: scripts/run.ps1).

Zakres pokrycia jest jednak większy, niż sugeruje nazwa: commonMain to większość kodu
(UI, parsery JSON, scrobbler, DSP normalizacji, wyszukiwanie), więc błąd w kodzie
wspólnym wyjdzie tutaj, mimo że dotyczy też Androida.

.PARAMETER SkipTests
Tylko kompilacja, bez testów jednostkowych (nieco szybciej).

.PARAMETER Online
Pozwól Gradle sięgnąć do sieci. Domyślnie skrypt działa w trybie --offline i korzysta
z lokalnego cache'u zależności. Użyj po dodaniu nowej zależności do build.gradle.kts.

.EXAMPLE
.\scripts\check-desktop.ps1
Kompilacja + 56 testów jednostkowych, ~25 s.

.EXAMPLE
.\scripts\check-desktop.ps1 -SkipTests
Tylko kompilacja.
#>
[CmdletBinding()]
param(
    [switch]$SkipTests,
    [switch]$Online
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot

# Desktop celuje w JVM 25. Pierwsza `java` na PATH bywa starszym Oracle JRE,
# więc tak jak run-windows.ps1 bierzemy Temurin (Eclipse Adoptium).
. (Join-Path $PSScriptRoot "Resolve-TemurinJdk.ps1")
$jdkHome = Resolve-TemurinJdkHome -MinimumMajor 25
if (-not $jdkHome) {
    throw "Nie znaleziono Temurin JDK 25+ (Eclipse Adoptium). Zainstaluj Temurin 25 albo buduj w Dockerze: .\scripts\build.ps1"
}
$env:JAVA_HOME = $jdkHome
$env:Path = "$(Join-Path $jdkHome 'bin');$env:Path"

$gradleArguments = @()
if (-not $Online) {
    # Offline domyślnie: bez tego Gradle za każdym razem odpytuje repozytoria, co przy
    # niedostępnej sieci wydłuża sprawdzenie z sekund do minut albo wysypuje build.
    $gradleArguments += "--offline"
}

$tasks = if ($SkipTests) { @(":composeApp:compileKotlinDesktop") } else { @(":composeApp:desktopTest") }
$gradleArguments += $tasks

$gradlew = Join-Path $projectRoot "gradlew.bat"
if (-not (Test-Path $gradlew)) {
    throw "Nie znaleziono $gradlew"
}

Write-Host "Sprawdzanie lokalnie (kod wspolny + desktop): $($tasks -join ', ')" -ForegroundColor Cyan
$stopwatch = [System.Diagnostics.Stopwatch]::StartNew()

Push-Location $projectRoot
try {
    $previousErrorActionPreference = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    & $gradlew @gradleArguments
    $exitCode = $LASTEXITCODE
    $ErrorActionPreference = $previousErrorActionPreference
} finally {
    Pop-Location
}

$stopwatch.Stop()
$elapsed = [math]::Round($stopwatch.Elapsed.TotalSeconds, 1)

if ($exitCode -ne 0) {
    Write-Host ""
    Write-Host "BLAD kompilacji/testow po ${elapsed}s. Popraw i uruchom ponownie przed pushem." -ForegroundColor Red
    exit $exitCode
}

Write-Host ""
Write-Host "OK po ${elapsed}s." -ForegroundColor Green
if ($SkipTests) {
    Write-Host "Uruchomiono tylko kompilacje. Testy: .\scripts\check-desktop.ps1" -ForegroundColor DarkGray
}
Write-Host "Pamietaj: :androidApp weryfikuje dopiero CI (brak lokalnego Android SDK)." -ForegroundColor DarkGray

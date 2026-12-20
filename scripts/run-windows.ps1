<#
.SYNOPSIS
Uruchamia Nutę w lokalnym oknie Windows i zachowuje ustawienia między uruchomieniami.

.DESCRIPTION
Kompiluje bieżące źródła (:composeApp:run) i otwiera okno na hoście. Katalog ustawień
leży poza buildem:

  %USERPROFILE%\.local\share\nuta

Są tam playback-settings.json, credentials, kolejka, polubione i sesja Spotify.
Kolejne uruchomienie skryptu — także po zmianie kodu i po gradlew clean — tego
katalogu nie rusza. Gradle przebudowuje tylko zmienione źródła.

To nie jest instalator EXE. Linux w Dockerze zostaje przy scripts/run.ps1.

.PARAMETER LogLevel
Poziom logów procesu (NUTA_LOG_LEVEL). Domyślnie DEBUG.

.PARAMETER Online
Pozwól Gradle sięgnąć do sieci. Domyślnie skrypt działa z --offline i lokalnym cache.

.PARAMETER SkipHelper
Nie buduj helpera logowania Spotify (WebView2). Okno i tak się otworzy.

.EXAMPLE
.\scripts\run-windows.ps1

.EXAMPLE
.\scripts\run-windows.ps1 -Online
Pierwsze uruchomienie, gdy brakuje zależności w cache Gradle.
#>
[CmdletBinding()]
param(
    [ValidateSet("TRACE", "DEBUG", "INFO", "WARN", "ERROR")]
    [string]$LogLevel = "DEBUG",
    [switch]$Online,
    [switch]$SkipHelper
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot

# Formularz statusu wymaga STA. Skrót i tak go podaje; to łapie zwykłe uruchomienie.
if ([System.Threading.Thread]::CurrentThread.ApartmentState -ne "STA") {
    $relaunch = @(
        "-STA", "-WindowStyle", "Hidden", "-NoProfile", "-ExecutionPolicy", "Bypass",
        "-File", $PSCommandPath
    )
    if ($Online) { $relaunch += "-Online" }
    if ($SkipHelper) { $relaunch += "-SkipHelper" }
    if ($LogLevel -ne "DEBUG") { $relaunch += @("-LogLevel", $LogLevel) }
    Start-Process -FilePath "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -ArgumentList $relaunch | Out-Null
    exit 0
}

function Close-NutaStatus {
    if ($script:StatusForm) {
        $script:StatusForm.Close()
        $script:StatusForm.Dispose()
        $script:StatusForm = $null
    }
}

function Show-NutaStatus([string]$Text) {
    Add-Type -AssemblyName System.Windows.Forms
    Add-Type -AssemblyName System.Drawing
    if (-not $script:StatusForm) {
        $form = New-Object System.Windows.Forms.Form
        $form.Text = "Uruchamianie"
        $form.FormBorderStyle = "FixedDialog"
        $form.StartPosition = "CenterScreen"
        $form.TopMost = $true
        $form.MaximizeBox = $false
        $form.MinimizeBox = $false
        $form.ClientSize = New-Object System.Drawing.Size(440, 100)
        $label = New-Object System.Windows.Forms.Label
        $label.Dock = "Fill"
        $label.TextAlign = "MiddleCenter"
        $label.Font = New-Object System.Drawing.Font("Segoe UI", 11)
        $form.Controls.Add($label)
        $script:StatusForm = $form
        $script:StatusLabel = $label
        $form.Show()
    }
    $script:StatusLabel.Text = $Text
    [System.Windows.Forms.Application]::DoEvents()
}

function Show-NutaFailure([string]$Message) {
    Close-NutaStatus
    Write-Host $Message -ForegroundColor Red
    Add-Type -AssemblyName System.Windows.Forms
    [void][System.Windows.Forms.MessageBox]::Show($Message, "Nuta", "OK", "Error")
}
trap {
    Show-NutaFailure $_.Exception.Message
    exit 1
}

if ($env:OS -ne "Windows_NT") {
    throw "Ten skrypt otwiera natywne okno Windows. Na Linuksie uzyj scripts/run.ps1."
}

# Desktop celuje w JVM 25. `java` z PATH bywa starszym Oracle JRE (tu 1.8) i skrót
# wtedy kończy się od razu. Bierzemy Temurin z Adoptium i podstawiamy go tylko
# temu procesowi — PATH użytkownika zostaje bez zmian.
. (Join-Path $PSScriptRoot "Resolve-TemurinJdk.ps1")
$jdkHome = Resolve-TemurinJdkHome -MinimumMajor 25
if (-not $jdkHome) {
    throw "Nie znaleziono Temurin JDK 25+ (Eclipse Adoptium)."
}
$env:JAVA_HOME = $jdkHome
$env:Path = "$(Join-Path $jdkHome 'bin');$env:Path"

if (-not (Get-Command mpv -ErrorAction SilentlyContinue)) {
    Write-Warning "Nie znaleziono mpv w PATH. Okno sie otworzy, ale odtwarzanie dzwieku nie zadziala."
}

# Ten sam układ co w kontenerze: NUTA_SESSION_DIR wskazuje podkatalog spotify-session,
# a playback-settings.json / kolejka / polubione lądują w katalogu nadrzędnym.
# Bez tej zmiennej SpotifyTestTokenStore zapisuje do /home/nuta/... (ścieżka kontenera).
$dataDir = Join-Path $env:USERPROFILE ".local\share\nuta"
$sessionDir = Join-Path $dataDir "spotify-session"
$logDir = Join-Path $dataDir "logs"
New-Item -ItemType Directory -Force -Path $sessionDir, $logDir | Out-Null

Show-NutaStatus "Uruchamiam Nutę…"

# Helper logowania nie blokuje okna. Gotowy plik jest podpinany od razu.
# Brakujący powstaje w tle dopiero po otwarciu aplikacji i działa od kolejnego startu.
$resourcesDir = $null
$pendingHelperPublish = $false
$helperProject = Join-Path $projectRoot "native\spotify-login\SpotifyLoginHelper.csproj"
$helperExe = Join-Path $projectRoot "native\spotify-login\bin\Release\net8.0-windows\win-x64\publish\SpotifyLoginHelper.exe"
if (-not $SkipHelper -and (Test-Path $helperProject)) {
    if (Test-Path $helperExe) {
        $resourcesDir = Split-Path $helperExe
    } elseif (Get-Command dotnet -ErrorAction SilentlyContinue) {
        $pendingHelperPublish = $true
    }
}

$gradlew = Join-Path $projectRoot "gradlew.bat"
if (-not (Test-Path $gradlew)) {
    throw "Nie znaleziono $gradlew"
}

# Ukośniki w przód: -P z backslashem bywa obcinany przez Gradle.
function ConvertTo-GradlePath([string]$Path) {
    return ($Path -replace '\\', '/')
}

$gradleArguments = @()
if (-not $Online) {
    $gradleArguments += "--offline"
}
$gradleArguments += @(
    ":composeApp:run",
    "-PnutaSessionDir=$(ConvertTo-GradlePath $sessionDir)",
    "-PnutaLogDir=$(ConvertTo-GradlePath $logDir)",
    "-PnutaLogLevel=$LogLevel"
)
if ($resourcesDir) {
    $gradleArguments += "-PnutaResourcesDir=$(ConvertTo-GradlePath $resourcesDir)"
}

Write-Host "Java: Temurin $jdkHome" -ForegroundColor DarkGray
Write-Host "Ustawienia: $dataDir" -ForegroundColor Cyan

# Gradle zostaje osobnym procesem bez okna konsoli. Ten PowerShell kończy się,
# gdy pojawi się okno Nuty albo gdy start się nie uda — nie towarzyszy aplikacji.
$outLog = Join-Path $logDir "launch.out.log"
$errLog = Join-Path $logDir "launch.err.log"

function Read-SharedText([string]$Path) {
    if (-not (Test-Path $Path)) { return "" }
    try {
        $stream = [System.IO.File]::Open($Path, "Open", "Read", "ReadWrite")
        try {
            $reader = New-Object System.IO.StreamReader($stream)
            return $reader.ReadToEnd()
        } finally {
            $stream.Dispose()
        }
    } catch {
        return ""
    }
}

function Test-NutaStarted {
    $text = (Read-SharedText $outLog) + (Read-SharedText $errLog)
    return $text -match '"event"\s*:\s*"app_started"'
}

function Complete-NutaLaunch {
    if ($pendingHelperPublish) {
        Start-Process -FilePath "dotnet" -ArgumentList @(
            "publish", $helperProject, "-c", "Release", "-r", "win-x64",
            "--self-contained", "true", "-p:PublishSingleFile=true",
            "-p:IncludeNativeLibrariesForSelfExtract=true"
        ) -WindowStyle Hidden | Out-Null
    }
    Close-NutaStatus
    exit 0
}

function Start-NutaLauncher([string[]]$Arguments) {
    if (Test-Path $outLog) { Remove-Item $outLog -Force -ErrorAction SilentlyContinue }
    if (Test-Path $errLog) { Remove-Item $errLog -Force -ErrorAction SilentlyContinue }
    $quotedArgs = ($Arguments | ForEach-Object { '"' + ($_ -replace '"', '""') + '"' }) -join " "
    $cmdLine = "/c call `"$gradlew`" $quotedArgs > `"$outLog`" 2> `"$errLog`""
    $startInfo = New-Object System.Diagnostics.ProcessStartInfo
    $startInfo.FileName = Join-Path $env:SystemRoot "System32\cmd.exe"
    $startInfo.Arguments = $cmdLine
    $startInfo.WorkingDirectory = $projectRoot
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.EnvironmentVariables["JAVA_HOME"] = $jdkHome
    $startInfo.EnvironmentVariables["Path"] = $env:Path
    $process = New-Object System.Diagnostics.Process
    $process.StartInfo = $startInfo
    if (-not $process.Start()) {
        throw "Nie udalo sie uruchomic Gradle."
    }
    return $process
}

Show-NutaStatus "Kompiluję Nutę…"
$launcher = Start-NutaLauncher $gradleArguments
$retriedOnline = $false

# app_started w logu jest pewniejsze niż tytuł okna: po zamknięciu Nuty Gradle
# kończy się kodem 0 i to nie jest błąd startu.
$deadline = (Get-Date).AddMinutes(8)
while ((Get-Date) -lt $deadline) {
    [System.Windows.Forms.Application]::DoEvents()
    $window = Get-Process java -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowTitle -like "Nuta*" }
    if ($window -or (Test-NutaStarted)) {
        Complete-NutaLaunch
    }
    if ($launcher.HasExited) {
        if ($launcher.ExitCode -eq 0 -or (Test-NutaStarted)) {
            Close-NutaStatus
            exit 0
        }
        $detail = (Read-SharedText $errLog) + (Read-SharedText $outLog)
        $offlineMiss = -not $Online -and -not $retriedOnline -and $detail -match "(?i)offline|no cached version|could not resolve"
        if ($offlineMiss) {
            $retriedOnline = $true
            Show-NutaStatus "Pobieram zależności…"
            $onlineArguments = @($gradleArguments | Where-Object { $_ -ne "--offline" })
            $launcher = Start-NutaLauncher $onlineArguments
            $deadline = (Get-Date).AddMinutes(8)
            continue
        }
        $lines = @($detail -split "`r?`n" | Where-Object { $_.Trim() })
        $compilerErrors = @($lines | Where-Object { $_ -match '^(e: |error:)' })
        $tail = if ($compilerErrors.Count -gt 0) { $compilerErrors | Select-Object -Last 8 } else { $lines | Select-Object -Last 12 }
        Show-NutaFailure ("Nuta nie wstała (kod $($launcher.ExitCode))." + [Environment]::NewLine + ($tail -join [Environment]::NewLine))
        exit $launcher.ExitCode
    }
    Start-Sleep -Seconds 1
}

Close-NutaStatus
exit 0

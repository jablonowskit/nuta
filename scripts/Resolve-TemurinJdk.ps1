# Wybiera Temurin (Eclipse Adoptium) JDK >= $MinimumMajor.
# Na hoście `java` z PATH potrafi być starszym Oracle JRE — skrót i Gradle
# mają iść w Temurin, nie w pierwszą javę z PATH.

function Resolve-TemurinJdkHome {
    param([int]$MinimumMajor = 25)

    $homes = New-Object System.Collections.Generic.List[string]

    $registryRoots = @(
        'HKLM:\SOFTWARE\Eclipse Adoptium\JDK',
        'HKLM:\SOFTWARE\AdoptOpenJDK\JDK'
    )
    foreach ($root in $registryRoots) {
        if (-not (Test-Path $root)) { continue }
        Get-ChildItem $root -Recurse -ErrorAction SilentlyContinue | ForEach-Object {
            $path = (Get-ItemProperty $_.PSPath -ErrorAction SilentlyContinue).Path
            if ($path) { $homes.Add($path.TrimEnd('\', '/')) }
        }
    }

    $directories = @(
        'C:\Program Files\Eclipse Adoptium',
        'C:\Program Files\AdoptOpenJDK',
        "$env:LOCALAPPDATA\Programs\Eclipse Adoptium"
    )
    foreach ($directory in $directories) {
        if (-not (Test-Path $directory)) { continue }
        Get-ChildItem $directory -Directory -ErrorAction SilentlyContinue | ForEach-Object {
            $homes.Add($_.FullName)
        }
    }

    $bestHome = $null
    $bestVersion = $null
    foreach ($candidate in ($homes | Select-Object -Unique)) {
        $releaseFile = Join-Path $candidate 'release'
        if (-not (Test-Path $releaseFile)) { continue }
        $line = Select-String -Path $releaseFile -Pattern '^JAVA_VERSION="(\d+(?:\.\d+)*)"' -ErrorAction SilentlyContinue |
            Select-Object -First 1
        if (-not $line) { continue }
        $versionText = $line.Matches[0].Groups[1].Value
        $major = [int]($versionText.Split('.')[0])
        if ($major -lt $MinimumMajor) { continue }
        if ($versionText.Split('.').Count -lt 2) { $versionText = "$versionText.0" }
        $version = [version]$versionText
        if ($null -eq $bestVersion -or $version -gt $bestVersion) {
            $bestVersion = $version
            $bestHome = $candidate
        }
    }

    return $bestHome
}

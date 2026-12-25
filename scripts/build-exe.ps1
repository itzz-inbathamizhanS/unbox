# Builds self-contained Unbox packages for Windows (they bundle their own Java runtime).
# Requires a JDK 21+ with jpackage. Output: dist\cli, dist\desktop and dist\release.
# An .msi installer for the desktop app is also built when the WiX 3 tools are present.
$ErrorActionPreference = "Stop"

function Find-JPackage {
    if ($env:JAVA_HOME -and (Test-Path "$env:JAVA_HOME\bin\jpackage.exe")) {
        return "$env:JAVA_HOME\bin\jpackage.exe"
    }
    $cmd = Get-Command jpackage -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $jdk = Get-ChildItem "C:\Program Files\Java\jdk-*" -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if ($jdk -and (Test-Path "$($jdk.FullName)\bin\jpackage.exe")) {
        return "$($jdk.FullName)\bin\jpackage.exe"
    }
    throw "jpackage.exe not found. Please install JDK 21+ and set JAVA_HOME."
}

# Deletes a directory, retrying for a while because virus scanners can hold files briefly.
function Remove-Tree($path) {
    for ($attempt = 1; Test-Path -LiteralPath $path; $attempt++) {
        try {
            Remove-Item -LiteralPath $path -Recurse -Force
        } catch {
            if ($attempt -ge 5) {
                throw "Could not delete '$path'. Close any running Unbox app or open folder and try again. $_"
            }
            Start-Sleep -Seconds 2
        }
    }
}

# Returns $true when candle.exe and light.exe (WiX 3) are usable, adding them to PATH if needed.
function Enable-Wix {
    if ((Get-Command candle.exe -ErrorAction SilentlyContinue) -and (Get-Command light.exe -ErrorAction SilentlyContinue)) {
        return $true
    }
    if ($env:WIX -and (Test-Path "$env:WIX\bin\candle.exe") -and (Test-Path "$env:WIX\bin\light.exe")) {
        $env:PATH = "$env:WIX\bin;$env:PATH"
        return $true
    }
    return $false
}

$jpackage = Find-JPackage
Write-Host "Using jpackage: $jpackage"

$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    $version = ([xml](Get-Content -Raw "pom.xml")).project.version
    if (-not $version) { throw "Could not read the version from pom.xml" }
    $appVersion = $version.Split("-")[0]

    Write-Host "1/3 Building JAR packages..."
    & .\mvnw.cmd -B -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw "Maven package failed" }

    $stage = Join-Path $root "target\jpackage"
    $stageCli = Join-Path $stage "cli"
    $stageDesktop = Join-Path $stage "desktop"
    $distCli = Join-Path $root "dist\cli"
    $distDesktop = Join-Path $root "dist\desktop"
    $release = Join-Path $root "dist\release"

    foreach ($dir in $stage, $distCli, $distDesktop, $release) { Remove-Tree $dir }
    New-Item -ItemType Directory -Path $stageCli, $stageDesktop, $distCli, $distDesktop, $release -Force | Out-Null

    Copy-Item "unbox-cli\target\unbox-cli.jar", "LICENSE", "THIRD-PARTY-NOTICES.txt" $stageCli
    Copy-Item "unbox-desktop\target\unbox-desktop.jar", "LICENSE", "THIRD-PARTY-NOTICES.txt" $stageDesktop

    $icon = @()
    if (Test-Path "unbox-desktop\src\main\packaging\unbox.ico") {
        $icon = @("--icon", "unbox-desktop\src\main\packaging\unbox.ico")
    }

    Write-Host "2/3 Packaging standalone CLI and desktop apps..."
    & $jpackage --type app-image --name unbox --app-version $appVersion --vendor "Unbox" `
        --input $stageCli --main-jar unbox-cli.jar --win-console --dest $distCli @icon
    if ($LASTEXITCODE -ne 0) { throw "jpackage CLI failed" }

    & $jpackage --type app-image --name Unbox --app-version $appVersion --vendor "Unbox" `
        --input $stageDesktop --main-jar unbox-desktop.jar --dest $distDesktop @icon
    if ($LASTEXITCODE -ne 0) { throw "jpackage Desktop failed" }

    Write-Host "3/3 Creating release files..."
    foreach ($kind in "cli", "desktop") {
        $app = if ($kind -eq "cli") { "$distCli\unbox" } else { "$distDesktop\Unbox" }
        $name = "unbox-$kind-$version-windows-x64"
        $top = Join-Path $stage "archive\$name"
        New-Item -ItemType Directory -Path $top -Force | Out-Null
        Copy-Item $app $top -Recurse
        Copy-Item "LICENSE", "THIRD-PARTY-NOTICES.txt" $top
        Compress-Archive -Path $top -DestinationPath "$release\$name.zip"
    }

    if (Enable-Wix) {
        $msiDir = Join-Path $stage "msi"
        # The upgrade UUID must never change, so that a newer installer replaces an older installation.
        & $jpackage --type msi --app-image "$distDesktop\Unbox" --name Unbox --app-version $appVersion `
            --vendor "Unbox" --license-file LICENSE --dest $msiDir `
            --win-per-user-install --win-menu --win-shortcut --win-dir-chooser `
            --win-upgrade-uuid "8f4e2c61-5b7a-4d0e-9c3f-2a1b6d8e4f70"
        if ($LASTEXITCODE -ne 0) { throw "jpackage MSI failed" }
        Move-Item "$msiDir\*.msi" "$release\unbox-desktop-$version-windows-x64.msi"
    } else {
        Write-Host "WiX 3 not found: skipping the .msi installer (the portable .zip files are complete)."
    }

    Write-Host ""
    Write-Host "Done."
    Write-Host "  CLI:     $distCli\unbox\unbox.exe"
    Write-Host "  Desktop: $distDesktop\Unbox\Unbox.exe"
    Get-ChildItem $release | ForEach-Object { Write-Host "  Release: $($_.Name)" }
} finally {
    Pop-Location
}

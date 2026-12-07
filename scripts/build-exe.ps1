$ErrorActionPreference = "Stop"

function Find-JPackage {
    $cmd = Get-Command jpackage -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    if ($env:JAVA_HOME -and (Test-Path "$env:JAVA_HOME\bin\jpackage.exe")) {
        return "$env:JAVA_HOME\bin\jpackage.exe"
    }
    $jdk = Get-ChildItem "C:\Program Files\Java\jdk-*" -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if ($jdk -and (Test-Path "$($jdk.FullName)\bin\jpackage.exe")) {
        return "$($jdk.FullName)\bin\jpackage.exe"
    }
    throw "jpackage.exe not found. Please install JDK 21+ and set JAVA_HOME."
}

$jpackage = Find-JPackage
Write-Host "Using jpackage: $jpackage"

$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    Write-Host "1/3 Building JAR packages..."
    & .\mvnw.cmd -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw "Maven package failed" }

    $stageCli = Join-Path $root "target\jpackage-cli"
    $stageDesktop = Join-Path $root "target\jpackage-desktop"
    $distCli = Join-Path $root "dist\cli"
    $distDesktop = Join-Path $root "dist\desktop"

    Remove-Item $stageCli, $stageDesktop, $distCli, $distDesktop -Recurse -Force -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Path $stageCli, $stageDesktop, $distCli, $distDesktop -Force | Out-Null

    Copy-Item "unbox-cli\target\unbox-cli.jar" $stageCli
    Copy-Item "unbox-desktop\target\unbox-desktop.jar" $stageDesktop

    Write-Host "2/3 Packaging standalone CLI (dist\cli\unbox\unbox.exe)..."
    & $jpackage `
        --type app-image `
        --name unbox `
        --app-version "0.1.0" `
        --vendor "Unbox" `
        --input $stageCli `
        --main-jar unbox-cli.jar `
        --win-console `
        --dest $distCli
    if ($LASTEXITCODE -ne 0) { throw "jpackage CLI failed" }

    Write-Host "3/3 Packaging standalone Desktop App (dist\desktop\Unbox\Unbox.exe)..."
    & $jpackage `
        --type app-image `
        --name Unbox `
        --app-version "0.1.0" `
        --vendor "Unbox" `
        --input $stageDesktop `
        --main-jar unbox-desktop.jar `
        --dest $distDesktop
    if ($LASTEXITCODE -ne 0) { throw "jpackage Desktop failed" }

    Write-Host ""
    Write-Host "Done! Portable standalone Windows executables created:"
    Write-Host "  CLI:     $distCli\unbox\unbox.exe"
    Write-Host "  Desktop: $distDesktop\Unbox\Unbox.exe"
} finally {
    Pop-Location
}

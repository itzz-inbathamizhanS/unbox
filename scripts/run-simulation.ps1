$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    & .\mvnw.cmd -o -q test-compile package -DskipTests
    if ($LASTEXITCODE -ne 0) { throw "Build failed" }
    & java -cp "unbox-core\target\test-classes;unbox-cli\target\unbox-cli.jar" dev.unbox.core.UnboxSimulationRunner
} finally {
    Pop-Location
}

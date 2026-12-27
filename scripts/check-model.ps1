# Read only the model catalog. Never pass the API key as a command-line option.
$ErrorActionPreference = 'Stop'
$jdk = & "$PSScriptRoot\find-jdk25.ps1"
Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
try {
    $jar = 'upgrade-server/target/upgrade-server-0.1.0-SNAPSHOT.jar'
    if (-not (Test-Path -LiteralPath $jar)) { throw 'Run scripts/mvn25.ps1 verify first.' }
    & "$jdk\bin\java.exe" -jar $jar '--check-model'
    $result = $LASTEXITCODE
} finally {
    Pop-Location
}
exit $result

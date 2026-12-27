# Explicitly load the ignored local file only for the read-only database check.
$ErrorActionPreference = 'Stop'
$jdk = & "$PSScriptRoot\find-jdk25.ps1"
Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
try {
    $jar = 'upgrade-server/target/upgrade-server-0.1.0-SNAPSHOT.jar'
    if (-not (Test-Path -LiteralPath $jar)) { throw 'Run scripts/mvn25.ps1 verify first.' }
    if (-not (Test-Path -LiteralPath '.local/secrets/application-local.yml')) {
        throw 'Missing .local/secrets/application-local.yml'
    }
    & "$jdk\bin\java.exe" -jar $jar '--spring.config.additional-location=file:./.local/secrets/application-local.yml' '--spring.flyway.enabled=false' '--spring.datasource.hikari.read-only=true'
    $result = $LASTEXITCODE
} finally {
    Pop-Location
}
exit $result

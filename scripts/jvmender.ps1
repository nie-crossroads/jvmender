$ErrorActionPreference = 'Stop'
$jdk = & "$PSScriptRoot\find-jdk25.ps1"
$jar = Join-Path $PSScriptRoot '..\upgrade-cli\target\jvmender.jar'
if (-not (Test-Path -LiteralPath $jar)) { throw 'Run scripts/mvn25.ps1 verify first.' }
& "$jdk\bin\java.exe" -jar $jar @args
exit $LASTEXITCODE

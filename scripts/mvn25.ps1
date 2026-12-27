# Use the project JDK for this process only. Keep the system Java settings intact.
$ErrorActionPreference = 'Stop'
$oldHome = $env:JAVA_HOME
$oldPath = $env:Path
$jdk = & "$PSScriptRoot\find-jdk25.ps1"
try {
    $env:JAVA_HOME = $jdk
    $env:Path = "$jdk\bin;$oldPath"
    # Let Maven resolve its own settings, mirrors and local repository.
    & mvn.cmd @args
    $result = $LASTEXITCODE
} finally {
    $env:JAVA_HOME = $oldHome
    $env:Path = $oldPath
}
exit $result

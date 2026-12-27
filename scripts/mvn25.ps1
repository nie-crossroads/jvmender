# Use the project JDK for this process only. Keep the system Java settings intact.
$ErrorActionPreference = 'Stop'
$oldHome = $env:JAVA_HOME
$oldPath = $env:Path
$oldHome8 = $env:JAVA8_HOME
$oldHome17 = $env:JAVA17_HOME
$jdk = & "$PSScriptRoot\find-jdk25.ps1"
try {
    # Optional target JDKs for P3 integration tests. Do not change the platform JDK.
    if (-not $oldHome8 -and (Test-Path -LiteralPath 'E:\java\JDKSource\jdk8\bin\javac.exe')) {
        $env:JAVA8_HOME = 'E:\java\JDKSource\jdk8'
    }
    if (-not $oldHome17) {
        $jdk17 = Get-ChildItem -Path "$PSScriptRoot\..\.local\toolchains\jdk17*" -Directory -ErrorAction SilentlyContinue |
            Where-Object { Test-Path -LiteralPath "$($_.FullName)\bin\javac.exe" } |
            Sort-Object Name -Descending | Select-Object -First 1
        if ($jdk17) { $env:JAVA17_HOME = $jdk17.FullName }
    }
    $env:JAVA_HOME = $jdk
    $env:Path = "$jdk\bin;$oldPath"
    # Let Maven resolve its own settings, mirrors and local repository.
    & mvn.cmd @args
    $result = $LASTEXITCODE
} finally {
    $env:JAVA_HOME = $oldHome
    $env:JAVA8_HOME = $oldHome8
    $env:JAVA17_HOME = $oldHome17
    $env:Path = $oldPath
}
exit $result

$jdk = @($env:JAVA25_HOME, $env:JAVA_HOME, 'E:\environment\Java\JDK\JDK25') |
    Where-Object {
        $_ -and (Test-Path -LiteralPath "$_\bin\javac.exe") -and
        (Test-Path -LiteralPath "$_\release") -and
        (Select-String -LiteralPath "$_\release" -Pattern '^JAVA_VERSION="25[."]' -Quiet)
    } | Select-Object -First 1
if (-not $jdk) { throw 'Set JAVA25_HOME to a JDK 25 installation.' }
return $jdk

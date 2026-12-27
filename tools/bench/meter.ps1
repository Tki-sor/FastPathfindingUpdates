$ErrorActionPreference = 'Stop'
$dir='build/thread-meter'
New-Item -ItemType Directory -Path $dir -Force | Out-Null
Set-Content -LiteralPath "$dir/manifest.mf" -Value "Premain-Class: ConsoleMeter" -Encoding ascii
& "$env:JAVA25_HOME/bin/javac.exe" -J-XX:ActiveProcessorCount=2 --release 17 -proc:none -d $dir tools/bench/ConsoleMeter.java
if ($LASTEXITCODE -ne 0) { throw 'Meter compilation failed' }
& "$env:JAVA25_HOME/bin/jar.exe" --create --date=2020-01-01T00:00:00Z --file build/thread-meter.jar --manifest "$dir/manifest.mf" -C $dir ConsoleMeter.class
if ($LASTEXITCODE -ne 0) { throw 'Meter packaging failed' }

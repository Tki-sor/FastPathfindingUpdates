$ErrorActionPreference = 'Stop'
$dir='build/tick-window'
New-Item -ItemType Directory -Path $dir -Force | Out-Null
Set-Content -LiteralPath "$dir/manifest.mf" -Value "Premain-Class: TickWindow" -Encoding ascii
& "$env:JAVA25_HOME/bin/javac.exe" -J-XX:ActiveProcessorCount=2 --release 17 -proc:none -d $dir tools/bench/TickWindow.java
if ($LASTEXITCODE -ne 0) { throw 'Tick window compilation failed' }
& "$env:JAVA25_HOME/bin/jar.exe" --create --date=2020-01-01T00:00:00Z --file build/tick-window.jar --manifest "$dir/manifest.mf" -C $dir TickWindow.class
if ($LASTEXITCODE -ne 0) { throw 'Tick window packaging failed' }

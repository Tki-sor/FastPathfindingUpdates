$ErrorActionPreference = 'Stop'
$out = 'build/client-window'
New-Item -ItemType Directory -Force -Path $out | Out-Null
Set-Content -LiteralPath "$out/MANIFEST.MF" -Value 'Premain-Class: ClientWindow' -Encoding ascii
& "$env:JAVA21_HOME/bin/javac.exe" --release 21 -proc:none -classpath '.cache/deps/*' -d $out tools/client/ClientWindow.java
if ($LASTEXITCODE -ne 0) {throw 'Client window helper compilation failed'}
& "$env:JAVA21_HOME/bin/jar.exe" --create --file build/client-window.jar --manifest "$out/MANIFEST.MF" -C $out ClientWindow.class
if ($LASTEXITCODE -ne 0) {throw 'Client window helper archive failed'}

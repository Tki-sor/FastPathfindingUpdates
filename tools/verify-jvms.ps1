# From repository root, after ./gradlew.bat build and installing the test servers.
# The full server class-definition checks stay in the JDK 25 Gradle suite.
# Here the older VMs load their own SRG types for the navigation slots. The
# bytecode replay suite reads the compile-time API as data using ASM.
param([string] $OutputFolder = 'build/jvm-checks')
$ErrorActionPreference = 'Stop'
New-Item -ItemType Directory -Path $OutputFolder -Force | Out-Null
$base = 'build/classes/java/main;build/classes/java/test;build/resources/test;.cache/test/*;.cache/deps/*'
$classes = Get-ChildItem -Path build/compileServer -Recurse -Filter '*.jar' |
    Where-Object { $_.Name -match '^fastutil-|^guava-|^server-' } |
    Select-Object -ExpandProperty FullName
if ($classes.Count -ne 3) {throw 'Run the Gradle build first'}
$resources = $classes -join ';'
foreach ($major in '17','21','25') {
    $homePath = [Environment]::GetEnvironmentVariable("JAVA$($major)_HOME")
    $exe = Join-Path $homePath 'bin/java.exe'
    $javaVersion = & $exe --version
    if ($LASTEXITCODE -or $javaVersion[0].Split(' ')[1].Split('.')[0] -ne $major) {throw "Expected Java $major"}
    $api = if ($major -eq '25') {
        $resources
    } else {
        $platform = if ($major -eq '17') {'forge-1.20.1'} else {'neoforge-1.21.1'}
        $servers = @(Get-ChildItem ".servers/$platform/libraries/net/minecraft/server" -Recurse -Filter '*-srg.jar')
        if ($servers.Count -ne 1) {throw "Expected the matching $platform server"}
        $servers[0].FullName
    }
    $dest = Join-Path $OutputFolder "java$major.txt"
    $common = @('-XX:ActiveProcessorCount=2','-Xmx490m','-cp')
    & $exe @common $base dev.fpu.index.IndexTest *> $dest
    if ($LASTEXITCODE) {throw "Index replay failed, see $dest"}
    & $exe @common "$base;$api;$resources" org.junit.runner.JUnitCore `
        dev.fpu.BurstVerificationTest dev.fpu.WorldStateVerificationTest dev.fpu.mixin.LevelStateVerificationTest *>> $dest
    if ($LASTEXITCODE) {throw "Lifecycle tests failed, see $dest"}
    & $exe @common "$base;$resources" org.junit.runner.JUnitCore `
        dev.fpu.ColumnVerificationTest dev.fpu.ExactTypesVerificationTest dev.fpu.RuntimeVerificationTest dev.fpu.LegacyMemoryVerificationTest `
        dev.fpu.BrainVerificationTest dev.fpu.bootstrap.PendingHooksVerificationTest `
        dev.fpu.bootstrap.RemovalVerificationTest *>> $dest
    if ($LASTEXITCODE) {throw "JVM checks failed, see $dest"}
    Select-String -Path $dest -Pattern '^java=|^OK ' | ForEach-Object { $_.Line }
}

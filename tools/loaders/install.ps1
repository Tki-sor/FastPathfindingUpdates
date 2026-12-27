#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [ValidateSet('1.20.1', '1.21.1', '26.1.2', '26.4.1', '26.4')] [string]$Minecraft,
    [string]$JavaHome,
    [string[]]$LibraryCaches = @()
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath "$PSScriptRoot/../..").Path
$cache = "$root/.cache/loaders"
$versions = @{
    '1.20.1' = @(17, '1.20.1-47.4.10', '1912760b4cb6b803d8a826de603c9076b1da71ec2765e9a1f8c1ca78f65278e3', '84194a2f286ef7c14ed7ce0090dba59902951553', '0b4dba049482496c507b2387a73a913230ebbd76')
    '1.21.1' = @(21, '21.1.268', '6e9da1f350ab34b303ebdec2d446389bd176632d84b61f7ba52eb5a80086c8ff', '59353fb40c36d304f2035d51e7d6e6baa98dc05c', '03f8985492bda0afc0898465341eb0acef35f570')
    '26.1.2' = @(25, '26.1.2.130', '69f726f2cb88755cb2a3d1dfb1cd36639594e511af00e5e242ed79122a29723f', '97ccd4c0ed3f81bbb7bfacddd1090b0c56f9bc51')
    '26.4.1' = @(25, '26.4.1.0-beta', '16e1155c006ab33cb0f970eab979b25c3a54144673bd8dba96d9e13ec8cfba08', '20079a472e74225dc17f924ae69eb7710b372f58')
    '26.4'   = @(25, '26.4.0.34-beta', 'a58bccb39196b36da5faa61a60c4c4a2e5ade52474f902ad0d6559bbf9d30a10', '61082a6d523bb729ae1e775a0c3c74bdee576c27')
}
$major, $version, $installerHash, $gameHash, $mapHash = $versions[$Minecraft]
if (-not $JavaHome) { $JavaHome = [Environment]::GetEnvironmentVariable("JAVA${major}_HOME") }
$java = if ($JavaHome) { (Get-Command "$JavaHome/bin/java").Source } else { (Get-Command java).Source }
if ((& $java -version 2>&1 | Out-String) -notmatch "version `"${major}\.") {
    throw "Use Java $major for Minecraft $Minecraft (pass -JavaHome or set JAVA${major}_HOME)."
}
if ($Minecraft -eq '1.20.1') {
    $loader, $maven, $group = 'forge', 'https://maven.minecraftforge.net', 'net/minecraftforge'
} else {
    $loader, $maven, $group = 'neoforge', 'https://maven.neoforged.net/releases', 'net/neoforged'
}
$target = "$root/.servers/$loader-$Minecraft"
$libraries = "$target/libraries"
$artifact = "$loader-$version-installer.jar"
$installer = "$cache/$artifact"
$argumentsFile = "libraries/$group/$loader/$version/win_args.txt"
New-Item -ItemType Directory -Path $cache, $libraries -Force | Out-Null

function Get-CheckedArtifact([string]$path, [string]$url, [string]$digest, [string[]]$sources) {
    $algorithm = if ($digest.Length -eq 64) { 'SHA256' } else { 'SHA1' }
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $path) | Out-Null
    foreach ($candidate in @($path) + $sources) {
        if ($candidate -and (Test-Path -LiteralPath $candidate -PathType Leaf) -and
            (Get-FileHash -LiteralPath $candidate -Algorithm $algorithm).Hash -eq $digest) {
            if ($candidate -ne $path) { Copy-Item -LiteralPath $candidate -Destination $path }
            return
        }
    }
    Write-Host "Fetching $url"
    curl.exe --fail --silent --show-error --location --retry 2 --max-time 360 --output "$path.part" $url
    if ($LASTEXITCODE -ne 0 -or (Get-FileHash -LiteralPath "$path.part" -Algorithm $algorithm).Hash -ne $digest) {
        throw "Download or checksum failed for $url"
    }
    Move-Item -Force -LiteralPath "$path.part" -Destination $path
}

Get-CheckedArtifact $installer "$maven/$group/$loader/$version/$artifact" $installerHash
$gamePath = "net/minecraft/server/$Minecraft/server-$Minecraft.jar"
$gameSources = @("$HOME/.gradle/caches/neoformruntime/artifacts/minecraft_${Minecraft}_server.jar",
    "$HOME/.gradle/caches/fabric-loom/$Minecraft/minecraft-server.jar", "$root/.cache/mc/$Minecraft.jar") + @($LibraryCaches | ForEach-Object { "$_/$gamePath" })
Get-CheckedArtifact "$libraries/$gamePath" "https://piston-data.mojang.com/v1/objects/$gameHash/server.jar" $gameHash $gameSources

$zip = [IO.Compression.ZipFile]::OpenRead($installer)
try {
    $reader = [IO.StreamReader]::new($zip.GetEntry('install_profile.json').Open())
    $install = $reader.ReadToEnd() | ConvertFrom-Json
    $reader.Dispose()
    $reader = [IO.StreamReader]::new($zip.GetEntry('version.json').Open())
    $runtime = $reader.ReadToEnd() | ConvertFrom-Json
    $reader.Dispose()
} finally { $zip.Dispose() }
if ($install.minecraft -ne $Minecraft) { throw "Installer targets $($install.minecraft)" }
if ($mapHash) {
    $mcp = $install.data.MOJMAPS.server.Split(':')[2]
    $mapPath = "net/minecraft/server/$mcp/server-$mcp-mappings.txt"
    $mapSources = @("$root/.cache/mc/$Minecraft.txt") + @($LibraryCaches | ForEach-Object { "$_/$mapPath" })
    Get-CheckedArtifact "$libraries/$mapPath" "https://piston-data.mojang.com/v1/objects/$mapHash/server.txt" $mapHash $mapSources
}

# Prefill the installer's Maven layout. Only copy matching artifacts, never configs or worlds.
$artifacts = ($install.libraries + $runtime.libraries).downloads.artifact | Where-Object { $_.url -and $_.sha1 } | Sort-Object path -Unique
$artifacts | ForEach-Object -Parallel {
    $ErrorActionPreference = 'Stop'
    $file = $_
    $dest = "$using:libraries/$($file.path)"
    $groupId, $module, $ver, $name = ($file.path -replace '^(.+)/([^/]+)/([^/]+)/([^/]+)$', '$1|$2|$3|$4').Split('|')
    $gradle = "$HOME/.gradle/caches/modules-2/files-2.1/$($groupId.Replace('/', '.'))/$module/$ver/$($file.sha1)/$name"
    foreach ($source in @($dest, $gradle) + @($using:LibraryCaches | ForEach-Object { "$_/$($file.path)" })) {
        if ((Test-Path -LiteralPath $source -PathType Leaf) -and (Get-FileHash -Algorithm SHA1 -LiteralPath $source).Hash -eq $file.sha1) {
            if ($dest -ne $source) {
                New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dest) | Out-Null
                Copy-Item -LiteralPath $source -Destination $dest
            }
            return
        }
    }
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dest) | Out-Null
    curl.exe -fsSL --retry 1 --max-time 120 -o "$dest.part" $file.url
    if ($LASTEXITCODE -eq 0 -and (Get-FileHash -LiteralPath "$dest.part" -Algorithm SHA1).Hash -eq $file.sha1) {
        Move-Item -Force -LiteralPath "$dest.part" -Destination $dest
    } else {
        Write-Warning "Installer will retry $($file.path)"
    }
} -ThrottleLimit 6

Push-Location -LiteralPath $target
try {
    & $java -Xmx2G -jar $installer --installServer
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $argumentsFile)) { throw "Installation failed for $artifact" }
    Write-Host "Ready in $target with Java $major and @$argumentsFile"
} finally { Pop-Location }

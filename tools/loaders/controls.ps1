#requires -Version 7.0
[CmdletBinding()]
param([string]$Target)

$ErrorActionPreference = 'Stop'
$cache = Join-Path (Resolve-Path "$PSScriptRoot/../..").Path '.cache/compat'
$items = Get-Content -LiteralPath "$PSScriptRoot/controls.json" -Raw | ConvertFrom-Json
if ($Target) {
    $items = $items | Where-Object { $Target -in $_.targets }
    if (-not $items) { throw "No pinned control mod for $Target" }
}
$items | ForEach-Object -Parallel {
    $ErrorActionPreference = 'Stop'
    $item = $_
    $source = $null
    foreach ($id in $item.targets) {
        if ($using:Target -and $id -ne $using:Target) { continue }
        $directory = "$using:cache/$id"
        New-Item -ItemType Directory -Force -Path $directory | Out-Null
        $path = "$directory/$($item.filename)"
        if (-not (Test-Path -LiteralPath $path) -or (Get-FileHash -LiteralPath $path -Algorithm SHA512).Hash -ne $item.sha512) {
            if ($source) {
                Copy-Item -LiteralPath $source -Destination "$path.part"
            } else {
                curl.exe -fsSL --retry 2 --max-time 180 --output "$path.part" $item.url
                if ($LASTEXITCODE -ne 0) { throw "Download failed for $id" }
            }
            if ((Get-FileHash -LiteralPath "$path.part" -Algorithm SHA512).Hash -ne $item.sha512) {
                throw "SHA512 mismatch for $id"
            }
            Move-Item -LiteralPath "$path.part" -Destination $path -Force
        }
        $source = $path
        Write-Host "Verified $id/$($item.filename)"
    }
} -ThrottleLimit 4
# A terminated parallel worker must make the whole command fail.
foreach ($item in $items) {
    foreach ($id in $item.targets) {
        if ($Target -and $Target -ne $id) { continue }
        if ((Get-FileHash -LiteralPath "$cache/$id/$($item.filename)" -Algorithm SHA512).Hash -ne $item.sha512) {
            throw "Invalid control mod for $id"
        }
    }
}

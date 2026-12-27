#requires -Version 7.0
param(
    [ValidateSet('1.20.1','1.21.1','26.1.2','26.4.1','26.4')]
    [string[]]$Minecraft = @('1.20.1','1.21.1','26.1.2','26.4.1','26.4'),
    [string]$Jdk = $env:JAVA25_HOME
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot/../..").Path
$javap = if ($Jdk) { (Get-Command "$Jdk/bin/javap").Source } else { (Get-Command javap).Source }
$output = "$root/.cache/loaders"
New-Item -ItemType Directory -Force -Path $output | Out-Null

function Get-CheckedMethod([string]$name, [string]$descriptor) {
    $blocks = @($methods | Where-Object {
        $_.Contains(" $name(") -and $_.Contains("descriptor: $descriptor")
    })
    if ($blocks.Count -ne 1) { throw "$version expected one $name$descriptor, found $($blocks.Count)" }
    return $blocks[0]
}

function Assert-Count([string]$body, [string]$pattern, [int]$want = 1) {
    $count = [regex]::Matches($body, $pattern).Count
    if ($count -ne $want) { throw "$version expected $want matches of '$pattern', found $count" }
}

function Assert-Ordered([string]$body, [string[]]$sequence) {
    $start = 0
    foreach ($step in $sequence) {
        $match = [regex]::new($step).Match($body, $start)
        if (-not $match.Success) { throw "$version missing or misordered '$step' at offset $start" }
        $start = $match.Index + $match.Length
    }
}

foreach ($version in $Minecraft) {
    $forge = $version -eq '1.20.1'
    $loader = if ($forge) { 'forge' } else { 'neoforge' }
    $target = "$loader-$version"
    $lib = "$root/.servers/$target/libraries/net"
    if ($version.StartsWith('1.')) {
        # 1.x ships an overlay and a remapped base. Put the patched classes first.
        $patched = @(Get-ChildItem "$lib/*/$loader/*/*-server.jar")
        $base = @(Get-ChildItem "$lib/minecraft/server/*/*-srg.jar")
        if ($base.Count -ne 1) { throw "$target requires exactly one remapped base" }
        $classpath = $patched + $base
    } else {
        $patched = @(Get-ChildItem "$lib/neoforged/minecraft-server-patched/*/*.jar")
        $classpath = $patched
    }
    if ($patched.Count -ne 1) { throw "Install exactly one $target before inspecting" }
    $classes = @('net.minecraft.server.level.ServerLevel', 'net.minecraft.server.level.ServerLevel$EntityCallbacks',
        'net.minecraft.world.entity.ai.navigation.PathNavigation', 'net.minecraft.core.Vec3i')
    $listing = & $javap -p -s -c -classpath ($classpath.FullName -join [IO.Path]::PathSeparator) @classes
    if ($LASTEXITCODE -ne 0) { throw "javap failed for $target" }
    $listing | Set-Content -Encoding utf8 -LiteralPath "$output/$target.javap.txt"
    $all = $listing -join [Environment]::NewLine
    $methods = $all -split '\r?\n\s*\r?\n'
    if ($forge) {
        $update, $members, $flag = 'm_7260_', 'f_143246_', 'f_200893_'
        $track, $untrack, $shape, $diff = 'm_141985_', 'm_141981_', 'm_60812_', 'm_83157_'
        $get, $predicate, $recompute = 'm_21573_', 'm_200903_', 'm_26569_'
        $delay, $done, $nodeCount, $end, $next = 'f_26506_', 'm_77392_', 'm_77398_', 'm_77395_', 'm_77399_'
        $closer, $distance, $distanceXYZ, $square = 'm_203195_', 'm_203193_', 'm_203198_', 'm_144952_'
    } else {
        $update, $members, $flag = 'sendBlockUpdated', 'navigatingMobs', 'isUpdatingNavigations'
        $track, $untrack, $shape, $diff = 'onTrackingStart', 'onTrackingEnd', 'getCollisionShape', 'joinIsNotEmpty'
        $get, $predicate, $recompute = 'getNavigation', 'shouldRecomputePath', 'recomputePath'
        $delay, $done, $nodeCount, $end, $next = 'hasDelayedRecomputation', 'isDone', 'getNodeCount', 'getEndNode', 'getNextNodeIndex'
        $closer, $distance, $distanceXYZ, $square = 'closerToCenterThan', 'distToCenterSqr', 'distToCenterSqr', 'square'
    }
    $block = 'Lnet/minecraft/world/level/block/state/BlockState;'
    $send = Get-CheckedMethod $update "(Lnet/minecraft/core/BlockPos;$block$($block)I)V"
    $exact = Get-CheckedMethod $predicate '(Lnet/minecraft/core/BlockPos;)Z'
    $compare = Get-CheckedMethod $closer '(Lnet/minecraft/core/Position;D)Z'
    $center = Get-CheckedMethod $distance '(Lnet/minecraft/core/Position;)D'
    $xyz = Get-CheckedMethod $distanceXYZ '(DDD)D'
    Assert-Count $all "ObjectOpenHashSet\.""<init>"":\(\)V\r?\n[^\n]*putfield.*Field $($members):Ljava/util/Set;"
    foreach ($entry in @(@($track, 'add'), @($untrack, 'remove'))) {
        $callback = Get-CheckedMethod $entry[0] '(Lnet/minecraft/world/entity/Entity;)V'
        Assert-Count $callback "ServerLevel\.$($members):Ljava/util/Set;"
        Assert-Ordered $callback @("ServerLevel\.$($members):Ljava/util/Set;", "java/util/Set\.$($entry[1]):\(Ljava/lang/Object;\)Z")
    }
    $loop = @("Shapes\.$($diff):", "Field $($members):Ljava/util/Set;", 'java/util/Set\.iterator:\(\)Ljava/util/Iterator;',
        "Mob\.$($get):\(\)Lnet/minecraft/world/entity/ai/navigation/PathNavigation;",
        "PathNavigation\.$($predicate):\(Lnet/minecraft/core/BlockPos;\)Z",
        'java/util/List\.add:\(Ljava/lang/Object;\)Z', 'java/util/List\.iterator:\(\)Ljava/util/Iterator;',
        "PathNavigation\.$($recompute):\(\)V")
    foreach ($step in $loop) { Assert-Count $send $step }
    Assert-Count $send "BlockState\.$($shape):" 2
    Assert-Count $send "putfield.*Field $($flag):Z" 3
    $prefix = @("getfield.*Field $($flag):Z")
    if (-not $forge) { $prefix += 'PathTypeCache\.invalidate:\(Lnet/minecraft/core/BlockPos;\)V' }
    Assert-Ordered $send ($prefix + @("BlockState\.$($shape):", "BlockState\.$($shape):") + $loop + @('athrow','Exception table:'))
    Assert-Ordered $exact @("Field $($delay):Z", 'ifnull', "Path\.$($done):\(\)Z", "Path\.$($nodeCount):\(\)I",
        "Path\.$($end):\(\)Lnet/minecraft/world/level/pathfinder/Node;",
        'Vec3\."<init>":\(DDD\)V', "Path\.$($nodeCount):\(\)I", "Path\.$($next):\(\)I",
        'isub', 'i2d', "BlockPos\.$($closer):\(Lnet/minecraft/core/Position;D\)Z")
    Assert-Count $exact 'pathfinder/Node\.\w+:I' 3
    Assert-Count $exact 'entity/Mob\.\w+:\(\)D' 3
    Assert-Count $exact 'double 2\.0d' 3
    Assert-Count $exact 'ddiv' 3
    Assert-Ordered $compare @("Method $($distance):\(Lnet/minecraft/core/Position;\)D", "Mth\.$($square):\(D\)D", 'dcmpg', 'ifge', 'iconst_1', 'iconst_0')
    Assert-Count $center "Method $($distanceXYZ):\(DDD\)D"
    Assert-Count $xyz 'double 0\.5d' 3
    $offsets = foreach ($pattern in $loop) { [regex]::Match($send, "(\d+):[^\n]*$pattern").Groups[1].Value }
    [pscustomobject]@{
        Target = $target
        PatchedJar = $patched[0].Name
        PatchedSha256 = (Get-FileHash $patched[0].FullName).Hash
        Update = $update
        Predicate = $predicate
        Container = 'ObjectOpenHashSet'
        IteratorBCI = $offsets[2]
        GetNavigationBCI = $offsets[3]
        PredicateBCI = $offsets[4]
        RecomputeBCI = $offsets[7]
    }
}

param([string]$Revision = '68821a23c71ff49adab386cacca86f0eb7c0a067')
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Set-Location $repo
$out = Join-Path $repo 'tmp\perf-20261207'
New-Item -ItemType Directory -Force -Path $out | Out-Null
$sources = @(
    'src/main/java/software/bernie/geckolib3/core/controller/AnimationController.java',
    'src/main/java/com/fox/ysmu/model/resource/YSMBinarySerializer.java',
    'src/main/java/com/fox/ysmu/model/resource/RawYsmModelAdapter.java'
)
foreach ($source in $sources) {
    $content = & git show ($Revision + ':' + $source)
    if ($LASTEXITCODE -ne 0) { throw "Cannot capture baseline $source" }
    $target = Join-Path $out ('baseline-src\' + $source.Substring('src/main/java/'.Length))
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $target) | Out-Null
    [IO.File]::WriteAllText($target, ($content -join [Environment]::NewLine) + [Environment]::NewLine, [Text.UTF8Encoding]::new($false))
}
[IO.File]::WriteAllText((Join-Path $out 'baseline-revision.txt'), $Revision, [Text.UTF8Encoding]::new($false))
foreach ($variant in @('before', 'after')) {
    $game = Join-Path $out ('client-' + $variant)
    if (Test-Path $game) { throw "Use a new capture folder; refusing to overwrite $game" }
    $custom = Join-Path $game 'config\ysmu\custom'
    New-Item -ItemType Directory -Force -Path $custom | Out-Null
    Copy-Item -LiteralPath (Join-Path $repo 'run\client\config\ysmu\custom\LaPluma2.5.3.ysm') -Destination $custom
    Copy-Item -LiteralPath (Join-Path $repo 'tmp\dragon-client\config\ysmu.cfg') -Destination (Join-Path $game 'config\ysmu.cfg')
    $options = Get-Content -LiteralPath (Join-Path $repo 'tmp\dragon-client\options.txt')
    $options = $options -replace '^renderDistance:.*', 'renderDistance:4' -replace '^maxFps:.*', 'maxFps:260' -replace '^enableVsync:.*', 'enableVsync:false' -replace '^overrideWidth:.*', 'overrideWidth:1280' -replace '^overrideHeight:.*', 'overrideHeight:720'
    Set-Content -LiteralPath (Join-Path $game 'options.txt') -Value $options -Encoding utf8
    New-Item -ItemType Directory -Force -Path (Join-Path $out $variant) | Out-Null
}
Write-Output "Prepared independent before/after clients and baseline $Revision under $out"

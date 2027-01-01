param([string]$Ffmpeg = 'ffmpeg')
$ErrorActionPreference = 'Stop'
$repoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
$fixtureRoot = Join-Path $repoRoot 'tmp/opus-fixtures'
New-Item -ItemType Directory -Force $fixtureRoot | Out-Null
function Invoke-AudioTool([string[]]$AudioArgs) {
    & $Ffmpeg -hide_banner -loglevel error -y @AudioArgs
    if ($LASTEXITCODE -ne 0) { throw "FFmpeg fixture generation failed ($LASTEXITCODE)" }
}
Invoke-AudioTool @('-f','lavfi','-i','sine=frequency=440:sample_rate=48000:duration=1.137','-c:a','libopus','-b:a','48k',"$fixtureRoot/mono.ogg")
Invoke-AudioTool @('-f','lavfi','-i','aevalsrc=0.2*sin(2*PI*440*t)|0.15*sin(2*PI*880*t):s=48000:d=1.137','-c:a','libopus','-b:a','96k',"$fixtureRoot/stereo.ogg")
Invoke-AudioTool @('-c:a','libopus','-i',"$fixtureRoot/mono.ogg",'-ac','1','-c:a','pcm_s16le','-f','s16le',"$fixtureRoot/mono-reference.pcm")
Invoke-AudioTool @('-c:a','libopus','-i',"$fixtureRoot/stereo.ogg",'-af','pan=mono|c0=0.5*c0+0.5*c1','-c:a','pcm_s16le','-f','s16le',"$fixtureRoot/stereo-reference.pcm")
Invoke-AudioTool @('-f','lavfi','-i','sine=frequency=660:sample_rate=44100:duration=0.25','-c:a','libvorbis',"$fixtureRoot/vorbis.ogg")
Write-Output "Generated independent Opus/Vorbis fixtures in $fixtureRoot"

# G09 Opus playback implementation and validation

The user requested a bundled Opus library and working playback. The port uses Maven Central
`io.github.jaredmdobson:concentus:1.0.2`, declared through the existing implementation + shadowImplementation
convention. It is pure Java, targets Java 8 and is redistributed under BSD-3-Clause with its exact source-release
notice in `META-INF/licenses/concentus.txt`.

## Behavior and upstream references

- SupportedAudioProbe is ported from `tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/format/media/SupportedAudioProbe.java:10-444`.
  It validates complete Ogg pages, checksums, serial/sequence/continuation and the exact playable timeline.
  The probe borrows the first segment of each packet. A continued packet always starts with 255 bytes,
  enough for the longest metadata read (30 bytes for Vorbis) and the exact 19-byte OpusHead size check.
  The checksum still covers the full page, including every skipped payload byte.
- OpusPcmStream follows `client/sound/stream/OpusAudioStream.java:16-117` and native
  `tmp/YesSteveModel-Native-dev/modules/codec/src/codec/opus.cc:408-557`: 48 kHz mono signed 16-bit little-endian,
  header gain, pre-skip, EOS trimming, and stereo downmix rounded to nearest with ties-to-even.
  Following native `codec/opus.cc:325-365,426-465,491-523`, it reads contiguous packets directly from the
  model bytes, assembles packets spanning pages, and checks the decoded sample count even on trimmed packets.
  Each decoder keeps one packet of PCM scratch space.
- CodecOpus adapts that stream to Minecraft 1.7.10's SoundSystem ICodec. Reinitialize rewinds loops, and cleanup releases
  encoded bytes and decoder state. ModelAudio selects a dedicated logical ysmuopus filename for Opus, preserving
  the host's global .ogg mapping for Vorbis. Local assets use the same route, with no renamed asset copy.
- YSMSoundManager and MolangSoundPlayback both consume ModelAudio. Existing owner, id, replacement, attenuation,
  volume/pitch and cleanup paths remain responsible for the sources.
- MXC audio admission follows `format/schema/model/views/SoundMedia.java:45-90,107-122,157-182,234-251`.
  The descriptor requires a standalone version-one OpusHead with matching channels and checksum.
  Target preparation decodes the complete first page that yields samples after pre-skip and EOS trimming.
  That page must fit within the declared frame count. Subsequent pages can remain unread. Complete stream
  admission still compares the assembled bytes against the descriptor and requires a valid EOS.
- Upstream `model/resource/client/audio/PlaybackAudioStream.java:367-386,419-422,446-459,560-573` reuses a
  multi-chunk PCM prefix together with the decoder checkpoint from native `codec/opus.cc:102-135`.
  Concentus 1.0.2 has no public decoder snapshot API. The 1.7.10 codec keeps one decoder across successive
  chunks and starts a fresh decoder on rewind. It retains complete PCM only for eligible single-chunk MXC
  sounds. A successful first-chunk validation creates no retained prefix and no decoder checkpoint.

The supported profile is the same mono/stereo mapping-family-0 profile as current upstream. Additional channel
mappings, chained/multiplexed Ogg streams and other codecs are rejected, not guessed.

## Repeatable independent checks

From the repository root:

```powershell
.\tools\port-review\opus-fixtures.ps1 -Ffmpeg D:\ffmpeg\ffmpeg.exe
.\gradlew.bat --offline opusCheck portReviewCheck
```

The fixture script invokes FFmpeg/libopus to encode generated sine signals and decode reference PCM.
The current `opusCheck` also covers a stereo packet split across pages and MXC chunks, read-only buffers at
nonzero offsets, malformed continuation and EOS pages, a prefix consumed entirely by pre-skip, a damaged
packet later on the first productive page, and a damaged subsequent page that remains unread.

## Original G09 regression snapshot

Final source regression log: `tmp/opus-final-check-console.log`.
Opus checks: **29 PASS / 0 FAIL**. Existing port review checks: **58 PASS / 0 FAIL**. Gradle: **BUILD SUCCESSFUL**.
The checks cover:

- MXC assembly preserves exact Opus bytes; the production binary client-sync codec preserves them too.
- Mono and stereo input PCM is compared to independent FFmpeg/libopus output, including stereo downmix.
- The 1.137-second fixtures produce exactly 54,576 output frames after pre-skip and end trimming.
- Final reference SNR is 70.7030 dB for mono and 69.7955 dB for stereo downmix. This is close PCM agreement,
  not a bit-identical claim; the production downmix follows upstream native ties-to-even rounding.
- Tiny/odd output buffers, nonzero granule origin, +6 dB header gain and exact rewind behavior.
- Truncated streams, CRC corruption and unsupported channel mapping rejection.
- Actual SoundSystem codec selection, mono 48 kHz AudioFormat, EOF, initialization failure and idempotent cleanup.
- Vorbis retains its route and the global .ogg codec is not replaced.

## Original G09 real-client validation

The first run, `tmp/capture-opus-20261206-console.log`, recorded 4 PASS / 1 FAIL, so it is not an acceptance result.
It exposed an existing host adaptation problem: reflective `getClass().getMethod("playing")` resolves an override
on Minecraft's non-public SoundSystemStarterThread (`SoundManager.java:530-549`), which is inaccessible from the
mod and makes long sounds appear stopped after the startup allowance. The production path now calls the public
SoundSystem base API directly. The diagnostic playing query uses the same public call.
The first probe also allowed its synthetic second owner to be rendered with a different default model; that valid
resource replacement can stop the test sound. The second owner is now isolated from model rendering.

R2 and R3 each reached 7 PASS / 1 FAIL at the loop check. R3's diagnostics proved the GUI stream was removed at
an ordinary OpenAL loop boundary: active=true, playing=false, stopped=false, while the other sources completed
three decodes. Host `StreamThread.java:145-172` schedules preload after the preceding buffers finish;
`Source.playing()` can be false before that preload. `YSMSoundManager.directSourceAlive` now respects the existing
host loop-source lifecycle (active, not stopped), while a failed Opus decoder is terminal. It introduces no retry
timer or auxiliary per-source state registry. Explicit stop, owner removal and global clear still remove the source.

Successful actual-client acceptance: `tmp/capture-opus-attack-20261206-r6-console.log`, **18 PASS / 0 FAIL**.
Final retest with the attack completion changes included: `tmp/capture-opus-20261206-r8-console.log`,
**18 PASS / 0 FAIL**; Gradle/client completed successfully. R7's fixed-time replacement-following sample had
failed at 12 PASS / 1 FAIL; the probe now awaits the same real playing/position condition for up to five seconds
to accommodate asynchronous SoundSystem commands, and diagnoses remaining sources on completion/timeout.
This only changes the opt-in probe; the playback implementation is unchanged from r6.
The capture selects a generated MXC model containing the actual Opus sample, loads its audio from the synced
encrypted client cache, invokes both real playback entry points and inspects SoundSystem/OpenAL source state:

- Local, synthetic second owner and GUI sources all actually played through CodecOpus; the legacy model-sound entry
  also played through the real host backend.
- Each looping source completed at least three initializations and 163,728 decoded PCM frames (three complete
  54,576-frame clips), and remained active. This checks actual rewinds, not one snapshot of the playing flag.
- Busy-id rejection, replacement, selective stop, position following, owner removal, one-shot EOF and global clear
  all passed. The synthetic second owner is an isolated EntityOtherPlayerMP sound holder, not a second client.

The r4 combined check stopped before client launch due to Windows native memory commitment failure, not a passing
result. Regression JavaExec tasks now have bounded 768 MB heaps. R5 subsequently completed 29 Opus / 58 format
checks with zero failures before its client launch was interrupted for the user-requested fresh r6 run.
Explicit opt-in is `YSMU_DEBUG_OPUS=1` alongside normal Debug Capture variables. No probe runs during ordinary launches.
After acceptance, only the temporary `run/client/config/ysmu/custom/review_opus.mxc` was removed;
the generated fixture under `tmp/opus-fixtures`, logs and screenshots are retained.

## Limits

Automated PCM/source-state checks do not constitute human auditory confirmation. The scenario does not substitute
for independent-server/multi-client testing or every authored sound effect. No external native decoder or process
is required for user playback; FFmpeg is used only to generate independent verification fixtures.

## Packaged artifact (audio acceptance snapshot)

The hash below belongs to the earlier audio acceptance build. The subsequent source-origin hand-loop
compatibility build and its current artifact checksum are recorded in `docs/HAND_LOOP_COMPAT_VALIDATION.md`.

`build/libs/ysmu-pre-3.2-rust-rust.3+a823bc25ba-dirty.jar` contains the relocated
`com/fox/ysmu/shadow/io/github/jaredmdobson/concentus/OpusDecoder.class`, CodecOpus and the Concentus licence.
Both inspected base classes have class version 52 (Java 8), and no unrelocated Concentus classes remain.
Final artifact size: 35,262,787 bytes.
SHA-256: `050756C0C2959DFF12AB84CECA8B64D63AEA6C0E179C72A460809361AAF551E7`.
Rechecked the final artifact: both classes are version 52, the licence is present, and no original-package
Concentus classes remain. This artifact also contains the attack completion fixes documented in
`docs/ATTACK_ANIMATION_VALIDATION.md`.

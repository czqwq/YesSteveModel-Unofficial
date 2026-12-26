# Headless parity + benchmark harness (Rust acceleration layer)

This directory proves that the Rust acceleration layer (`rust/ysmu_native`, loaded through
`com.fox.ysmu.nativebridge.*`) produces **exactly the same result** as the shipped Java implementations,
and measures their throughput. Gradle's `nativeParity` task runs these checks without launching Minecraft.

Nothing here is part of the mod jar and nothing writes outside `rust/parity/out/` (the only other writes
are `NativeLoader`'s own `config/ysmu/native/...` extraction when the packaged-artifact path is used,
exactly as in game).

## What it checks

| module | Java reference | Rust module | assertion |
| --- | --- | --- | --- |
| `zstd` | `rip/ysm/zstd/ZstdUtil` + `rip/ysm/algorithms/YsmZstd` | `NativeCodecs` (M1) | both cross-decode directions byte-identical, the `YsmZstd` wire frame round-trips with each implementation forced, bounded decompression declines oversized frames, every facade declines when `Config.EnableRustNative=false` |
| `blake3` | `org.apache.commons.codec.digest.Blake3` | `NativeBlake3` | exact 32-byte digests for full arrays, slices and ordered file segments, invalid ranges, interrupt handling, configuration fallback and recovery |
| `png` | `javax.imageio.ImageIO` | `NativeImages` (M2) | every built-in PNG decodes to the exact `ImageIO.getRGB` ARGB pixels; `encodePng` output decodes back to the same pixels |
| `geometry` | `Converter.fromJsonString` → `RawGeometryTree.parseHierarchy` → `GeoBuilder.constructGeoModel` | `NativeGeometry.bake` → `.blob` → `NativeGeometryReader.read` (M3) | order-sensitive, field-for-field, raw-f32-bit equality of the whole `GeoModel` graph for every built-in geometry document; `NativeGeometry.info` counts/flags |
| `render` | `IGeoRenderer.renderCube` loop driven from one `NativeGeometryReader` model | `NativeDrawGroups.emit` (M4) | raw `Tessellator` int arrays byte-identical per (bone, cube filter) draw group under a deterministic pose |

Benchmarks for every module are printed next to the parity result (MiB/s, ms/model, vertices/ms) and the
whole run is written to `out/report.md`.

## Commands

Use the repository Gradle wrapper with the project's runtime classpath. The reference digest comes from
Commons Codec 1.19.0 in `dependencies.gradle`. The legacy `run.ps1` selects older versions lacking BLAKE3.

```powershell
# Run all modules with the prebuilt library for this platform.
.\gradlew.bat --offline --max-workers=2 --console=plain nativeParity

# Run just the digest comparison.
.\gradlew.bat --offline --max-workers=2 --console=plain nativeParity "-PparityArgs=--modules=blake3"

# Rebuild the host library with Cargo before running all modules.
.\gradlew.bat --offline --max-workers=2 --console=plain -PysmuNative=build nativeParity

# Run the Rust crate tests separately.
.\gradlew.bat --offline --max-workers=2 --console=plain cargoTest
```

### Zstd range coverage

Upstream `natives/Zstd.java:18–29` and `modules/codec/src/codec/zstd.cc:131–141` compress the selected
bytes. The `zstd` module compares native frames for slices and exact-size inputs. The tests cover the
last byte, 4 KiB, 64 KiB and 128 KiB boundaries, empty and overflowing ranges and configuration changes.
The protocol check borrows padded arrays containing real geometry, animation and texture data. It verifies
that each implementation preserves the source and produces the same wire frame as its own full-array path,
then decodes that frame with the other implementation.

Windows x86_64 requires the native range entry. On other platforms an older ABI 3 library can produce a
`PENDING` row for the optional entry. The protocol check still runs with the existing full-array codec.

### BLAKE3 coverage

Upstream `util/BufferHash.java:12–25` and `natives/Blake3.java:31–39,73–81` hash the exact requested
bytes. The JNI copy boundary is 4096 bytes. YSMU also checks for cancellation every 64 KiB when computing
an MXC file digest. The harness tests lengths immediately before, at and after both boundaries, including
slices with a nonzero offset and slices ending at the last byte. The cancellation check confirms an
already interrupted caller keeps its interrupt flag, ordinary chunk digests still work and the next
operation succeeds after the flag is cleared. The segmented entry is checked against the exact
concatenation, including empty pieces, rejected null segments and 16,384 JNI references.

The Windows x86_64 build must return a native digest. An older library on other platforms can lack the
optional ABI 3 entries. This produces a `PENDING` row for the missing capability. The throughput tests use the same
capped 4 MiB model, texture and synthetic corpus on both paths and checks every timed result against
the Java reference. The full-array benchmark enables cancellation checks. The segmented benchmark
uses the source importer’s ordinary non-interruptible updates.

## Which native library is loaded

The harness prefers the shipping path but never proves a stale artifact:

1. If the DLL packaged in `build/resources/main` is at least as new as every other candidate
   (`build/generated/rust-resources`, `rust/target/release`, `build/rust-target/release`), the harness
   calls `NativeLoader.ensureLoaded()`; that extracts the resource into `config/ysmu/native/...` relative
   to the repository root and `System.load`s it, exactly like the game.
2. Otherwise (the usual case while a milestone is being iterated on: `cargo build` produced a newer DLL
   than Gradle copied) it `System.load`s the newest DLL directly and flips `NativeLoader`'s private
   `attempted`/`available` fields so the public facades treat the layer as available. The report marks
   this as `direct-load (packaged artifact stale)` and warns to rerun with `-PysmuNative=build` for the packaged run.

Both paths compare `NativeLoader.nVersion()` with `NativeLoader.ABI_VERSION`. Check the reported
library path and loading mode before interpreting the measurements.

## Output

```
out/report.md                 the benchmark + parity table with environment, command and details
out/geometry-mismatches.txt   per-model first difference when geometry parity fails (for the M3 owner)
```

`out/` contains generated files and can be left uncommitted.

Status meanings:

- `PASS` — the assertion held (equality or the fallback contract) or the row is a measurement of a
  passing module.
- `FAIL` — a real mismatch; the `details:` section names the model/bone/pixel and both values.
- `PENDING` — the owning milestone's native side is not in the loaded artifact yet (missing facade method,
  `bake`/`blob`/`emit` returned 0/-1 and the module was disabled, reader class absent). Rerun after the
  milestone reports done; this is not a parity failure by itself.
- `SKIP` — an optional measurement needs a Java facility that is missing in this environment (for example
  the `Tessellator` fields cannot be reflected).

The `speedup` column is Rust relative to Java: `> 1x` means Rust is faster. Time-based rows (ms/model)
use the same convention through `Report.timeSpeedup` (Java ms / Rust ms).

## Headless caveats

- No OpenGL context is created. The Java emission reference uses `Tessellator.startDrawing(7)` and the
  vertex methods only; `Tessellator.draw()` is never called. `rawBuffer`/`rawBufferIndex` are read/written
  through reflection, the same seam production uses in `TessellatorBufferKeep`/`TessellatorRawAccess`.
  Groups are rewound per bone so the nearly-full flush (which would call `draw()`) never triggers; groups
  larger than `0x1B000` ints are excluded from the comparison and counted in the report.
- The log4j configuration bundled in the 1.7.10 runtime references a `ServerGuiConsole` appender that does
  not exist headlessly; the resulting `ERROR Unable to locate appender` lines on stderr are harmless. The
  Java zstd port also triggers JDK 25 deprecation warnings for `sun.misc.Unsafe`; also harmless.
- The run is intentionally single-threaded and not a JMH benchmark: every measurement is a warm-up call,
  then three timed batches sized to roughly 0.4 s each, and the fastest batch is reported (`Bench.time`).
  Best-of-three is deliberate because Gradle/cargo builds may run on the same machine while the harness is
  used. Treat the numbers as a same-machine before/after comparison, not as absolute guarantees.
- No Rust-side test file is added by this harness on purpose: the Java harness already drives the real
  Rust code through the production JNI facades on the full built-in corpus, which subsumes a corpus
  integration test. The crate keeps its own unit tests under `rust/ysmu_native/src/**` (`cargo test`).

## Adding a module

1. Add `src/parity/ParityXxx.java` with a `public static void run(Path repo, Report report)` entry point
   that always reports at least one row (PASS/FAIL/PENDING/SKIP) and never throws.
2. Call it from `Main`'s module switch and add its id to `selectedModules`' default list.
3. Use `Corpus` for the built-in payloads, `Bench` for timing and `Report` for rows so the ASCII table and
   `report.md` stay in one shape.

# Provenance: the vendored GeckoLib engine

This file records where the GeckoLib 3 animation engine inside this repository came from, so that
"which engine is in this jar" stays answerable. It was written when the engine was vendored
(2026-02-20, alongside the change that deleted `libs/geckolib-5.09.52.417-dev.jar`).

## What is vendored

The engine's source is in this repository under three package roots:

- `src/main/java/software` - 275 files
- `src/main/java/com/eliotlash` - 48 files
- `src/main/java/net/geckominecraft` - 4 files

327 files in total, verified 327/327 byte-identical to the source repository at snapshot time.

ImageStream (the JPEG/WebP/AVIF decoder library, `src/main/java/rip/ysm/imagestream`, 238 files plus its two
`META-INF/services/javax.imageio.spi.*` files) is vendored the same way but is not part of the engine; its
provenance and licence note are in `NOTICE.md`, and why it is source rather than a jar in
`.agent/phase54-imagestream-packaging.md`.

**Local fix to the vendored ImageStream JPEG decoder (2026-11-07).** `internal/DCT.java` is no longer byte-identical
to upstream `71fa2bf`. Upstream's `idctRow`/`idctCol` butterfly was mathematically wrong: the odd-part rotations were
missing, the odd terms were shifted down 11 bits while the even terms were shifted up 11 bits, and the F4 term came
out about 8x too large. Every 8-bit baseline JPEG therefore decoded silently wrong - AC coefficients collapsed to
zero, each 8x8 block became its own average (blocky blur) and colours broke into patches. The progressive path also
wrote its output to `Component.codeBytes`, which only the baseline path allocates, so progressive JPEGs threw an NPE.
Both are fixed: the 1-D IDCT is now the exact matrix transform scaled to the callers' existing convention (one pass
x2*sqrt2, both passes x8, consumed by `(v + 128 * 8 + 4) >> 3`), and the progressive branch writes the samples to
`codeBlock`, the array `decodeSamplesWithOutput` reads for that path. Verified against the JDK decoder: mean channel
error on a 1080x1208 photo dropped from 50.69/255 to 0.22/255 (max 765 -> 43), synthetic 4:4:4 and gray charts are
within 0.06/0.03 of the JDK, and progressive/4:2:0/4:2:2 now decode without exceptions (residual <= 1.1/255 is the
decoder's nearest-neighbour chroma upsampling, not the IDCT). The two `META-INF/services/javax.imageio.spi.*` files
are unchanged: on the tested JVM the JDK JPEG reader is already preferred for `ImageIO.read`, and ysmu's own path
(`ModelImageConverter`) calls `new JpegDecoder()` directly.

**`src/main/java/rip/ysm/{security,algorithms,zstd}` - bounded decode overlays and length-before-allocation guards
(phase55).** The `/ysm upload` / `/ysm manage` validator has to decode bytes that arrived over the network, so four
narrow edits were made to the vendored OpenYSM crypto/zstd code; every one is additive and leaves the existing call
paths byte-for-byte unchanged:

- `algorithms/YsmZstd.decompress(byte[], long maxOutputBytes)` and `zstd/ZstdUtil.decompress(byte[], long)` add an
  output-size ceiling (frame-declared size compared before allocating; streaming fallback counted while reading).
  The one-argument overloads delegate to them with `Long.MAX_VALUE`, so the disk/load paths are unchanged.
- `security/YsmCrypt.decryptYsmFile(byte[], long maxDecompressedBytes)` passes the ceiling through to zstd; the
  one-argument overload keeps the previous unbounded behaviour.
- `security/YSMByteBuf.readString()/readByteArray()` compare the varint length against `readableBytes()` **before**
  allocating. This is an invariant every caller already relies on (a declared length above the remaining bytes is
  always invalid); without it a decompressed payload could declare a 1 GiB string and make the server allocate it
  before failing - the "prevent injection" requirement of the upload feature.

The bounded overloads exist for the upload validator only; the ordinary model scan, cache and sync paths still call
the unbounded methods. Recorded with the feature in `.agent/phase55-model-upload-command.md`.

**OpenYSM allocation changes in phases 94–95.** The server cache writer can compress a readable range
of a heap buffer. `rip/ysm/algorithms/YsmZstd` and `security/YsmCrypt` retain the array fallback and the
existing frame format. The upstream references are `buffer/ArrayBuffer.java` lines 61–71 and
`natives/Zstd.java` lines 18–29. In `algorithms/CityHash` the two working pairs are reused within one
64-bit computation. See `modified_city_hash.cc` lines 126–141 and 165–225 and
`legacy_city_hash_test.cc` lines 17–51. The Java zstd decoder reuses a local bit loader per input
stream in `BitInputStream`, `FiniteStateEntropy`, `Huffman` and `ZstdFrameDecompressor`.
Each refill resets the cursor, bits, consumption and overflow. No decoder state is shared between calls.
The CityHash and bit-loader changes are pending compilation and runtime validation.

The `@Mod` annotation and its `preInit` handler were removed from
`software/bernie/geckolib3/GeckoLib.java`, which stays as a plain class carrying `LOG` and the
`geoStatsEnabled` switch (17 read sites in 11 engine files, plus `Config.java:294`). That was the only
file the three trees differed in **at vendoring time**; the javadoc was rewritten at the same
time. The engine therefore ships inside the YSMU jar and `geckolib` is no longer a mod id this
build registers. Later port work has also edited engine files - an engine edit is made in this
repository now - and every such deviation is recorded in `.agent/divergences.md`; the list below is
the part of it that is written against this snapshot.

## Deviations recorded against this snapshot

- **Java-serialisation support for the parsed animation graph (17 files), groundwork for an animation cache.** The
  snapshot's `Animation.copy` (`core/builder/Animation.java:57-75`) round-trips an `Animation` through
  `ObjectOutputStream`, but it has never worked: the graph is full of types without `Serializable`, so the method's
  `catch (Exception)` silently returns the original animation. Adding the interface is behaviour-neutral - nothing
  calls `Animation.copy` today, and no live object travelled through this path before - and it is the prerequisite for
  caching a parsed animation file instead of re-parsing 60-100 ms of Molang per model. Measured with
  `tmp/_analysis/probe-bake/AnimCacheProbe` on the built-in packs: `Endfield_Rossi` main animation set parses in 98 ms,
  serialises in 31 ms and deserialises in 33 ms (round trip byte-stable); its whole model is 210 ms of parse versus
  85 ms of deserialise. Files touched, all additive:
  - `com/eliotlash/mclib/math/{Constant,Group,IndexValue,Negate,Negative,Operator,Ternary,Variable}.java` and
    `functions/Function.java` - `implements Serializable` plus `serialVersionUID = 42L`. Every `math.*` function
    subclass inherits it from `Function`, whose only state is its argument array and name.
  - `com/eliotlash/mclib/math/MathBuilder.java` - the private `LazyCondition` value (short-circuit `&&`/`||`/ternary)
    is part of a parsed expression, so it carries the interface too.
  - `software/bernie/geckolib3/core/ConstantValue.java`, `molang/value/{FloatValue,MolangValue,RotationValue}.java`
    - engine-side `IValue` implementations, same treatment.
  - `core/molang/expressions/MolangExpression.java` - implements the interface and its `MolangParser context` field is
    now `transient`: the field is only ever assigned (never read anywhere in the engine) and a parser is live state
    (variable tables, registered functions) that must not be serialised.
  - `core/molang/LazyVariable.java` - its `DoubleSupplier` is a capturing lambda and therefore not serialisable, so
    the field is `transient` and `get()` answers the stored literal (or 0) instead of throwing when it is absent. This
    only affects a deserialised copy; no runtime instance ever loses its supplier.
  - `core/molang/MolangParser.java` - `VARIABLES`, the shared MoLang name table, is now a
    `java.util.concurrent.ConcurrentHashMap` instead of a fastutil `Object2ObjectOpenHashMap`. The table is written
    during *parsing* (`getVariable`'s `computeIfAbsent` creates a variable on first sight), and parsing now happens on
    two threads: the client thread builds animations on demand and the model loader pre-builds them. The per-frame
    controller paths read entries here without a lock, so the plain map was a data race.
  - `core/molang/MolangParser.java` - the two anonymous `IValue` wrappers it installs into a parsed expression
    (`cond ? {...} : {...}` at `:480` and the `a ?? b` wrapper at `:695`) became the named, `Serializable` nested
    classes `ConditionalSelect` and `NullCoalesce`. An anonymous class cannot be written to the animation cache at all
    (`NotSerializableException: MolangParser$2`), and the built-in default model uses both. Their semantics are
    unchanged; `NullCoalesce`'s explicit-variable lookup is live parser state and is therefore `transient`, so a
    deserialised `?? ` answers the plain `l != 0` rule (the engine's answer when no lookup is installed).

- **Serialisation support for the client's baked-geometry cache (two files).** The port's content-addressed geometry
  cache (`com.fox.ysmu.client.model.BakedGeometryCache`, see
  `.agent/plan-bake-cache-and-structured-bridge.md`) writes a built `GeoModel` with `ObjectOutputStream`, and two
  snapshot types could not be written as-is. Both changes are additive and change no rendering or parse behaviour.
  - **`software/bernie/geckolib3/geo/raw/pojo/ExtraInfo.java` - now `implements Serializable` (`serialVersionUID =
    42L`).** It is reachable from `ModelProperties.extraInfo`, hence from `GeoModel.properties`, and was the only type
    in that graph without the interface: a model that declares `extra_info` - every YSM pack does - failed with
    `NotSerializableException: ExtraInfo`. The snapshot writes `Serializable` on every other geo pojo
    (`ModelProperties`, `GeoModel`, `GeoBone`, `GeoCube`, `GeoQuad`, `GeoVertex`), so this is the missing member of an
    existing family rather than a new mechanism.
  - **`software/bernie/geckolib3/geo/render/built/GeoQuad.java` - `direction` is `transient` and written as an
    ordinal by a new `writeObject`/`readObject` pair.** 1.7.10's `net.minecraft.util.EnumFacing` is a plain enum
    without `Serializable`, so the default serialisation of this field threw. `normal`/`normalVector` stay serialised:
    `net.geckominecraft.util.math.Vec3i` is this engine's own `Serializable` class and `javax.vecmath.Vector3f`
    implements `Serializable` too. The ordinal is stable for as long as a cache file can be read at all, because the
    cache ABI tag embeds the mod version (see the class' own comment).

- **The immutable render context, ported into six engine files.** A GUI preview must present one stable pose for a
  whole frame; upstream gets that from its `RenderContext`'s `immutable` bit
  (`tmp/YesSteveModel-dev-1.20 .../geckolib3/geo/RenderContext.java:9-21`), resolved through the animatable's
  whitelist (`.../model/AnimatableEntity.java:452-461`) and consumed by `tickAnimation`'s
  `mutableRender` (`:344`) with `shouldUpdate`/`shouldTick` (`:373-374`) and a single `mainRenderData` for an
  immutable context (`:265-277`). Recorded in full in `.agent/phase42-track-f-engine.md`.
  - **`software/bernie/geckolib3/geo/RenderContext.java` - new, upstream's own type.** A record carrying the four
    bits this port can answer (`firstPersonMod`, `inventory`, `paperDoll`, `immutable`), `withImmutable` (`:16-21`),
    a `NONE` constant (the mutable context an engine-built event carries) and one factory per pass. Upstream's
    `level`, `irisShadow` and `offScreen` fields and its `nativeType()` (`:9`, `:23-28`) are deliberately **not**
    modelled: this port has no native renderer layer and no Iris shadow pass, and upstream's only extraction point
    passes `offScreen` as `false` (`util/RenderUtil.java:57-67`).
  - **`software/bernie/geckolib3/geo/ImmutableFramePose.java` - new, the port's stand-in for upstream's extracted
    model state.** `AnimatableEntity:255-263` extracts the posed model into `GeoRenderData.modelState` and `:265-277`
    reuses it; this port's renderer draws the live `GeoBone`s and every preview draw restores a `ModelPoseSnapshot`
    (`com.fox.ysmu.client.render.ModelPoseSnapshot`), so the smallest equivalent is a nine-float-per-bone record
    written back onto the bones. It holds no bone reference, so it cannot keep released geometry alive.
  - **`software/bernie/geckolib3/core/IAnimatable.java` - `determineImmutableContext(RenderContext)`, default
    `false`.** Upstream asks its animatable the same question (`AnimatableEntity:456-461`, with
    `client/gui/CustomGuiPlayerEntity.java:43-46` answering true); its own default reads the three flags this port
    does not model, so the port's default is false and only an animatable that declares otherwise enters the path.
  - **`software/bernie/geckolib3/core/event/predicate/AnimationEvent.java` - the event carries the context.**
    `getRenderContext()` is never null (`RenderContext.NONE` until a caller attaches one) and `setRenderContext`
    normalises null to it, so every engine-built event (`AnimatedGeoModel:71`, `AnimationController:1084`,
    `GeoEntityRenderer:107`) keeps today's mutable behaviour. Upstream's event carries the same value
    (`.../core/event/predicate/AnimationEvent.java:15`, read at `AnimatableEntity:343`).
  - **`software/bernie/geckolib3/core/manager/AnimationData.java` - one `immutableFrame` field.** Upstream keeps this
    per-frame state on the animatable (`AnimatableEntity:52`, `:55-58`); this port's animatables are host classes
    implementing `IAnimatable` while `AnimatedGeoModel` is shared by all of them, so the per-animatable state lands
    on the object that already is per-animatable.
  - **`software/bernie/geckolib3/model/AnimatedGeoModel.java` - the gate.** `setLivingAnimations` resolves
    `immutable = context.immutable() || animatable.determineImmutableContext(context)` and, for an immutable context
    whose frame already produced a pose, writes that pose back and returns before
    `animationProcessor.tickAnimation` (`:376-386` is the branch it replaces). The frame is the render tick
    (`seekTime`, upstream's `renderTicks`, `AnimatableEntity:342`). The union of the two declaration routes is
    upstream's own effective semantics: `resolveRenderContext`'s context always comes from
    `RenderUtil.extractRenderContext()` with `immutable = false` (`:57-67`, so the whitelist never downgrades
    anything), while `client/entity/CustomEntity.java:247` hands an already-immutable context straight to
    `update(float, RenderContext)`. `AnimationProcessor` and `AnimationController` are untouched, so the HUD/world
    double-process invariant (`AGENTS.md` Runtime Flow, `.agent/phase7-geckolib-dependency.md`) is unaffected: that
    path is mutable by default and every engine-built event is `RenderContext.NONE`.

- **Authored concurrent Bedrock controller players (verification pending).**
  `AnimationController` owns one holder per state animation, each with independent processed-clock completion,
  events and sound token, and folds weighted position/rotation sums and scale products. Legacy sequential queues
  remain. State progression uses visited zero-player destinations, name-derived hierarchy (depth 5), segmented
  transition values and per-child blend weights. LOOP/HOLD completion uses `>`; PLAY_ONCE completion starts at `>=`
  when ending begins. The initial universal-strict-boundary finding was corrected from deeper source review.
  See `.agent/task30-animation-finished-deviation.md` for upstream sources, the port-specific same-tick HUD guard,
  and unverified runtime acceptance. No shortest-path consumer was invented.

- **Active coded versus authored rotation blending (2026-12-06).**
  `AnimationController.isAdditiveRotation` follows upstream `HybridAnimationController.java:30-36,112-113`,
  `IAnimationController.java:86-87` and `CodedAnimationController.java:221-223`: the legacy coded parallel
  path adds rotations only while RUNNING; the active authored Bedrock path replaces them. The port's
  concurrentMode represents the active Bedrock branch. Previously the slot's additive flag applied to
  both, doubling main-idle plus full-body sword-pose rotations. Actual-client before/after on the dragon
  model measured about45 degrees of extra leg rotation before, and zero error over15 components after.
  See `docs/DRAGON_SWORD_POSE_VALIDATION.md`; this scoped acceptance does not certify all concurrent behavior.


- **`software/bernie/geckolib3/geo/raw/pojo/ModelProperties.java` — `forceCulling` documentation corrected.**
  The native consumer is available at `tmp/YesSteveModel-Native-dev/modules/gfx/src/bake/baked_model.cc:685-734`:
  it chooses culling partitions for full six-face cubes without turning translucent faces opaque. Rendering then
  uses transformed face planes and winding. The initial edit changed documentation only; task32 now adds texture-owned
  immutable per-face alpha partitions, clip-plane/winding CPU culling and per-segment translucent ordering to
  `IGeoRenderer`, including its direct-arm entry. Shared `GeoCube` geometry is unchanged. `MaterialSource` is the
  host interface for CPU texture pixels; unavailable pixels keep the legacy fallback. See
  `.agent/task32-material-execplan.md` for native bake/transform evidence and optional Angelica publication,
  holder invalidation and GPU-accounting ownership. Shader visual parity and arbitrary callback GL state remain
  unverified; continuous segments do not sort across layers or callbacks.

- **`software/bernie/geckolib3/geo/material/MaterialFacing.java` — a mirrored draw is not CPU-culled (phase45).**
  The port mirrors the model in two of its draws, both vanilla conventions it follows: the biped arm
  (`FirstPersonHandRenderer#alignGeckoArmToVanillaBipedArm`, `glScalef(1, -1, 1)`) and the inventory preview / paper
  doll (`RenderUtil#renderPlayerEntity`, `glScalef(-scale, scale, scale)`; vanilla's own
  `GuiInventory.func_147046_a:94` is the same shape). Live client report: the arms of every opaque-skinned built-in
  model showed holes and see-through cubes, the bodies did not. Cause: the native facing rule the material path
  ports (`render_state_impl.inc:35-50`) takes its sign from the determinant of the chain its cofactors come from, so
  a mirror turned "the side the viewer sees" into "the side the viewer is behind" - and only cubes whose six faces
  are opaque get the culling partition that drops faces (`MaterialBake:44-53`), which is why arms were affected and
  bodies were not. The native renderer is safe here because its orientation sign is accumulated **per bone**
  (`pose_stack_impl.inc:53-60`, consumed at `render_state_impl.inc:55-62`) and its outer matrix never mirrors
  (upstream's own arm mirror is the even-handed `scale(-1, -1, 1)`); the port's mirrors sit in the middle of the
  model-to-eye chain, where a segment cannot undo them from its own matrices. `MaterialFacing.mirrored(Matrix4f)`
  detects them (handedness of the model-to-eye matrix, never of a model-to-clip one) and
  `MaterialFacing.culled(face, coefficient, mirrored)` then keeps the faces - for a closed model that is the same
  picture, since the far faces stay behind the near ones for the depth test and the segment draws with GL culling off
  anyway (`MaterialDrawSession#drain`). Unmirrored draws are byte-for-byte the previous behaviour. Verified by
  `MaterialFacingSortTest` (11 tests in the package, including the real built-in arm asset baked cube by cube);
  `.agent/phase45-mirrored-draw-face-culling.md` records the evidence and the one remaining gap (the paper doll's own
  `glFrontFace` half, left for the owner).

- **`software/bernie/geckolib3/core/molang/MolangPhysicsRuntime.java` - the variable scope is per (entity, model), not
  per animation.** `ScopeKey` carried the `animationId`, so a variable written by an animation file's timeline and read
  by a controller lived in two different stores: `4_default_controllers/animations/arm.animation.json`'s `swing:sword`
  timeline writes `v.jump=q.is_jumping&&(q.vertical_speed<0)` from the arm domain while the same model's
  `player.post_swing` reads `v.swing_sword&&!v.jump&&…` from the body domain, so the controller read 0 and the sword
  combo never left its first state. Upstream keeps one store per entity; dropping the animation component restores that
  granularity. The port had already worked around the symptom once, for `swing_sword` alone, which is why only that
  variable crossed domains. Verified in-game: with the key shared, the log shows `jump=1.0` (impossible before) and the
  state machine walking `attack1 -> attack2 -> attack3 -> attack_jump -> default` with its clips active. See
  `.agent/phase49-cross-domain-variables.md`.

- **`software/bernie/geckolib3/core/molang/MolangPhysicsRuntime.java` - a scope can be opened outside a render pass
  (phase78).** `begin`/`end` only opened the per-(entity, model) scope during a render pass, so the model settings panel
  and an authorized config action arriving from the server could not read or write the real player's MoLang memory when
  that player was not being drawn (the defect: writes went to the panel preview's fake scope, the world never changed
  and reopening the panel read a fresh empty scope). Upstream's per-installation Molang memory is persistent
  (`EntityExpressionRuntime.java:104-108,1372-1387`; the GUI reads it synchronously in
  `client/gui/AnimationRouletteScreen.java:230-258`), so the engine gained a narrow `pushScope(entity, modelId)` window
  that reuses the existing `STATES`/`ScopeKey` table (nested-safe, no dirty-set rotation, no bone reset, no processor),
  plus `snapshotVariables` (read-only `v.*` copy for the roaming sampler and the panel preview's read-through) and
  `clearRoamingVariables` (the reset path). `bone()` now answers "no bone" when the window has no processor instead of
  NPE-ing. This is a 1.7.10/architecture difference recorded in `.agent/phase78-model-config-sync.md`, not a new
  semantic: every read/write resolves the same store the renderer uses.
- **`software/bernie/geckolib3/core/molang/RemoteAnimationVariables.java` - FULL/DELTA apply (phase78).** The roaming
  channel now carries upstream's `PlayerStateUpdate.roaming` modes, so the entity table gained
  `apply(entity, map, full)`: FULL replaces the entity's namespace (an empty FULL is an empty namespace, never `null`),
  DELTA merges. Same rule as upstream `PlayerStateHandler.applyClientUpdate:327-338,353-357`; the client store and this
  table are the two places a received roaming state lands.

- **`software/bernie/geckolib3/core/molang/MolangParser.java` (+ `MolangException.java`) - ternary ordering and a
  diagnosable parse failure.** Three narrow engine edits, each taken from upstream's parser shape rather than invented:
  (1) `parseSymbols` resolves a ternary **before** delegating to `MathBuilder`, because upstream's Pratt parser binds
  `?:` at `PRECEDENCE_QUES` - outside every other operator *and* outside unary minus - while `MathBuilder.parseSymbols`
  starts with its leading-unary-minus repair, which slices the symbol list first and therefore threw
  `There is no such operator ':'` for `a?(b):-(c)`. That was the live-client line, from LaPluma2.5.3's
  `(query.vertical_speed>0)?(math.clamp(…)):-(math.clamp(…))`; with it fixed every expression that pack ships parses,
  and the expression itself is pinned in the tracked
  `MolangParserCompatibilityTest#ternaryBranchesWithSpacedStringArgumentsParse`. Non-ternary lists are untouched - they
  still reach `MathBuilder` unchanged. (2) `reportParseFailure` now names the offending expression, tracked in
  `parsingExpression`, while keeping the once-per-distinct-reason rule a real pack needed (Wine Fox & Friends produced
  3985 stderr lines before it); without the text a log could say "There is no such operator ':'" and never say where.
  (3) `MolangException` gained a cause-carrying constructor and the three catch sites chain it - before, the reason was
  discarded and only `Couldn't parse '<whole expression>' expression!` surfaced, which is why this bug took three
  measurement rounds to find. See `.agent/phase47-pack-timeline-never-dispatched.md`.

- **`software/bernie/geckolib3/geo/GeoReplacedEntityRenderer.java` - the frame's animation event moved into a method,
  so a second animatable of the same entity can be ticked with it.** `doRender` built the `EntityModelData` and the
  `AnimationEvent` inline and kept four of its inputs in locals for the layer pass; the port's first-person arm is a
  second animatable for the same player and must be ticked with the same per-frame values (its bones had never entered
  an `AnimationProcessor` at all, which is why that arm drew at its bind pose). The computation moved verbatim into
  `buildAnimationEvent(EntityLivingBase, float, T)` plus `resolveBodyYaw(EntityLivingBase, float, boolean)`; `doRender`
  reads the four locals back off the event it already has (the two head values are stored negated in the entity data,
  so they are negated back) and calls the same two methods. No behaviour change for a world draw. **Upstream
  counterpart: yes, and this is its shape** - one event builder per entity, used by both the body and the arm
  (`tmp/YesSteveModel-dev-1.20` `geckolib3/model/AnimatableEntity.java:280-339` builds it, `:341-390` ticks with it,
  `client/entity/CustomFirstPersonArmEntity.java:105-108` is the arm's override). Recorded in
  `.agent/phase22-first-person-arm-pose.md`.
- **`com/eliotlash/mclib/math/MathBuilder.java:147-171` - the two-character operator merge deleted the assignment
  operator, so a ternary right after `=` failed to parse.** Two cleanup paths that the code comment already
  described as alternatives (the merged operator's first character is either in the token buffer or was pushed
  into `symbols`) were executed in sequence, and the second one removed the last `symbols` entry whenever its text
  equalled that character - which is also true of an assignment `=` that `MolangParser` pushes as its own
  single-character operator. `v.x = v.y==0?1:v.y` therefore lost its assignment, `MolangParser.parseOneLine:393-396`
  stopped recognising it, and `tryTernary` read `[v.x, v.y, ==, 0]` as the condition and threw
  (`IndexOutOfBoundsException` at `MathBuilder:283`). Fix: the `symbols` cleanup became an `else if` of the buffer
  cleanup. **Upstream counterpart: none** - `tmp/YesSteveModel-dev-1.20` vendors no mclib math parser at all
  (`NOTICE.md:20`), and its own lexer keeps `=` and `==` as different tokens
  (`com/elfmcys/ysm/molang/parser/MolangParserImpl.java:310-311`) with `?` at its own precedence (`:256-271`), so
  the ambiguity cannot arise there. Guarded by `MolangParserCompatibilityTest.ternaryImmediatelyAfterAssignmentParses`.
- **`com/eliotlash/mclib/math/MathBuilder.java` - a unary minus in front of a parenthesised group failed to parse.**
  `breakdownChars` folds a minus into the token buffer for every follower except `(`, and the `(` branch pushes the
  buffered `-` as its own symbol, so `-(1)/25` tokenises to `[-, [1], /, 25]`. `parseSymbols` split at the `/`,
  recursed into `[-, [1]]`, found no operator (`lastOp == -1`) and threw `IndexOutOfBoundsException` from
  `operationForOperator(symbols.get(-1))`, killing the whole expression. `-(1)` alone worked only because it has no
  binary operator, and `-(1)+25` / `-(1)-(2)` only because `+`/`-` rank below `*`/`/` in the split rule. The logged
  shape is the model particle argument `-(ysm.bone_pivot_abs('X').z)/25`. Fix: `parseLeadingUnaryMinus`, called first
  in `parseSymbols`, resolves a bare `-` that sits in operand position (first symbol, or after an operator or a comma)
  by replacing the operator to its left along with it - so `-(1)*25` stays `(-1)*25` and the binary `10-3` is
  untouched. **Upstream counterpart: none** - `tmp/YesSteveModel-dev-1.20` vendors no mclib math parser (`NOTICE.md:20`)
  and its own Pratt parser has a real `UnaryExpression` (`com/elfmcys/ysm/molang/parser/MolangParserImpl.java:156-158`).
  Guarded by `MolangParserCompatibilityTest.unaryMinusBeforeAGroupParses`.
- **`software/bernie/geckolib3/core/molang/MolangParser.java` - the vector bone queries are registered, not only
  rewritten.** The `).<axis>` rewrite (`rewriteVectorFunction`, reached from the `breakdown` override) matches only a
  call whose own `)` is immediately followed by `).x`, and a pack also writes the vector form bare
  (`math.max(ysm.bone_pivot_abs('Root'),ysm.bone_pivot_abs('AllBody'))`), which used to throw
  `Function 'ysm.bone_pivot_abs' couldn't be found!` and kill the whole timeline instruction. The four engine-owned
  names (`ysm.bone_rot`/`bone_pos`/`bone_position`/`bone_scale`) are now registered in `doCoreRemaps` beside their
  `_x`/`_y`/`_z` forms (the host-owned `ysm.bone_pivot_abs` in `AnimationRegister.registerFunctions`), the
  `axis()` of `BoneRotation`/`BonePosition`/`BoneScale` falls back to `x` when the registered name carries no axis
  character, and `MolangParser.VECTOR_FUNCTIONS` + `isVectorFunctionName` give hosts one table to ask instead of
  re-deriving which names the rewrite supports. **Upstream counterpart: yes, its shape** -
  `tmp/YesSteveModel-dev-1.20` binds the same names as real functions and answers a member-access struct
  (`YSMBinding.java:79-85`, `functions/BoneParamFunction.java:13-31`, `struct/Vec3fStruct.java:11-23`); mclib's
  `IValue` is a bare `double`, so the member access stays a rewrite and only the bare form is answered by a
  fallback axis, which upstream's unfinished `BoneAbsolutePivot` does not define either. Recorded in
  `.agent/phase24-vector-bone-queries.md`.
- **`software/bernie/geckolib3/core/molang/MolangParser.java` - a braced block is one statement, with upstream's
  execution-scope semantics.** `splitStatements` used to split on every `;` outside a string literal, so a pack's
  `cond?{stmt;stmt}:{stmt}` timeline block (LaPluma2.5.3's hair/camera physics, the `?{` / `}:{` fragments in the
  client log's "Failed to execute OpenYSM timeline Molang instruction" lines) was cut into fragments starting with
  `}` and parsed one by one, each failing; a self-contained `{stmt}` fared worse, because
  `replaceBracePlaceholders` turned it into `0`, so the block's assignments silently never ran. It now tracks brace
  depth and splits only at depth 0, and `parseBracedStatement` (first thing `parseOneLine` does, before mclib's
  tokenizer) builds the block as a `MolangMultiStatement` and a braced ternary as a `MolangValue` that evaluates only
  the arm it takes. `{data3}` stays the port's documented 0-valued placeholder. **Upstream counterpart: yes, its
  shape** - `tmp/YesSteveModel-dev-1.20` lexes `{` (`molang/lexer/MolangLexerImpl.java:269-270`), parses it as an
  execution scope (`molang/parser/MolangParserImpl.java:90-118`,
  `molang/parser/ast/ExecutionScopeExpression.java:42-56`), evaluates it as an ordered sequence whose value is the
  last statement (`molang/runtime/ExpressionEvaluatorImpl.java:241-257`) and takes only the selected ternary arm
  (`:393-399`, colon-less form at `MolangParserImpl.java:269`); `SOURCE` splits the same way as the old port did, so
  its only form of this shape is `PackFunctionScript.java:229-309` for `.molang` files, which this mirrors. Recorded
  in `.agent/phase25-braced-molang-scopes.md`.
- **`com/eliotlash/mclib/math/functions/utility/DieRoll.java` and `DieRollInteger.java` - the snapshot's roll loop
  never terminated.** Both classes had `while (i < getArg(0))` with no increment and a spread of
  `(getArg(2) - getArg(2))`, i.e. exactly 0, so `math.die_roll(...)` / `math.die_roll_integer(...)` with a roll count
  above 0 spun forever on the client thread instead of answering a value. The bodies are now upstream's
  (`tmp/YesSteveModel-dev-1.20` `.../geckolib3/core/molang/builtin/math/DieRoll.java:14-30` and
  `DieRollInteger.java:14-31`, which the vendored newer MoLang VM mirrors item-for-item at
  `software/bernie/geckolib3/molang/builtin/math/DieRoll.java`); upstream's two classes are genuinely different shapes
  (round vs truncate, bounds float vs int, a different swap and `nextFloat` vs `nextInt`), so both were ported
  separately. Two documented substitutions: `Math.random()` stands in for upstream's per-entity `RandomSource`, which
  this layer has no entity to reach, and a degenerate span answers `min` instead of upstream's `nextInt(0)`. Note this
  is a defect the **reference branch carries too** (`tmp/YesSteveModel-Unofficial-perf-previewUI/.../mclib/math/
  functions/utility/DieRoll.java:26-28`), so it is an example of what "copy the reference implementation verbatim"
  must not copy. Recorded in `.agent/phase27-mclib-math-defects.md`.
- **`com/eliotlash/mclib/math/functions/classic/Sin.java` and `Cos.java` are unreachable, and stay as they are.** They
  compute `Math.sin`/`Math.cos`, i.e. radians, which contradicts upstream's degrees
  (`tmp/YesSteveModel-dev-1.20` `.../molang/builtin/math/Sin.java:11` `Mth.sin(arg/180f*PI)`) - but they never run:
  `MolangParser.java:98-99` registers `SinDegrees`/`CosDegrees` under the short keys first and `:181`/`:153` +
  `remap` (`:217-222`) remove the originals afterwards, so the live `math.sin` is
  `software/bernie/geckolib3/core/molang/functions/SinDegrees.java:21` (`arg / 180 * PI`, degrees). Javadoc was added to
  both classes recording that, so nobody converts them to degrees on the assumption that they are live. Recorded in
  `.agent/phase27-mclib-math-defects.md` section 0.
- **`MolangParser.doCoreRemaps` registers four more upstream names, one per implementation.** `math.roll`,
  `math.rolli`, `math.hermite` and `math.randomi` (`:158-166`) are upstream's own spellings for the same four
  implementations the `math.die_roll`/`die_roll_integer`/`hermite_blend`/`random_integer` names already use
  (`tmp/YesSteveModel-dev-1.20` `.../molang/builtin/MathBinding.java:46-48` vs `:54-57`), and a pack written against
  upstream lost the whole channel on the missing name. The neighbouring classes were reused rather than copied, and
  `remap` was deliberately not used because it deletes the short keys existing packs call. Recorded in
  `.agent/phase27-mclib-math-defects.md`.
- **`software/bernie/geckolib3/core/molang/MolangPhysicsRuntime.java` - the debug-overlay accessors, with the
  per-frame snapshot made demand-driven.** The port's debug overlay needs the same view of the last frame's `v.*`
  scope that the reference branch's host-side `MolangPhysicsRuntime` provides, so the engine gained
  `getLastFrameVariables()`, `getLastFrameVariable(String)`, `clearLastFrameSnapshot()`, `clearPlayer(UUID)`,
  `getGlobalVarSource(String)`, `noteGlobalVarOwner(String)` (the last writes the `GLOBAL_VAR_OWNER` table its single
  producer fills - `MolangInstructionExecutor` on a `MolangAssignment`, the reference's own producer at
  `.../MolangInstructionExecutor.java:340`), plus `setSnapshotCaptureEnabled`/`isSnapshotCaptureEnabled`, and `clear()`
  now drops the snapshot and the owner table with the scope it already cleared. **The one deliberate divergence:**
  the reference copies the whole scope into a new `HashMap` in `end()` **unconditionally, every frame**
  (`tmp/YesSteveModel-Unofficial-perf-previewUI/.../client/animation/molang/MolangPhysicsRuntime.java:244-250`) -
  a per-frame allocation paid in normal play, purely for a debug overlay and a `/ysm query`. The port copies only
  while capture is demanded (`Config.DEBUG_MOLANG_OVERLAY && (queryCaptureRequested || DebugOverlay.isActive())`, one
  predicate in `MolangDebugSnapshot.refreshCaptureDemand()`), so a default install allocates nothing; a query issued
  between frames requests a capture and defers its read one hop, so it never reads a stale map. Three of the
  reference's members were deliberately **not** added: `getModelDisplayName` stays host-side
  (`client/debug/MolangDebugSnapshot.modelDisplayName` over `ModelIdUtil`) because the engine must not reference the
  host - the engine's own `GeoStats.java:19` records that rule - and `getGlobalScopedValue` /
  `isGlobalVarReadable` / `noteUnscopedGlobalVarWrite` are omitted because they need
  `ScopedMolangVariable.globalFallback` / `unscopedWriteSink`, which this tree never wires; adding them would be dead
  code. Recorded in `.agent/phase33-m4-debug-overlay-ported.md`.

- **`->`（箭头表达式/结构体访问）在动画文件路径上可用。** 引擎侧两处改动：`com/eliotlash/mclib/math/Operation.java`
  新增 `ARROW("->", 6)`（优先级取全表最高），`MathBuilder` 新增 `StructAccessHost` 接口 + `static volatile
  structAccessHost` + `binary(Operation, IValue, IValue)`，并把 `parseSymbols` 里四处 `new Operator(...)` 改走
  `binary(...)`。**原因**：包写 `ysm.projectile_owner->ysm.equipped_enchantment_level('Mainhand',
  'minecraft:flame')`（`tmp/wiki/molang_misc.md:148`、`molang_ref.md:229`），而这张运算符表里没有 `->`，
  `breakdownChars` 因此把它切成分开的 `-`/`>`，整条表达式解析失败、那条通道静默保持旧值（本仓审计
  `.agent/wiki-parity-audit.md` 把这条列为第一号缺口）。**上游对应物**：`TokenKind.ARROW`
  （`.../molang/lexer/TokenKind.java:144`，词法在 `MolangLexerImpl.java:245`）、优先级与解析
  （`.../molang/parser/BinaryExpression.java:127` 的 `ARROW(3000, 10)`、`MolangParserImpl.java:313`）、求值
  （左边为 null 则整体为 null，否则 `createChild(左边)` 造子求值器再跑右边：
  `.../molang/runtime/ExpressionEvaluatorImpl.java:58-69`；`YSMBinding.java:193` 的 `projectile_owner` 就是一个
  context）。**为什么引擎自己不能实现**：这张表的契约是"两个 double 进、一个 double 出"，而箭头的语义是副作用
  （换掉 subject）；本树的值也只有 `double`。因此 `Operation.ARROW.calculate` 抛 `IllegalStateException`（非受检：
  `calculate` 的签名不允许受检异常），`MathBuilder.binary` 把两侧交给 mod 安装的宿主，宿主未安装时**解析阶段就带
  原因失败**（"requires a struct/context host"），而不是悄悄只取一侧。宿主钩子的形状与
  `MolangParser.ysmFunctionRegistrar`/`explicitVariableLookup` 一致（静态、反向控制、本文件不引用 mod 类），
  由 `AnimationRegister.registerMolangHooks()` 安装。记录见 `.agent/phase50-arrow-expressions.md`。

- **Per-frame draw-path and Molang-table performance edits (2026-10-28 round).** Eight engine files changed
  for measured-static hot paths, all narrow and behaviour-preserving on their enabled path; the full
  rationale, upstream references and acceptance notes are in `.agent/perf-optimization-round.md`
  (audits: `.agent/perf-audit-frame-cpu.md`, `.agent/perf-audit-memory.md`).
  - `geo/material/MaterialDrawSession.java` - reworked. The segment now classifies faces only when the
    partitioned result differs from plain fixed-function drawing (a translucent render type, or `all_cutout`
    force-culling); every other model draws through the plain vertex path, which is equivalent for fully
    opaque geometry on the cutout render type and is what every model used before this class existed. The
    enabled path reuses its matrices/arrays/`Face` objects from a small pool (no per-cube/per-quad
    allocation), sorts only the translucent partition, and carries the lighting state instead of querying
    `glIsEnabled(GL_LIGHTING)` per face. **Upstream:** the partition tags are baked once
    (`tmp/YesSteveModel-Native-dev/modules/gfx/src/bake/baked_model.cc:685-734`) and consumed by the native
    renderer; this port has no native layer, so the Java equivalent is only sound where the partition
    changes the picture.
  - `geo/material/MaterialFacing.java` - allocation-free `coefficient(Matrix4f, float[])` /
    `normal(BakedFace, Matrix3f, boolean, float[])` overloads for the per-cube/per-face calls; the
    allocating forms remain for other callers.
  - `geo/IGeoRenderer.java` - the material segment is opened before the per-bone lighting decision and
    `setLit(false/true)` around emissive bones, so the per-face GL query is gone.
  - `core/molang/LazyVariable.java` + `core/molang/MolangParser.java` - `setLiteral(double)` slot so
    `setValue(String, double)` no longer allocates a capturing `() -> value` lambda per call (three per
    controller per frame). Upstream shape: a stored value on a `Variable`
    (`.../geckolib3/core/molang/binding/ContextBinding.java:50-90`).
  - `core/molang/MolangPhysicsRuntime.java` - the bone-tracking key (`modelId + "::" + boneName`) is cached
    per bone in a `WeakHashMap` instead of being concatenated for every bone every frame, and `clear()`
    drops the key cache with the capture table. Upstream keys bone data by index
    (`.../geckolib3/model/AnimatedGeoModel.java:21`).
  - `core/keyframe/BoneAnimationQueue.java` + `core/controller/AnimationController.java` - a
    `activeThisTick` flag replaces `List.contains` per animated bone per controller (upstream has no such
    membership list; `.../geckolib3/core/processor/AnimationProcessor.java:87-128`).

## Where it came from

- Source repository: `E:\IDEA\Geckolib` (symlinked into this workspace as `tmp/Geckolib`).
- Engine repository state when the snapshot was taken: branch `master`, HEAD
  `ef11b7a2ccccb6409106c7af08365b907225c237`, with one uncommitted working-tree modification
  (`src/main/java/software/bernie/geckolib3/core/builder/Animation.java`).
- The previous workflow recorded the engine commit `1154d090f337c5960a787c21571575681d5594bb`
  (`master`) as its fixed baseline, with `5ca328b` one `.gitignore` line later
  (`.agent/phase7-dev-rebaseline.md`).
- **No hash of a file manifest was recorded** for this snapshot, by the captain or by any earlier
  agent, and no manifest file exists in this repository. It is not reconstructed here, because a hash
  computed after the fact describes the current tree rather than the snapshot. The file counts above
  and the "only `GeckoLib.java` differs" statement are the recorded identity; if a manifest hash is
  wanted, the tree must be re-hashed against the source repository before any further engine edit.

## One-time snapshot, no upstream to sync from

This is a **one-time source snapshot**. There is no sync path from `E:\IDEA\Geckolib` into this
repository: no build step copies from it, no version is pinned, and no upstream merge is planned. The
externally-built `libs/geckolib-*.jar` it replaced is gone, and with it the "edit the engine, rebuild
its jar, reinstall it in `libs/`" workflow.

## Ownership

The vendored `software/bernie`, `com/eliotlash` and `net/geckominecraft` trees are third-party
compatibility code **owned by this repository**. An engine change is therefore made here, not in the
engine repository. Keep every such edit as narrow as the defect - do not refactor, re-style or
reformat vendored code around a fix - and record the deviation, with its reason and its upstream
counterpart, in the relevant `.agent/` ExecPlan and in this file.

## Licence

The engine is MIT-licensed. Its licence text was copied verbatim to `LICENSE-geckolib-engine.txt`
(byte-identical to `E:\IDEA\Geckolib\LICENSE`, SHA-256
`C4D38B71AEFA6FEB4CB26A12353698489B1E0951859FF6DA24A173B7005873CC`; copyright (c) 2026 czqwq).

## 2026-11-03 audit round: engine edits

A team audit of rendering memory/GC, missing upstream code and engine-vs-upstream semantics made the following
edits in the vendored trees. Each one is a defect/parity fix, not a refactor; the authoritative account with
evidence and residual deviations is `.agent/audit-2026-11-03-team-render-memory-and-parity.md` and
`.agent/divergences.md` (same date section).

| file | change |
|---|---|
| `core/keyframe/AnimationPoint.java` | Catmull-Rom segments need the two keyframes outside the segment: added `controlLeft`/`controlRight`/`hasControlPoints` + `obtainWithControls`; plain `obtain` resets the flag so every non-catmullrom path is byte-equivalent. |
| `core/controller/AnimationController.java` | `findCurrentKeyFrame` exposes the found index (all return paths); `getAnimationPointAtTick` supplies the outer control points for `EasingType.Catmullrom` and converts them with the source frame's own primitive flag (`convertKeyFrameValue`), so the degree→radian / X-Y sign rule is applied exactly once. Also caches `blend_weight`/`anim_speed` parsed expressions per animation instead of re-parsing them every frame in `processConcurrent` (upstream parses them at assembly: `AnimationPlayer:318,346,365`). |
| `core/util/MathUtil.java` | Added the four-control-point `catmullRom(percent,left,begin,end,right)` exactly as upstream (`.../geckolib3/core/util/MathUtil.java:71-77`) and a no-boxing Catmullrom fast path; scalar `EasingManager.catmullRom` stays for points without control values. |
| `core/easing/EasingManager.java` | `catmullRom(double)` made public for the above (visibility only; behaviour unchanged). |
| `core/builder/Animation.java` | Two `transient` slots + accessors to hold the parsed `blend_weight`/`anim_speed` expressions (upstream's `Animation` carries parsed expressions too). |
| `util/json/JsonKeyFrameUtils.java` | Easing parsing aligned with upstream `EasingType.fromJson:19-26`: only `linear`/`catmullrom`, everything else LINEAR with a de-duplicated warning instead of `RuntimeException` that killed the whole clip; `easingArgs` normalised to the declared `List<Double>` (a string entry used to throw CCE every frame at evaluation). |
| `geo/IGeoRenderer.java` | `renderEarly`/`renderAfter` in try/finally: the static `MATRIX_STACK` used to leak one depth level per escaped draw exception and then poison every later model draw. |
| `geo/GeoReplacedEntityRenderer.java` | Visibility aligned with upstream `:86-128`: `bodyVisible = !isInvisible() && !isInvisibleToPlayer()` is what `getRenderType` sees (null → draw nothing), and the layers/held items/hurt colour draw only inside the same gate. Upstream asks exactly this, the port used to draw invisible-but-visible-to-team players as an opaque model and their held items regardless. |
| `geo/material/MaterialBake.java` | Alpha inspection reads the image's `getAlphaRaster()` band instead of `BufferedImage.getRGB` per texel (no `ColorModel` conversion), short-circuits images without alpha, keeps `getRGB` for palette images. Same classification bits, once-per-texture baked cost removed. |
| `geo/render/built/GeoCube.java` | Upstream-shape fixes: skip a face whose uv/uv_size data is missing (`GeoBuilder:186-193`) instead of failing the whole model; box-UV layout honours bone-level `mirror`; box-UV non-mirrored down-face winding changed to upstream `{p1,p5,p6,p2}` (the old ring made `windingSign=-1`, so CPU-culled cutout/translucent draws dropped the bottom face); `texture_width/height == 0` treated as undeclared→64 as upstream. |
| `geo/render/built/GeoModel.java` | Added `locatorGroup(String baseName)` — upstream's digit-stripping locator groups (`GeoLocatorType:33-47`) as a transient, lazily-built index over `topLevelBones`; serialization stream is unchanged (BakedGeometryCache readable in both directions, no BAKE_FORMAT bump). |
| `geo/RiderPose.java` | Shared model-space locator transforms with `api/rendering/event/GeoRenderData.java`. YSM `9f11443` in `geckolib3/geo/animated/GeoModelState.java:121-205` and native `modules/gfx/src/renderer/model_state_impl.inc:162-167,185-190,203-225` select active locators and apply their pivot. The 1.7.10 event passes a JOML matrix, with rider-specific corrections confined to mounting. See `.agent/phase90-overlay-review.md`. |
| `geo/raw/pojo/FaceUv.java` | `getRotationEnum()` now always `NONE`: upstream comments `uv_rotation` out as unimplemented (`format/parser/pojo/model/FaceUv.java:10-15`) and native has no such concept, so the engine's legacy/cube path stops diverging from both. Parsing/type/`rotateUvs` kept. |
| `geo/raw/tree/RawGeometryTree.java` | Restored the geometry-array guard from upstream `GeoBuilder:27-31` (readable `IOException` instead of an NPE when the layout has no `minecraft:geometry`); the former MON-04 guard was lost in a re-vendor. |
| `util/RenderUtils.java` | Per-bone temporary quaternions replaced by scratch instances (bit-identical results, hot path in held-item/head layers). |
`core/keyframe/AnimationPoint`'s pool is unchanged and `EasingManager`'s scalar catmullrom path stays: the pre/post
flattened-entry residual (22,041 keyframes whose catmullrom tangent comes from the neighbouring entry rather than the
neighbouring keyframe) is recorded in `.agent/divergences.md`, not guessed at.

## 2026-11-07 animation-runtime round: engine edits

Two narrow engine edits made while removing the remaining animation-path work of the stuttering-tick profile (see
`.agent/perf-animation-runtime-and-hud-floor.md`; the HUD paper-doll overlay itself was kept, and its refresh floor was
lowered 12 Hz → 5 Hz in the host's `HudPreviewCache` by the same owner decision). Both preserve the computed results;
they remove a per-frame lookup and a per-frame map copy respectively.

| file | change |
|---|---|
| `core/controller/AnimationController.java` | The playing animation is resolved from the model once per animation-file answer instead of on every frame (`refreshCurrentAnimation`; the "file answer" is `IAnimatableModelProvider#getAnimationFileLocation`, which changes on parked-payload install and model switch). Upstream shape: `AnimationPlayer` holds `currentAnim` and resolves only in `setAnimation`/`loadNextAnim` (`tmp/YesSteveModel-dev-1.20/.../core/controller/AnimationPlayer.java:69,426`). Also reuses the `processConcurrent` fold storage (map/order/scratch arrays) and one child `AnimationEvent` per controller instead of allocating them per frame. |
| `core/molang/MolangPhysicsRuntime.java` | `syncToRuntimeState` copies from two reused dirty-set generations (`ScopeState#dirtyCurrent`/`dirtyPrevious`, rotated by `begin()`) instead of iterating the whole scope once per controller predicate. The javadoc on that method already recorded the reference branch's identical "本帧/上一帧脏集" shape; this is now the port's implementation. Writes funnel through the single `ScopeState#putVariable`/`MolangPhysicsRuntime#setVariable` entry, so no Molang assignment site needed a hook. |

A follow-up on the same day added one log-only engine change, made necessary by the host's deferred animation install
(`ClientModelManager#ensureAnimations`, see `.agent/perf-animation-runtime-and-hud-floor.md` § follow-up B): the
"Could not load animation: … Is it missing?" notice is now emitted once per animation name
(`AnimationController#MISSING_ANIMATION_REPORTED` / `reportMissingAnimation`) instead of on every frame that a
controller asks for a name the current file does not define. Whether a name exists is a property of the model, not of
the frame; during the deferred window the old per-frame print would repeat the same line. No behaviour other than the
number of log lines changes.

## 2026-11-07 bug-fix round: engine edit

One additive engine accessor, made for the nested-head-locator regression (see
`.agent/phase67-default-inheritance-and-nested-head-locators.md`; the other half of that round was a host-side
`defaultAnimationFile` id fix, not an engine change):

| file | change |
|---|---|
| `geo/render/built/GeoModel.java` | Added `locatorGroupRoots(String)`: the members of a locator group with no ancestor in the same group. The three humanoid consumers (`CustomPlayerModel#codeAnimation`, `CustomPlayerHeadLayer`, `CustomPlayerItemInHandLayer`) use it instead of `locatorGroup`, so a nested group member (`Head3` under `Head` in LaPluma) inherits the transform once instead of twice. Additive: `locatorGroup` and every existing call site keep their behaviour; the index is built from `topLevelBones` like the group accessor and stays out of the serialised geometry stream. Recorded as a deliberate refinement of upstream's literal per-member loop in `.agent/divergences.md`. |

## 2026-11-07 hot-path round: engine edits

Two lock removals on per-frame paths, made after reviewing upstream's `b844fed3` ("细化热路径并发契约，消除
防御性同步", 2026-11-01) - the port had the same class of defensive synchronization, not the same code. See
`.agent/phase69-upstream-sep21-to-nov01-triage.md`.

| file | change |
|---|---|
| `geo/render/built/GeoModel.java` | Locator-group index is a `ConcurrentMap` instead of a `HashMap` guarded by `synchronized` on every lookup, and `locatorGroupRoots` results are cached in their own transient concurrent map. The accessors sit on the per-frame draw path (head rotation, head/hand layers) and the group build can belong to another renderer's model, so the lock was pure overhead; construction is `putIfAbsent`-idempotent and both maps remain transient, so the serialised geometry stream is unchanged. |
| `core/keyframe/AnimationPoint.java` | The point pool is a `ThreadLocal<ArrayDeque>` instead of one static list guarded by `synchronized`. Obtain/recycle happens a few times per bone channel per animation update (the hottest evaluation path) and a point never crosses a thread between obtain and recycle, so the monitor was unnecessary. Same `POOL_MAX_SIZE` bound, now per thread. |

## 2026-11-07 Furina walk round: engine edit

One engine edit made while fixing a shipped pack's invisible walk clip (see
`.agent/phase72-furina-walk-blend-weight.md`; the other half of that round is host-side and not an engine change):

| file | change |
|---|---|
| `core/builder/Animation.java` | `instructionKeyframes` now falls back to statement-by-statement parsing when a timeline entry's joined text does not parse as a whole. `MolangParser#parseExpression` throws for the whole text as soon as one statement fails, so one bare `[` / `]` section marker (used by shipped packs inside timeline entries; Furina's `parallel0` tick-0 entry is 365 statements) discarded every assignment in that entry - the pre-`6c678ef` per-statement executor and upstream's `EventKeyFrame<IValue[]>` (`AnimationProtoMapper.java:77-87` -> `InstructionKeyFrameExecutor.java:18-35`) both cost only the failing statement. Entries that parse whole keep the single cached program, so the perf shape of `6c678ef` is preserved for the normal case. |

## 2026-11-07 TacZ compat: compile-only API subset

`libs/tacz-api.jar` is not source we own: it is a class-file subset extracted from the 1.7.10 TacZ port
(`https://github.com/czqwq/TacZ`, MIT, mod id `tacz`), built locally from `build/libs/tacz-1.0-dev.jar`. Contents:
`com/tacz/guns/api/**` and `com/tacz/guns/resource/index/**` (174 classes selected, 236 KB), i.e. exactly the classes
YSM's compat layer compiles against; the 72 MB dev jar (which carries all assets) is not committed.

- Purpose: `compileOnly` dependency for `com.fox.ysmu.client.compat.tacz` so offline builds work on a machine without
  the TacZ checkout. It is never packaged: `compileOnly` keeps it out of the mod jar, and the player's installed TacZ
  provides the real classes at runtime. With TacZ absent the adapter is inert (`TACZCompat.isInstalled()`).
- Regeneration (from the TacZ repo): extract the two package trees from `build/libs/tacz-1.0-dev.jar` and
  `jar cf libs/tacz-api.jar com`; refresh this section if the TacZ API surface ever changes. The handoff document
  `TacZ/docs/YSM_COMPAT_HANDOFF.md` is the contract that says which symbols must stay.
- Licence: TacZ is MIT (`LICENSE`, Copyright (c) 2026 czqwq); the subset is redistributed here under the same terms.
- See `.agent/phase71-tacz-compat.md` for the adapter itself and `.agent/divergences.md` for the 1.7.10 substitutions.


## 2026-11-11 loop-type round: engine edit

One engine edit made while fixing a model switch that changed a shared clip's loop type for the rest of the session
(see `.agent/phase75-loop-type-carried-across-animation-files.md`; no host-side change):

| file | change |
|---|---|
| `core/controller/AnimationController.java` | `refreshCurrentAnimation` no longer copies the replaced animation object's `loop` onto the object the name re-resolves to after the animation-file answer changed; it re-applies only the loop type the controller itself asked for (new `requestedLoopType`, read from the current builder's `RawAnimation`) and otherwise keeps the new file's authored loop. The host's per-domain default fallback inserts the built-in default's `Animation` instances into every model's file by reference, so the copy wrote one model's loop onto a clip every other model inherits: `AK_特蕾西娅` re-played the `hold_mainhand:pickaxe` raise every 2.5 s after a model switch (authored `hold_on_last_frame`) until the game restarted. Upstream has no counterpart - each render target owns its animation store and a switch never hands A's object to B - so this removes a port-specific defect rather than diverging from upstream. Verified with `tmp/_probe/LoopCarryProbe.java` against the real `AnimationController#process`: pre-fix the shared clip became `LOOP`, post-fix it keeps `HOLD_ON_LAST_FRAME` and an explicit `PLAY_ONCE` request is still re-applied after the switch. |

## 2026-11-11 animation-storage round: engine edit

One engine edit, the first milestone of porting upstream's per-model animation storage
(`.agent/plan-animation-store-port.md`, M1; the storage itself is host-side and not an engine change). Upstream's
definitions are immutable - `Animation.loop` is `public final LoopType loop`
(`tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/geckolib3/core/builder/Animation.java:19`) - and the loop a
play call asks for is kept on the playback object: `AnimationPlayer#setAnimation(name, loopTypeOverride)` resolves the
clip and stores `override != null ? override : animation.loop` in its own `nextAnim`/`currentLoopType`
(`.../core/controller/AnimationPlayer.java:77-84,139-165,461`), which `process` branches on (`:195,240,249`). The
vendored GeckoLib 3 controller wrote the override onto the `Animation` instead.

| file | change |
|---|---|
| `core/controller/AnimationController.java` | Removed the three `animation.loop = ...` writes (`setAnimation`, `setAnimationPreservingTick`, phase75's re-apply in `refreshCurrentAnimation`). The played loop type is now per-controller state (`currentLoopType` + the two identities it is derived from, `currentLoopType()`), re-derived only when the current animation or the play request changes, and read by `processCurrentAnimation`'s PLAY_ONCE/HOLD/repeat decisions; `releaseAnimationResources` drops it with the animation it describes. This makes a shared definition read-only during playback, which is what lets the host share the built-in default model's clips by reference as a store fallback. Phase75's behaviour is strictly stronger, not regressed: nothing is written, and an explicit request still wins over the file's authored loop. Verified with `tmp/_probe/ImmutableLoopProbe.java` (definition keeps its authored loop, controller still plays PLAY_ONCE, Java-serialisation round trip unchanged) and `tmp/_probe/LoopCarryProbe.java` (both scenarios PASS). |
| `core/builder/Animation.java` | Javadoc on `loop` only: parse-time authored value, never written by playback; records why it cannot be `final` here (the definition is Java-serialised by the host's `BakedAnimationCache`, which restores it without running the constructor) and points at the phase75 incident. No field, type or serialisation-stream change. |

## Rust acceleration layer

`rust/` is project-owned Rust source, not ported or vendored third-party code. `rust/ysmu_native` is written for this
repository against the same module split as upstream's native layer
(`tmp/YesSteveModel-Native-dev/modules/**`: geometry bake, per-frame vertex emission, zstd, PNG) and uses upstream's
Java-side native contracts (`tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/natives/**`) as the shape
reference. It is not a copy of upstream's C++ code: the behaviour it must reproduce is this port's Java
implementation, and `rust/parity` asserts equality against it. See `.agent/phase78-rust-native-modules.md` and
`AGENTS.md` "Rust 原生加速层".

Dependencies (crates.io, statically linked into the shipped cdylib; `rust/Cargo.lock` pins the exact versions):

| crate | licence | used for |
|---|---|---|
| `jni` 0.21 | MIT OR Apache-2.0 | JNI bindings |
| `zstd` 0.13 / `zstd-safe` 7.4 / `zstd-sys` 2.1 (bundled zstd 1.5.7 C source) | Rust wrapper MIT OR BSD-3-Clause; zstd itself BSD-3-Clause OR GPL-2.0 (this project uses the BSD option) | standard zstd frames |
| `png` 0.17 | MIT OR Apache-2.0 | model texture PNG decode/encode |
| `image-webp` 0.2.5 | MIT OR Apache-2.0 | lossless (VP8L) WebP decode for texture normalization |
| `serde` / `serde_json` 1 | MIT OR Apache-2.0 | geometry JSON parsing |

Only the compiled artifact (`native/<platform>/`, packaged as `assets/ysmu/native/<platform>/` inside the jar and
extracted at runtime) is distributed; no crate source is vendored into `src/`. The Windows DLL links the CRT statically
(`rust/.cargo/config.toml`), so it depends only on Windows system DLLs.


## 2026-12-06 model source compatibility

`com/fox/ysmu/model/resource/LegacyArrow.java` follows upstream
`tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/format/parser/LegacyManifestBuilder.java:22-76`:
paired arrow geometry/texture, separate projectile target, optional animation, and no arrow skin in the player list.

`com/fox/ysmu/model/resource/mxc/` is an adapter for the upstream CC0 Mixel protobuf schemas
(`src/main/proto/{manifest,asset,common}`), the wire container in `format/container/AssetContainerReader.java:43-210`,
`ChunkDecoding.java:19-65`, and named image metadata in `format/schema/file/ChunkImageSource.java:132-148`.
The portable-program source reconstruction follows the active `expression/frontend/MolangSourceParser.java:235-356`
and the portable bytecode wire layout used by the upstream bundled Semaweave engine. The renderer still consumes
RawYsmModel. The adapter reads the container 0.1.0-unstable and model schemas 0.1.1-unstable and 0.1.2-unstable.
Unsupported schema versions and unrepresentable config write programs fail with a checked reason. This is not a
claim of complete upstream media/runtime parity. The former G09 Opus playback gap was subsequently implemented
with the bundled Java decoder described below; its validation is recorded separately.

Added Maven dependencies (packaged and relocated by the existing shadow convention, not vendored source):

| Dependency | License | Purpose |
|---|---|---|
| Apache Commons Compress 1.28.0 | Apache-2.0 | 7z decoding behind the existing bounded archive staging path |
| XZ for Java 1.9 | Public domain | LZMA/LZMA2 codec used by 7z |
| Apache Commons Codec 1.19.0 | Apache-2.0 | BLAKE3 preamble and payload verification for MXC |

`tools/port-review/` creates independent schema fixtures from the bundled model assets and checks the production
parsers and client sync codec through the repository Gradle task `portReviewCheck`. See `docs/PORT_REVIEW_VALIDATION.md`
for the exact captured coverage and remaining limits.


## 2026-12-06 G09 Opus playback

`io.github.jaredmdobson:concentus:1.0.2` (Maven Central) is declared as implementation and shadowImplementation.
It is a pure Java 8 Opus implementation, packaged and relocated by the existing shadow convention. No new
platform-native library or external player is required. The exact release's Java source BSD-3-Clause notice is
included as `META-INF/licenses/concentus.txt`. Sources and release metadata:
https://central.sonatype.com/artifact/io.github.jaredmdobson/concentus/1.0.2 and
https://repo.maven.apache.org/maven2/io/github/jaredmdobson/concentus/1.0.2/concentus-1.0.2-sources.jar.

`com/fox/ysmu/model/resource/SupportedAudioProbe.java` is ported from upstream
`format/media/SupportedAudioProbe.java:10-444` (covered by LICENSE-ORIGINAL.txt), retaining complete Ogg CRC,
serial/sequence/continuation and codec timeline admission. The decoder contract follows upstream
`client/sound/stream/OpusAudioStream.java:16-117` and native
`tmp/YesSteveModel-Native-dev/modules/codec/src/codec/opus.cc:408-557`: mono signed s16le at 48 kHz,
per-channel header gain, pre-skip, exact end trimming and ties-to-even stereo downmix. `OpusPcmStream` adapts
Concentus packets to that contract. `CodecOpus` exposes it through the 1.7.10 host's existing ICodec streaming
lifecycle instead of 1.20's AudioStream interface. `ModelAudio` registers a dedicated ysmuopus extension;
Minecraft's global ogg codec is preserved. Encoded model audio stays in memory and only packet-sized PCM is held.

The former in-memory and local-file Vorbis-only routes in YSMSoundManager and MolangSoundPlayback now share this
codec routing, preserving their existing owner/id/stop behavior. MXC Sound descriptors are admitted against actual
Opus metadata and assembled bytes, following `format/schema/model/views/SoundMedia.java:43-90`.
Independent FFmpeg/libopus PCM fixtures and the real SoundSystem/OpenAL probe are documented in
`docs/OPUS_VALIDATION.md`. The test waveform is generated sine audio, with no third-party recording distributed.

### Attack completion parity (2026-12-06)

The vendored GeckoLib `AnimationController` now keeps a completed sequential player stopped when its predicate
returns CONTINUE without a new request/reload, and marks terminal playback finished. This follows upstream
`tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/geckolib3/core/controller/AnimationPlayer.java:185-205`.
The host predicate follows `SwingPredicate.java:50-70`, allowing the authored tail after the vanilla swing flag clears.
Without the completion guard, the port revived the ended clip and dispatched its drained t=0 timeline repeatedly,
causing an extra sword-combo trigger from one click. The controller runtime no longer synthesizes attack variables
owned by model timelines. Evidence and remaining historical loop-version gap: `docs/ATTACK_ANIMATION_VALIDATION.md`.


### 2026-12-06: model origin and hand-loop compatibility

Port upstream `format/schema/model/ModelOriginVersion.java:10-57` and `client/animation/predicate/IAnimationPredicate.java:26-33` from `tmp/YesSteveModel-dev-1.20`.
YSMU uses Forge's existing Maven version comparator and its geometry metadata carrier (including a streaming description read beside native blob v1), replacing upstream render-target info ownership.
`ModelProperties.ysm_origin_version` is a host metadata addition to the embedded GeckoLib snapshot, not an engine loop change.
Legacy origin comes from the native legacy decoder's trailing info field (decoder.cc:1205-1207); MXC uses properties.proto field 3.
See `.agent/hand-loop-origin-execplan.md` for authority, transport and validation.

The same port also removes RawYsmModelAdapter's eager copying of default files: upstream `ModelRenderTargetLoader:375-379` and `AnimationStore:223-228` retain fallback provenance. Embedded AnimationController now preserves a finished unchanged setAnimation request (upstream `AnimationPlayer:139-153`); interrupting active playback through STOP rearms it (`CodedAnimationController:80-85`). Existing explicit reload edges remain in use. These defects were exposed by the separate r1 real-client capture, not accepted from parser-only tests.


### 2026-12-12: player rendering state review

The embedded GlStateManager now forwards setters unconditionally because the 1.7.10 host also changes raw GL;
its private state cannot suppress requests safely. Java and native bone traversals submit pending plain vertices
on both sides of an emissive lighting change and restore the entry lighting. MaterialDrawSession initializes all
state on the first face of a partition. GeoReplacedEntityRenderer retains one hurt pass inside its visibility
gate; RenderHurtColor brackets actual GL attributes, preserving GUI lightmap and active texture state.
These are fixed-function adaptations of upstream RenderType/packed overlay and native per-bone packed light,
not changes to material partitioning or animation semantics. Exact authority, scope and regression coverage:
.agent/render-state-review-fixes.md. The opt-in client RenderStateDebugProbe records real GL state at production
vertex batch boundaries and tests the visibility, nested hurt and pending applied-arm call paths.

## Expression runtime (9f11443)

The port follows YesSteveModel dev-1.20 build.gradle lines 174–192 and 387–389. The upstream file dependencies and the separate compiler API are vendored in libs for offline builds. Shadow relocates their classes under com.fox.ysmu.shadow. ASM and fastutil remain host dependencies. The original Janino license is supplied separately in META-INF/ysmu-janino-LICENSE.txt to avoid META-INF/LICENSE collisions with other dependencies.

| File | Origin | SHA-256 |
| --- | --- | --- |
| semaweave-engine-0.1.0-SNAPSHOT.jar | YesSteveModel 9f11443 libs, build receipt source revision 60f664f6dba08c454cd417d448369c48afc85994, source-dirty=true | b006c1d74e337219b808e360d1186e565ef2aeb769fc5fd9f13300062b8cfb54 |
| janino-3.1.12-semaweave.jar | YesSteveModel 9f11443 libs, patched Janino fork based on bc44da6fc90340221de28a68d2a71603358e5104 | a04852ca5e13ef29f485f1299d6fe34c323a5c1c6afcd76e23eb1f55f4a5b24d |
| commons-compiler-3.1.12.jar | Maven Central org.codehaus.janino commons-compiler 3.1.12, checked against published checksum | 17ea25d860225f4b59d0a512b4995f2e4711bdae5e15736cbcd5f6ce4dda8f7c |

The packagedExpressionCheck task adapts src/verification/molang/packagedExpressionSmoke/java/com/elfmcys/ysm/verification/PackagedExpressionRuntimeSmoke.java lines 62–126 and 357–416. The test compiles a Molang expression, verifies the serialized artifact, loads generated code and checks the value and roaming state. The supplied Janino backend targets Java 17 for its generated bytecode. The 1.7.10 runtime retains the existing animation interpreter.

## Roaming installation and non-player scopes

The snapshot's software/bernie/geckolib3/core/molang/MolangPhysicsRuntime now applies model-scoped Roaming updates at installation and on patches. ClientRoamingSession.java lines 90–118 and 336–345 in 9f11443 separate restoration from ordinary frames. Repeated frame seeding previously overwrote timeline writes. Retiring one scope releases the installed model state. Non-player controllers use a scoped store for projectiles and vehicles because the host's living-entity key cannot represent them.

## Model sound playback

The audio API follows 9f11443 api/client/audio/AudioBackend.java and AudioBackends.java. The execution adapter uses ClientAudioRuntime.java lines 63–118, 293–386 and 435–681, SoundInstanceManager.java lines 22–124 and SoundMedia.java lines 43–104 and 234–264. The encoder adapter follows modules/legacy/src/v3/conversion/projector.cc lines 1125–1182 and the native sound normalizer. Existing Java Concentus and the host JOrbis handle the 1.7.10 media transport. Source and validation details are recorded in .agent/phase88-audio-normalization.md.

## Hybrid controller handoff

The vendored AnimationController.process uses the current predicate result again when that same invocation switches from concurrent playback to coded playback. In HybridAnimationController.java lines 86–102 and CodedAnimationController.java lines 68–77 at 9f11443, a controller evaluates one coded hook per update. The 1.7.10 engine carries both modes in a single controller. Re-evaluating the predicate in the second branch advanced states and ran sound or sync actions twice.

## Phase 89 declaration component ownership

The embedded GeckoLib source in software/bernie/geckolib3/core/manager/AnimationData.java now owns a
com.fox.ysmu.client.entity.AnimatableEntity declaration binding per actual animation instance, independently
of the shared renderer. Replacing the player session revokes its component scope. Releasing the bound geometry,
animation file, or owner revokes the associated declarations without closing shared model resources. The existing
weak live-data registry also handles owners that have left the client world. This is the 1.7.10 adaptation of
upstream 9f11443 client/entity/AnimationSession.java lines 26–40, 54–119 and 123–153, and
client/animation/AnimationParallelTicker.java lines 189–212. The generated-provider contracts and subject
sample are ported from expression/host in that same revision. See .agent/phase89-provider-lifecycle.md.

## Extension compatibility

The optional API and declaration processor sources are ported from YesSteveModel dev-1.20 at 9f11443, src/main/java/com/elfmcys/ysm/api and src/declaration/java. See gradle/declarations.gradle for the private relocation, generated host identity and independent consumer fixture. The checker uses the 1.7.10 FML side, loader and reobfuscation markers. The private ASM build uses 9.9.1 for compatibility with the project's Java 25 compiler. It does not replace Forge's ASM 5.

| Maven Central file | SHA-256 |
| --- | --- |
| asm-9.9.1.jar | 6f3828a215c920059a5efa2fb55c233d6c54ec5cadca99ce1b1bdd10077c7ddd |
| asm-tree-9.9.1.jar | 0f3555096b720b820bbacab0b515589bee0200bee099bda14c561738ae837ba1 |

The original license from ASM 9.9.1 ClassReader.java is in META-INF/licenses/asm.txt. The embedded controller's input targets and MolangParser's typed expression entry follow ControllerExecutionState.java lines 8–17, AnimationExecutionState.java lines 7–15, and InterpretedExpressionPrograms.java lines 65–82 and 216–246. These let a resolved model supply the immutable call inputs and preserve composite values until their scalar result reaches mclib.

### Model animation sample recovery (phase 90)

The vendored engine's core/molang/MolangParser.java adds a sample-only entry point. util/json/JsonKeyFrameUtils.java and the host RawAnimationBuilder use it for individual string components. core/builder/Animation.java uses it for a declared blend weight. core/molang/MolangException.java can carry recovered segment and UTF-16 offsets to the original model and clip trace. Direct parseExpression and parseJson retain their strict behavior.

Upstream 9f11443f format/parser/AnimationBuilder.java:60-67,86-127, natives/legacy/LegacyFormalModelMapper.java:157-186, expression/frontend/MolangFrontend.java:66-69,95-104 and MolangSourceParser.java:393-406 recover each failed statement to Unset. expression/inventory/ProgramRole.java:23,103-106 specifies the numeric fallback. The host's existing portable projection is needed because the embedded 1.7 engine consumes IValue trees. See .agent/phase90-molang-recovery.md and AnimationSampleRecoveryCheck for the unchanged wine_fox/21_saint fixture.

### Animation vectors and simultaneous sounds (phase 90)

The embedded GeckoLib `util/json/JsonAnimationUtils.java` and `JsonKeyFrameUtils.java` share the ordered keyframe decoder across rotation, position and scale. The decoder accepts scalar components, vector/easing and pre/post forms and preserves all sounds at a timestamp. This follows upstream `9f11443f` in `format/parser/pojo/animation/Animation.java:123-178`, `keyframe/BoneKeyFrameList.java:28-94`, `value/Vector3v.java:24-41` and `model/resource/client/render/BakedAnimationMapper.java:49-65,79-115,132-156`. The 1.7 transport requires broadcasting each scalar over three binary components. The MXC exporter retains the original scalar arity. See `.agent/phase90-mxc-program-writer.md` and `MxcProgramExportCheck`.

## Phase 90 native platform and material compatibility

The standalone physics bridge includes device_quality.h, adapted from YesSteveModel-Native-dev 6d67a180 modules/core/src/device_quality.h lines 10–20 and device_quality.cc lines 37–177 and 192–268. Its CPUID checks apply cpu.cc lines 17–34 without a new cpu_features dependency. The optional Java device probe follows dev-1.20.1 9f11443 natives/NativeRuntime.java lines 91–120.

The embedded GeckoLib geo/IGeoRenderer.java, geo/material/MaterialDrawSession.java and geo/material/MaterialPartition.java carry the origin-18 cutout transition and per-partition bone opacity. These follow natives/render/GeometryBakeOptions.java lines 6–18 and native modules/gfx/src/bake/baked_model.cc lines 27 and 612–664, renderer/render_state_impl.inc lines 99–103 and 234–246, and renderer/render_impl.inc lines 50–53. See .agent/phase90-native-audit.md for compatibility and verification details.

### Controller playback reset (phase 90)

The embedded GeckoLib `core/controller/AnimationController.java` distinguishes a coded playback reset from retiring the model. The former discards pending and playing clips and active samples, retaining the bound rig and listeners. This follows YesSteveModel dev-1.20.1 `9f11443f` in `geckolib3/core/controller/AnimationPlayer.java:506-524,597-616`, `CodedAnimationController.java:191-193` and `HybridAnimationController.java:86-102`. See `.agent/phase90-player-controller.md` and `PlayerControllerCheck`.

### Rendering, animation sessions and diagnostics (phases 88–90)

The following changes adapt YesSteveModel dev-1.20.1 revision `9f11443f`. Java references are relative to
`src/main/java/com/elfmcys/ysm/` in that checkout.

* The embedded `geo/GeoReplacedEntityRenderer` forwards the scaled pose to body and layer listeners for world
  and preview draws. See `geckolib3/geo/GeoReplacedEntityRenderer.java:77-117,137-173,282-291`,
  `geckolib3/geo/IGeoRenderer.java:29-33` and `util/RenderUtil.java:268-291`. The extracted
  `model/AnimatedGeoModel.useModel` lets isolated previews supply their own geometry as in
  `client/gui/PreviewRenderHost.java:41-66,225-245` and
  `model/resource/client/ClientModelRenderTargetManager.java:379-396`.
* The embedded `core/manager/AnimationData.PlayerSession` owns the installed poses and releases them on
  replacement. The model clock and sampling follow `client/entity/EntityAnimation.java:125-157,318-378`,
  `client/entity/PlayerPoses.java:82-94,183-234` and `geckolib3/core/util/RateLimiter.java:3-37`.
  The port still samples the shared player renderer serially. See `.agent/phase90-frame-rate.md`.
* `core/controller/PlaybackCapture` and transition handling follow
  `geckolib3/core/controller/AnimationPlayer.java:146-172,193-317,360-365,476-525` and
  `transition/SegmentedBlendTransition.java:12-42`. The latter expresses the source pose fraction.
  The local transition expresses the complementary destination fraction. See `.agent/phase88-controller-audio.md`.
* `core/processor/DebugInfo` follows the watch evaluation and display of
  `geckolib3/core/processor/DebugInfo.java:19-65` and `client/gui/overlay/DebugAnimationScreen.java:139-145,176-236`.
  `MolangPhysicsRuntime.SubEntityScope` exposes the current roaming owner to the suggestion provider.
  The 46 published names in the overlay come from `expression/host/RoamingMember.java:7-19`.
  The host uses the live controller and function tables as described in `.agent/phase90-authority-export.md`.
* `core/molang/MolangParser` normalizes roaming assignment aliases per
  `expression/frontend/MolangSourceParser.java:414-423`. Its extension resolver skips lookup when no declarations
  were admitted. See `.agent/phase90-host-review.md` for argument evaluation permissions and
  `.agent/phase89-host-verification.md` for the packaged Java 8 module-export adapter.

### Phase 91 upstream rendering, animation and expression changes

The embedded engine changes below use the Java reference at 9f11443 and the native reference at 6d67a18.

* GeoReplacedEntityRenderer passes the chosen texture, layer order, render context and material information to both rendering events. It restores the body texture after callbacks. Equipment layers share the active locator test. See geckolib3/geo/GeoReplacedEntityRenderer.java lines 139–170 and 282–291, IGeoRenderer.java lines 42–50 and GeoModelState.java lines 77–90 and 164–189. See .agent/phase91-bones.md.
* GeoBone and IGeoRenderer preserve the ysmGlow default and select the correct lightmap values for each draw. See upstream geckolib3/geo/render/built/GeoBone.java line 26, geckolib3/model/AnimatedGeoBone.java line 47 and modules/gfx/src/renderer/render_state_impl.inc lines 248–253. See .agent/phase91-gfx.md and .agent/phase91-entities.md.
* The mclib MathBuilder, Group and Ternary and embedded GeckoLib MolangParser and MolangStringPool preserve the difference between numeric and quoted sound identifiers. See expression/host/builtin/EffectBuiltins.java lines 54–87 and ModelSoundId.java lines 20–35. See .agent/phase91-media.md for the cache change and limits of scalar-only inputs. Query changes and dynamic controller registration are recorded in .agent/phase91-molang.md and .agent/phase91-controllers.md.

### Phase 94 camera queries and native geometry ownership

The embedded GeckoLib changes use YesSteveModel dev-1.20.1 `9f11443f`.

* `molang/builtin/QueryBinding.java` and `molang/builtin/query/Rot2Camera.java` share the current main view with the keyframe and controller paths. The upstream calls are in `expression/host/builtin/RenderBuiltins.java` lines 70–84. Forge 1.7.10 supplies the camera through the render view and its model-view matrix.
* The ownership comment on `geo/render/built/GeoModel.java` now describes the per-candidate lifetime of `nativeHandle`. There is no serialized format change. The port's manager and providers release individual candidates and installed models, following `natives/NativeObject.java` lines 11–18 and 80–88 and `model/resource/client/render/ModelRenderTargetCache.java` lines 296–314 and 504–530. See `.agent/phase94-resource-delivery-and-loading.md`.
* `geo/YsmRenderType.layeredSkin` carries a fixed-function alpha test alongside blending for the platform skin supplied by SimpleSkinBackport. Upstream `client/event/VanillaPlayerRenderEvent.java` lines 19–24 and 31–53 and `client/renderer/CustomPlayerRenderer.java` lines 81–86 scope a skin override to the selected Steve or Alex draw. With no CPU copy of the external texture or entity shader on 1.7.10, discarding zero-alpha texels prevents the jacket from occluding the body while preserving nonzero overlay opacity. The mod supplies its own skins at runtime. No SimpleSkinBackport code or assets are bundled.
* `geo/IGeoRenderer.render` restores the host blend, alpha and culling state in a finally block on exceptional exits. Upstream `geckolib3/geo/IGeoRenderer.java` lines 19–27 and 35–50 relies on the host's RenderType and propagates draw failures. Forge 1.7.10 needs an explicit fixed-function reset before equipment and GUI draws.
* `geo/GeoReplacedEntityRenderer` asks the owner to revalidate prepared geometry after body and layer listeners, texture binding and vertex submission. See upstream `geckolib3/geo/GeoReplacedEntityRenderer.java` lines 144–179 and 282–291, and `IGeoRenderer.java` lines 42–50. The 1.7.10 shared player renderer checks the current entity and the installed geometry by object identity. Standalone renderers retain their own input.
* `core/processor/AnimationProcessor` uses indexed traversal of the controller's existing active bone queue list. It keeps the order of upstream `geckolib3/core/processor/AnimationProcessor.java` lines 102–120 and `geckolib3/core/controller/CodedAnimationController.java` lines 183–188. The 1.7.10 implementation owns an array-backed list per controller and consumes each active queue without allocating an iterator.
* Spark Lwi8sqK3J2. The embedded engine reuses the active bone work list and canonical Molang lookups, batches identically transformed native cubes and lets the host provide an optional writer for sorted material runs. The model now owns its transient pre-order bone list. See upstream `geckolib3/core/processor/AnimationProcessor.java` lines 102–120, `api/molang/MolangNames.java` lines 29–35, `GeoModelState.java` lines 54–61 and 78–85 and native `modules/gfx/src/renderer/render_impl.inc` lines 29–87. The 1.7 HUD can target Angelica 2.2.46 `TessellatorStreamingDrawer.drawPacked` without bundling it. All other submissions keep Tessellator. See `.agent/spark-Lwi8sqK3J2.md`.

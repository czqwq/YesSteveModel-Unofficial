# Asynchronous model reload and vanilla keepalive

## Reload modes and progress (2026-12-08)

The owner-requested command surface is now /ysm reload [fast|full], defaulting to full. Full bypasses source-index
restoration and runs the existing parsers/bakers; content-addressed output files may still be retained when their
bytes are identical. Fast uses ModelIndexCache's complete content fingerprints, fallback-animation/config/version
inputs and stored-payload validation. Missing, corrupt or changed entries rebuild. Hits are retained when replacing
the completed index scope, so consecutive fast reloads keep hitting instead of alternating with rebuilds.

Discovery collects the existing ordered scanner operations before processing. Like upstream
ReloadableModelCatalog.java:422-458 and CatalogScanProgress.java:3-11, the denominator is unknown during discovery
and fixed during processing. Counts identify distinct disk sources; modern/legacy attempts on one source count once.
Failed sources count as processed; loaded counts accepted model ids, and reused counts sources restored from cache.
Conflicts and rejected inputs can therefore make loaded smaller than total. Published models remain available while
the candidate builds. /ysm reload_status prints current/last mode, phase, processed/total, loaded this scan, reused,
currently available and elapsed milliseconds. It uses the same level-two gate as reload, with a separate
ServerUtilities rank node.

The server publishes a fixed-size progress snapshot at most once per five ticks on new clientbound id 42. Protocol
15 rejects older peers before that new discriminator can be sent during normal play. The client draws server scan
progress at top center with the same helper as login asset loading; simultaneous transfer progress occupies a second row. Existing
SHOW_LOADING_PROGRESS controls both. Disconnect clears the observation, and queued packets check connection identity.
The starting Chinese message is 模型重载中.

Verification commands require authorization and use the local wrapper and existing cache:

    $env:GRADLE_USER_HOME = 'D:\gradle_cache'
    .\gradlew.bat --offline reloadModesCheck reloadConnectionCheck keepAliveCheck catalogScanCheck build --console=plain

reloadModesCheck writes only its own tmp/reload-modes-check game directory. It exercises full, consecutive fast,
same-size/same-mtime source edits, corrupt caches, deleted and new sources, status/argument/completion dispatch,
progress counting and malformed packets. Actual client/HUD capture is opt-in through the existing capture harness:
set YSMU_DEBUG_CAPTURE to a workspace output directory and YSMU_DEBUG_RELOAD=1, then run the authorized local-wrapper
runClient task. It executes real full/fast/status commands in the harness's disposable world and writes screenshots
and reload-check.tsv.

Authorized results: tmp/reload-modes-build.log completed successfully in 8m22s, with RELOAD_MODES_RESULT 40/0,
ASYNC_RELOAD_RESULT 23/0, KEEPALIVE_RESULT 8/0 and CATALOG_SCAN_RESULT 11/0 (26 bundled models). This includes
equal-length content edits with the original mtime, cache corruption, new/deleted sources and consecutive fast runs.

The first real-client capture passed 4/0 but visually exposed the bottom bar overlapping command chat. Reload and
its follow-up sync now use top-center rows; ordinary login retains its previous bottom placement. After that repair,
the authorized build/runClient in tmp/reload-client-capture-r2.log completed successfully in 6m52s. Actual commands
in the disposable integrated world processed 67 sources and selected 48 unique model ids (source conflicts preserve
the existing priority rules). Full completed in 89,412 ms with zero source-index reuse; fast completed in 13,350 ms
with all 67 sources restored. This is an observed local comparison, not a server-performance guarantee.
tmp/reload-client-capture-20261208-r2/reload-check.tsv reports four passes, zero failures. All four PNGs in its
screenshots directory were generated; full-progress, fast-progress and fast-status were visually inspected after
the placement repair. The top bar shows actual processed/total and no longer covers status chat. Client transfer
progress remains visible after server completion. No remote dedicated-server multiplayer session was exercised.

Final runtime artifact: build/libs/ysmu-pre-3.2-rust-rust.5+3eab0e6991-dirty.jar, 35,363,777 bytes, SHA-256
92920f528563b608e66dc3249a519a63feecc301579570dc9519ff0ee3fb8aa5. New progress/collection/packet classes were checked
as Java 8 class version 52 before the final presentation-only repair. Final git diff --check passed.

Updated 2026-12-07. `/ysm reload` now starts one low-priority catalog worker and returns immediately. Disk validation,
built-in extraction/checks, discovery, conversion, compression, encryption and cache-index writing run there. Only a
completed catalog, authorization refresh, online-player resync and sender feedback run on the server thread. Startup
preInit still loads synchronously before connections exist.

## Source and publication

The reference is `tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/command/sub/ModelCommand.java:105-129`
and `model/catalog/ReloadableModelCatalog.java:66-68,180-199,255-278`: asynchronous scan, BUSY admission, and owner-side
replacement of the complete catalog. The port's static scanner entry points use a worker-local candidate to carry
the same context. All model maps, pack metadata, configuration declarations, source priorities and conflict counts
belong to that candidate. A volatile reference publishes them together; public Map fields are read-only views.
Readers already iterating a catalog retain that generation. A failed scan does not publish.

Only one request is admitted until its owner completion finishes. Stopping the server cancels publication and drops
the queued completion's captured sender/candidate; an old completion cannot release a newer job's admission. The
single worker serializes any remaining disk work with a later request. Existing per-model error handling still
skips invalid individual sources and reports them in logs.

Live reload retains the initialized legacy password and OpenYSM key. It also retains old content-addressed cache
files: a previously admitted transfer can still reference them. Unregistered cache pruning now happens at startup,
before transfers exist. Repeated live reloads can therefore retain stale files until the next restart.

## Keepalive

`ClientKeepAlive` is installed once per remote connection before NetworkManager's `packet_handler`. It consumes only
the vanilla S00 keepalive and writes the exact C00 reply, including the original id, on that connection's network
thread. It never accesses a world, player or GUI. Every other packet follows its original path. This reproduces
1.7.10 `NetHandlerPlayClient.java:1377-1380` while bypassing the game-tick queue in
`NetworkManager.java:107-118`. The channel owns the handler's lifetime. Local connections have no socket timeout
and keep their original path.

This is an owner-requested 1.7.10 transport adaptation, rather than an upstream model-protocol feature. No packet id,
wire format or global timeout is changed. Asynchronous server work allows normal server ticks to send vanilla
keepalives; the client reply remains possible during a long model publication/texture upload. A lost network still
times out normally. Whole-JVM GC pauses or an already blocked network event loop cannot be fixed by this handler.

## Reproduction and evidence

Run from the repository with automatic/user build authorization, the local wrapper and the existing Gradle cache:

    $env:GRADLE_USER_HOME = 'D:\gradle_cache'
    .\gradlew.bat --offline reloadConnectionCheck keepAliveCheck catalogScanCheck --console=plain
    .\gradlew.bat --offline build --console=plain

`reloadConnectionCheck` drives the production admission and catalog-registration code with a blocked worker. It
checks continued old-catalog reads, deferred publication, all metadata/authorization changing together, failed-scan
rollback, worker context cleanup, duplicate rejection, cancellation, retry and executor rejection. It does not claim
to measure a Minecraft server's TPS.

`keepAliveCheck` uses real loopback TCP, real vanilla packet bodies, the production responder and a one-second server
ReadTimeoutHandler. Its game queue is deliberately never drained. Without the responder the connection must time out;
with it, 20 heartbeats must return with unchanged ids and the connection must survive. Ordinary packets must still
reach the queue, and duplicate installation must produce one responder. Packet/Log4j initialization is warmed before
timing: initial failed runs (`tmp/reload-connection-check.log`, `tmp/keepalive-check-r2.log` through r4) first loaded
Packet on the network thread and spent the observation window scanning logging plugins. The r4 thread dump identifies
that fixture initialization problem; the temporary selector-setting experiment was removed.

`catalogScanCheck` actually extracts/scans/bakes the packaged built-in corpus, then calls the production asynchronous
reload and drains the owner queue while it runs. It checks model-set preservation, key stability, old-iteration
survival, retained cache files and duplicate rejection. All generated files stay below `tmp/catalog-reload-check`;
it does not read or modify a user's game directory.

The authorized combined run in `tmp/reload-connection-check-r5.log` passed: lifecycle 23/0, TCP 8/0, actual catalog
11/0 with 26 bundled models and 156 owner-queue turns. That catalog rescan used the warm index. The final run
(`tmp/async-reload-build.log`) removes only the isolated fixture's model index before asynchronous scanning to
exercise actual parsing/baking on the worker. It also passed 11/0, retained all 26 models and allowed 1081 owner
queue turns while scanning. `catalogScanCheck build` completed successfully in 2m 58s through the authorized local
wrapper. The December 7 runtime artifact was `build/libs/ysmu-pre-3.2-rust-rust.5+3eab0e6991-dirty.jar` (35,322,361 bytes), SHA-256
`105f73897d5d21130c7cd470e6b9691b5692566980ad82455e64184cfe809e9b`. The packaged CatalogReload, ServerModelManager
and ClientKeepAlive classes are present with Java 8 class version 52. `git diff --check` passed. A dedicated-server/client
session with the owner's large custom corpus has not been exercised by these standalone checks.

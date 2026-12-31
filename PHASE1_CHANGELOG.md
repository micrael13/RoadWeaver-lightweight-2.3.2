# RoadWeaver 2.3.2 — PWGC Phase 1 change log (instrumentation only)

Base: `RoadWeaver-1.21.1-Architectury.zip` (mod version 2.3.2-1.21.1). Target of the original request was 2.3.1;
the 2.3.1 source was not available, so 2.3.2 is the development baseline. Compare against the 2.3.1 JAR at runtime.

## Status (be precise)
- **Not compiled against Minecraft/NeoForge** (no Gradle/MC cache or network in the authoring sandbox).
- **Verified here:** `WorldgenPerf` compiles with plain `javac -Xlint:all` and passes a standalone harness
  (disabled = no-op, bucket math, quantiles, 8-thread exactness, dump output). Edited files have no parse errors,
  no wildcard/unused imports (repo rules in `PackageStructureTest`).
- **Not verified here:** full build, `PackageStructureTest`, `WorldgenPerfTest` (JUnit), in-game behavior.
  Run `./gradlew :common:test :neoforge:build` first.
- No behavior change: probes only. Off unless `-Droadweaver.perf=true`; when off each probe is one volatile read.

## Files
| File | Change |
|---|---|
| `core/metrics/WorldgenPerf.java` | NEW. Timers (count/total/mean/p50/p95/max via 1/4-octave histogram, ~25% bucket error), counters, `dump()` |
| `test/.../core/metrics/WorldgenPerfTest.java` | NEW JUnit test |
| `worldgen/road/RoadWorldgenPlanCache.java` | timers: get, miss-compile, queryRect, compile; counters: hit/miss/retry/failure |
| `worldgen/road/RoadChunkPlanCompiler.java` | counters: roads/segments scanned, slices emitted |
| `worldgen/road/PathFeature.java` | timers: place (road chunks only), bridge ranges, height profile (+bridge transition), segment loop, decorations; counters: slices, whole-road segments vs slice segments |
| `mixin/neoforge/BeardifierMixin.java` | timer around the plan lookup in the noise-stage hook |
| `planning/neoforge/ServerPlanningHooks.java` | reset on server start, log dump every 6000 ticks and on stop (only when enabled) |

## How to profile
1. Add JVM arg `-Droadweaver.perf=true` (client or server).
2. Use a fixed seed, same RoadWeaver config, same route; generate cold (fresh world) and warm (revisit) separately.
3. Read the `[RoadWeaver perf]` block in the log (every 5 min and at shutdown). Save with JFR if possible.
4. Repeat on the 2.3.1 JAR for a coarse comparison (it has no probes; use JFR/spark there).

## Reading the output
- `plan_cache_get` count vs `plan_cache_misses`: misses pay `plan_cache_miss_compile` (= `plan_query_rect` + `plan_compile`).
  The miss path runs inside `ConcurrentHashMap.compute`, so a high miss p95/max suggests worldgen-thread contention.
- `plan_cache_retries` > 0 means the 2.3.2 revision-retry loop is spinning (invalidation during compile).
- **Hypothesis H1 (per-chunk cost scales with whole-road length):**
  - `derived segments_scanned/compile` ≫ segments near one chunk, and
  - `derived pf_road_segments/slice_segments` ≫ 1 (e.g. 50x+), with `pf_bridge_ranges` / `pf_height_profile`
    a large share of `path_feature_place`.
  - If instead `pf_segment_loop` (+ `pf_decorations`) dominates, H1 is refuted.
- `shared_pool_backlog` is the RW-Worker queue depth at dump time.

## Known limits
- `path_feature_place` only counts chunks with a non-empty plan.
- A "miss" is any lookup whose first attempt did not hit; a thread that blocks in `compute` behind another
  thread's compile is counted as a miss but does no compile of its own.
- Percentiles are approximate bucket upper bounds. Use for comparison only.

---
# Addendum: OpenCL master switch, pillar-bridge material, load-speed changes (NOT compiled against MC here)

## 1. OpenCL master switch
- New config `performance.openclEnabled` (default true) + in-game toggle (NeoForge & Fabric screens, en/zh lang).
- JVM flag `-Droadweaver.opencl=false` disables OpenCL before any config is read (use this on dedicated servers).
- When off: `OpenCLBridge.open` returns null before `CL.create()`, `tryCreateAccurateGpu` returns null, coarse/accurate backends use CPU.
## 2. Ground bridge with pillars
- `RoadSupports.support(..., roadMaterials)`: deck and pillars now use the road's own full-block material (e.g. mud bricks); no planks/fences.
  Road slabs already on top are left as-is. Old behavior remains if no materials are passed. Water bridges untouched.
## 3. Load speed
- `RW-Gen/Worker/Map` and `RW-CoarseTile` threads run at low priority (RW-Initial unchanged).
- `planAroundPlayer`: tiles already planned/backfilled/map-complete are remembered (`SETTLED_TILES`) so the once-per-second disk shard query stops.
- Map-tile backfill (coarse sampling for the in-game map only) is deferred while the shared pool backlog > 16.
- Not done (needs measurement/compile): memoizing 2D density nodes in `FastHeightSampler`. A failed map backfill is not retried until restart.

## Addendum 2: coarse-sampling speedup + in-game CPU cap (NOT compiled against MC here)
- `terrain/Memo2DDensity` (new) + `FastHeightSampler`: `flat_cache`/`cache_2d` markers (pass-through without a NoiseChunk, so re-evaluated at every y of the downward scan) are memoized per thread by (x,z). Results identical to the old pass-through evaluation. Falls back to the original function if the tree can't be mapped.
  - Disable: `-Droadweaver.memo2d=false`. Check equality at runtime: `-Droadweaver.verifyHeights=true` (logs one ERROR on any mismatch; slower).
  - Gain is UNMEASURED: 3D noise (BlendedNoise) is still evaluated per y.
- `CoarseTerrainRegionSampler`: when called from RW-Worker/RW-Map/RW-Gen (in-game dynamic planning / map backfill) at most availableProcessors/4 tiles are sampled concurrently. Initial generation (loading screen) keeps full parallelism.
- Rejoin log (16:14) shows the join point was ~3.7k blocks from spawn, so a fresh 128-chunk coarse region load (289 tiles) started right at join; RoadWeaver worldgen-thread cost in that 92 s was ~0.16 s total.
- Fix: `Memo2DDensity` no longer names `DensityFunctions.Marker` (protected in 1.21.1; first build failed on it). Markers are detected by class name + record toString prefix; the log prints "已对 N 个 flat_cache/cache_2d 节点启用记忆化" — N=0 means detection didn't match and nothing is memoized.

## Addendum 3: progress-bar diagnostics (cause of "stuck at 100%" NOT yet confirmed)
- `InitialGenerationProgressTracker.enterStage` now logs every stage change with elapsed ms and the % floor (`RoadWeaver 初始生成阶段 A -> B`).
- `snapshot(active=true)` never reports FINISHED (shows PLANNING + kept floor instead); `InitialGenManager.begin` sets `active=true` only after `reset()`.
- Measured (685ec1b7 log): memoization active on 119 nodes; initial coarse region 16:40:36 -> ~16:41:50 (~74 s, was ~270 s).

## Addendum 4: initial plan deferred until spawn is final (NOT compiled against MC here)
- Cause (2c2d6454 log): Biome Spawn Point moved spawn to (2656,1760) after RoadWeaver planned + registered the cabin at the predicted spawn (~(-24,-24)).
- `InitialSpawnPlanning`: if Biome Spawn Point is present (class probe) or `-Droadweaver.deferInitialPlan=true`, planning/cabin run in `afterSpawnSearch` around the final spawn. Chunks generated during the biome search get no roads. Override off with `-Droadweaver.deferInitialPlan=false`.

## Addendum 5: parallel accurate (exact) corridor sampling (NOT compiled against MC here)
- 288aa92a log: EXACT_SAMPLING took ~40 s, the largest remaining planning step; `CpuAccurateHeightBackend.sampleGrid` ran chunk by chunk on ONE thread.
- Now chunks are sampled in parallel (each chunk builds its own NoiseChunk, writes disjoint grid indexes; calling thread participates). Up to 8 threads during initial generation; cores/4 when called from RW-Worker/RW-Map/RW-Gen. Disable: `-Droadweaver.parallelAccurate=false`.
- Results should be identical; compare road layout / the "精确量化地形区域已完成" line with the flag on and off if in doubt.
- Also: `gradle-wrapper.properties` -> services.gradle.org; `build-neoforge.cmd` added.

## Addendum 6: structure-prediction diagnostics
- 4e7a6eee log: parallel exact sampling cut EXACT_SAMPLING from ~40 s to ~10 s; initial plan total 87 s -> 33 s.
- `StructureIndexService` now logs `结构预测: predicted=N verified=M byId={...}`; add `-Droadweaver.logStructures=true` for one line per predicted structure (id @ pos).
- Finding: predictions come from structure-set placement + one biome sample; `StructureVerificationService` treats CHUNK_LOAD_NEEDED (chunk not generated yet) as verified, so mods that replace/block structures at generation (NoStructureOverlap, structure-set overlaps) can make a planned "village" end up as something else.

## Addendum 7: only one village in range (33d89f1c log)
- Log: `结构预测: predicted=1 byId={minecraft:village_taiga=1}`, planning range contains only spawn_cabin + 1 village -> the road ends at that village. Default whitelist is only `#minecraft:village`; village mods in this pack (Epic Structures: Villages etc.) use other IDs/tags and are ignored.
- `StructurePredictor.Filters`: whitelist/blacklist entries may now contain `*` globs, e.g. `*village*`.

## Addendum 8: predicted villages that never generated (a704c770 log)
- Log proof: both predicted `minecraft:village_plains` spots were blocked at generation by the NoStructureOverlap mod ("Blocked minecraft:village_plains ... overlaps dungeons_arise:lighthouse" and "... overlaps mvs:medium_oak_lantern"), so the roads led to structures that do not exist.
- `StructureVerificationService.confirmAgainstRealStarts`: after the old biome check, each predicted point's chunk is advanced to `ChunkStatus.STRUCTURE_STARTS` (vanilla `getChunk`) and the real structure starts are read. No valid start passing the whitelist -> prediction dropped (INFO log "结构预测未在真实生成中出现，已丢弃"); a start that passes -> real structure ID is used. Because our check generates the village's start first, a later overlapping structure is blocked instead of the village.
- Disable: `-Droadweaver.confirmStarts=false`. `StructurePredictor.passesFilters` added for this.
- Not covered: structures already cached from earlier scan windows in an existing world.


## Addendum 9
- OpenCL is now **off by default** (`PerformanceConfig.openclEnabled = false`). Players opt in via the config screen; `-Droadweaver.opencl=false` still force-disables it. Existing configs that saved `true` keep `true` until changed.
- `StructureDiscoveryService` logs a one-time list of every discovered structure id, grouped by namespace (`结构 id 清单`), to help write whitelist/blacklist entries.
- Memo2DDensity only wraps the CPU `FastHeightSampler` density; the OpenCL graph compiler does not use it, so re-enabling OpenCL is unaffected.

## Addendum 10
- Default `initialPlanRadiusChunks` lowered 128 -> 64 (the original zh_cn tooltip already recommended 64). Initial planning area is ~4x smaller; farther villages are planned by the existing dynamic planner (`planAroundPlayer`) as the player explores. Existing configs keep their saved value (edit `planning.initialPlanRadiusChunks` in `config/roadweaver.json`).

## Addendum 11
- Dynamic planning throttle: `planAroundPlayer` starts at most one tile at a time and skips while the smoothed server tick interval exceeds 80 ms (`RoadPlanningService.reportTickInterval`, fed from `ServerPlanningHooks.onServerTick`). Skipped tiles are retried on the next check, so nothing is lost.

## Addendum 12 (dynamic planning speed)
1. **Look-ahead planning**: `RoadPlanningService.planAroundPlayer` tracks each player's smoothed movement (once per ~1 s check) and plans the tile 512 blocks ahead of the travel direction first, falling back to the tile under the player. Stationary players / teleports (>256 blocks) get no look-ahead.
2. **Memoization under C2ME**: the `ClassCastException` against C2ME's `IFastCacheLike` is now logged once at INFO ("高度采样记忆化不适用…") instead of a WARN per tile; the original density function is used (C2ME's compiled functions are already optimized). No speed-up is claimed for C2ME packs.
3. **Narrowed coarse sampling** (`CoarseCorridorPlanningAdapter`): coarse terrain is sampled only over the bounding rectangle of the connection endpoints plus a margin `max(640, 0.5 × longest connection)` instead of the whole planning box. After coarse pathing, if any connection found no path, or any coarse path comes within 2 steps of a narrowed (non-box) edge, the planner discards the result and redoes the coarse pass over the full box (log: "粗采样收窄区域不足以容纳路径，回退到完整规划框"). Disable with `-Droadweaver.coarseMargin=0` (always full box). Exact corridor sampling/pathing is unchanged.
   Risk: the restricted optimum could in rare cases differ from the full-box optimum without touching the edge; compare routes with `-Droadweaver.coarseMargin=0` if a road looks off.

## Addendum 13
- **Server-thread stall fix**: `StructureVerificationService.confirmAgainstRealStarts` called `level.getChunk(..., STRUCTURE_STARTS, true)` from RW-Worker threads; vanilla runs that on the server thread and blocks it until the chunk is generated (2–6 s "Can't keep up" right at each dynamic planning round; log timestamps matched the `结构预测` lines to the millisecond). Off the main thread it now submits `getChunkFuture(...)` for all candidates and waits on the worker (90 s timeout; on timeout/failure the candidate is kept). On the main thread (initial plan) behavior is unchanged.
- **Redundant road filter** (`planning/RedundantEdgeFilter`): before terrain planning, a new connection A–C is skipped if A and C are already linked through existing + already-accepted connections by a route ≤ 1.6× the straight-line distance (greedy spanner, shortest first). Fixes parallel duplicate roads produced when later windows' Delaunay/RNG results add edges like A–C next to existing A–B–C. Logs "已跳过 N 条冗余连接". Also reduces exact-sampling work.

## Addendum 14 (lamps)
- New `decoration/base/DecorationSafety.placeAllOrNothing`: used by `LamppostDecoration` and `LanternPostDecoration`. Before placing it requires the support block below to be sturdy (not fluid/leaves) and every footprint cell (pole, lamp, detector, 4 trapdoors) to be inside the build height, writable (`WorldGenLevel.ensureCanWrite`) and free (air/replaceable/leaves, no fluid). After placing it reads every block back; if any is missing it removes the blocks it placed. A failed lamp places nothing (the old fallback lantern is kept only for the original "unsuitable ground" case).
- Limitation: it cannot stop another mod's feature that runs after RoadWeaver from removing lamp blocks later.

## Addendum 15 — shutdown-safe road status, redundant-road flag

- `RoadGenerationService` / `IdleRoadGenerationService`: a road whose generation fails while the server is stopping is now set back to `PLANNED` (retried next session) instead of `FAILED` (never retried). Previously a world save during shutdown could permanently lose a road.
- `-Droadweaver.pruneRedundant=false` disables the redundant-edge filter (default on).
- Not compiled or run in the sandbox (no Minecraft toolchain/network); needs your build and test.

## Addendum 16 — Phase 2, step 1: map backfill yields to server lag

- Audit result: coarse tiles are already single-flight + memory + disk cached (`CoarseTerrainTileCache`), so the earlier "duplicate sampling" note was inaccurate. The RW-Map cost is the backfill sampling the *full* planning box for map display, while the planner samples only a narrowed corridor.
- `RoadPlanningService.ensureTerrainMapTilesAsync`: skips starting a backfill while the smoothed tick interval exceeds 80 ms. The tile is not registered, so it is retried on a later round. Road planning/output is untouched; only when the map image gets filled changes.
- Not compiled in the sandbox.

## Addendum 17 — adaptive initial plan radius

- `RoadPlanningService.initialPlan` / `initialPlanAsync`: before planning, count connectable structures (incl. spawn cabin) in the configured radius. If fewer than 3 (cabin + 2 villages), widen to 1.5× then 128 chunks (±2048 blocks) and re-count, stopping as soon as 3 are found. Worlds with enough nearby villages take the same path and time as before (one cached count).
- Never widens past 128 chunks; skipped if the configured radius is already ≥128. Disable with `-Droadweaver.adaptiveInitial=false`.
- Logs `初始规划半径自适应放宽: A -> B` when it widens. Extra cost only where villages are sparse (prediction + start-check of the extra ring).
- Trigger case: 218c7c7e world had only the cabin within ±1024 blocks of spawn → no roads at creation. Log 42daa264 (3 structures) is unchanged by this.
- Not compiled in the sandbox.

## Addendum 18 — low-memory protection (limited-hardware focus)

Cause (logs 08b1abd3/59f60d3f): two `OutOfMemoryError`s at 4 GB heap, server 32–48 s behind. RoadWeaver's caches are small (coarse tile cache ≈2–3 MB), so no confirmed RoadWeaver leak; this change makes RW stop adding pressure instead of guessing.
- New `runtime/MemoryPressure`: reads old-generation live size after the last GC (not raw usage); "high" at >70% of max heap; cached 2 s.
- While high: dynamic look-ahead planning pauses and map-tile backfill is deferred (both retry later; road output unchanged, roads still generate when you reach them).
- Heap ≤ 4.5 GB: world-gen plan cache 4096→1536 plans, chunk-revision table 8192→3072 (only memory/recompute trade-off; roads identical).
- Perf dump (`-Droadweaver.perf=true`) now prints `heap_used_mb / heap_max_mb / pressure_high`.
- Not compiled in the sandbox.

## Addendum 19 — Phase 2: dynamic-planning duty cycle + queue metrics

- Stable keys: audited — dynamic planning already uses per-tile keys (`PLANNING_TILES`, `SETTLED_TILES`, planned-tile history), so overlapping windows are not re-planned; no change needed.
- Duty cycle: after a dynamic round that took T, the next round waits T×(1/0.35−1) ≈ 1.9×T (capped 30 s). Bounds background CPU on weak machines; look-ahead still runs ahead of the player. Tune/disable with `-Droadweaver.dynDuty=<0..1>` (0 = off). Road output unchanged; only when rounds start.
- Perf dump (`-Droadweaver.perf=true`) adds `dyn_plan_round` timer and counters `dyn_plan_started`, `dyn_skip_backlog`, `dyn_skip_server_busy`, `dyn_skip_memory`, `dyn_skip_duty_cycle` so skip reasons are visible.
- Not changed: retry of FAILED roads (alters output; needs approval). Not compiled in the sandbox.

## Addendum 20 — memory-pressure threshold 70% → 85%

Log 1dd6992d perf dump: `dyn_plan_started=8` vs `dyn_skip_memory=330`, `heap_used_mb=2959 heap_max_mb=3584 pressure_high=true`. The pack's own resident memory sits near 70% of a 3.5 GB heap, so the 70% gate paused dynamic planning almost permanently. Threshold raised to 85% so it only pauses when the heap is genuinely nearly full. Not compiled in the sandbox.

## Addendum 21 — [BRIDGE-PILLARS] full-width pillars, thicker deck, optional arches (EXPERIMENTAL, removable)

Replaces the earlier pillar/arch planning discussion. Applies only to columns where `RoadSupports` already decided the road is elevated over a gap (> 2 blocks, open to the side); ground roads and short embankments are untouched.
- Along the road (segment index `i`, ~1 block each, global per road so chunk borders match): period 12 = 3 pillar segments + 9 empty. A pillar segment fills its whole width (3×7 for a 7-wide road), down to ground or 150 blocks (old limit was 32, and beyond it the road was left floating).
- Deck: 2 extra blocks under the road, same material, only on those elevated columns.
- Arches: REMOVED in Addendum 22 (user decided against them).
- Cost estimate: only over deep gaps; ≈ up to a few thousand block writes per pillar group, ~1–3 ms per chunk slice worst case, no extra memory, no change to road paths.
- Switches: `-Droadweaver.bridgePillars=false` (old posts back), (arch switch removed with the arches).
- Remove completely: delete `worldgen/road/BridgePillars.java` and the lines marked `// [BRIDGE-PILLARS]` in `RoadSupports.java` (5 places) and `SegmentPaver.java` (1 line: drop the `, segmentIndex` argument).
- Not compiled or run in the sandbox. Water bridges (`BridgeSegmentPlanner`) are not affected.

## Addendum 22 — arches removed, pillar weathering

- Arch code and `-Droadweaver.bridgeArches` deleted from `BridgePillars`.
- Weathering of the bridge pillars (deterministic from block coordinates, so identical across chunk borders and reloads): 2×2×2 hole clusters (≈7% of clusters, ~¾ of the cells inside a cluster become air), ≈14% cracked variants (stone bricks→cracked stone bricks, cobblestone→mossy cobblestone, deepslate/nether bricks→cracked), ≈8% mossy stone bricks. Roads in other materials only get holes. The top 6 blocks under the deck and the last 2 blocks above ground are never holed. Switch: `-Droadweaver.bridgeWeathering=false`.
- Cost: one hash per pillar block; negligible next to the block writes. Not compiled in the sandbox.

## Addendum 23 — corridor radius test flag

Measured (log 1dd6992d, dynamic round): coarse sampling ≈8 s, exact corridor sampling ≈12 s, pathing <1 s. Exact sampling scales with corridor area. `-Droadweaver.corridorRadius=<blocks>` (default 64, unchanged behaviour; minimum 16) lets you test e.g. 48 for less sampling. Smaller values restrict how far a road may deviate from the coarse path, so check road placement before keeping it. Not compiled in the sandbox.

## Addendum 24 — adaptive initial radius capped when dynamic planning is on

Log 80adc8e8: world creation took ~2m19s (initial plan 94 s). Widening 64→128 chunks pulled in villages 1.7–2 km from spawn; connecting them made exact corridor sampling take 61 s (vs ~10 s in the 31 s plans before). Those villages are far from where the player stands at creation, and dynamic planning plans them in the background as you explore. Now: if `dynamicPlanEnabled`, widening stops at 96 chunks (override `-Droadweaver.adaptiveMaxRadius=N`); if dynamic planning is off, it still goes to 128 since the initial plan is then the only chance. Not compiled in the sandbox.

## Addendum 25 — background sampling yields while the server stalls

Log 9507efcd: creation took 37 s total (RoadWeaver plan 27 s). In play, a dynamic round near z≈-9400 had 10 villages in range, exact corridor sampling ran ~32 s, and the server thread reported a 23 s stall (plus 5 s and 4.5 s) at the end of it. Cause not proven, but it lines up with the long sampling.
- New `runtime/ServerLoadMonitor` (tick interval + "no tick for 200 ms" detection), fed by `RoadPlanningService.reportTickInterval`.
- `CoarseCorridorPlanningAdapter`: after each exact-sampling batch, background threads (`RW-Worker*`, `RW-Map*`) sleep 100 ms if the server is stalled. The loading-screen initial plan is not affected. Costs: rounds run slower while the game is lagging; the road result is unchanged.
- Not compiled in the sandbox.

## Addendum 26 — real background initial plan (correction)

Log af360834 showed `-Droadweaver.deferInitialPlan=true` still blocked loading (54 s of 65 s). My earlier description was wrong: that flag only postpones the plan until after the spawn search; it still blocks. New: `-Droadweaver.backgroundInitialPlan` (default true). `InitialSpawnPlanning.runInitial` only registers the spawn cabin; the SERVER_STARTED hooks (NeoForge + Fabric) call `InitialGenManager.beginBackground`, which runs `RoadPlanningService.initialPlanAsync` (the dedicated-server path), holds `InitialPlanGate` so dynamic rounds wait, and releases it on completion. `=false` restores the old blocking behaviour. Gap: chunks generated before the plan finishes get no road blocks. Not compiled in the sandbox.

## Addendum 27 — low-memory mode (≤ 3.5 GiB heap)

Log 363552b6 (dedicated, 3 GB heap, 2 cores): four planning rounds at 128-chunk radius, then `OutOfMemoryError` in `Worker-Main` (Dungeons Arise template load) and the player was kicked. The pack alone is close to 3 GB, so RoadWeaver must not add peaks.
CORRECTION (Addendum 28): this overstated the corridor cost. Found in the code: the exact-corridor stage built the sample points (up to 500k `BlockPos` + a `LinkedHashMap`, then a boxed sample map) for ALL connections before pathing and kept every corridor until the end: hundreds of MB transient on a long network.
- New `runtime/LowMemoryMode`: automatic when max heap ≤ 3584 MB; `-Droadweaver.lowMemory=true|false` forces it. Nothing changes on bigger heaps.
- Corridors are processed one connection at a time (positions → sample → path → drop). Progress bar total is estimated (`AccurateCorridorTerrain.estimateColumns`).
- Radius caps: initial plan ≤ 64 chunks, dynamic round ≤ 48 chunks (farther villages are planned later as the player moves).
- Pools: shared ≤ 2, generation ≤ 2, initial ≤ 2, map 1. Map-tile backfill (display only) skipped.
- Smaller caches: coarse tile cache /8, accurate chunk cache 48, column cache 1024, path cache 100k points, worldgen plan cache 512/1024.
- Governor (`MemoryPressure`): "high" at 80 % old-gen live (85 % normally). When high, planning workers call `awaitRoom` (release caches, optional GC hint every 30 s, wait ≤ 8 s per corridor / ≤ 4 s per batch); dynamic rounds are skipped and caches released. `ThreadPoolManager` catches `OutOfMemoryError` in RW tasks and releases caches immediately.
- Limits: RoadWeaver cannot free the pack's own memory; if the pack + chunk generation alone exceed the heap, only a bigger heap or lower view/simulation distance fixes that. Not compiled in the sandbox.

## Addendum 28 — planning anchors (log 749682bd)

Server log: cabin at (1600,256), only village found at (1152,3120), 2864 blocks away. Each round only saw one structure ("共 1 个可连接结构") so no road was ever planned. Causes: (1) my low-memory radius cap (48 chunks = ±768 blocks) means two structures 1000–2000 blocks apart never share a planning rectangle; (2) the planner's max edge length is 2048 blocks, so a 2864-block pair is never linked by design. The OOM in this log happened at 20:19:50 in `Worker-Main` (chunk generation, Dungeons Arise template NBT) ~2 minutes after the last RoadWeaver round: RoadWeaver was idle, so this crash is not caused by it. Corridor sample counts are in fact small (step 8: ~10k columns per connection), so the sequential-corridor change in Addendum 27 saves little.
- New `extendWithAnchors` in `planRectAsync`: for each structure in the rectangle that has no connection yet, pull in the nearest already-known structure outside the rectangle within `-Droadweaver.anchorMaxBlocks` (default 2048, max 3 anchors per round) and enlarge the planning rectangle to include it. Logged as `规划锚点`.
- The planner's max edge length becomes max(2048, anchorMaxBlocks), so `-Droadweaver.anchorMaxBlocks=3200` allows the 2864-block pair above (long road, planned in the background).
- Not compiled in the sandbox.

## Addendum 29 — anchor distance default 4096 (log 6a36b8aa)

New world: cabin (1536,1536) and village (2032,2160) were both seen at creation and the initial plan ran in the background (plan 20:30:11→20:30:25, player joined 20:30:54). The anchor linked the village at (2144,240) to (2032,2160) (~1.9 km). The two later OutOfMemoryErrors are again in `Worker-Main` (Dungeons Arise templates) / a Netty connection (ragdollified), with no RoadWeaver frames. `-Droadweaver.anchorMaxBlocks` now defaults to 4096 (was 2048) so the flag is no longer needed for ~3 km pairs; 0 disables. Not compiled in the sandbox.

## Addendum 30 — Phase 2 measurement + status command (no behaviour change)

- New `planning/PlanCoverageTracker`: each dynamic round registers its rectangle on a 256-block grid and reports how much of it was already covered by earlier rounds (overlap %). This measures the duplicate work left between neighbouring rounds. Metric only: nothing is skipped, so road output is unchanged. (Skipping partially covered rounds could drop structures in the uncovered sliver, so it is deliberately not done.)
- `RoadPlanningService.describeQueue()` is appended to the `[perf]` dump (NeoForge): rounds in flight, settled tiles, rounds/covered cells/overlap %, initial plan state.
- New command `/roadweaver status` (op level 2; added to the existing `roadweaver` command tree in `MapAccessCommand`): initial plan state, in-flight rounds, saved planned tiles, coverage, connection counts by status, skip counters (need `-Droadweaver.perf=true`), shared pool backlog, heap and low-memory mode. Plain text (no lang keys).
- Tests: `PlanCoverageTrackerTest` (5 cases). Anchor/trim/memory-gate logic needs a ServerLevel and is not unit-testable without extracting it first. Not compiled or run in the sandbox.

## Addendum 31 — per-stage timers and sample-source counters (measurement only)

Log 3ee9bda4: 15 dynamic rounds, mean 6.5 s (max 30.6 s), round-area overlap ≈55 %. To find out whether the overlap is really recomputed, the perf dump now has timers `stage_coarse_sample`, `stage_coarse_path`, `stage_exact_sample`, `stage_exact_path` (both the normal and the low-memory corridor path in `CoarseCorridorPlanningAdapter`) and counters `exact_cols_memory_hit / store_hit / fresh` (in `AccurateHeightSampler.samplePositionsInternal`), plus a derived line `exact_columns memory/store/fresh %`. Decision rule: if `fresh` is high and exact sampling dominates the round time, overlap-based dedup is worth building; if most columns come from memory/store, skip it. No behaviour change. Not compiled in the sandbox.

## Addendum 32 — in-game planning progress bar (log 3fd8d6c3)

With the background initial plan the vanilla loading screen is gone before the plan starts, so the loading overlay (`LevelLoadingScreenMixin`) never showed. New `LoadingGenerationOverlayRenderer.renderHud`: a small card (title "Planning roads…" + percent + bar) at the top of the screen while `InitialPlanGate.isRunning()`, hidden with F1 and when `loadingProgressEnabled` is off; idle cost is one volatile read per frame. Registered via `RegisterGuiLayersEvent` (NeoForge) and `HudRenderCallback` (Fabric); new lang key `gui.roadweaver.initgen.hud_title`. Integrated server only (dedicated servers have no shared tracker with the client). Not compiled in the sandbox.

## Addendum 33 — orphan structures are adopted into the next round

Problem (maps, 32 vs 64 runs): a village discovered before its neighbours had no road ever, because later rounds only pull anchors for in-rectangle structures that are themselves unconnected. New `RoadPlanningService.adoptOrphans`: any stored structure with no connection at all (not in any existing connection endpoint), outside the rectangle but within `-Droadweaver.anchorMaxBlocks` (default 4096) of a structure in the round, is added to that round's points (nearest first, max 3), and the rectangle grows to include it. Logged as `规划孤儿`. Endpoints of FAILED connections are not treated as orphans (they have a connection record, and FAILED edges are still never retried). Cost: one extra structure query per round. Not compiled in the sandbox.

## Addendum 34 — progress bar off by default

`ClientConfig.loadingProgressEnabled` now defaults to false (covers the loading-screen card and the in-game "Planning roads..." bar). Existing config files keep their saved value. Set it to true to show the bar.

## Addendum 35 — frontier expansion for dead-end structures (log 4b5ea7f5)

Log: world 1 found one village in the whole ±1024 initial rectangle and every later round only re-saw that same village; world 2 found two villages, both linked to the cabin, and nothing beyond. Not a connection bug: no further structure was inside any rectangle.

New `RoadPlanningService.startFrontierRound`, called from `planAroundPlayer` after all the existing throttles (initial-plan gate, backlog, server-busy, memory, duty cycle). It finds structures with exactly one non-FAILED connection ("dead ends", the cabin included), picks the one nearest a player (≤ 4096 blocks), and plans a rectangle of `-Droadweaver.frontierRadiusBlocks` (default 2048, 0 = off) around it, via the normal `planRectAsync`. A village discovered and connected that way becomes a dead end itself and extends the network further on the next call. Limits: one round at a time (tile rounds wait), 24 rounds per run, each center only once per run, radius capped to 96 chunks in low-memory mode. Trigger is "connection published", not "blocks placed" (blocks are placed at chunk generation anyway). `/roadweaver status` shows the frontier counter. Not compiled in the sandbox.

## Addendum 36 — frontier rounds predict beyond their rectangle (log a8ace9e3)

Log: spawn cabin (1984,1984) and village (1936,1984) 48 blocks apart; a far village at (192,2000) (1744 blocks away) was only planned at 18:05:37, after the player had already walked past a dovecote along the future path, so those chunks were generated before the plan existed and got no road blocks (blue line on the map, nothing in the world). The frontier round at 18:02:40 could not have found it: its rectangle was capped to ±1536 in low-memory mode. `planRectAsync` gets a private overload with `predictMargin`; frontier rounds pass 2048, which only runs structure prediction (13–277 ms in this log) over the wider area, so far structures reach the index and `adoptOrphans`/anchors pull them in (corridor sampling still only covers the rectangle plus the adopted structure). Intended effect: such roads are planned at world start, before the player arrives. Not compiled in the sandbox.

## Addendum 37 — frontier rounds are nearest-first (log 19ce30f2)

Log: frontier rounds took 50–192 s each, adopted up to 3 orphans per round and chained out to ~8000 blocks, with heap at ~3.2 of 3.5 GB. Prediction is cheap (ms); corridor sampling/pathing is what costs. Frontier rounds now: rectangle radius 512 around the dead end (`FRONTIER_RECT_BLOCKS`), prediction margin out to the search distance (`-Droadweaver.frontierRadiusBlocks`, default 4096, capped to 3072 in low-memory mode), and at most 1 orphan (the nearest unconnected structure) per round (`planRectAsync(..., predictMargin, maxOrphans)`). That behaves like the 1000→2000→3000→4000 ring search without repeated rounds: the nearest structure wins and only one corridor is planned. Only dead ends within 3000 blocks of a player are expanded; farther ones stay unmarked and expand when a player gets closer. Normal rounds keep 3 orphans. Not compiled in the sandbox.

## Addendum 38 — retrofit: pave roads into chunks generated before their plan (log a8ace9e3)

Roads were only placed by `PathFeature` while a chunk generates, so a plan that arrived after the player had passed produced a blue line and no road. New `worldgen/road/RoadRetrofitService`:
- `PathFeature.place` now delegates to `placeChunk(world, server, chunkPos, random)` which also records the chunk in an "applied" set (persisted at `data/roadweaver/persistence/retrofit/<dim>/applied_chunks.bin`).
- Triggers: `RoadChangeNotifier.onChunksChanged` (new road data) and the chunk-load hook (`ChunkEvent.Load` / `CHUNK_LOAD`). A chunk with a non-empty road plan that is not in the applied set was generated without the plan and gets queued.
- Runs on the server thread in `tick` with a 3 ms budget. A chunk is only processed when it and all 8 neighbours are loaded (road width and decorations cross chunk borders; writing into an unloaded neighbour would force synchronous generation). Chunks missing neighbours are retried every 40 ticks, up to 12 times, and again on the next load event.
- Uses `ServerLevel` as the `WorldGenLevel`, a per-chunk seeded `RandomSource`, then `SignTextService.onChunkReady`.
- New worlds only: `init(level, newWorld)` enables it when the world had no road data at server start (`shouldRunInitialGeneration`); a world without the marker file is treated as legacy and retrofit is off for it, because there is no record of which chunks already have roads. `-Droadweaver.retrofit=false` turns it off. `/roadweaver status` shows a `retrofit:` line.
- Limits: surface paving, bridges and decorations only; the terrain density carve that happens during generation cannot be redone; a road added later across a chunk that already has a road is not re-applied. Not compiled in the sandbox.

## Addendum 39 — `/roadweaver here` diagnostic, retrofit checks the plan before the neighbours (log 999c45fc)

Log: frontier rounds now take 9–34 s each (was 50–192 s). `retrofit: on, applied chunks=0, queued=0, waiting=13` at the one status call. Retrofit `process` now looks up the (cached) chunk plan first and only then requires the 3×3 neighbourhood, so ordinary road-free chunks no longer pile up in `waiting`. New `/roadweaver here` (op level 2): prints the player's chunk state (applied/queued/waiting) and a 9×9 map around it: `R` = road plan, applied; `r` = road plan, NOT applied (a cut road); `.` = no plan; `_` = not loaded. Intended for the cut-road report at ~1191,94,520. Not compiled in the sandbox.

## Addendum 40 — `/roadweaver here` also reports structure avoidance (cut-road report)

`/roadweaver here` at the cut (1191,94,520): the 9×9 map showed all `R` (plan present and applied), so the cut is not a missing retrofit. `StructureAvoidanceService.shouldAvoid` skips every road block inside any structure-piece bounding box at or above sea level, and the boxes are bigger than the visible structure; it also returns false while its per-chunk cache is not ready, so the same road can pierce a structure one time and be cut around it another. The command now prints, per slice in the chunk: segments in the chunk, how many are avoided by a structure, and the middle segment's surface Y, planned Y and the blocks there. Run it twice (the first call may only trigger the cache preload). Not compiled in the sandbox.

## Addendum 41 — `/roadweaver here` also reports bridge/skip flags

At the cut (chunk 75,31, mid segment 306 @1211,505): plan present, applied, 0 segments avoided by structure, surfaceY=67, plannedY=67, top block grass_block, air at plannedY, i.e. no road blocks although the segment is planned and the chunk is marked applied. Remaining suspects inside `PathFeature.processRoadSlice`: the segment lies in a BRIDGE span (planned from sampled water while the real surface is land, or a bridge that places nothing), or in `skipSegments` (bridge longer than `bridgeMaxLengthBlocks`). The command now prints bridge/skipped segment counts, span count and `bridgeEnabled` for the chunk. Not compiled in the sandbox.

## Addendum 42 — `/roadweaver repave` (diagnostic)

Second `/roadweaver here` at the cut: now `slices=2` (earlier `slices=1`) with segments 293 @1211,508 and 252 @1211,507, both with bridge=0, skipped=0, avoided=0, surfaceY=planned Y=67, grass on top, air at planned Y: two roads cross here and neither has blocks at its middle, although the chunk is marked applied. Two things follow: (a) the plan for the chunk changed after it was marked applied (a later road is never re-applied), (b) the roads that were in the plan also left nothing. `/roadweaver repave` (op) re-runs `PathFeature.placeChunk` on the player's chunk ignoring the applied marker (needs the 3×3 chunks loaded) and prints how many of the 256 surface columns changed. Road appears after repave → the earlier placement did not take effect or was against an older plan; no change → the paving logic itself skips these segments. Not compiled in the sandbox.

## Addendum 43 — retrofit tracks roads per chunk and heals missing surfaces (repave result)

`/roadweaver repave` at the cut changed 86 of 256 surface columns and the road appeared, so the road data and paving logic are fine; the chunk was just recorded as applied without the road being there. Two causes covered: (1) a road planned after the chunk was marked (two roads crossing at a village; `slices` went 1 → 2) was never applied; (2) a road recorded as applied whose surface is missing. Changes: the record is now chunk → set of road identities (`RoadRetrofitService.roadKey`: owners, width, first middle, segment count), persisted in `retrofit/applied_roads.bin` (magic `RWR2`; the earlier `applied_chunks.bin` is ignored). `PathFeature.placeChunk(..., Predicate<RoadChunkSlice>)` paves only the selected roads and records exactly those. On chunk load or road-data change, `process` repaves roads that are unrecorded, or recorded but `looksMissing` (type-0 roads only: ≥2 sampled non-bridge, non-avoided middle points whose top block is not a road material or slab; once per run per chunk and road, so a false positive cannot repave in a loop). `/roadweaver here` map: `R` all roads recorded, `r` unrecorded road, `M` recorded but surface missing. `/roadweaver status` shows repaved and heal counts. Not compiled in the sandbox.

## Addendum 44 — retrofit no longer gives up on chunks whose neighbours load later

Status/`here` from a test at -1710,70,-672: `retrofit: on, recorded=14, repaved=4, heals=0`, frontier 10/24, connections completed=2 generating=1 failed=0, heap 2683/3584 MB. `/roadweaver here` showed many `r` chunks (road plan, not recorded) around the player, including the player's own chunk (recorded roads=0, queued=false, waiting=0). Cause: `process` retried a chunk whose 3×3 neighbourhood was not loaded at most 12 times (~24 s) and then dropped it; once the player walked closer the neighbours loaded, but nothing re-queued the already-loaded chunk. Now a chunk stays in `waiting` (cap 2048) and is retried every 40 ticks until it is paved, has no plan, or unloads (a later load event re-queues it). Not compiled in the sandbox.

## Addendum 45 — retrofit outcome counters in `/roadweaver status`

Second test (same world, chunk -107,-42): recorded roads 0 → 3 and the mid segment's top block is `packed_mud`, so the retrofit did act on that chunk, but the 9×9 map still shows many `r` chunks (road plan, not recorded) with every chunk loaded, and one `M`. To see why chunks are not being processed, `statusLines` now reports `checked`, `unloaded`, `no-plan`, `all-recorded` and `neighbours-missing` outcome counts. Not compiled in the sandbox.

## Addendum 46 — world shutdown no longer turns planned roads into FAILED (log ddd8d135)

Log: 6 ms before "Stopping server" two RW-Gen tasks threw `IllegalStateException: Accurate height sampler is closed` ((3120,2096)→(3984,4864) and →(3968,32)). `serverStopping(level)` was not yet true, so they were recorded FAILED, and FAILED connections are never retried: those roads were lost for good. `generateTask` now recognises a closed-sampler failure (cause chain), logs `道路生成因世界关闭而中止，下次启动继续` instead of a warning, and flags it in a thread-local (`consumeShutdownAbort`); `RoadGenerationService.safeGenerate` and `IdleRoadGenerationService` then set the status back to PLANNED so the next start generates them. `InitialGenManager` still counts a false result as failed (only used for its progress counters). Not compiled in the sandbox.

## Addendum 47 — retrofit verified in play; `looksMissing` reads blocks at the planned height

Test (same world, build with Addenda 44–46): `/roadweaver here` map almost entirely `R` (one `M`, no `r`), `recorded=85, repaved=46, heals=0, checked=417 [no-plan=158 all-recorded=5 neighbours-missing=208]`, connections completed=10 failed=0, waiting=4, heap 2156/3584 MB. The remaining `M` was at (-1700,-675): surfaceY=82, plannedY=68, top=stripped_spruce, i.e. a structure above the road, so the heightmap-based check misread it as a missing road. `looksMissing` now looks at the blocks between plannedY-2 and plannedY (from `RoadData.targetY`) instead of the heightmap top; the heightmap is only a fallback when no planned height exists. Not compiled in the sandbox.

## Addendum 48 — Road reuse (cooperative planning)
- `PathTerrainField.onExistingRoad` (default false) + `PathfindingHelper.reuseAdjust`: all four pathfinders multiply a step's cost by 0.35 (`-Droadweaver.roadReuseFactor`) on cells already covered by a road.
- `RoadReuseSet` (4-block cells, ±1 band): stored roads in the planning bounds + every path finished earlier in the same round. Separate sets for coarse and exact stages so a road never discounts its own coarse line.
- Connections in a round are planned shortest-first (backbone first). No extra searches; one set lookup per step.
- Log: `road reuse (coarse|exact): stored roads=…, in-round paths=…, cells=…, discounted steps=…`. Disable: `-Droadweaver.roadReuse=false`.
- Not compiled in the sandbox (no Gradle network); build locally.

## Addendum 49 — (withdrawn) decoration structure check reverted at user's request.

## Addendum 50 — [Lite] config group: cabin road gap + dotted trail (NOT compiled in sandbox)
- New `LiteConfig` (config key `lite`), shown as the **[Lite]** category in the Cloth config screen (NeoForge + Fabric) with en/zh lang. Everything not in original RoadWeaver goes here.
- `cabinRoadGap` (0–48, default **0 = original behaviour**, no extra work). >0: `CabinGap.split` (called from `Road.generateRoad`) cuts the road where it comes within the gap of the spawn cabin and stores the removed stretch as a tiny type-3 "trail" RoadData (width 1, no owners, so snapping/reuse ignore it).
- `RoadChunkPlanCompiler`: type-3 roads emit slices only (no terrain stamp). `PathFeature` -> `CabinTrailPlacer`: one block every `cabinTrailSpacing` (3–16, default 7) blocks of path length, surface only (OCEAN_FLOOR_WG), skips water/structure boxes/non-sturdy ground, never changes terrain.
- `cabinTrailBlocks` (default dirt_path, coarse_dirt); unknown IDs ignored, empty list = defaults. Tooltip carries the "slightly longer loading" heads-up. Applies to newly planned roads only.
- Flower/native-vegetation trail deliberately not built (would require guessing on modded biomes). Lamp fix withdrawn (Addendum 49).

## Addendum 51 — Cabin config GUI cleanup
- Category renamed from "[Lite]" to **Cabin Road** (new rule: groups are named for what they do). Sliders replaced by min/max-checked int fields like the rest of the screen; tooltips shortened and split into lines (warning on its own line); labels carry units. Lang en/zh updated.

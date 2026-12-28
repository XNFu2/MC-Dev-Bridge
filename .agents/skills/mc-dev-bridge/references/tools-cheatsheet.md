# MC Dev Bridge 0.2.1 tool arguments

Match the live version and catalog first. See [0.1.x compatibility](playbooks.md#legacy) for older instances. The payloads below go in `-Body` or `-BodyFile` with CLI `check`. Inspect `outcome` and read the original envelope under `response`. For direct MCP read `result.structuredContent`.

Use a single JSON object per call. MCP accepts the underscore alias (`world_assert`) and REST accepts the canonical name (`world.assert`). Check both the envelope and the tool-specific result. In a long tick test include a wall-clock `timeoutMs` up to 300000.

## Observe

### `runtime.info`

```json
{"includeMods":false}
```

Check `bridge.serverAvailable`, `bridge.clientAvailable`, `bridge.enableWriteTools`, `bridge.enableEval`, `jvm`, `modCount` and, in a world, `server.tps` and `server.mspt`.

### `world.inspect`

```json
{"positions":[[0,70,0],[1,70,0]],"fields":["blockState","blockEntity"]}
```

Use `pos` for a single result, `positions` for 1–64 results in `data.blocks`. The default dimension is `minecraft:overworld`. Require `chunkLoaded:true` before interpreting any fields. `fields` defaults to all four groups, including `nbt` and `capabilities`. Legacy `includeNbt:false` and `includeCapabilities:false` still suppress their groups. Select `nbtFormat` from `json`, `snbt` or `both`.

```json
{"pos":[0,70,0],"fields":["capabilities"],"capabilities":["item"],"sides":[null,"north"],"slotOffset":0,"slotLimit":16,"skipEmptySlots":true}
```

Choose from `energy`, `fluid`, `item` and the six faces plus unsided `null`. Read `capabilities["null"].item.nextSlotOffset` for continuation on that handler. Physical slots are paged before filtering empties. An empty page can still have a successor. Omit `slotLimit` for all remaining slots or specify 1–1024.

### `world.assert`

```json
{"check":"blocks_match","blocks":[{"pos":[0,70,0],"id":"minecraft:barrel","properties":{"facing":"north"}},{"pos":[1,70,0],"properties":{"face":"wall"}}]}
```

Check `data.passed` and `mismatches`. Each of 1–64 entries needs `pos` and a condition on `id`, `properties` or exact `blockEntityClass`. For single positions use a live check from `scenario.run` below. Add `timeoutTicks` for repeated checks, otherwise it checks once. Missing capability and unloaded position both fail.

```json
{"check":"item_count_min","item":"minecraft:iron_ingot","pos":[0,70,0],"side":null,"expected":3,"timeoutTicks":200,"intervalTicks":4}
```

### `registry.query`

```json
{"type":"recipe","namespace":"minecraft","output":"stick","offset":0,"limit":10}
```

Supported types are `item`, `block`, `fluid`, `tag`, `recipe` and `loot_table`. Use `query` for a substring. Recipes also accept `recipeType` and `output`. For tags `includeEntries:true` previews up to 32 members. Inspect `membersTruncated` and use `member` to verify membership across the entire tag.

### `registry.batch`

```json
{"type":"tag","registry":"item","ids":["minecraft:logs","minecraft:planks"],"member":"minecraft:oak_log"}
```

Check 1–256 IDs in order. Accepts all query types plus `entity_type`. `missing` and `allFound` concern ID existence. For tags also check `memberExists` and `entries[].containsMember`. `registry` can be `item` (default), `block`, `fluid` or `entity_type`.

### `recipe.inspect`

```json
{"id":"minecraft:stick","maxInputs":32,"maxAlternatives":8}
```

Use the exact recipe ID. Limits are 64 ingredient positions and 32 alternatives per position. Check `ingredientsAvailable`, `ingredientsTruncated`, `resultAvailable` and slot-level `available` and `alternativesTruncated`. Dynamic recipes may not expose a static result.

### `logs.summary` and `logs.query`

Start with `logs.summary` for repeated messages by level, logger and message.

```json
{"minLevel":"WARN","sampleLimit":500,"limit":20}
```

Check `historyLost`, `sampleTruncated` and `groupsTruncated`. For entries and stacks, call `logs.query`.

```json
{"minLevel":"WARN","keyword":"exception","regex":false,"afterSeq":0,"order":"oldest","limit":50}
```

Use `order:"oldest"` for incremental reads with unchanged filters. Pass `nextAfterSeq` as the next `afterSeq`. Continue while `hasMore` and reset on process restart. Default `latest` selects the newest page. Both tools accept `loggerPrefix` and `sinceEpochMs`. The independent warning ring defaults to 4000 entries and can evict older warnings. Check `historyLost` before asserting complete history.

### `client.state`, `client.worlds` and `client.wait`

Use `{}` for state or saves. State includes `fps`, `inWorld`, `isPaused`, window size, `guiScale`, `hideGui`, active `screen`, `player` and `hitResult` when available. Saves include `levelId`, `levelName`, `currentLevelId` and session state.

```json
{"inWorld":true,"screenClass":"none","dimension":"minecraft:overworld","stableFrames":3,"waitTimeoutMs":10000}
```

The wait requires all submitted conditions. Use a full or short screen class name or `none`. Optional player pose uses `pos`, `yaw`, `pitch`, `positionTolerance` (0.1), `angleTolerance` (1 degree). `stableMs` and `stableFrames` can be combined. Check `matched` and `waitedMs`.

### `client.screenshot`

Both screenshot tools require `bridge.enableScreenshots` in the runtime response. The TOML key is `security.enableScreenshots`.

```json
{"fileName":"check.png","inlineBase64":false}
```

`path`, `width`, `height` and `sizeBytes` are enough for local processing. Set `inlineBase64:true` for REST `imageBase64` with `mimeType` or MCP `content[type=image]`. Use unique names to avoid overwriting images.

## Actions and regression tests

These require `enableWriteTools=true`. Use a dedicated test area and verify the active world.

### `client.join_world` and `client.leave_world`

```json
{"world":"mc_dev_bridge_qa_flat","waitForReady":true,"autoConfirmExperimental":false,"leaveCurrentIfNeeded":false}
```

Join with exactly one of `world` or `serverAddress`. Optional `serverName` labels the remote server. A multiplayer connection also needs `enableMultiplayerJoin`. Version 0.2.1 defaults to `autoConfirmExperimental:false`. Check the screen on `CONFIRMATION_REQUIRED`. Default join wait is 90000 ms. To leave, send `{"waitForTitle":true,"waitTimeoutMs":30000}`. Always verify the resulting state.

### `client.capture_views`

```json
{"views":[{"fileName":"north.png","yaw":180,"pitch":20},{"fileName":"south.png","yaw":0,"pitch":20}],"hideGui":true,"stableMs":250,"stableFrames":2,"waitTimeoutMs":60000}
```

This moves the actual local player. Private singleplayer only, permission level 2, flying in creative mode or spectating, no GUI, no pause. Use 1–32 views with unique names, yaw and pitch. Optional `pos` is the feet position in loaded chunks. Omission uses the starting position. Check `restored` and `views`. After an error verify the pose, HUD and any files already saved.

### `world.set_blocks`

```json
{"requireLoaded":true,"blocks":[{"pos":[0,70,0],"state":"minecraft:barrel[facing=north]"}],"fill":{"from":[1,70,0],"to":[2,70,0],"state":"minecraft:stone"}}
```

Use `blocks` or `fill` or both. Keep `requireLoaded:true`. For unloaded chunks, `fill` can return 400 and `blocks` can return HTTP 200 with per-entry `errors`. Check `placed` and `errors` before proceeding.

### `structure.grab` and `structure.place`

Save a local template.

```json
{"from":[0,70,0],"to":[2,70,0],"name":"test_rig","includeEntities":false}
```

Place a template in a verified empty area. Set `source` to `template_manager` for registered IDs.

```json
{"origin":[10,70,0],"name":"test_rig","source":"file","rotation":"CLOCKWISE_90","mirror":"NONE"}
```

### `cap.mutate`

```json
{"pos":[0,70,0],"side":null,"kind":"item","op":"insert","payload":{"item":{"id":"minecraft:diamond_sword","count":1,"components":{"minecraft:damage":12}}}}
```

```json
{"pos":[2,70,0],"side":"up","kind":"energy","op":"receive","payload":{"amount":256,"simulate":true}}
```

```json
{"pos":[4,70,0],"side":"north","kind":"fluid","op":"fill","payload":{"fluid":{"id":"minecraft:water","amount":1000}}}
```

Operations include `get` for any kind, `receive`/`extract` for energy, `fill`/`drain` for fluids, and `insert`/`extract`/`set_slot`/`clear` for items. Check actual amounts.

<a id="fake-player"></a>
### `interact.fake_player`

```json
{"pos":[2,70,0],"side":"north","hand":"main","item":{"id":"immersiveengineering:hammer","count":1},"action":"auto","sneaking":false}
```

Check `chainTrace`, `interactionResult` and the target's immediate `before` and `after`. Other actions include `use_on_first`, `use_item_on`, `use_without_item`, `use_on`, `attack`.

### `command.run`

```json
{"command":"time query daytime","permissionLevel":2}
```

Both direct commands and scenario command steps require `enableCommandTool`. The default permission level is the lower of 2 and `maxCommandPermissionLevel`. Check `permissionLevel`, `succeeded`, `returnValue`, `messages` and `errorMessages`.

### `scenario.run`

```json
{"name":"fixture","failFast":true,"report":"failures","steps":[{"type":"wait_until","check":"blocks_match","blocks":[{"pos":[0,70,0],"id":"minecraft:barrel"}],"timeoutTicks":80,"intervalTicks":2},{"type":"assert","check":"no_errors"}]}
```

- A plan accepts 1–512 steps. The server checks every command permission before starting the plan.
- Steps include `set_blocks`, `structure_place`, `cap_mutate`, `interact_fake_player` (`interact`), `command`, `wait_ticks`, `snapshot`, `assert`, `wait_until`.
- Live checks include `blocks_match`, `block_is`, `block_not`, `has_block_entity`, `energy_equals`, `energy_min`, `energy_max`, `fluid_min`, `fluid_equals`, `item_count_min`, `nbt_contains`.
- `wait_until` takes a live check. Defaults are `timeoutTicks:100` and `intervalTicks:1`, both in 1–6000. Only immediate `assert` steps support earlier snapshots and `diff_changed`, `no_errors` or `no_warnings`.
- Require `data.status=="PASS"`. `executionOk` means the step returned normally. `ok` includes its business result. With `report:"failures"`, read failed checks in `assertions` by `stepIndex`. `failFast:true` skips later normal steps on failure. Steps marked `always:true` survive fail-fast, but cancellation or outer timeout can still prevent cleanup.

## Reflection and live code

### `reflect.inspect` (READ)

```json
{"className":"net.minecraft.server.MinecraftServer","memberFilter":"getRecipeManager"}
```

Normal signature lookup loads without initialization. Reading static values with `includeStaticValues:true` requires `enableStaticFieldReads` and can trigger initialization. Search with `{"packagePrefix":"net.minecraft.server","search":"MinecraftServer","limit":10}`. Check `cacheHit` and `truncated`. Use `refresh:true` after development directory changes.

### `eval.java` and `eval.js` (EVAL)

Use only when temporarily enabled. Java requires a JDK compiler. Keep code and imports stable and pass changes through `ctx.args()`.

```json
{"side":"server","args":{"ticks":3},"code":"return ctx.waitTicks(ctx.args().get(\"ticks\").getAsInt());"}
```

A successful Java return includes `result`, `compiled`, `cacheHit`, `compileShared`, `compileMs`, `compilePhaseMs` and `async`. Inspect `error.details.errors` and `numberedSource` on compiler failure. `EvalContext` also exposes `server()`, `overworld()`, `level(dim)`, `client()`, `scheduler()` and `logger()`.

Rhino JS exposes `ctx`, `server` and `args`. On Rhino 2101.x some zero-argument getters are properties.

```json
{"side":"server","args":{"name":"qa"},"code":"args.name + ':' + ctx.server().overworld().dimension.location()"}
```

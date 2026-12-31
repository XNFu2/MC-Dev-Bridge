# MC Dev Bridge 0.3.1

English | [简体中文](README.zh-CN.md)

**Mostly developed by AI.** [XNFu](https://github.com/XNFu2) handles requirements review and real-world usage feedback, and [gao918929](https://github.com/gao918929) provides ChatGPT 6.3 Astra usage quota support. Original code and documentation are licensed under the [MIT License](LICENSE); third-party dependencies follow their respective license terms.

MC Dev Bridge exposes local development and regression-testing interfaces for **Minecraft 1.21.1 / NeoForge 21.1.268**. AI agents and scripts can inspect worlds, run scenarios, diagnose errors, and capture client screenshots over MCP Streamable HTTP (`/mcp`) or REST JSON (`/api/*`) on a single port.

The mod builds with Java 21 and targets runtimes including Java 25 / ZGC. Its HTTP server uses the JDK's built-in `HttpServer`, with no Node.js, Mixins, or modpack dependency required. Rhino is used only for the optional `eval.js` tool.

[API Reference](docs/API_REFERENCE.md) · [Agent Skill](.agents/skills/mc-dev-bridge/SKILL.md) · [JSON Cheatsheet](.agents/skills/mc-dev-bridge/references/tools-cheatsheet.md) · [Architecture](docs/ARCHITECTURE.md)

## Build & Run

Install **JDK 21** and **Gradle 9.2.1**, then run the following from the project root. The first build requires network access to download dependencies; add `--offline` once cached.

```powershell
gradle test build --no-daemon
```

The public repository omits the Gradle Wrapper. Generate it locally if needed:

```powershell
gradle wrapper --gradle-version 9.2.1 --distribution-type bin
```

Afterward, use `.\gradlew.bat` on Windows or `./gradlew` on Linux and macOS in place of `gradle`.

The bridge artifact is written to `build/libs/mc_dev_bridge-0.3.1.jar`. For manual installation, place a single JAR in your target NeoForge test instance's `mods/` folder. Building never deploys automatically into a modpack. To launch a dev client, run `gradle runClient`. Preserve the IDE run configs under `build/moddev/`—avoid running `clean` or deleting that directory. Use `gradle build --rerun-tasks` for a forced recompile.

For multiplayer test servers, follow the [OP Data Sync Guide](docs/SERVER_DATA_EDITING_PROPOSAL.md) using `build/distributions/mc_dev_bridge-0.3.1-data-kit.zip`. Install only the slim receiver under `server/` on the server (plus the companion adapter script if using KubeJS), and use `client/` on the author client. Supports `/dbdata check`, `apply`, `status`, and `undo`, keeping the current and previous revision per save.

Once started, Bridge listens only on `127.0.0.1`, defaulting to port `25580` with automatic fallback on conflict. Check `<gameDir>/mc_dev_bridge/discovery.json` for the actual address. Only the instance discovery file contains the random Bearer token—keep it private. `~/.mc_dev_bridge/instances/<pid>.json` stores discovery metadata only.

## Connecting to a Test Instance

The PowerShell 7 snippet below connects from the project root to a running local dev instance. Replace `$gameDir` for other instances (PrismLauncher typically uses the instance's `minecraft` directory). An explicit directory that cannot be matched fails loudly.

```powershell
$gameDir = (Resolve-Path ./run).Path
$cli = './.agents/skills/mc-dev-bridge/scripts/bridge_cli.ps1'
$target = & $cli preflight -GameDir $gameDir | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw $target.reason }
$target.tools
& $cli check logs.query -GameDir $gameDir -ExpectedPid $target.pid -Body '{"minLevel":"WARN","limit":5}'
```

MCP clients can read `mcpUrl` from the discovery file and supply Bearer authentication. `tools/list` exposes underscore aliases while tool calls also accept dot notation. Dedicated servers register 18 tools; clients register 25. While connected to a remote server, a client-side Bridge cannot directly read or write the remote world.

**Starting in `0.2.1`, new configs default to read-only.** In `config/mc_dev_bridge-common.toml`, `bridge.enableBridge=true` while `bridge.enableWriteTools` and `bridge.enableEval` default to `false`. Upgrades preserve existing TOML values—double-check instances that may have enabled writes previously. Commands, screenshots, remote server connections, and static field reads each have dedicated toggles; see the [Security & Upgrade Checklist](docs/SECURITY_021.md).

Permission level 2 can view `/devbridge status`. Management commands are restricted to the server console or an authorized single-player owner; tokens cannot be copied from chat. Reconnect and re-verify state after changing permissions or rotating tokens. Operations already in flight do not roll back automatically.

## Reducing Round-Trips

| Task | Recommendation |
| --- | --- |
| Inspect blocks and machines | `world.inspect` reads up to 64 positions at once; filter with `fields` and `slotLimit`. Use read-only `world.assert` when you only care whether expectations match. |
| Check tags or recipes | `registry.batch` checks up to 256 IDs per call; `recipe.inspect` returns inputs, candidates, and outputs for a single recipe. |
| Wait for machine output | Use `wait_until` inside `scenario.run` with `report:"failures"` to return only failure details. For pure reads, pass `timeoutTicks` to `world.assert`. |
| Investigate repeated errors | Start with `logs.summary`, then filter stack traces or follow-up lines with `logs.query`. |
| Verify visuals | Use `client.wait` for UI stability, `client.screenshot` for a single shot, and `client.capture_views` to move the player and capture batches in a private single-player test save. |

**Check both transport and business status.** HTTP 200 and outer `ok=true` can still carry `data.passed=false`, `data.status="FAIL"`, command failures, or placement errors. Timeouts do not roll back completed writes—test in an isolated world and inspect state before retrying.

## Agent & Test Scripts

- Prefer `preflight` and `check` for single operations: the former verifies target identity and available tools, while the latter defaults to read-only and distinguishes business failures, preflight rejections, and unconfirmed outcomes. See the [Agent Guide & Exit Codes](docs/API_REFERENCE.md#agent).
- Copy the entire [Skill](.agents/skills/mc-dev-bridge/SKILL.md) directory into compatible agent workspaces, keeping `scripts/bridge_cli.ps1` and `scripts/McDevBridge.psm1` together.
- See [Playbooks](.agents/skills/mc-dev-bridge/references/playbooks.md) for reusing PowerShell sessions, checking saves, executing scenarios, and cleaning up.
- The [optional Kotlin DSL](examples/kotlin-dsl/README.md) generates `scenario.run` JSON outside the game. Once the Gradle Wrapper and dependency cache are prepared, run `pwsh -NoProfile -File .\examples\kotlin-dsl\verify.ps1` to compile and validate offline. Generated files do not connect to the game, and the mod does not require the Kotlin runtime or dynamic execution. Submitting scenarios requires write permission.

## Contributors

- [XNFu](https://github.com/XNFu2) — Requirements review and real-world usage feedback.
- [gao918929](https://github.com/gao918929) — ChatGPT 6.3 Astra usage quota support.

# MC Dev Bridge 0.3.1

[English](README.md) | 简体中文

本项目主要由 AI 完成，[XNFu](https://github.com/XNFu2) 负责需求评审与实际使用反馈，[gao918929](https://github.com/gao918929) 提供 ChatGPT 6.3 Astra 使用额度支持。项目自有代码和文档采用 [MIT 许可证](LICENSE)，第三方依赖遵循各自的许可条款。

MC Dev Bridge 为 **Minecraft 1.21.1 / NeoForge 21.1.268** 提供本地开发与回归测试接口。AI Agent 和脚本可通过同一个端口的 MCP Streamable HTTP（`/mcp`）或 REST JSON（`/api/*`）检查世界、执行场景、定位异常和拍摄客户端画面。

模组使用 Java 21 构建，目标运行环境包括 Java 25 / ZGC。HTTP 服务使用 JDK 内置的 `HttpServer`，无需 Node.js、Mixin 或指定整合包。Rhino 仅用于可选的 `eval.js`。

[API 与接入手册](docs/API_REFERENCE.md) · [Agent Skill](.agents/skills/mc-dev-bridge/SKILL.md) · [JSON 速查表](.agents/skills/mc-dev-bridge/references/tools-cheatsheet.md) · [架构说明](docs/ARCHITECTURE.md)

## 构建与启动

安装 **JDK 21** 和 **Gradle 9.2.1**，在项目根目录运行以下命令。首次构建需要联网下载依赖，缓存齐全后可加 `--offline`。

```powershell
gradle test build --no-daemon
```

公开仓库不附带 Gradle Wrapper。如需使用，可在本地生成。

```powershell
gradle wrapper --gradle-version 9.2.1 --distribution-type bin
```

生成后，Windows 可用 `.\gradlew.bat`，Linux 和 macOS 可用 `./gradlew` 代替 `gradle`。

开发桥产物为 `build/libs/mc_dev_bridge-0.3.1.jar`。手动安装时，将单份 JAR 放入目标 NeoForge 测试实例的 `mods/`。构建不会自动部署到整合包。如需启动开发客户端，运行 `gradle runClient`。请保留 `build/moddev/` 下的 IDE 运行配置，避免执行 `clean` 或删除该目录。强制重编译请用 `gradle build --rerun-tasks`。

联机测试服请按[OP 数据同步手册](docs/SERVER_DATA_EDITING_PROPOSAL.md)使用 `build/distributions/mc_dev_bridge-0.3.1-data-kit.zip`。服务端只装 `server/` 中的精简接收端，使用 KubeJS 时另装同目录下的适配脚本。作者客户端使用 `client/`。支持 `/dbdata check`、`apply`、`status`、`undo`，每个存档保留当前版和上一版。

启动后，Bridge 仅监听 `127.0.0.1`，默认端口 `25580`，冲突时可自动回退。以 `<gameDir>/mc_dev_bridge/discovery.json` 中的实际地址为准。只有实例发现文件含随机 Bearer Token，须保持私密。新版在 `~/.mc_dev_bridge/instances/<pid>.json` 中仅保留定位元数据。

## 连接测试实例

下面的 PowerShell 7 命令从项目根目录调用已启动的本地开发实例。其他实例需替换 `$gameDir`，PrismLauncher 一般使用实例下的 `minecraft` 目录。显式指定目录后，找不到该实例会报错。

```powershell
$gameDir = (Resolve-Path ./run).Path
$cli = './.agents/skills/mc-dev-bridge/scripts/bridge_cli.ps1'
$target = & $cli preflight -GameDir $gameDir | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw $target.reason }
$target.tools
& $cli check logs.query -GameDir $gameDir -ExpectedPid $target.pid -Body '{"minLevel":"WARN","limit":5}'
```

MCP 客户端可从发现文件读取 `mcpUrl` 并设置 Bearer 鉴权。`tools/list` 使用下划线别名，调用时也接受点号名。专用服务端注册 18 个工具，客户端增至 25 个。连接远程服务器时，客户端上的 Bridge 不能直接读写远端世界。

**从 0.2.1 起，新配置默认只读。** `config/mc_dev_bridge-common.toml` 中 `bridge.enableBridge=true`，`bridge.enableWriteTools` 与 `bridge.enableEval` 默认关闭。升级沿用已有 TOML 的值，尤其应核对旧版可能已开启的写入。命令、截图、连接多人服务器和读取静态字段值有独立开关，见[安全说明与升级清单](docs/SECURITY_021.md)。

权限等级 2 可以查看 `/devbridge status`。管理命令限定服务器控制台或有权限的单人世界所有者，聊天中无法复制令牌。授权范围改变或手动轮换后，重新连接并复核现场。已开始的操作不会自动回滚。

## 怎样减少重复调用

| 任务 | 建议 |
|---|---|
| 核对方块与机器 | `world.inspect` 一次读取最多 64 个位置，用 `fields` 选字段、`slotLimit` 限制槽位。只关心是否符合预期时用只读 `world.assert` |
| 查标签或配方 | `registry.batch` 一次核对最多 256 个 ID，`recipe.inspect` 获取单个配方的原料、候选和结果 |
| 等机器产出 | 在 `scenario.run` 中用 `wait_until` 等条件成立，`report:"failures"` 仅返回失败明细。纯读取可给 `world.assert` 设置 `timeoutTicks` |
| 查重复异常 | 先看 `logs.summary`，再用 `logs.query` 筛选堆栈或读取后续日志 |
| 验收画面 | `client.wait` 等界面稳定，`client.screenshot` 保存单张，`client.capture_views` 在私有单人测试存档中移动实际玩家并批量拍摄 |

**判断结果时同时检查工具与业务状态。** HTTP 200 和外层 `ok=true` 仍可能伴随 `data.passed=false`、`data.status="FAIL"`、命令失败或放置错误。超时不会回滚已经完成的写入。请在隔离测试世界验证，并在重试前检查现场。

## Agent 与测试脚本

- 单次操作优先用 `preflight` 和 `check`。前者确认目标和可用工具，后者默认只读，可区分业务失败、预检拦截和结果未确认。见[调用规范与退出码](docs/API_REFERENCE.md#agent)。
- [Skill](.agents/skills/mc-dev-bridge/SKILL.md) 可整目录复制到支持项目技能的 Agent 工作区。请将 `scripts/bridge_cli.ps1` 和 `scripts/McDevBridge.psm1` 保留在同一目录。
- [操作示例](.agents/skills/mc-dev-bridge/references/playbooks.md) 展示如何复用 PowerShell 会话、核对存档、执行场景和清理现场。
- [可选 Kotlin DSL](examples/kotlin-dsl/README.md) 在游戏外生成 `scenario.run` 的 JSON。按示例说明准备好 Gradle Wrapper 和依赖缓存后，运行 `pwsh -NoProfile -File .\examples\kotlin-dsl\verify.ps1` 可离线编译和验证示例。生成文件不会连接游戏，模组也无需 Kotlin 运行库或开启动态执行。实际提交场景需要写权限。

## 贡献者

- [XNFu](https://github.com/XNFu2) 负责需求评审与实际使用反馈。
- [gao918929](https://github.com/gao918929) 提供 ChatGPT 6.3 Astra 使用额度支持。

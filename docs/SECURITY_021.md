# MC Dev Bridge 安全设置与升级指南

本文介绍 0.2.1 起的本地开发桥安全设置，适用于 Minecraft 1.21.1、NeoForge 21.1.268。有关各工具的输入和返回值见 [API 手册](API_REFERENCE.md)，Agent 操作见 [Skill](../.agents/skills/mc-dev-bridge/SKILL.md)。

## 从 0.2.0 升级

1. 保留原有 JAR 与配置备份。一个运行实例只加载一个 Bridge 版本。
2. 检查 `config/mc_dev_bridge-common.toml` 的已有值。**新配置默认只读，升级时保留已有的显式配置**。0.2.0 默认打开写入。若想让升级后的实例也只读，确认 `enableWriteTools`、`enableEval` 及下列四个功能开关均为 false。
3. 只从指定实例的私有文件读取凭据。依赖全局索引中 `token` 的旧客户端需调整，既有项目 SDK 已适配。外部脚本只用索引定位本地游戏目录，核对 PID 和端口后再读该目录中的 `mc_dev_bridge/discovery.json`。旧版本留下的索引可能仍含旧令牌。新版不会批量删除其他 PID 的文件。
4. 重新调用 `preflight`，或用 MCP 读取 `tools/list` 和 `runtime_info`。核对进程、端别、游戏目录、版本和当前权限。操作单人世界时核对 `client_worlds.currentLevelId`。旧连接不会自动取得新权限。
5. 只对有权操作的测试实例临时提升必要权限。任务结束恢复原值，再用新连接核对实际开关与业务结果。若回退到旧版本，旧版会恢复原来的权限规则，无法识别新增的开关。

### 按任务选用开关

以下为原生工具的服务端检查。表中 `bridge` 和 `security` 是 TOML 分组。Agent 还应遵守任务范围和 CLI 检查。

| 任务 | 所需条件 | 默认状态 |
|---|---|---|
| 查看运行状态、日志、已加载世界、注册表、配方、类签名 | `bridge.enableBridge` 及有效凭据，按工具满足世界或端别条件 | 允许 |
| 世界写入、结构工具、模拟交互、场景、进退本地存档 | 加开 `bridge.enableWriteTools` | 关闭 |
| 执行命令或含命令步骤的场景 | 写入及 `security.enableCommandTool` | 关闭 |
| 连接多人服务器 | 写入及 `security.enableMultiplayerJoin` | 关闭 |
| 获取并保存单张游戏截图 | `security.enableScreenshots` | 关闭 |
| 移动玩家并连续截图 | 写入及 `security.enableScreenshots`，还需满足私有单人世界条件 | 关闭 |
| 读取公开的静态常量值 | `security.enableStaticFieldReads` 及请求中的 `includeStaticValues=true` | 关闭 |
| 在游戏进程内运行 Java 或 JavaScript | 独立的 `bridge.enableEval` 及相应运行时 | 关闭 |

`security.maxCommandPermissionLevel` 允许 0–4，默认 2。省略命令等级时取 2 与上限的较小值。显式请求更高等级会被拒绝。场景中的全部命令先检查再开始写入，执行时复查。最多 512 个步骤。开关约束的是 Bridge 的具体工具入口。世界写入可触发原版及第三方行为，Minecraft 权限等级也无法限制其他模组内部的实现。

需要只读配置时，在已有 TOML 分组内修改对应键。不要向已有文件重复追加同名分组。

```toml
[bridge]
enableBridge = true
enableWriteTools = false
enableEval = false

[security]
enableCommandTool = false
maxCommandPermissionLevel = 2
enableMultiplayerJoin = false
enableStaticFieldReads = false
enableScreenshots = false
```

## 连接和撤权

- 服务仅绑定 `127.0.0.1`。除最小存活探针 `GET /api/health` 外，要求单一有效 Bearer 头。校验实际监听端口、回环 Host 和提交的 Origin。使用浏览器请求时，Origin 须与本地 HTTP 地址同源。设计参照 [MCP 2025-03-26 传输规范](https://modelcontextprotocol.io/specification/2025-03-26/basic/transports#security-warning)。
- 两种协议共用请求检查和工具权限。请求体上限 16 MiB，最多 64 层容器和 262144 个 JSON 值，拒绝重复对象键。HTTP 工作线程上限为配置并发数加 4，队列 32。工具并发默认 16，超过时可返回 429。HTTP 队列饱和也可能导致连接中断。
- MCP 会话最多 256 个，空闲 30 分钟过期。仍支持无会话头的原生调用。携带失效会话 ID 且 Bearer 有效时返回 404。服务端会检查 `tools/call` 的请求 ID 和参数对象，避免将无效参数当成空请求执行。
- 内部通过随机 256 位令牌和授权标识管理凭据。更改写入、动态执行、任一安全开关、命令等级上限或输出目录会轮换凭据。旧请求在后续检查点停止。收到 401 或失联先重连、读回状态，禁止盲目重发。已经完成的写入、正在运行的第三方代码及已启动的游戏界面流程可能继续产生影响。
- `/devbridge status` 要求权限等级 2。`/devbridge reload`、`/devbridge token` 和 `/devbridge token rotate` 另限服务器控制台或有权限的单人世界所有者。聊天和点击事件均不传递令牌。手动读取配置失败时关闭监听。
- PowerShell 7 的 `eval-toggle` 必须指定 `-GameDir` 和 `-ExpectedPid`。新版通过 NeoForge 监听配置变化，验证凭据轮换、同实例运行状态与两种 eval 工具，关闭时同样验证。若身份或文件被其他人改动，不覆盖现场。监视器不可用、配置格式不明确或恢复未确认时，请复核文件和当前进程。

## 文件、日志和客户端

- 实例发现文件和无令牌索引使用同目录随机临时文件，在创建时设定私有权限，写入前核验，原子替换。Windows 使用当前用户 ACL，POSIX 要求 `0600`。文件系统不支持所需权限或无法安全发布实例文件时关闭监听。可选索引失败仅记录警告。仅清理自己最近发布且所有者和内容仍一致的文件。参考 [JDK 21 的创建时 ACL 接口](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/attribute/AclFileAttributeView.html)。
- 结构和截图使用游戏目录下的相对路径，检查普通文件及目录、链接、Windows 重解析点和文件类型。同名输出通过原子替换更新。结构抓取最多 262144 格。外部模板读取限制为 16 MiB 压缩文件、64 MiB NBT 计量和 262144 条跨调色板方块记录。复杂方块实体可能使抓取结果超过读取预算。
- 写入两个日志环前过滤常见 Authorization、Bearer、口令、令牌和 API 密钥字段。正文和异常消息分别限 4096 个 UTF-16 代码单元，堆栈限 16384 个单元、80 项及 5 层异常。命令反馈和部分错误信息也使用该过滤器。参考 [OWASP 日志中的敏感数据处理建议](https://cheatsheetseries.owasp.org/cheatsheets/Logging_Cheat_Sheet.html#data-to-exclude)。
- 本地世界根据游戏枚举的存档解析，优先精确目录 ID。默认保留备份提示。显式开启 `autoConfirmExperimental` 也仅允许已识别的单人备份跳过按钮。若收到 `CONFIRMATION_REQUIRED`，请先查看游戏界面。

**信任边界**　只在受信任的本地开发环境使用。能以同一系统账户读写游戏目录的程序、同进程模组及已授权的动态代码仍有广泛权限。文件检查依赖本地运行目录稳定。脱敏无法覆盖无标记、拆分或编码的凭据，也不改写 Minecraft 原始日志、截图、NBT、动态代码返回值或编译诊断中的源代码。共享结果前仍应审阅。

0.2.1 的安全设置在 Windows 隔离环境中验证过，未覆盖 POSIX 系统、完整整合包或所有第三方确认弹窗。

# L008 次日 2 行接线清单（双轨团本踢人适配器、全员 S2C 广播器与 0xF20B 鉴权守卫）

## 1. 概述与零冲突写锁说明

L008 模块全部业务代码位于独占包 `server-source/src/main/java/org/jfzr/expansion/l008/`，本批次未修改任何存量共享 `.java` 文件、`opcodes.csv` 或 `p12_wire_schemas.tsv`。在执行下方 2 行接线前，L008 处于编译就绪但未激活状态，对基线 `PhaseEPvpRaidRegression` 零影响。

## 2. 次日精确 2 行接线代码

### 第 1 行：在 `GameHandler.buildRoutes` 注册 L008 双轨路由与 0xF20B 守卫

文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`buildRoutes()` 内、`return index.freeze(...)` 之前）

```java
org.jfzr.expansion.l008.L008RaidExpansionModule.registerRoutes(index);
```

该调用向 `UnifiedOpcodeDispatcher.Builder<GameHandler>` 注册以下 6 个 C2S Opcode（与存量显式路由零冲突）：
- 标准轨：`0x7227`（`KickMemberFromRaid` -> `0x609B`）、`0x7CF9`（`AnswerKickMemberFromRaid` -> `0x93A4`）
- 存量轨：`0x4701`（`OP_KICK_MEMBER` -> `0x322B`）、`0x97F0`（`OP_ANSWER_KICK` -> `0x16CA`）、`0x723E`（`OP_CANCEL_KICK` -> `0x538C`）
- 成员鉴权守卫：`0xF20B`（`OP_REQ_SIMPLE_INFO` -> `0xE2D9` / 58073）

### 第 2 行：在服务端启动阶段挂接团本阶段/通关 S2C 广播监听器

文件：服务端启动入口（如 `ServerEntry` 或 `GameHandler` 构造初始化后）

```java
org.jfzr.expansion.l008.L008RaidS2cBroadcaster.attachListener();
```

该调用通过 `RaidInstanceService.setEventListener(...)` 链式挂接监听器（保留既有监听器），在 `STAGE_ADVANCED` 与 `CLEARED` 事件触发时自动通过只读查询读取团本全量快照，并向全部在线成员异步推送 `UpdateRaidStageState (0x3105)`、`RaidStageClear (0x0474)` 与完整 `SetRaidInfo (0x0432)`（含 `Members` 与 `StageInfos`）。

## 3. 运行时开关与 0 代码瞬时回退

| JVM 启动参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l008.kick.enabled=false` | `true` | **瞬时回退开关**：设为 `false` 后，L008 路由自动回退至 `P12WaveRouter.tryHandle`，0 代码恢复存量路由行为，无数据库结构回滚成本。 |
| `-Djfzr.l008.kick.allowLegacy1Byte=true` | `false` | **显式 1 字节旧载荷兼容开关**：默认关闭（严格要求 12 字节 `u64 oidPlayer + u32 voteResult`）；仅在确需兼容 1 字节旧回归脚本时显式开启。 |

## 4. 后续清理与真机联调备忘

- **存量死代码隔离**：受零冲突写锁约束，本次未删除 `RaidInstanceService.java` 内 12 个未接线历史死代码处理器（含 `handleKickOpcode` / `handleAnswerKickOpcode` 等），L008 路由已完全绕开并走 `P12WaveStateDao.runAtomic` 独立事务路径；建议在后续统一清理窗口中移除这些死代码方法。
- **真机客户端复核项**：标准轨 S2C 回包 `0x609B` 与 `0x93A4` 当前按小端序 `u32 Result (+ u32 VoteResult) + u64 OidPlayer` 编码，真机客户端联调时需复核实际反序列化字节序与字段对齐。

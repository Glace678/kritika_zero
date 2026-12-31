# L002 DevEnvSystem 零信任路由一键挂载清单

本文档声明 `org.jfzr.expansion.l002` 独占扩展模块对 `ClientUplinkTable.java:427-435` 中全部 **9 条 `DevEnvSystem` 上行协议** 的路由治理与一键挂载清单。

> **写锁边界说明**：本批次遵循 200 路并发独占写锁，未修改 `FeatureCommandRouter.java`、`FrameCodec.java` 或 `GameHandler.java` 等存量共享文件；合入阶段只需在 `FeatureCommandRouter.bindFeatures(...)` 中添加 1 行注册调用即可完成全量接管。

## 1. 全部 9 条 DevEnvSystem 上行路由清单

| 序号 | 十六进制 Opcode | 十进制 | 协议名称 (`ClientUplinkTable`) | 分组 | L002 处理器 / 治理策略 |
| --- | --- | --- | --- | --- | --- |
| 1 | `0x084B` | `2123` | `ToServer::DevEnvSystem::UiMemoryProfile` | MemoryProfile | `DevEnvGuardRouter` -> `L002MemoryProfileGuard`（2048B 硬上限 + 非 GM 零信任封锁 + 令牌桶限流 + 日志清洗） |
| 2 | `0x0BE1` | `3041` | `ToServer::DevEnvSystem::TotalMemoryProfile` | MemoryProfile | `DevEnvGuardRouter` -> `L002MemoryProfileGuard`（同上） |
| 3 | `0x1659` | `5721` | `ToServer::DevEnvSystem::LuaAndSoundMemoryProfile` | MemoryProfile | `DevEnvGuardRouter` -> `L002MemoryProfileGuard`（同上） |
| 4 | `0x1CDE` | `7390` | `ToServer::DevEnvSystem::FileBufferMemoryProfile` | MemoryProfile | `DevEnvGuardRouter` -> `L002MemoryProfileGuard`（同上） |
| 5 | `0xC323` | `49955` | `ToServer::DevEnvSystem::CacheMemoryProfile` | MemoryProfile | `DevEnvGuardRouter` -> `L002MemoryProfileGuard`（同上） |
| 6 | `0x0C98` | `3224` | `ToServer::DevEnvSystem::Cheat` | DevEnv / Cheat | 零信任 GM 守卫组（非 `SUPER_ADMIN`/`GM_OPERATOR` 100% 硬拒 + FairPlay 取证与断连） |
| 7 | `0x55C3` | `21955` | `ToServer::DevEnvSystem::RequestWatchMode` | DevEnv / Watch | 零信任 GM 守卫组（同上） |
| 8 | `0x88D2` | `35026` | `ToServer::DevEnvSystem::CheatOptionList` | DevEnv / Cheat | 零信任 GM 守卫组（同上） |
| 9 | `0xB0DA` | `45274` | `ToServer::DevEnvSystem::CheatCommandList` | DevEnv / Cheat | 零信任 GM 守卫组（同上） |

## 2. 一键挂载接入示例

唯一推荐挂载方式为在 `GameHandler.buildRoutes()`（或 `FeatureCommandRouter.bindFeatures(UnifiedOpcodeDispatcher.Builder<GameHandler> index)`）中通过 `UnifiedOpcodeDispatcher.Builder` 直绑：

```java
org.jfzr.expansion.l002.DevEnvGuardRouter.register(index, h -> h.ctx);
```

> **禁止经 `RequestGroup.Compatibility.run` 调用**：`DevEnvGuardRouter.register(RequestGroup.Registrar)` 仅作为 `FeatureCommandRouter` 适配器保留，不可挂载到 `RequestGroup.Compatibility` 调用；`dev_env.memory_profile` 未列入 `RequestGroup.DOMAIN_POLICIES` 白名单，经 `Compatibility.run` 会固定命中 `ScenePolicy.DENY_ALL`。

挂载后：
1. 全部 5 条 `*MemoryProfile` 协议（`0x084B` / `0x0BE1` / `0x1659` / `0x1CDE` / `0xC323`）在落入 `noteUnroutedInput` 前即被 `DevEnvGuardRouter.tryHandle(...)` 截获并返回 `true`。
2. 执行严格四级短路流水线：
   - **Stage 1（长度硬闸门）**：零反序列化直接判断 `packet.bodyLength() > maxProfileBytes`（默认 `2048` 字节），超限立刻硬拒并上报高权 `Signal(Kind.RATE, 55, ...)`。
   - **Stage 2（零信任鉴权）**：通过 `L002GmRoleLookup` 只读查询 `p9_gm_roles`（仅放行 `SUPER_ADMIN` 与 `GM_OPERATOR`，显式拒绝普通玩家与 `VIEWER`）并校验会话有效性与 `FairPlayBanStore.isBanned`；非 GM 100% 硬拒、落库 `p9_fairplay_evidence` 并累进风险分，达阈值自动封禁并断连。
   - **Stage 3（会话级令牌桶限流）**：默认单会话每 `10000ms` 最多 `1` 次，突发超限上报 `Signal(Kind.RATE, 35, ...)` 并按策略升级断连。
   - **Stage 4（控制字符校验与日志清洗）**：默认生产配置下 `jfzr.l002.memoryProfile.enabled=false`（Fail-Closed 硬拒）；显式开启诊断窗口后，先原位扫描字节数组拒绝控制字符（`0x00-0x1F`/`0x7F`），再经 `L002LogSanitizer` 剥离 ANSI ESC 并截断至 `<= 96` 字符（取证元数据 `<= 64` 字符）输出结构化诊断摘要。

## 3. 系统属性配置（默认 Fail-Closed）

| 系统属性 | 默认值 | 说明 |
| --- | --- | --- |
| `jfzr.l002.memoryProfile.enabled` | `false` | 是否允许授权 GM 记录清洗后的内存剖析诊断摘要（生产默认关闭） |
| `jfzr.l002.memoryProfile.maxBytes` | `2048` | `*MemoryProfile` 单包体硬上限（字节） |
| `jfzr.l002.memoryProfile.rateWindowMs` | `10000` | 单会话令牌桶补充窗口（毫秒） |
| `jfzr.l002.memoryProfile.enforceDisconnect` | `true` | FairPlay 达到 `QUARANTINE`/`AUTO_SUSPEND` 时是否自动封禁并断连 |

## 4. 构建与回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l002-test \
  server-source/src/test/java/org/jfzr/expansion/L002MemoryProfileGuardTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l002-test:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L002MemoryProfileGuardTest
```

---

# L002 DevEnvGuardRouter 接线说明

## 1. 模块范围

本模块严格收敛于独占扩展包 `org.jfzr.expansion.l002`，负责统一收口 `DevEnvSystem` 三条高危上行协议：

| C2S Opcode (Hex / Dec) | 协议名称 | 默认处置 |
| --- | --- | --- |
| `0x0C98` / `3224` | `ToServer::DevEnvSystem::Cheat` | 非 GM 零容忍硬拒 + `hard=true` FairPlay 取证与按策略封禁断连；GM 默认关闭 |
| `0x88D2` / `35026` | `ToServer::DevEnvSystem::CheatOptionList` | 非 GM 硬拒 + FairPlay 取证与按策略封禁断连；GM 仅在显式调试开关开启时返回只读 `0x39E5` |
| `0xB0DA` / `45274` | `ToServer::DevEnvSystem::CheatCommandList` | 非 GM 硬拒 + FairPlay 取证与按策略封禁断连；GM 仅在显式调试开关开启时返回只读 `0x82C5` |

## 2. 次日一键接线（`UnifiedOpcodeDispatcher.Builder` 直绑）

### 唯一推荐方式：直绑到 `UnifiedOpcodeDispatcher.Builder`（1-2 行）

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `buildRoutes()` 中（`index.freeze(...)` 之前）追加：

```java
import org.jfzr.expansion.l002.DevEnvGuardRouter_PR975;
// 在 GameHandler.buildRoutes() 中 index.freeze(...) 之前追加 1 行：
DevEnvGuardRouter_PR975.register(index, h -> h.ctx);
```

> **关于 `RequestGroup.Registrar` 适配器重载的限制**：`DevEnvGuardRouter_PR975.register(RequestGroup.Registrar)` 仅用于 `FeatureCommandRouter.bindFeatures(index)` 将 `RequestGroup.Registrar` 适配为 `UnifiedOpcodeDispatcher.Builder.register(...)` 的历史桥接，**严禁**挂载到 `RequestGroup.Compatibility` 并经 `Compatibility.run(...)` 调用——`RequestGroup.DOMAIN_POLICIES` 仅放行 10 个核心域，未登记域 `security.devEnvGuard` 一律命中 `ScenePolicy.DENY_ALL` 且要求非空 `context`/`session`。

## 3. 运行时 JVM 开关

| JVM 属性 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l002.devEnvDebugEnabled` | `false` | 生产默认关闭；关闭时即便 `SUPER_ADMIN`/`GM_OPERATOR` 亦硬拒并记录脱敏审计日志。仅受控测试环境可设为 `true` 返回只读诊断回执（`0xB7C5`/`0x39E5`/`0x82C5`），绝不下发 `0x3BCE`。 |
| `-Djfzr.p9.fairplayEnforce` | `false` | 开启后且 `ServerTuning.factor(db, "enforce") >= 0.5` 时，非 GM 触碰立即写入封禁并触发 `session.revoke()` 与 `channel.close()`；关闭时仍写入 append-only `p9_fairplay_evidence` 证据链。 |
| `-Djfzr.l002.probeHard` | `true` | 控制 `0x88D2`/`0xB0DA` 是否上报 `hard=true`（`AUTO_SUSPEND`）；设为 `false` 时上报 `weight=90, hard=false`（`QUARANTINE`）。`0x0C98` 恒定 `hard=true`。 |

## 4. 构建与回归验证

```bash
# 1. 全仓编译
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L002 确定性单测
mkdir -p /tmp/l002-test-classes
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l002-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L002DevEnvCheatGuardTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l002-test-classes:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L002DevEnvCheatGuardTest
```

## 5. 回滚方案

移除上述 2 行注册代码并重新运行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 即可完整回滚；本模块未改动任何数据库迁移或存量共享类。

---

# L002 只读观战闭环、写隔离闸门与断线清理 — 次日最小挂载指南

本模块严格位于独占包 `org.jfzr.expansion.l002`，当前阶段未修改任何存量共享 `.java` 文件。次日合入共享主干时，仅需以下最小挂载点即可完成全链路接线。

## 1. 路由注册（收口 9 条 `DevEnvSystem` 上行路由）

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `buildRoutes()` 中（`bindPhaseCEAndCombatRoutes(index)` 之后）追加一行：

```java
org.jfzr.expansion.l002.DevEnvGuardRouter.register(index, h -> h.ctx);
```

或先在 `GameHandler` 构造器中绑定上下文后直接调用单参重载：

```java
// GameHandler(GameContext inputCtx, SqliteWriteBatchEngine lane)
org.jfzr.expansion.l002.DevEnvGuardRouter.bindContext(this, inputCtx);

// GameHandler.buildRoutes()
org.jfzr.expansion.l002.DevEnvGuardRouter.register(index);
```

纳入收口的 9 条 `DevEnvSystem` 路由：
- `0x55C3` (`21955`): `ToServer::DevEnvSystem::RequestWatchMode`（只读观战进入/退出闭环，回发 `0xE34F` 与真实线协议 `0x6B10` / `27408`）
- `0x0C98` (`3224`): `Cheat`
- `0x88D2` (`35026`): `CheatOptionList`
- `0xB0DA` (`45274`): `CheatCommandList`
- `0x084B` (`2123`): `UiMemoryProfile`
- `0x0BE1` (`3041`): `TotalMemoryProfile`
- `0x1659` (`5721`): `LuaAndSoundMemoryProfile`
- `0x1CDE` (`7390`): `FileBufferMemoryProfile`
- `0xC323` (`49955`): `CacheMemoryProfile`

## 2. 前置写隔离钩子（观战态 100% 拦截 8 类写操作）

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `handlePacket(Session clientSession, Packet packet)` 分派前最顶部加入：

```java
if (!org.jfzr.expansion.l002.L002SpectatorWriteGuard.beforeDispatch(
    clientSession, packet, this.ctx == null ? null : this.ctx.database())) {
  return;
}
```

拦截范围覆盖全部 8 类写操作：
1. 攻击/命中/战斗上报（`0xA6B8`/`42680`、`0x04B1`、`0x2F74`、`0x493E`、`0x8FBC`、`0xBF6A`、`16108`、`2522`、`29041` 及 P12 战斗回报码）
2. 施法（`43422`、`0xFEDA`、`0xF8F0`、`0xF395`）
3. 拾取掉落（`0x825B`）
4. 开箱/礼包/奖励/道具与背包变更（`0xB11E`、`0x1B1D`、`0xBBC1`、`0x0C66`、`0xC89D`、`0xE4DA`）
5. 移动与 AOI 同步（`0x66DC`、`0xA8B2`、`0x1379`）
6. 传送门/切扇区/刷波/进图（`0x65D5`、`0x75AA`、`0xD753`、`0x59CB`、`0x8C56`、`0x82C2`、`26606`、`53775`）
7. 复活（`0xBF61`）
8. 通关与结算（`15295`）

## 3. 房间登记与频道绑定

1. **频道绑定**：在 `GameHandler.onPacket` 完成 `OP_SWITCH_CHANNEL` 后，绑定当前连接频道：
   ```java
   org.jfzr.expansion.l002.L002WatchModeRegistry.shared()
       .bindSessionChannel(clientSession, currentChannelId);
   ```
2. **存活副本房登记**：在 `StageLifecycleRouter.onStageEnter` 成功进入非城镇副本后登记房主房间策略（含频道、私密标记、密码、允许观战开关）：
   ```java
   org.jfzr.expansion.l002.L002WatchModeRegistry.shared()
       .registerHostRoom(clientSession, channelId, isSecret, roomPassword, allowWatch);
   ```

## 4. 全路径退出/断线/通关清理钩子（防内存泄漏与 NPE）

1. **连接断开与顶号踢旧**（`GameHandler.cleanupOnlineModesOnDisconnect(Session session)`）：
   ```java
   org.jfzr.expansion.l002.DevEnvGuardRouter.onSessionDisconnect(
       org.jfzr.expansion.l002.L002WatchModeRegistry.shared(),
       session,
       this.ctx::sendPacket);
   ```
2. **退回选角 / 切换角色**（`SessionGatewayRouter.unbindActiveCharacter(GameHandler game, Session session)`）：
   ```java
   org.jfzr.expansion.l002.DevEnvGuardRouter.onSessionDisconnect(
       org.jfzr.expansion.l002.L002WatchModeRegistry.shared(),
       session,
       game.ctx::sendPacket);
   ```
3. **副本通关结算**（`StageClearRewards.handle(GameHandler game, Session clientSession, Packet packet)`）：
   ```java
   org.jfzr.expansion.l002.DevEnvGuardRouter.onHostStageClosed(
       org.jfzr.expansion.l002.L002WatchModeRegistry.shared(),
       clientSession,
       game.ctx::sendPacket);
   ```
4. **回城 / 切图**（`StageLifecycleRouter.onReturnVillage` 与 `CrossStageTransfer` 离房前）：
   ```java
   org.jfzr.expansion.l002.DevEnvGuardRouter.onHostStageClosed(
       org.jfzr.expansion.l002.L002WatchModeRegistry.shared(),
       clientSession,
       game.ctx::sendPacket);
   ```

## 5. 验证入口

- 编译：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
- 回归测试：`org.jfzr.expansion.L002WatchModeIsolationTest`

# L002 DevEnvGuardRouter 九条路由单一权威一键挂载清单

本文档为 `org.jfzr.expansion.l002` 独占扩展模块的**唯一权威接线清单**，统一覆盖 `ClientUplinkTable.java:427-435` 中全部 **9 条 `DevEnvSystem` 上行协议**、只读观战前置写隔离闸门以及全路径断线/离房清理钩子。

> **写锁边界说明**：本模块严格收敛于独占包 `org.jfzr.expansion.l002`，未修改 `GameHandler.java`、`FeatureCommandRouter.java`、`RequestGroup.java`、`StageRoom.java`、`SessionManager.java`、`AdminControlPlane.java`、`P12WaveRouter.java` 或任何存量共享类；合入阶段只需在下方指定挂载点粘贴最小调用即可一次编译通过并接管全部 9 条路由。

## 1. 全部 9 条 `DevEnvSystem` 上行路由清单

单次调用 `DevEnvGuardRouter.register(...)` 即按协议分组精确绑定以下 9 条路由，与 `P12WaveRouter::isRedlineOpcode` 零冲突、零降级弱桩：

| 序号 | 十六进制 Opcode | 十进制 | 协议名称 (`ClientUplinkTable`) | 路由组名 (`UnifiedOpcodeDispatcher`) | 专职守卫与治理策略 |
| --- | --- | --- | --- | --- | --- |
| 1 | `0x084B` | `2123` | `ToServer::DevEnvSystem::UiMemoryProfile` | `devenv.memoryProfile` (`IMMEDIATE`) | `L002MemoryProfileGuard`：2048B 硬上限（零反序列化）+ 非 GM 零信任封锁 + 令牌桶限流 + 控制字符拒收与日志清洗 |
| 2 | `0x0BE1` | `3041` | `ToServer::DevEnvSystem::TotalMemoryProfile` | `devenv.memoryProfile` (`IMMEDIATE`) | 同上 |
| 3 | `0x1659` | `5721` | `ToServer::DevEnvSystem::LuaAndSoundMemoryProfile` | `devenv.memoryProfile` (`IMMEDIATE`) | 同上 |
| 4 | `0x1CDE` | `7390` | `ToServer::DevEnvSystem::FileBufferMemoryProfile` | `devenv.memoryProfile` (`IMMEDIATE`) | 同上 |
| 5 | `0xC323` | `49955` | `ToServer::DevEnvSystem::CacheMemoryProfile` | `devenv.memoryProfile` (`IMMEDIATE`) | 同上 |
| 6 | `0x0C98` | `3224` | `ToServer::DevEnvSystem::Cheat` | `devenv.cheatGuard` (`IMMEDIATE`) | 零容忍作弊守卫：非 GM / `VIEWER` 恒定 `hard=true` 即时斩杀（`AUTO_SUSPEND` + 取证 + 按策略封禁断连）；生产默认关闭，绝不下发 `0x3BCE` |
| 7 | `0x88D2` | `35026` | `ToServer::DevEnvSystem::CheatOptionList` | `devenv.cheatGuard` (`IMMEDIATE`) | 零容忍作弊守卫：非 GM 硬拒 + FairPlay 取证与封禁断连；GM 仅在显式开启调试开关时返回只读 `0x39E5` |
| 8 | `0xB0DA` | `45274` | `ToServer::DevEnvSystem::CheatCommandList` | `devenv.cheatGuard` (`IMMEDIATE`) | 零容忍作弊守卫：非 GM 硬拒 + FairPlay 取证与封禁断连；GM 仅在显式开启调试开关时返回只读 `0x82C5` |
| 9 | `0x55C3` | `21955` | `ToServer::DevEnvSystem::RequestWatchMode` | `devenv.watchMode` (`SESSION`) | 只读观战闭环：统一 GM / 裁判白名单鉴权 + 频道/隐私/密码/存活校验，回发 `0xE34F` 与原版线协议 `0x6B10`（`27408`，严禁 `0xADB2`） |

> 全部 9 条路由共用唯一零信任鉴权实现 `L002GmRoleLookup`（`session != null`、`!session.isRevoked()`、`session.characterId() > 0`、`FairPlayBanStore.isBanned` 与只读查询 `p9_gm_roles ORDER BY granted_at DESC, rowid DESC LIMIT 1`，仅放行 `SUPER_ADMIN` 与 `GM_OPERATOR`）及唯一风控桥接实现 `L002FairPlayBridge`。

## 2. 一键路由注册（接管全部 9 条 `DevEnvSystem` 路由）

### 方式 A：推荐直接传入上下文提取器（1 行挂载）

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `buildRoutes()` 中（`bindPhaseCEAndCombatRoutes(index)` 之后、`index.freeze(...)` 之前）追加：

```java
org.jfzr.expansion.l002.DevEnvGuardRouter.register(index, h -> h.ctx);
```

对应源码签名：

```java
public static <T> void register(
    UnifiedOpcodeDispatcher.Builder<T> index, Function<T, GameContext> contextExtractor)
```

### 方式 B：构造器绑定上下文 + 单参注册

在 `GameHandler(GameContext inputCtx, SqliteWriteBatchEngine lane)` 中绑定上下文，并在 `buildRoutes()` 中调用单参重载：

```java
// GameHandler 构造器内
org.jfzr.expansion.l002.DevEnvGuardRouter.bindContext(this, inputCtx);

// GameHandler.buildRoutes() 内
org.jfzr.expansion.l002.DevEnvGuardRouter.register(index);
```

对应源码签名：

```java
public static void bindContext(GameHandler handler, GameContext ctx)
public static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index)
```

## 3. 观战态前置写隔离钩子

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `handlePacket(Session session, Packet packet)` 分派前最顶部加入：

```java
if (!org.jfzr.expansion.l002.L002SpectatorWriteGuard.beforeDispatch(
    session, packet, this.ctx == null ? null : this.ctx.database())) {
  return false;
}
```

对应源码签名：

```java
public static boolean beforeDispatch(Session session, Packet packet, Database db)
```

拦截范围覆盖观战态下全部 8 类写操作（攻击/命中/战斗上报、施法、拾取掉落、开箱/礼包/奖励与背包变更、移动与 AOI 同步、传送门/切扇区/刷波/进图、复活、通关结算），命中即硬拒并上报 `L002FairPlayBridge.recordSpectatorWriteViolation(...)`。

## 4. 频道绑定与存活副本房登记

1. **连接频道绑定**（`GameHandler` 完成 `OP_SWITCH_CHANNEL` 后）：

   ```java
   org.jfzr.expansion.l002.L002WatchModeRegistry.shared()
       .bindSessionChannel(clientSession, currentChannelId);
   ```

   对应源码签名：`public void bindSessionChannel(Session session, int channelId)`

2. **存活副本房登记**（`StageLifecycleRouter.onStageEnter` 进入非城镇副本后）：

   ```java
   org.jfzr.expansion.l002.L002WatchModeRegistry.shared()
       .registerHostRoom(clientSession, channelId, isSecret, roomPassword, allowWatch);
   ```

   对应源码签名：
   `public String registerHostRoom(Session host, int channelId, boolean secret, String password, boolean allowWatch)`

## 5. 全路径断线 / 切角 / 离房清理钩子（防内存泄漏与 NPE）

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

4. **回城 / 切图离房**（`StageLifecycleRouter.onReturnVillage` 与 `CrossStageTransfer` 离房前）：

   ```java
   org.jfzr.expansion.l002.DevEnvGuardRouter.onHostStageClosed(
       org.jfzr.expansion.l002.L002WatchModeRegistry.shared(),
       clientSession,
       game.ctx::sendPacket);
   ```

对应源码签名：

```java
public static void onSessionDisconnect(Session session)
public static void onSessionDisconnect(
    L002WatchModeRegistry registry, Session session, BiConsumer<Session, Packet> sender)
public static void onHostStageClosed(Session hostSession)
public static void onHostStageClosed(
    L002WatchModeRegistry registry, Session hostSession, BiConsumer<Session, Packet> sender)
```

## 6. 运行时 JVM 系统属性配置（默认 Fail-Closed）

| JVM 系统属性 | 默认值 | 适用分组 | 说明 |
| --- | --- | --- | --- |
| `jfzr.l002.devEnvDebugEnabled` | `false` | `devenv.cheatGuard` | 生产默认关闭；关闭时即便 `SUPER_ADMIN`/`GM_OPERATOR` 亦硬拒。仅受控测试环境开启返回只读回执（`0xB7C5`/`0x39E5`/`0x82C5`），绝不下发 `0x3BCE`。 |
| `jfzr.p9.fairplayEnforce` | `false` | `devenv.cheatGuard` | 开启且 `ServerTuning.factor(db, "enforce") >= 0.5` 时，非 GM 触碰立即写入封禁并 `revoke` + 断连；关闭时仍落库 `p9_fairplay_evidence`。 |
| `jfzr.l002.probeHard` | `true` | `devenv.cheatGuard` | 控制 `0x88D2`/`0xB0DA` 是否上报 `hard=true`（`AUTO_SUSPEND`）；`false` 时降为 `weight=90, hard=false`（`QUARANTINE`）。`0x0C98` 恒定 `hard=true`。 |
| `jfzr.l002.memoryProfile.enabled` | `false` | `devenv.memoryProfile` | 是否允许授权 GM 记录清洗后的内存剖析诊断摘要（生产默认关闭）。 |
| `jfzr.l002.memoryProfile.maxBytes` | `2048` | `devenv.memoryProfile` | `*MemoryProfile` 单包体硬上限（字节），超限零反序列化直接硬拒。 |
| `jfzr.l002.memoryProfile.rateWindowMs` | `10000` | `devenv.memoryProfile` | 单会话令牌桶补充窗口（毫秒）。 |
| `jfzr.l002.memoryProfile.enforceDisconnect` | `true` | `devenv.memoryProfile` | FairPlay 达到 `QUARANTINE`/`AUTO_SUSPEND` 时是否自动封禁并断连。 |

## 7. 全仓构建与全部 3 份 L002 回归验证命令

```bash
# 1. 全仓编译
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行全部 3 份 L002 确定性回归测试
mkdir -p /tmp/l002-test-classes
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l002-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L002DevEnvCheatGuardTest.java \
  server-source/src/test/java/org/jfzr/expansion/L002MemoryProfileGuardTest.java \
  server-source/src/test/java/org/jfzr/expansion/L002WatchModeIsolationTest.java

LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l002-test-classes:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L002DevEnvCheatGuardTest

LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l002-test-classes:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L002MemoryProfileGuardTest

LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l002-test-classes:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L002WatchModeIsolationTest
```

## 8. 回滚边界

移除上述挂载点代码并重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 即可 100% 回滚；本模块未改动任何数据库表结构或存量共享类。

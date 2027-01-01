# L019 统一总路由接线清单（权威基线：`c76e293b7`）

> **执行窗口硬约束：本文档全部共享文件修改仅在总路由接线窗口执行！**  
> 在并发开发阶段严禁改动任何存量共享 `.java` 文件或 `config.properties`。当前 `main`（`c76e293b7`）中，所有 L019 扩展类与测试均完全隔离于独立包与文档路径，主链路零引用、零副作用。

---

## 1. 隔离扩展产物总览

### 1.1 生产代码（`server-source/src/main/java/org/jfzr/expansion/l019/`）

| 组件类别 | 类名 | 核心职责 |
| :--- | :--- | :--- |
| 唯一广播总线出口 | `ServerPushEventBroadcaster` | 零阻塞全服广播总线与单目标公告守卫；只读注入 `SessionManager`，执行双重会话资格过滤（`Stage.GAME`、`handshakeDone()`、非空 `account()`、`characterId() > 0`、`!isRevoked()`、`channel().isActive()`）、单次明文帧预编码与每连接 EventLoop 独立克隆加密、`isWritable()` 双段非阻塞慢连接跳过 |
| 广播回执与指标 | `BroadcastReceipt`、`BroadcastMetricsSnapshot` | 单次广播扇出回执与基于 `LongAdder` 的无锁累计可观测指标快照 |
| 文本净化与来源隔离 | `BroadcastTextSanitizer`、`L019S2cFrameCodec` | GFx HTML + BBCode 单次富文本转义与长度/保留词校验；`0x2DBC` / `0x4E4A` 协议来源隔离编解码 |
| 停服倒计时与世界状态 | `WorldStatusBroadcastEncoder`、`ShutdownCountdownCoordinator` | `0xAD41` / `0xFF6D` 编解码与 `IDLE -> COUNTING_DOWN -> FREEZING_AND_FLUSHING -> SHUTDOWN_READY` 阶梯倒计时状态机 |
| +15 高强与稀有掉落门控 | `EnhanceRareDropBroadcastGate`、`BroadcastRateLimiter`、`BroadcastWireCodec` | 服务端权威品阶硬门控、按角色（2/30s）与全服（10/3s）双层令牌桶及 `0x2DBC`/`0x4E4A` 封包 |
| 世界/Boss/团本/活动推送 | `L019WorldEventFrameCodec`、`WorldBossAndEventPushDispatcher` | `0xD479`/`0xF6CC`/`0xCD99`/`0xD085`/`0xF6BC` 五类 S2C 编解码器（已收口原 PR #897 临时后缀命名）与全服/公会/团本定向调度、定时巡检去重及 `RaidEventListener` 桥接 |

### 1.2 独立回归测试（`server-source/src/test/java/org/jfzr/expansion/`）

- `L019ServerPushEventBroadcasterTest.java`
- `L019BroadcastSanitizerTest.java`
- `L019ShutdownCountdownTest.java`
- `L019EnhanceRareDropBroadcastGateTest.java`
- `L019BossRaidEventPushTest.java`

---

## 2. 统一协议契约与 `0x2DBC` / `0x4E4A` 枚举约定

### 2.1 `0x2DBC` 与 `0x4E4A` 枚举统一与 `Type=2` 仲裁说明

1. **`0x2DBC`（`AnnonceSystem::WorldNoticeByUser`，`p12_s2c_catalog.tsv:L99`）**
   - 线缆字段：`Type|i32`、`PlayerID|wstring`、`Level|i64`、`TargetItemName|wstring`、`ResultItemNames`（空数组）、`LinkItemRdbSerial|i64`、`Gold|i64`。
   - **历史并发定义差异（必须在总路由接线与实机冒烟时显式仲裁）**：
     - `L019S2cFrameCodec.AnnonceNoticeType` 定义：`PLAYER_EVENT(1)`、`SYSTEM_GM_NOTICE(2)`；
     - `EnhanceRareDropBroadcastGate` 定义：`NOTICE_TYPE_ENHANCE = 1`、`NOTICE_TYPE_RARE_DROP = 2`。
   - **统一接线约定**：
     - 强化事件统一使用 `Type = 1`；
     - 实机联调时优先核验客户端对 `0x2DBC` `Type = 2` 的横幅模板：
       - 若客户端 `Type = 2` 固定绑定稀有掉落横幅，则 GM 全服公告在接线期统一切换至 `0x4E4A`（`ChannelName = "SYSTEM_NOTICE"`）或调整 `L019S2cFrameCodec.AnnonceNoticeType.SYSTEM_GM_NOTICE` 线缆枚举值；
       - 若旧客户端仅识别 `Type = 1`，仅需单点调整上述常量映射，无需修改业务调用方。
2. **`0x4E4A`（`InventorySystem::BroadcastToWorld`）**
   - `WorldBroadcastOrigin.PLAYER_WORLD` -> `ChannelName = "WORLD"`（玩家世界喇叭、+15 强化/稀有掉落广播）；
   - `WorldBroadcastOrigin.SYSTEM_NOTICE` -> `ChannelName = "SYSTEM_NOTICE"`（系统/GM 公告；若旧客户端不识别则仅调整 `L019S2cFrameCodec.SYSTEM_CHANNEL_NAME`）。
3. **单次净化边界（严禁二次转义）**
   - `BroadcastTextSanitizer.escapeRichText` 依次转义 `& -> &amp;`、`< -> &lt;`、`> -> &gt;`、`[ -> &#91;`、`]` -> `&#93;`，且码点上限（玩家 `120`、GM `240`）与脏词脱敏均在转义前执行。
   - 若上游已完成转义（如 `ChatMessagePolicy.plain`），下游严禁再传入 `L019S2cFrameCodec.encodePlayerBroadcastToWorld` 或 `encodeSystemAnnoncePush` 做二次转义，避免 `&lt;` 被展开为 `&amp;lt;`。

### 2.2 其余 L019 S2C 协议锁定总表

| 协议 | 实测二进制 Opcode | 原生协议名 | 编码入口 | 关键约束 |
| :--- | :--- | :--- | :--- | :--- |
| 停服倒计时 | `0xAD41` (`44353`) | `SessionSystem::SetShutDownInfo` | `WorldStatusBroadcastEncoder` | 固定 8 字节 `Shutdown\|i32;KickTime\|i32`（`p12_s2c_catalog.tsv:L791`） |
| 世界状态 | `0xFF6D` (`65389`) | `SessionSystem::WorldInfo` | `WorldStatusBroadcastEncoder` | 全部 11 字段（`p12_s2c_catalog.tsv:L807`），启动自检 `verifyWireParity()` |
| 世界 Boss 状态 | `0xD479` (`54393`) | `RankSystem::GetWorldBossInfo` | `L019WorldEventFrameCodec.encodeWorldBossInfo(...)` | 按 `native_structured_schema.xml:L105`，.NET ticks + `DATETIME_TAG=30425` |
| 公会 Boss 召唤 | `0xF6CC` (`63180`) | `GuildSystem::NoticeGuildBossSummoned` | `L019WorldEventFrameCodec.encodeNoticeGuildBossSummoned()` | 零字节 `EMPTY` 载荷，与 `P12BinaryWireCodec.encodeS2c(0xF6CC, Map.of())` 等价 |
| 团本系统消息 | `0xCD99` (`52633`) | `RaidSystem::RaidSystemMessage` | `L019WorldEventFrameCodec.encodeRaidSystemMessage(result, msg)` | `Result\|i32;Message\|wstring`，`null` 规整为空串 |
| 活动公告列表 | `0xD085` (`53381`) | `EventSystem::SetEventNoticeInfos` | `L019WorldEventFrameCodec.encodeEventNoticeInfos(rows)` | **严禁使用公式哈希 `0x4FAC`**；LZMA `(3,0,2,16384)`，保留 `CompressedEventNoticeInfos` 与 `Propertices0..4` |
| 活动公告结束 | `0xF6BC` (`63164`) | `EventSystem::SetEventNoticeInfoEnd` | `L019WorldEventFrameCodec.encodeEventNoticeInfoEnd(serverTime)` | **严禁使用公式哈希 `0x7750`**；Apple 微秒（`1400-01-01` 基准）+ `DATETIME_TAG=30425` |

---

## 3. 总路由接线清单（按 `c76e293b7` 真实行号校准）

> 所有全服广播子模块统一复用 `ServerPushEventBroadcaster` 作为唯一广播出口，消除 N 次 `Packet` 深拷贝、流密码状态污染与慢连接阻塞风险。

### 3.1 唯一广播总线出口（`ServerPushEventBroadcaster`）

1. **`server-source/src/main/java/org/jfzr/Bootstrap.java`**
   - **挂载点**：`installCoreServices(GameContext gameContext)` 内 **`L468`**（原 `org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(gameContext::sendPacket);`）。
   - **清理锚点**：`L345`（`finally` 中 `LiveGmOperator.setGlobalNoticeBroadcaster(null);` 保持不变）。
   - **接线代码（替换 `L468`）**：
     ```java
     var l019Broadcaster = new org.jfzr.expansion.l019.ServerPushEventBroadcaster(gameContext.sessions());
     org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(l019Broadcaster::deliverNotice);
     ```
   - 累计可观测指标通过 `l019Broadcaster.metricsSnapshot()` 读取（`attempted` / `enqueued` / `written` / `skippedIneligible` / `skippedOnLoopRecheck` / `droppedUnwritable` / `droppedRejected`）。
2. **`server-source/src/main/java/org/jfzr/ServerListenerRun.java`**
   - **挂载点**：`broadcast(Packet packet)`（**`L205-L214`**）。
   - **接线方式**：持有共享 `l019Broadcaster` 实例，将 `broadcast(Packet)` 替换为单行委托：
     ```java
     l019Broadcaster.broadcastToAuthenticatedGame(packet);
     ```
   - 下游 `ShutdownCountdownCoordinator`、`EnhanceRareDropBroadcastGate`、`WorldBossAndEventPushDispatcher` 的 `packetSender` / 全服广播回调均注入同一 `l019Broadcaster::deliverNotice`（或 `broadcastToAuthenticatedGame`）。

### 3.2 文本净化与协议来源隔离（4 处共享文件）

1. **`server-source/src/main/java/org/jfzr/economy/ChatMessagePolicy.java`**
   - **`L138-L152`（`plain(String text)`）**：在 `TextSanitizer.validateText` 前后补齐 `BroadcastTextSanitizer.hasDisallowedCodePoint` 与 `hasForgedSystemPrefix` 校验，并由 `BroadcastTextSanitizer.escapeRichText(maskProfanity(value))` 完成单次转义。
   - **`L171-L200`（`sanitizeSenderName(String rawName, int characterId)`）**：保留词判定与转义委托给 `BroadcastTextSanitizer.isReservedSenderTitle` / `escapeRichText`，保留原有审计告警日志。
   - **`L287-L289`（`escapeMarkup(String value)`）**：直接委托给 `BroadcastTextSanitizer.escapeRichText(value)`，补齐 BBCode `[`/`]` 转义。
   - 保持不变：`ALLOWED_MEGAPHONE_DESIGNS`、频控窗口与 `maskProfanity`。
2. **`server-source/src/main/java/org/jfzr/admin/GmCommunityOperations.java`**
   - **`L223-L234`（`buildNoticePacket(String actor, String message)`）**：切换为调用 `L019S2cFrameCodec.encodeSystemAnnoncePush(actor, message)`（或在 `Type=2` 仲裁选用 `0x4E4A` 时调用 `encodeSystemBroadcastToWorld`）。
   - **`L236-L248`（`broadcastNotice(AdminAuth.Login user, Map<String, String> args)`）**：对 `args.get("message")` 执行 `BroadcastTextSanitizer.sanitizeSystemNotice(rawMsg, 240)` 写入审计表 `p9_admin_announcements`，同时向 `buildNoticePacket` 传入未转义原文（避免二次转义）。
3. **`server-source/src/main/java/org/jfzr/economy/ChatSync.java`**
   - **`L360-L369`（`encodeBroadcastToWorld(...)`）**：保留公共静态方法签名兼容既有调用与单测。
   - **`L439-L465`（`consumeAndBroadcastMegaphone`，调用点 `L461`）**：将 `encodeBroadcastToWorld("WORLD", name, text, design, 0)` 迁移为单次净化后由 `L019S2cFrameCodec.encodePlayerBroadcastToWorld(rawSenderName, owner, maskedRawMessage, sanitizedDesign, 0)` 封包（脏词脱敏在转义前执行，禁止与 `ChatMessagePolicy.plain` 叠加二次转义）。
4. **`server-source/src/main/java/org/jfzr/feature/P12ProgressionMiscService.java`**
   - **`L559-L567`（`buildAnnoncePush(String playerName, int level, String itemName)`）**：保留三参签名向后兼容玩家事件默认 `Type=1`，新增重载：
     ```java
     public static Packet buildAnnoncePush(
         org.jfzr.expansion.l019.L019S2cFrameCodec.AnnonceNoticeType type,
         String playerName,
         int characterId,
         int level,
         String itemName) {
       return org.jfzr.expansion.l019.L019S2cFrameCodec.encodeAnnoncePush(
           type, playerName, characterId, level, itemName);
     }
     ```

### 3.3 阶梯停服倒计时与动态世界状态（`0xAD41` / `0xFF6D`）

1. **`server-source/src/main/java/org/jfzr/ServerListenerRun.java`**
   - **`L259-L281`（`awaitShutdown()`）**：在 `AdminControlPlane.configured(...)`（`L268`）前执行 `WorldStatusBroadcastEncoder.verifyWireParity()` 并初始化 `ShutdownCountdownCoordinator`：
     - 广播回调统一委托 `packet -> l019Broadcaster.broadcastToAuthenticatedGame(packet).enqueued()`；
     - 冻结落盘回调触发 `SaveGuardian` 刷盘；
     - `onShutdownReady` 绑定 `shutdownSignal::countDown`。
   - **`L296-L325`（`close()`）**：在 `L312`（`closeStep("admin-console", ...)`）之后增加 `closeStep("shutdown-countdown", () -> closeIfPresent(shutdownCoordinator))`。
2. **`server-source/src/main/java/org/jfzr/handler/WorldStatusHandler.java:L29-L32` 与 `server-source/src/main/java/org/jfzr/game/GameMessageDelivery.java:L222-L237`**
   - `WorldStatusHandler.onConnect`（`L29-L32`）保持不变。
   - 在 `GameMessageDelivery.sendWorldStatus(Session clientSession)`（`L222-L237`）入口处，若已挂载 `shutdownCoordinator`，优先发送 `shutdownCoordinator.currentWorldInfoPacket()`，否则回退原 `WorldStatusPush.buildBody(...)`。
3. **`server-source/src/main/java/org/jfzr/admin/AdminControlPlane.java:L697-L704` 与 `server-source/src/main/java/org/jfzr/admin/LiveGmOperator.java`**
   - 复用现有 `/api/gm` POST 入口（`AdminControlPlane.java:L697-L704`），不新增裸露 HTTP 路由。
   - **`LiveGmOperator.execute`（`L407-L455`）**：在 `switch (action)` 新增 `shutdown_schedule`、`shutdown_extend`、`shutdown_cancel`、`shutdown_status` 分支，**强制校验 `user.role() == AdminAuth.Role.SUPER_ADMIN`**，非超级管理员记录 `recordSecurityDenial(GmDataOperations.DenialTier.AUTH_RBAC, ..., 403)` 并抛出 `AdminAuth.Denied(403)`。
   - **`LiveGmOperator.executeInGameCommand`（`L853-L886`）**：在 `L880-L886` `switch (sub)` 新增 `case "shutdown"`（支持 `<seconds> [reason]` / `extend <seconds> [reason]` / `cancel [reason]` / `status`），同样强制仅允许 `SUPER_ADMIN`，拒绝时记录 `recordDeniedGmAttempt` 并返回 `access_denied`。

### 3.4 +15 高强与稀有掉落全服通告门控

1. **`server-source/src/main/java/org/jfzr/game/EnhanceSync.java`**
   - **`L157`**（`executeRequest` 中 `publishMaterialAndResult(ctx, clientSession, attempt, inv, downgraded);` 之后、`L158` `QuestSync` 之前）新增 2 行：
     ```java
     org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.shared()
         .onEnhanceCommitted(ctx, clientSession, attempt, inv, grades);
     ```
   - 位于 SQLite 强化事务提交与个人结果下发之后；内部异常隔离，绝不回滚已提交强化事务或中断任务同步。
2. **稀有掉落结算预留挂点**（副本/活动/Boss 掉落入包事务提交后、使用服务端权威 `ItemInfo` 元数据调用）：
   ```java
   org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.shared()
       .onRareDropCommitted(ctx, clientSession, itemSerial, itemId, itemName, grade, gold);
   ```

### 3.5 世界 Boss / 公会 Boss / 团本 / 活动公告实时推送

1. **`server-source/src/main/java/org/jfzr/game/GameContext.java`**
   - 构造末尾（`database`、`sessions`、`l019Broadcaster` 就绪后）创建 `WorldBossAndEventPushDispatcher`（传入 `l019Broadcaster::deliverNotice` 作为 `packetSender`），依次调用 `attachRaidEventListener()` 与 `start()`。
   - **`L440`（`close()`）** 顶部释放 `l019PushDispatcher.close()`（幂等停调度器并恢复原 `RaidEventListener`）。
2. **`server-source/src/main/java/org/jfzr/pvp/GuildExpeditionService.java:L3317-L3357`**
   - 在 `handleSummonGuildBoss` 提交成功（`result == 0 && syncedGuildId[0] > 0L`，`L3354-L3356`）后触发 `ctx.l019PushDispatcher().pushGuildBossSummoned(syncedGuildId[0])`（内置定时巡检亦对 `guild_boss_spawn` 活跃记录兜底）。
3. **`server-source/src/main/java/org/jfzr/world/zenithboss/WorldBossService.java:L323-L345,L428` 与 `WorldBossQueries.java:L164-L167`**
   - 在新实例生成（`spawnInstance`）、伤害记账击杀（`recordDamage` 返回 `killedNow() == true`）及窗口过期（`expireOverdue > 0`）后调用 `ctx.l019PushDispatcher().broadcastWorldBossSnapshot(inst)`；T-5m / T-1m 预警由 5 秒巡检去重兜底。
4. **`server-source/src/main/java/org/jfzr/pvp/RaidInstanceService.java`**
   - **`L443`（`setEventListener`）**：`attachRaidEventListener()` 自动链式订阅 `STARTED`、`STAGE_ADVANCED`、`CLEARED`、`FAILED`、`DISBANDED` 并推送 `0xCD99`。
   - **可选失败路径增强**：`OP_START_RAID` 阻断（`L2234-L2236`）与入团申请失败（`L2710-L2731`、`L2770-L2793`）可按需调用 `ctx.l019PushDispatcher().pushRaidSystemMessage(raidSerial, result, outcome.message(), 0)`。
5. **`server-source/src/main/java/org/jfzr/handler/GatewayHandler.java:L448-L473`**
   - 在 `replayLoginBatch` 的 `clientSession.loginBatchSent(true);`（**`L471`**）之后追加：
     ```java
     if (!entries.contains(8) && this.ctx.l019PushDispatcher() != null) {
       this.ctx.l019PushDispatcher().pushEventNoticeToSession(clientSession);
     }
     ```
   - 保持 `config.properties` 默认 `loginbatch.reply.indices=13` 不变；运行期更新 `login_configuration_definition`（`message_index=8`）后由巡检自动广播 `[0xD085, 0xF6BC]`。

---

## 4. 一键验收命令与实机联调未证实项

### 4.1 本地确定性一键验收（仓库根目录执行）

```bash
# 1. 确认零临时 PR 后缀残留引用
git grep -n "_PR897" && exit 1 || echo "OK: 0 residual references"

# 2. 全量构建 server.jar（JDK 21）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 3. 一次性编译并运行全部 5 组 L019 回归测试（输出目录放 /tmp 避免污染工作区）
mkdir -p /tmp/l019-test-classes
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l019-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L019ServerPushEventBroadcasterTest.java \
  server-source/src/test/java/org/jfzr/expansion/L019BroadcastSanitizerTest.java \
  server-source/src/test/java/org/jfzr/expansion/L019ShutdownCountdownTest.java \
  server-source/src/test/java/org/jfzr/expansion/L019EnhanceRareDropBroadcastGateTest.java \
  server-source/src/test/java/org/jfzr/expansion/L019BossRaidEventPushTest.java

for cls in \
  org.jfzr.expansion.L019ServerPushEventBroadcasterTest \
  org.jfzr.expansion.L019BroadcastSanitizerTest \
  org.jfzr.expansion.L019ShutdownCountdownTest \
  org.jfzr.expansion.L019EnhanceRareDropBroadcastGateTest \
  org.jfzr.expansion.L019BossRaidEventPushTest; do
  LC_ALL=C.UTF-8 java -ea -Xmx512m \
    -cp "/tmp/l019-test-classes:server-source/build/server.jar:app/lib/*" \
    "$cls"
done
```

### 4.2 实机客户端联调未证实项（总路由接线后人工复核）

- `0x2DBC`：`Type = 1` 与 `Type = 2` 在客户端横幅模板的实际映射（见第 2.1 节仲裁规则）。
- `0x4E4A`：`ChannelName = "WORLD"` 与 `"SYSTEM_NOTICE"` 在聊天栏频道标签的渲染样式。
- `0xAD41`：`Shutdown = 1 / 0` 与 `KickTime` 对停服倒计时条的弹出/关闭表现（已参数化 `Config.activeShutdownFlag`）。
- `0xFF6D`：`WorldStatus = "MAINTENANCE"` 与 `PlayerCreateDisabled = true/false` 在选服界面的维护态与恢复表现（已参数化 `Config.maintenanceWorldStatus`）。
- `0xD479` / `0xF6CC` / `0xCD99` / `0xD085`+`0xF6BC`：双账号跨公会、跨团本在线实机验证受众隔离与热更新无卡死。

---

## 5. 单条权威回滚步骤

- **总路由接线后紧急回滚（推荐，保留 L019 隔离包零数据迁移）**：对总路由接线提交执行单条撤销即可恢复全部共享文件至接线前状态：
  ```bash
  git revert --no-edit <L019_WIRING_COMMIT_SHA>
  ```
- **彻底移除 L019 独立扩展包（仅在未接线或已回滚接线后执行）**：
  ```bash
  git rm -r server-source/src/main/java/org/jfzr/expansion/l019 \
            server-source/src/test/java/org/jfzr/expansion/L019*Test.java \
            docs/expansion_wiring/L019_wiring.md
  ```

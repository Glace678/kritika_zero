# L019 次日一键接入清单（公告文本净化器与协议来源隔离编解码器）

## 1. 背景与独立扩展产物

为严格遵守 200 路并发硬文件锁，本轮仅在独立包与文档目录新增以下文件，未改动任何存量共享 `.java` 文件：

- `server-source/src/main/java/org/jfzr/expansion/l019/BroadcastTextSanitizer.java`
- `server-source/src/main/java/org/jfzr/expansion/l019/L019S2cFrameCodec.java`
- `server-source/src/test/java/org/jfzr/expansion/L019BroadcastSanitizerTest.java`
- `docs/expansion_wiring/L019_wiring.md`

基线提交：`7762519cf4b71769a47675f59cc31976ddbb3a4b`

---

## 2. 单次净化边界约束（防止二次转义）

`BroadcastTextSanitizer.escapeRichText` 会依次转义 `& -> &amp;`、`< -> &lt;`、`> -> &gt;`、`[ -> &#91;`、`]` -> `&#93;`。接线时必须遵守以下边界：

1. **长度上限在转义前校验**：`sanitizePlayerBody` / `sanitizeSystemNotice` 均先对原始未转义文本校验码点上限（玩家 `120` 码点、GM `240` 码点），再执行富文本转义。
2. **禁止重复净化**：
   - 若上游（如 `ChatSync.handleUseMegaphone`）已通过 `ChatMessagePolicy.plain` 或 `BroadcastTextSanitizer.sanitizePlayerBody` 完成正文净化，不得在下游再次传入 `L019S2cFrameCodec.encodePlayerBroadcastToWorld` 做二次转义，否则 `&lt;` 会被二次展开为 `&amp;lt;`。
   - 推荐做法：**统一由 `L019S2cFrameCodec` 接管原始输入净化与封包**，或在 `ChatSync` 侧将原始 `req.message()` 交给 `L019S2cFrameCodec.encodePlayerBroadcastToWorld` 并在 `ChatMessagePolicy` 仅保留频控、设计白名单与脏词脱敏（注意脏词脱敏需在 `escapeRichText` 之前执行）。

---

## 3. 四处存量共享文件最小接入替换点

### 3.1 `server-source/src/main/java/org/jfzr/economy/ChatMessagePolicy.java`

- **目标行号**：`L31-L34`, `L134-L144`, `L163-L196`, `L213-L237`
- **替换说明**：
  1. 在 `plain(String text)`（`L134-L144`）中先执行 `BroadcastTextSanitizer.sanitizePlayerBody` 的前缀/控制字符校验与脏词脱敏：
     ```java
     static String plain(String text) {
       if (text == null || text.length() > MAX_RAW_LENGTH) {
         throw new IllegalArgumentException("Chat is too long");
       }
       if (BroadcastTextSanitizer.hasDisallowedCodePoint(text)) {
         throw new IllegalArgumentException("Invalid chat text");
       }
       String value = text.strip();
       int n = value.codePointCount(0, value.length());
       if (n == 0 || n > MAX_CODE_POINTS || BroadcastTextSanitizer.hasForgedSystemPrefix(value)) {
         throw new IllegalArgumentException("Invalid chat text");
       }
       return BroadcastTextSanitizer.escapeRichText(maskProfanity(value));
     }
     ```
  2. 将 `sanitizeSenderName(String rawName, int characterId)`（`L163-L196`）的保留词判定（`isReservedSenderTitle`）与富文本转义（`escapeMarkup`）委托给 `BroadcastTextSanitizer.isReservedSenderTitle(...)` 与 `BroadcastTextSanitizer.escapeRichText(...)`，保留原有审计告警日志。
  3. 将 `escapeMarkup(String value)`（`L235-L237`）直接委托给 `BroadcastTextSanitizer.escapeRichText(value)`，补齐 BBCode `[`/`]` 转义。
- **保持不变**：`ALLOWED_MEGAPHONE_DESIGNS`、频控窗口（`NORMAL_WINDOW` / `MEGAPHONE_WINDOW` / `CROSS_CHANNEL_WINDOW`）及 `maskProfanity`。

### 3.2 `server-source/src/main/java/org/jfzr/admin/GmCommunityOperations.java`

- **目标行号**：`L181-L197`
- **替换说明**：
  1. 在 `broadcastNotice(AdminAuth.Login user, Map<String, String> args)`（`L194-L197`）中，保留 `AdminSupport.text(args, "message", 240)` 的基础入参校验或直接将原始 `args.get("message")` 传入 `BroadcastTextSanitizer.sanitizeSystemNotice(rawMsg, 240)`，确保审计表 `p9_admin_announcements` 与审计日志记录的 `msg` 均已完成 GFx HTML 与 BBCode 转义（注意不要在 `buildNoticePacket` 中重复转义）。
  2. 将 `buildNoticePacket(String actor, String rawMessage)`（`L181-L192`）切换为调用 `L019S2cFrameCodec.encodeSystemAnnoncePush(actor, rawMessage)`，使 GM 全服公告以 `0x2DBC` `Type = 2`（`SYSTEM_GM_NOTICE`）下发。
- **参数映射**：
  - `user.user()` -> `rawActor`（经 `sanitizeSystemLabel` 净化后写入 `PlayerID`）
  - `args.get("message")` -> `rawMessage`（经 `sanitizeSystemNotice(..., 240)` 净化后写入 `TargetItemName`）

### 3.3 `server-source/src/main/java/org/jfzr/economy/ChatSync.java`

- **目标行号**：`L342-L351`, `L438-L444`
- **替换说明**：
  1. 在 `consumeAndBroadcastMegaphone`（`L438-L444`）中，将 `encodeBroadcastToWorld("WORLD", name, text, design, 0)` 替换为：
     - 若 `name` 与 `text` 尚未转义，直接调用 `L019S2cFrameCodec.encodePlayerBroadcastToWorld(rawSenderName, owner, rawMessage, sanitizedDesign, 0)`；
     - 若上游 `handleUseMegaphone` 已完成 `ChatMessagePolicy.plain`（含脏词脱敏与转义）及 `resolveSenderName`（含 `sanitizeSenderName`），则先对原始输入调用 `maskProfanity`，再交由 `L019S2cFrameCodec.encodePlayerBroadcastToWorld` 一次性完成净化与 `0x4E4A` 编码，避免二次转义。
  2. 保留 `encodeBroadcastToWorld(...)` 公共静态方法签名以兼容历史单测与调用方。
- **参数映射**：
  - `rawSenderName` + `owner` -> `PlayerId`（强制 `sanitizeSenderName`）
  - `req.message()` -> `Message`（强制 `sanitizePlayerBody(..., 120)`）
  - `sanitizedDesign` -> `PremiumType`
  - `0` -> `SenderVipStepType`
  - 固定 `ChannelName = "WORLD"`

### 3.4 `server-source/src/main/java/org/jfzr/feature/P12ProgressionMiscService.java`

- **目标行号**：`L536-L544`
- **替换说明**：
  1. 新增带来源类型的重载方法，委托给 `L019S2cFrameCodec`：
     ```java
     public static Packet buildAnnoncePush(
         L019S2cFrameCodec.AnnonceNoticeType type,
         String playerName,
         int characterId,
         int level,
         String itemName) {
       return L019S2cFrameCodec.encodeAnnoncePush(type, playerName, characterId, level, itemName);
     }
     ```
  2. 保留原有三参签名 `buildAnnoncePush(String playerName, int level, String itemName)` 向后兼容存量玩家强化/掉落事件调用（默认走 `AnnonceNoticeType.PLAYER_EVENT` / `Type=1`）。

---

## 4. 客户端联调兼容性与平滑回退说明

当前仓库仅包含服务端源码与 `p12_s2c_catalog.tsv` 线缆布局（`0x2DBC` 含 `Type|i32`，`0x4E4A` 含 `ChannelName|wstring`），尚未做客户端二进制实机渲染验证。次日接线后联调需确认：

1. 客户端对 `0x2DBC` `Type = 2`（`SYSTEM_GM_NOTICE`）的 UI 样式展示是否正常；若旧客户端仅识别 `Type = 1`，仅需调整 `L019S2cFrameCodec.AnnonceNoticeType.SYSTEM_GM_NOTICE` 的线缆映射值，无需改动任何业务调用方。
2. 客户端对 `0x4E4A` `ChannelName = "SYSTEM_NOTICE"` 的频道标签渲染是否正常；如需回退，仅需调整 `L019S2cFrameCodec.SYSTEM_CHANNEL_NAME` 常量配置。

---

## 5. 回滚方式

- **本轮未接线前**：直接删除以下 4 个新增文件即可完全回滚，对线上链路零影响：
  - `server-source/src/main/java/org/jfzr/expansion/l019/BroadcastTextSanitizer.java`
  - `server-source/src/main/java/org/jfzr/expansion/l019/L019S2cFrameCodec.java`
  - `server-source/src/test/java/org/jfzr/expansion/L019BroadcastSanitizerTest.java`
  - `docs/expansion_wiring/L019_wiring.md`
- **次日接线后**：对第 3 节的 4 个共享文件执行单提交 `git revert` 即可恢复原有调用链，保留独立扩展包不受影响。

---

<!-- Merged from PR #857 -->

# L019 阶梯停服倒计时与 0xAD41/0xFF6D 扩展接线指南

本文档用于次日将 `org.jfzr.expansion.l019` 扩展包挂载到 `kritika_zero` 服务端管理端、世界状态推送与停机链路。当前扩展包已完全隔离在新增目录中，未修改任何存量共享文件。

## 1. 模块清单与职责

- `server-source/src/main/java/org/jfzr/expansion/l019/WorldStatusBroadcastEncoder.java`
  - `OP_SET_SHUTDOWN_INFO = 0xAD41` (`44353`)：`SessionSystem::SetShutDownInfo`，严格按 `p12_s2c_catalog.tsv:L791` 写入 `Shutdown|i32;KickTime|i32`（固定 8 字节）。
  - `OP_WORLD_INFO = 0xFF6D` (`65389`)：`SessionSystem::WorldInfo`，严格按 `p12_s2c_catalog.tsv:L807` 写入全部 11 字段（含 `Info|struct_hdr|16655|45571`、实时 `TotalCapacity`/`TotalPlayerCount`、`PlayerCreateDisabled`、`BannerListUrl`、`ErrorReportUrl`），默认参数与 `WorldStatusPush.buildBody` 逐字节一致。
  - 启动自检：`WorldStatusBroadcastEncoder.verifyWireParity()`。
- `server-source/src/main/java/org/jfzr/expansion/l019/ShutdownCountdownCoordinator.java`
  - 状态机：`IDLE -> COUNTING_DOWN -> FREEZING_AND_FLUSHING -> SHUTDOWN_READY`。
  - 默认阶梯：`600s (10m) -> 300s (5m) -> 60s (1m) -> 30s -> 10s`，默认归零前 5 秒进入冻结落盘窗口，落盘超时保护默认 30 秒。
  - 幂等与防幽灵帧：单调递增 `generation` 令牌校验；`AutoCloseable` 释放自有调度器。

---

## 2. 精确挂载点与接线代码

### 2.1 协调器实例化与优雅停机信号接线
- **目标文件**：`server-source/src/main/java/org/jfzr/ServerListenerRun.java:L177-236`
- **挂载位置**：
  1. 在 `awaitShutdown()`（`L177-198`）创建 `AdminControlPlane` 前初始化 `ShutdownCountdownCoordinator`，将 `onShutdownReady` 绑定到 `shutdownSignal::countDown`。
  2. 在 `close()`（`L213-236`）中 `closeStep("admin-console", ...)` 之后增加 `closeStep("shutdown-countdown", () -> closeIfPresent(shutdownCoordinator))`，确保异常退出时取消未执行定时器。
- **推荐组装代码**：

```java
WorldStatusBroadcastEncoder.verifyWireParity();

ShutdownCountdownCoordinator shutdownCoordinator =
    new ShutdownCountdownCoordinator(
        ShutdownCountdownCoordinator.Config.defaults(),
        () -> new WorldStatusBroadcastEncoder.WorldInfoSnapshot(
            1L,
            config.worldName(),
            config.worldName(),
            config.advertiseHost() + ":" + config.gatewayPort(),
            config.worldStatusText(),
            500L, // 可替换为 config.maxPlayers() 或容量配置
            context.sessions().byStage(Stage.GAME).size(),
            false,
            "",
            ""),
        packet -> {
          int delivered = 0;
          for (var session : context.sessions().byStage(Stage.GAME)) {
            if (session.characterId() > 0 && session.channel() != null && session.channel().isActive()) {
              context.sendPacket(session, packet);
              delivered++;
            }
          }
          return delivered;
        },
        flushCtx -> {
          long t0 = System.currentTimeMillis();
          // 在此调用业务冻结与脏数据刷盘（如 SaveGuardian / GameContext flush）
          if (guardian != null) {
            guardian.flushNow(); // 按实际刷盘入口替换
          }
          return ShutdownCountdownCoordinator.FlushResult.ok(
              System.currentTimeMillis() - t0, "pre_shutdown_flush_ok");
        },
        shutdownSignal::countDown);
```

### 2.2 动态 `0xFF6D` 世界状态接入单播替换
- **目标文件**：
  - `server-source/src/main/java/org/jfzr/handler/WorldStatusHandler.java:L29-32`
  - `server-source/src/main/java/org/jfzr/game/GameMessageDelivery.java:L222-237`
- **挂载方式**：
  - `WorldStatusHandler.onConnect`（`L29-32`）仍调用 `this.ctx.sendWorldStatus(clientSession)`，无需改动 `WorldStatusHandler` 签名。
  - 在 `GameMessageDelivery.sendWorldStatus(Session clientSession)`（`L222-237`）中，若已挂载 `shutdownCoordinator`，优先发送 `shutdownCoordinator.currentWorldInfoPacket()`，否则回退原 `WorldStatusPush.buildBody(...)`：

```java
void sendWorldStatus(Session clientSession) {
  ShutdownCountdownCoordinator coordinator = context.shutdownCoordinator();
  if (coordinator != null) {
    Packet dynamicPacket = coordinator.currentWorldInfoPacket();
    this.sendPacket(clientSession, dynamicPacket);
    return;
  }
  // 回退存量静态单播逻辑 (L223-236)
}
```

### 2.3 HTTP 管理端接口 (`/api/gm`) 权限与路由接线
- **目标文件**：
  - `server-source/src/main/java/org/jfzr/admin/AdminControlPlane.java:L546-551`（复用现有 `/api/gm` POST 入口与审计落库，无需新增裸露路由）
  - `server-source/src/main/java/org/jfzr/admin/LiveGmOperator.java:L243-286`
- **权限要求**：
  - 停服倒计时属于高危操作，**强制限制为 `AdminAuth.Role.SUPER_ADMIN`**（与 `edit_character`、`backup`、`rollback` 保持一致；非 `SUPER_ADMIN` 记录 `recordSecurityDenial(..., 403)` 并抛出 `AdminAuth.Denied(403)`）。
- **推荐 `LiveGmOperator.execute` 分支（`L251-285`）**：

```java
case "shutdown_schedule", "shutdown_extend", "shutdown_cancel", "shutdown_status" -> {
  if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
    recordSecurityDenial(user.address(), user.user(), user.role(), action, 403);
    throw new AdminAuth.Denied(403);
  }
  yield handleShutdownAction(user, action, args);
}
```

其中 `handleShutdownAction` 映射：
- `shutdown_schedule`：解析 `duration_sec`（默认 `600`）、`reason`，调用 `shutdownCoordinator.scheduleShutdown(durationSec, reason, user.user())`。
- `shutdown_extend`：解析 `remaining_sec`、`reason`，调用 `shutdownCoordinator.extendShutdown(remainingSec, reason, user.user())`。
- `shutdown_cancel`：解析 `reason`，调用 `shutdownCoordinator.cancelShutdown(reason, user.user())`。
- `shutdown_status`：返回 `shutdownCoordinator.snapshot()` 序列化视图。

### 2.4 游戏内 `/gm` 命令接线
- **目标文件**：`server-source/src/main/java/org/jfzr/admin/LiveGmOperator.java:L575-605`
- **权限要求**：
  - 在 `executeInGameCommand`（`L591-605`）中，仅允许 `role == AdminAuth.Role.SUPER_ADMIN`（或显式授权的高级 GM 角色）执行 `/gm shutdown` 子命令；普通 GM/VIEWER 调用记录 `recordDeniedGmAttempt` 并返回 `access_denied`。
- **推荐子命令语法（`L597-604` switch 新增分支）**：
  - `/gm shutdown <seconds> [reason]` -> `scheduleShutdown(seconds, reason, account)`
  - `/gm shutdown extend <seconds> [reason]` -> `extendShutdown(seconds, reason, account)`
  - `/gm shutdown cancel [reason]` -> `cancelShutdown(reason, account)`
  - `/gm shutdown status` -> `snapshot()`

---

## 3. 次日真实客户端联调核验清单

以下两项在服务端静态源码中无客户端硬编码定义，次日接通真实客户端时需逐项核验（均已在 `ShutdownCountdownCoordinator.Config` 中参数化，无需改代码即可调整）：

1. **`0xAD41` (`SessionSystem::SetShutDownInfo`, 客户端 `OnPacket` `0x00c5c5b0`)**：
   - 验证 `Shutdown=1, KickTime=600` 是否弹出/刷新系统停服倒计时条。
   - 验证 `Shutdown=0, KickTime=0` 是否立即关闭倒计时条且不误踢玩家。
   - 若客户端要求其他非零标志值（如 `2`），仅需调整 `Config.activeShutdownFlag`。
2. **`0xFF6D` (`SessionSystem::WorldInfo`, 客户端 `OnPacket` `0x00c69280`)**：
   - 验证 `WorldStatus="MAINTENANCE"` 与 `PlayerCreateDisabled=true` 在选服界面是否展示维护态并禁用创角按钮。
   - 若客户端选服文案映射为 `"CLOSE"` / `"INSPECTION"` / `"CHECK"`，仅需调整 `Config.maintenanceWorldStatus`。
   - 验证取消倒计时后重推 `"COMFORTABLE"` 与 `PlayerCreateDisabled=false` 客户端能实时恢复。

---

## 4. 回滚策略

1. **接线前**：直接删除以下 4 个新增文件即可 100% 恢复基线，零存量影响：
   - `server-source/src/main/java/org/jfzr/expansion/l019/WorldStatusBroadcastEncoder.java`
   - `server-source/src/main/java/org/jfzr/expansion/l019/ShutdownCountdownCoordinator.java`
   - `server-source/src/test/java/org/jfzr/expansion/L019ShutdownCountdownTest.java`
   - `docs/expansion_wiring/L019_wiring.md`
2. **接线后**：在 `ServerListenerRun` 将 `shutdownCoordinator` 置空或移除上述 4 处调用，`GameMessageDelivery.sendWorldStatus` 自动回退至原 `WorldStatusPush.buildBody`，`AdminControlPlane`/`LiveGmOperator` 恢复原路由表，不影响存量单播与 `STOP` 停机流程。

---

<!-- Merged from PR #894 -->

# L019 扩展挂载说明：+15 高强与稀有掉落全服通告门控

## 1. 模块位置

- 生产代码：`server-source/src/main/java/org/jfzr/expansion/l019/EnhanceRareDropBroadcastGate.java`
- 节流组件：`server-source/src/main/java/org/jfzr/expansion/l019/BroadcastRateLimiter.java`
- 单元测试：`server-source/src/test/java/org/jfzr/expansion/L019EnhanceRareDropBroadcastGateTest.java`

本阶段严格遵守 200 路全并发硬文件锁，未修改任何存量共享 `.java` 文件。

## 2. 强化结算挂载点（次日合流 2 行接入）

目标文件：`server-source/src/main/java/org/jfzr/game/EnhanceSync.java`

在 `executeRequest` 方法第 `157` 行 `publishMaterialAndResult(ctx, clientSession, attempt, inv, downgraded);` 之后新增以下 2 行调用：

```java
      publishMaterialAndResult(ctx, clientSession, attempt, inv, downgraded);
      org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.shared()
          .onEnhanceCommitted(ctx, clientSession, attempt, inv, grades);
      new QuestSync(ctx).publishCommittedQuestChanges(clientSession, owner, attempt.changedQuests());
```

### 上下文参数与执行顺序说明

- `ctx` (`GameContext`)：提供数据库连接（读取服务端权威品阶 `EnhanceService.gradeColumnExpr`）、角色 DAO（解析权威角色名）及 `sessions()` / `sendPacket`。
- `clientSession` (`Session`)：当前已认证发起者会话（提供 `characterId()`）。
- `attempt` (`EnhanceService.Attempt`)：已提交的强化事务结果（仅当 `attempt.improved() == true` 且 `attempt.level() >= 15` 才触发数据库品阶查验与令牌桶判断；其余情况零 DB 查询、零副作用立即返回）。
- `inv` (`List<FeatureDb.InvRow>`)：事务提交后的最新背包快照（作为物品 ID 辅助定位）。
- `grades` (`List<String>`)：由 `QuestGradeOrder.forContext(ctx)` 解析的品阶顺序列表；为空时自动回退至严格白名单 `RARE/RARE1/RARE2/EPIC/UNIQUE/LEGEND/MYTH`。
- **事务与异常隔离**：该 2 行调用位于 SQLite 强化事务提交、个人背包与 `0x18AE` 发送之后；`onEnhanceCommitted` 内部捕获所有运行时异常并逐会话隔离发送失败，绝不回滚已提交强化事务或中断后续任务同步。

## 3. 稀有掉落结算预留挂点（1 行接入）

在副本/活动/Boss 稀有掉落完成入包提交并确认服务端权威物品元数据后，直接调用：

```java
org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.shared()
    .onRareDropCommitted(ctx, clientSession, itemSerial, itemId, itemName, grade, gold);
```

### 前置条件

1. 必须在掉落入包事务成功提交后调用，禁止在事务回滚前触发。
2. `itemId`、`itemName`、`grade` 必须来自服务端 `ItemInfo` / 结算表权威记录，严禁使用客户端上行字段。
3. 仅命中服务端稀有品阶白名单（默认 `RARE` 及以上，可通过构造参数收紧为 `LEGEND`/`MYTH` 子集）且通过按角色（2 令牌 / 30s）与全服（10 令牌 / 3s）双层令牌桶后，才会向在线 `Stage.GAME` 活跃会话推送 `0x2DBC`（`Type = 2`）与 `0x4E4A` 帧。

## 4. 紧急回滚方式

移除 `EnhanceSync.java:L157` 后新增的 2 行调用（及稀有掉落处的 1 行调用）即可立即恢复基线行为。本扩展不新增数据库表或持久化状态，令牌桶为进程内内存态，无需任何数据库迁移或数据清理。

## 5. 合流后实机冒烟复核项（未证实前提）

- `0x2DBC`（`AnnonceSystem::WorldNoticeByUser`）已严格按 `p12_s2c_catalog.tsv:L99` 填充全部 7 个字段（`Type`、`PlayerID`、`Level`、`TargetItemName`、`ResultItemNames` 空数组、`LinkItemRdbSerial`、`Gold`），并通过 `P12BinaryWireCodec.decodeS2c` 零剩余字节往返验证。
- 实机客户端对 `Type = 1`（强化）与 `Type = 2`（稀有掉落）的横幅模板映射，以及 `0x4E4A` 中 `ChannelName = "WORLD"` 的聊天栏频道渲染样式，需在次日合流后的实机/协议冒烟阶段确认。

---

<!-- Merged from PR #904 -->

# L019 零阻塞全服广播总线最小接线清单

## 1. 组件清单（隔离扩展包）

- `server-source/src/main/java/org/jfzr/expansion/l019/ServerPushEventBroadcaster.java`
  - 独立无状态全服广播总线与单目标公告守卫；只读注入 `SessionManager`。
  - 双重过滤（`Stage.GAME`、`handshakeDone()`、非空 `account()`、`characterId() > 0`、`!isRevoked()`、`channel() != null && channel().isActive()`）。
  - 单次明文帧预编码（`FrameCodec.packetBuffer`）+ 每连接目标 EventLoop 独立克隆加密（`session.enc().encodeInPlace`）+ 零跨连接共享 `ByteBuf`。
  - 发送前与目标 EventLoop 侧双段 `channel.isWritable()` 非阻塞慢连接跳过，绝不在跳过时推进流密码状态。
- `server-source/src/main/java/org/jfzr/expansion/l019/BroadcastReceipt.java`
  - 单次全服广播同步扇出回执（Java 21 `record`）。
- `server-source/src/main/java/org/jfzr/expansion/l019/BroadcastMetricsSnapshot.java`
  - 基于 `LongAdder` 的无锁累计可观测指标快照（Java 21 `record`）。
- `server-source/src/test/java/org/jfzr/expansion/L019ServerPushEventBroadcasterTest.java`
  - 独立 `main` 入口定向回归测试（无 JUnit 依赖）。

---

## 2. 次日合入期最小 2 行接线

### 挂载点

`server-source/src/main/java/org/jfzr/Bootstrap.java:L322`（`installCoreServices(GameContext gameContext)` 内）

### 原代码（L322）

```java
org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(gameContext::sendPacket);
```

### 替换为以下 2 行

```java
var l019Broadcaster = new org.jfzr.expansion.l019.ServerPushEventBroadcaster(gameContext.sessions());
org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(l019Broadcaster::deliverNotice);
```

> 说明：`GmCommunityOperations.broadcastNotice` 在循环内自行累加 `delivered++`，挂载 `l019Broadcaster::deliverNotice` 后所有非 `Stage.GAME`、未握手、未登录、未选角、已撤销、空通道及不可写慢连接均会被安全拦截且零写包；真实落盘与跳过审计指标请从 `l019Broadcaster.metricsSnapshot()` 读取。

---

## 3. 可观测指标读取入口

若运维控制台或健康探针需要读取累计指标，可持有 `l019Broadcaster` 引用并调用：

```java
org.jfzr.expansion.l019.BroadcastMetricsSnapshot snap = l019Broadcaster.metricsSnapshot();
// 字段：attempted, enqueued, written, skippedIneligible, skippedOnLoopRecheck, droppedUnwritable, droppedRejected
```

---

## 4. 后续可选迁移：`ServerListenerRun.broadcast`

`server-source/src/main/java/org/jfzr/ServerListenerRun.java:L166-L175` 中的 `broadcast(Packet)` 当前逐会话调用 `context.sendPacket(session, packet)` 且缺少 `handshakeDone()` / `!isRevoked()` / `isWritable()` 预检。

后续解除文件锁后，可将 `ServerListenerRun.broadcast(Packet)` 迁移为单行委托：

```java
broadcaster.broadcastToAuthenticatedGame(packet);
```

从而同步消除 Buff/AI 调度广播路径上的 N 次 `Packet` 深拷贝与重写钩子空转。

---

## 5. 编译与回归验证命令

在 `server-source/` 目录下执行：

```bash
# 1. 全量编译与基线回归
JAVA_TOOL_OPTIONS=-Xmx2g python3 build.py
JAVA_TOOL_OPTIONS=-Xmx2g python3 test.py --skip-probes

# 2. 编译并运行 L019 定向回归测试
javac --release 21 -cp build/server.jar:../app/lib/* -d build/test-classes \
  src/test/java/org/jfzr/expansion/L019ServerPushEventBroadcasterTest.java
java -cp build/test-classes:build/server.jar:../app/lib/* \
  org.jfzr.expansion.L019ServerPushEventBroadcasterTest
```

---

## 6. 回滚方案

### 隔离阶段回滚（未接线前）

直接删除 L019 白名单新增文件即可零残留回退：

```bash
rm -rf server-source/src/main/java/org/jfzr/expansion/l019 \
       server-source/src/test/java/org/jfzr/expansion/L019ServerPushEventBroadcasterTest.java \
       docs/expansion_wiring/L019_wiring.md
```

### 接线后 1 行回滚

将 `server-source/src/main/java/org/jfzr/Bootstrap.java:L322` 恢复为：

```java
org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(gameContext::sendPacket);
```

---

<!-- PR #897 -->

# L019 声明式接线指南：世界 Boss / 公会 Boss / 团本系统消息 / 活动公告实时推送

本文档描述独立扩展包 `org.jfzr.expansion.l019`（`L019S2cFrameCodec` + `WorldBossAndEventPushDispatcher`）在统一合入阶段的最小接线清单。为遵守 200 路全并发硬文件锁，本扩展未修改任何存量共享 `.java` 文件或 `config.properties`。

---

## 1. 协议真值与 Opcode 锁定总表

| 协议 | 实测二进制 Opcode | 原生协议名 | 受众范围 | 编码入口 | 关键约束 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| 世界 Boss 状态推送 | `0xD479` (`54393`) | `RankSystem::GetWorldBossInfo` | 全服在线 `Stage.GAME` | `L019S2cFrameCodec_PR897.encodeWorldBossInfo(...)` | 未收录于 `p12_s2c_catalog.tsv`，按 `native_structured_schema.xml:L105` 编码，Apple 微秒（`1400-01-01` UTC 基准，`LoginProtocolCodec.appleMicroseconds`）+ `DATETIME_TAG=30425`（`<= 0` 或溢出安全回退 `0L`） |
| 公会 Boss 召唤通知 | `0xF6CC` (`63180`) | `GuildSystem::NoticeGuildBossSummoned` | 目标公会在线 `Stage.GAME` 成员 | `L019S2cFrameCodec.encodeNoticeGuildBossSummoned()` | `EMPTY` 零字节载荷，与 `P12BinaryWireCodec.encodeS2c(0xF6CC, Map.of())` 等价 |
| 团本系统消息 | `0xCD99` (`52633`) | `RaidSystem::RaidSystemMessage` | 目标团本在线 `Stage.GAME` 成员 | `L019S2cFrameCodec.encodeRaidSystemMessage(result, msg)` | `Result\|i32;Message\|wstring`，委托 `P12BinaryWireCodec.encodeS2c`，`null` 规整为空串 |
| 活动公告列表 | `0xD085` (`53381`) | `EventSystem::SetEventNoticeInfos` | 全服在线 `Stage.GAME` / 单会话登录补发 | `L019S2cFrameCodec.encodeEventNoticeInfos(rows)` | **严禁使用 `opcodes.csv` 公式哈希 `0x4FAC`**；LZMA `(3,0,2,16384)`，保留 `CompressedEventNoticeInfos` 与 `Propertices0..4` |
| 活动公告结束 | `0xF6BC` (`63164`) | `EventSystem::SetEventNoticeInfoEnd` | 与 `0xD085` 成对下发 | `L019S2cFrameCodec.encodeEventNoticeInfoEnd(serverTime)` | **严禁使用 `opcodes.csv` 公式哈希 `0x7750`**；Apple 微秒（`1400-01-01` 基准）+ `DATETIME_TAG=30425` |

---

## 2. 存量共享入口接线清单（5 处）

### 2.1 `GameContext` 启动与停机接线（生命周期锚点）

- **目标文件**：`server-source/src/main/java/org/jfzr/game/GameContext.java`
- **字段与 getter**：
  ```java
  private final org.jfzr.expansion.l019.WorldBossAndEventPushDispatcher l019PushDispatcher;

  public org.jfzr.expansion.l019.WorldBossAndEventPushDispatcher l019PushDispatcher() {
    return this.l019PushDispatcher;
  }
  ```
- **启动次序**（在 `GameContext` 构造末尾、`database` 与 `sessions` 就绪后）：
  ```java
  this.l019PushDispatcher = new org.jfzr.expansion.l019.WorldBossAndEventPushDispatcher(this);
  this.l019PushDispatcher.attachRaidEventListener();
  this.l019PushDispatcher.start();
  ```
- **停机次序**（在 `GameContext.close()` / 关闭连接前）：
  ```java
  this.l019PushDispatcher.close(); // 幂等停止定时巡检并恢复原有 RaidEventListener
  ```

### 2.2 `GuildExpeditionService.handleSummonGuildBoss` 接线（`0xF6CC` 即时推送）

- **目标文件**：`server-source/src/main/java/org/jfzr/pvp/GuildExpeditionService.java:L2612-L2647`
- **触发条件**：`result == 0` 且 `overrides.get("OidGuild")` 为正公会 ID。
- **参数映射**：`long guildId = ((Number) overrides.getOrDefault("OidGuild", 0L)).longValue();`
- **调用代码**：
  ```java
  if (result == 0 && guildId > 0L && ctx != null && ctx.l019PushDispatcher() != null) {
    ctx.l019PushDispatcher().pushGuildBossSummoned(guildId);
  }
  ```
- **兜底机制**：即使未显式接入该行，`WorldBossAndEventPushDispatcher` 的内置定时巡检也会以只读方式检测 `guild_boss_spawn` 表中新增的 `state='ACTIVE' AND boss_remaining_hp > 0` 记录并补发 `0xF6CC`。

### 2.3 `WorldBossService` / `WorldBossQueries` 接线（`0xD479` 毫秒级即时广播）

- **目标文件**：
  - `server-source/src/main/java/org/jfzr/world/zenithboss/WorldBossQueries.java`（`recordDamage` 击杀分支）
  - `server-source/src/main/java/org/jfzr/world/zenithboss/WorldBossService.java`（`spawnInstance`、`expireOverdue`）
- **触发条件**：
  1. 新世界 Boss 实例生成（`spawnInstance` 返回新实例）
  2. 伤害记账触发击杀（`DamageResult.killedNow() == true`）
  3. 窗口过期批量收敛（`expireOverdue` 变更行数 `> 0`）
- **调用代码**：
  ```java
  WorldBossService.latestInstance(conn, now)
      .ifPresent(inst -> ctx.l019PushDispatcher().broadcastWorldBossSnapshot(inst));
  ```
- **兜底与预警**：内置 5 秒周期巡检负责 T-5 分钟 / T-1 分钟开启前预警，以及状态跃迁（`ACTIVE` / `KILLED` / `EXPIRED`）的去重兜底广播。
- **只读排查备注（`Apple::DateTime` 跨路径口径对齐）**：`L019S2cFrameCodec_PR897.encodeWorldBossInfo` 已将 `0xD479` 的 `StartTime`/`EndTime`（`typeTag=30425`）统一切换为 `LoginProtocolCodec.appleMicroseconds`（`1400-01-01` UTC 纪元微秒），与同文件 `0xF6BC`（`ServerTime`）及 `ServerFrameCatalog.java:L342` 保持一致。次日合流接线时，请同步核查上游存量主动查询路径 `server-source/src/main/java/org/jfzr/world/zenithboss/WorldBossQueries.java`（`L101-L102`、`L300`）中的历史 `toDotNetTicks` 用法，避免主动查询（`WorldBossQueries.infoPacket`）与主动推送（`L019S2cFrameCodec_PR897.encodeWorldBossInfo`）在 `0xD479` 时间字段上出现口径分叉。

### 2.4 `RaidInstanceService` 团本事件与失败路径接线（`0xCD99`）

- **自动桥接（零改存量文件）**：`dispatcher.attachRaidEventListener()` 已通过 `RaidInstanceService.setEventListener(...)`（`L379`）链式订阅 `STARTED`、`STAGE_ADVANCED`、`CLEARED`、`FAILED`、`DISBANDED` 事件并自动向团本在线成员推送 `0xCD99`。
- **可选增强（失败路径即时提示）**：
  - `server-source/src/main/java/org/jfzr/pvp/RaidInstanceService.java:L1981`（`OP_START_RAID` 条件阻断）
  - `server-source/src/main/java/org/jfzr/pvp/RaidInstanceService.java:L2441`（入团申请失败）
  - 参数映射：
    - `raidSerial`：`outcome.raidSerial()` 或 `targetSerial`
    - `result`：`outcome.conditionResult() != 0 ? outcome.conditionResult() : 1`
    - `message`：`outcome.message()`
    - `excludeCharacterId`：`0`（全团广播）或 `characterId`（排除触发者自身）
  - 调用代码：
    ```java
    ctx.l019PushDispatcher().pushRaidSystemMessage(raidSerial, result, outcome.message(), 0);
    ```

### 2.5 `GatewayHandler.replayLoginBatch` 接线（`0xD085` + `0xF6BC` 登录补发）

- **目标文件**：`server-source/src/main/java/org/jfzr/handler/GatewayHandler.java:L213-L238`
- **背景**：`config.properties` 默认 `loginbatch.reply.indices=13`，默认登录批次不会下发 `case 8` (`0xD085`) 与 `case 9` (`0xF6BC`)。
- **调用代码**（在 `replayLoginBatch` 末尾、`clientSession.loginBatchSent(true)` 之后，保持 `config.properties` 默认值不变）：
  ```java
  if (!entries.contains(8) && this.ctx.l019PushDispatcher() != null) {
    this.ctx.l019PushDispatcher().pushEventNoticeToSession(clientSession);
  }
  ```
- **运行期热推送**：运营更新 SQLite `login_configuration_definition`（`message_index=8`）后，内置定时巡检检测到原始载荷 SHA-256 变化，自动向全部在线 `Stage.GAME` 会话成对推送 `[0xD085, 0xF6BC]`。

---

## 3. 端到端联调与验收检查步骤

1. **编译打包**：
   ```bash
   cd server-source
   JAVA_TOOL_OPTIONS=-Xmx2g python3 build.py --build-dir build
   ```
2. **运行 L019 确定性单元测试**（7 组字节对表 + 受众隔离 + 定时去重 + 监听器桥接）：
   ```bash
   cd server-source
   javac --release 21 -encoding UTF-8 -cp "build/server.jar:../app/lib/*" \
     -d build/l019-test-classes src/test/java/org/jfzr/expansion/L019BossRaidEventPushTest.java
   java -Xmx256m -cp "build/l019-test-classes:build/server.jar:../app/lib/*" \
     org.jfzr.expansion.L019BossRaidEventPushTest
   ```
3. **运行基线回归**：
   ```bash
   cd server-source
   JAVA_TOOL_OPTIONS=-Xmx2g python3 test.py --skip-probes
   ```
4. **实机联调核验**：
   - 登录 2 个不同公会、不同团本的测试账号进入城镇（`Stage.GAME`）。
   - 验证世界 Boss 预开启/开启/击杀时双端均收到 `0xD479` 且血量/最后一击字段与数据库一致。
   - 账号 A 召唤公会 Boss，确认仅同公会在线成员收到 `0xF6CC`，账号 B 未收到。
   - 账号 A 开启/推进/结束团本，确认仅团本内成员收到 `0xCD99` 且中文提示无乱码。
   - 更新 `login_configuration_definition` (`message_index=8`)，确认一个巡检周期内双端按序收到 `0xD085` + `0xF6BC` 且客户端公告栏刷新无卡死。

---

## 4. 回退策略

本扩展完全隔离于以下新增路径：
- `server-source/src/main/java/org/jfzr/expansion/l019/L019S2cFrameCodec.java`
- `server-source/src/main/java/org/jfzr/expansion/l019/WorldBossAndEventPushDispatcher.java`
- `server-source/src/test/java/org/jfzr/expansion/L019BossRaidEventPushTest.java`
- `docs/expansion_wiring/L019_wiring.md`

如需回退，直接删除上述文件即可 100% 恢复基线提交 `7762519c`，零存量副作用。

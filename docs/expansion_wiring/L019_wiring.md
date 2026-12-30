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

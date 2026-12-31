# L014 Expansion Wiring Guide: Title Meta Guard & Unified Sync Coordinator

## 1. Scope & File-Lock Compliance
- **Isolated package**: `org.jfzr.expansion.l014` (`L014TitleMetaGuard.java`, `L014TitleSyncCoordinator.java`)
- **Regression test**: `server-source/src/test/java/org/jfzr/expansion/L014TitleLifecycleGuardTest.java`
- **Zero-conflict guarantee**: No existing `.java` files modified; Astra off-limits files (`DailyTimer.java`, `QuestAuxiliaryDao.java`) remain untouched.

## 2. Next-Day Wiring Points

### 2.1 `QuestAuxiliaryDao.java` (lines 200-239)
- **Current issue**:
  - `ON CONFLICT` uses `expires_at <= 0 THEN 0`, promoting corrupted negative timestamps (`-1`) to permanent `0`.
  - `parsePeriodExpiry` falls back to `now + 7L * 86400L` (fail-open) on unrecognized non-empty `<PeriodOption>`.
- **Wiring target**:
  - Replace the body of `QuestAuxiliaryDao.saveTitleMeta(conn, owner, titleId, def)` with:
    ```java
    L014TitleMetaGuard.saveTitleMeta(
        conn, owner, titleId, def, System.currentTimeMillis() / 1000L);
    ```
  - Remove legacy `QuestAuxiliaryDao.parsePeriodExpiry`.

### 2.2 `QuestAuxiliarySync.java` (lines 56-62) & `QuestAuxiliaryCodec.java` (lines 16-34)
- **Current issue**:
  - `QuestAuxiliarySync.publish` pushes `0x23B5` from `questAuxiliaryDao.titles(...)` without checking `character_quest_title_meta` expiry and hardcodes permanent `ExpirationTime` (`271389657600000000L`).
- **Wiring target**:
  - Replace the `0x23B5` title loop in `QuestAuxiliarySync.publish` with `L014TitleSyncCoordinator.buildActiveTitlePackets(gameContext.database(), characterId, Instant.now().getEpochSecond())` (with existing per-session deduplication keyed by `characterId + ":title:" + view.oid()`).

### 2.3 `RoleBusinessFrames.java` (line 140)
- **Current issue**:
  - `case 8002` still delegates to legacy `this.panels.selectedTitleValues(inputSnapshot)` instead of `RoleSnapshotProjector.selectedTitleValuesAt`.
- **Wiring target**:
  - Delegate `case 8002` to `RoleSnapshotProjector.selectedTitleValues(this.ctx.database(), inputSnapshot.character().id())` (or `L014TitleSyncCoordinator.buildSelectedTitlesPacket`).

### 2.4 `P12ProgressionMiscService.java` (lines 528-531)
- **Current issue**:
  - `"TitleSystem"` (`0x9484`) only writes `title_expired_checked=CHECKED` without calling `TitleSelection.pruneExpiredAt` or refreshing `8002` + `0x221A`, causing up to 60s delay.
- **Wiring target**:
  - Hold a shared `L014TitleSyncCoordinator` instance (default 5-second per-character debounce).
  - On `"TitleSystem"` (`0x9484`), invoke:
    ```java
    titleSyncCoordinator.handleTitleExpired0x9484(
        gameContext, clientSession, Instant.now().getEpochSecond());
    ```
  - Only when expired slots are actually pruned will `8002` and `0x221A` (`ActorEquipmentStatusSync.publish`) be dispatched, preventing client-forged `0x9484` refresh storms.

## 3. Verification Commands
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# Compile & run L014TitleLifecycleGuardTest, TitleLifecycleFailClosedRegression, LoopG09TitleSnapshotCombatPowerRegression
```

---

<!-- Merged from PR #922 -->

# L014 工单线层编解码与精确 i32 回包网关挂载说明

## 1. 背景与根因

- **Opcode 错配**：`server-source/src/main/resources/opcodes.csv:1100,1302` 确认 `PetitionSystem::RequestSendPetition` 的原版哈希真值为 `0xCF2E (C2S) -> 0xAF0C (S2C)`，但现网 `Phase9Wire.java:82` 仅注册了兼容别名 `0xC50F -> 0x48CE`。
- **`RemainTime` 比特错位**：`server-source/src/main/resources/p12_s2c_catalog.tsv:598` 定义回包格式为 `Result|i32;RemainTime|i32`，但 `Phase9Replies.java:153` 按 `f32` 写入导致 `60` 编码为 `0x42700000`（客户端按 `i32` 解析约 35.3 年），且拒绝时恒为 `0`。
- **511 码元截断与静默吞包**：`Phase9Wire.java:152` 复用 `QuestCodec.readString`（上限 511 码元），且 `Phase9GameplayRouter.java:131-135` 捕获 `IllegalArgumentException` 后直接 `return true` 不回发 S2C 回执，导致客户端请求挂起。

## 2. 本阶段独立交付物（零存量文件修改）

- `server-source/src/main/java/org/jfzr/expansion/l014/L014PetitionWireCodec.java`
- `server-source/src/main/java/org/jfzr/expansion/l014/L014PetitionPacketHandler.java`
- `server-source/src/test/java/org/jfzr/expansion/L014PetitionCodecTest.java`

## 3. 次日挂载到 `Phase9GameplayRouter` 的 2 行路由委托

在次日合入挂载阶段，于 `server-source/src/main/java/org/jfzr/feature/Phase9GameplayRouter.java` 的 `handle(...)` 入口（**必须在 `!Phase9Wire.supports(inputPacket.opcode())` 之前**，以便同时拦截原版真值 `0xCF2E` 与兼容别名 `0xC50F`）添加以下 2 行委托：

```java
import org.jfzr.expansion.l014.L014PetitionPacketHandler;

// 位于 Phase9GameplayRouter.handle(...) 内、!isEnabled() 之后且 !Phase9Wire.supports(...) 之前：
if (L014PetitionPacketHandler.tryHandle(ctx, clientSession, inputPacket)) {
  return true;
}
```

### 挂载顺序说明

1. `Phase9GameplayRouter.handle(...)` 第 87-94 行当前先判断 `ctx/clientSession/inputPacket` 非空及 `isEnabled()`，随后检查 `!Phase9Wire.supports(inputPacket.opcode())`。
2. 由于 `0xCF2E` 尚未加入 `Phase9Wire`，若将两行委托放在 `Phase9Wire.supports(...)` 之后会导致 `0xCF2E` 漏过；置于其前即可无缝拦截 `0xCF2E` 与 `0xC50F` 并保留其他 56 个 Phase9 Opcode 行为不变。

## 4. 协议线格式与错误码契约

### 4.1 Opcode 映射

| 请求 Opcode (C2S) | 回包 Opcode (S2C) | 来源依据 |
|---|---|---|
| `0xCF2E` | `0xAF0C` | `opcodes.csv:1100,1302`（原版真值） |
| `0xC50F` | `0x48CE` | `Phase9Wire.java:82`、`p12_s2c_catalog.tsv:598`（兼容别名） |

### 4.2 C2S 净荷布局（上限 16384 字节）

1. `title`：UTF-16LE 宽字符串（`u16` 码元数含 NUL，内容上限 128 码元，强制 `\0` 终止、禁止内嵌 `\0`）
2. `content`：UTF-16LE 宽字符串（`u16` 码元数含 NUL，内容上限 2000 码元，强制 `\0` 终止、禁止内嵌 `\0`）
3. `category`：小端 `i32`（合法区间 `[0, 100]`）
4. 尾字节校验：`remaining() == 0`

### 4.3 S2C 回包布局（固定 8 字节）

- Offset `0..3`：`Result`（小端 `i32`）
- Offset `4..7`：`RemainTime`（小端 `i32`，钳制 `>= 0`，`60` 编码为 `3C 00 00 00`）

| `Result` 枚举值 | 常量名 | 含义 |
|---|---|---|
| `0` | `RESULT_OK` | 提交成功（`RemainTime` 为冷却秒数，默认 `60`） |
| `1` | `RESULT_MALFORMED_PACKET` | 解码失败（截断 UTF-16LE、缺失 NUL、内嵌 `\0`、尾字节残留、超 16384 字节、校验尾错误） |
| `2` | `RESULT_TITLE_EMPTY` | 标题为空或全空白 |
| `3` | `RESULT_TITLE_TOO_LONG` | 标题超过上限 |
| `4` | `RESULT_CONTENT_EMPTY` | 正文为空或全空白 |
| `5` | `RESULT_CONTENT_TOO_LONG` | 正文超过 2000 码元 |
| `6` | `RESULT_INVALID_CATEGORY` | 分类超出 `[0, 100]` |
| `7` | `RESULT_COOLDOWN_ACTIVE` | 冷却期内拒绝（`RemainTime` 为真实剩余冷却秒数） |
| `8` | `RESULT_QUOTA_EXCEEDED` | 未结工单上限或 24 小时配额已满 |
| `9` | `RESULT_INTERNAL_ERROR` | 持久化内部异常（显式回包不挂起客户端） |

## 5. 验证与回滚

- **独立单测**：编译并运行 `org.jfzr.expansion.L014PetitionCodecTest` 与既有 `PetitionHardeningRegression`。
- **回滚**：移除 `Phase9GameplayRouter.handle(...)` 中上述 2 行委托即可立即回退至既有 `Phase9Wire` 路径，不影响数据库表结构。

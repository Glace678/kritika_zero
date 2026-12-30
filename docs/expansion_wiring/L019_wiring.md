# L019 声明式接线指南：世界 Boss / 公会 Boss / 团本系统消息 / 活动公告实时推送

本文档描述独立扩展包 `org.jfzr.expansion.l019`（`L019S2cFrameCodec` + `WorldBossAndEventPushDispatcher`）在统一合入阶段的最小接线清单。为遵守 200 路全并发硬文件锁，本扩展未修改任何存量共享 `.java` 文件或 `config.properties`。

---

## 1. 协议真值与 Opcode 锁定总表

| 协议 | 实测二进制 Opcode | 原生协议名 | 受众范围 | 编码入口 | 关键约束 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| 世界 Boss 状态推送 | `0xD479` (`54393`) | `RankSystem::GetWorldBossInfo` | 全服在线 `Stage.GAME` | `L019S2cFrameCodec.encodeWorldBossInfo(...)` | 未收录于 `p12_s2c_catalog.tsv`，按 `native_structured_schema.xml:L105` 编码，.NET ticks + `DATETIME_TAG=30425` |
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

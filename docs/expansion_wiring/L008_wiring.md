# L008 团本防黑与高可用护栏统一接线清单（`L008RaidFacade`）

> **基线提交**：`c76e293b7c4418ee9f28afb345869eede2877633`  
> **权威入口**：`org.jfzr.expansion.l008.L008RaidFacade`  
> **写锁说明**：本文档仅作为次日合流窗口的精确接线指南；当前写锁窗口内不修改任何存量共享 `.java` 文件或存量数据库表结构。

---

## 1. 主注册接线（2 行核心调用）

次日合流时，先接入以下 2 行主注册，即可激活双轨踢人路由、`0xF20B` 简略信息鉴权、`0x555D` 断线重连路由及四合一团本事件监听链：

### 主接线 1：注册 L008 团本扩展路由
- **目标文件与行号**：`server-source/src/main/java/org/jfzr/handler/GameHandler.java:L604`（`buildRoutes()` 内，`L612` `bindPhaseCEAndCombatRoutes(index);` 之后、`L613` `return index.freeze(...)` 之前）
- **新增代码**：
  ```java
  org.jfzr.expansion.l008.L008RaidFacade.registerRoutes(index);
  ```
- **效果**：统一注册 `0x7227`/`0x7CF9`/`0x4701`/`0x97F0`/`0x723E`（双轨踢人，内部先过 `L008AntiKickPolicyEngine` 防黑策略再入 `L008KickWireAdapter` 严格 12 字节解码与 S2C 广播）、`0xF20B`（`L008SimpleInfoAuthGuard`）与 `0x555D`（`L008DisconnectDelayManager`）。内部通过 `L008RaidFacade.resolveDao(ctx.database())` 缓存构造 `P12WaveStateDao`，仅依赖 `GameHandler.ctx`。

### 主接线 2：挂载统一团本事件监听链
- **目标位置**：服务端启动初始化阶段（`Database db` 就绪后，且不覆盖其他监听器）
- **新增代码**：
  ```java
  org.jfzr.expansion.l008.L008RaidFacade.installEventListeners(db);
  ```
- **效果**：幂等读取当前 `RaidInstanceService.eventListener()`（`RaidInstanceService.java:L447`）作为下游基准，通过单次 `RaidInstanceService.setEventListener(...)`（`RaidInstanceService.java:L443`）按确定顺序复合挂载：
  1. `L008TimeoutAndVoteCoordinator.handleRaidEvent`（投票清理与幽灵票剔除）
  2. `L008DelayReconciler.handleRaidEvent`（失败/解散/通关后延迟标记清零）
  3. `L008RaidS2cBroadcaster.handleRaidEvent`（`STAGE_ADVANCED` 推 `0x3105 + 0x0432`，`CLEARED` 推 `0x0474 + 0x0432`）
  4. `L008RaidReviveCoordinator`（`STARTED`/`STAGE_ADVANCED` 自动初始化全团/阶段复活配额）
  5. 原有基线监听器（异常按子监听器隔离记录，互不阻断；可调用 `L008RaidFacade.uninstallEventListeners()` 摘除恢复）

---

## 2. 按需点位委派表（单行替换，均核对至 `c76e293b7`）

以下 6 处均为单行委派，全部通过 `L008RaidFacade` 统一透传并受 `-Djfzr.l008.enabled` 总控：

| # | 目标文件与 `c76e293b7` 行号 | 现有代码 | 替换为（单行委派） | 解决的防护项 |
|---|---|---|---|---|
| 1 | `server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java:L58` | `index.game("combat.revive", (h, s, p) -> ReviveSync.handle(h.ctx, s, p.body()), OP_COMBAT_REVIVE);` | `index.game("combat.revive", (h, s, p) -> L008RaidFacade.handleRevive(h.ctx, s, p.body()), OP_COMBAT_REVIVE);` | 团本两阶段复活配额 + 冷却 + 签发一次性重生令牌 |
| 2 | `server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java:L162` | `game.stageSettlement.claim(clientSession, packet.body());` | `L008RaidFacade.guardStageSettlementClaim(game.ctx, game.stageSettlement, clientSession, packet.body(), L008RaidFacade.resolveActiveRaidSerial(game.ctx.database(), clientSession));` | 翻牌领奖双门禁串联（存活态断言 -> 三维有效贡献 -> `claim`） |
| 3 | `server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java:L626` | `game.stageSettlement.open(clientSession);` | `L008RaidFacade.guardStageSettlementOpen(game.ctx, game.stageSettlement, clientSession, L008RaidFacade.resolveActiveRaidSerial(game.ctx.database(), clientSession));` | 翻牌开启双门禁串联（存活态断言 -> 三维有效贡献 -> `open`） |
| 4 | `server-source/src/main/java/org/jfzr/handler/GameHandler.java:L624` | `(h, s, p) -> org.jfzr.feature.P12CombatReports.handle(h.ctx, s, p),` | `(h, s, p) -> org.jfzr.expansion.l008.L008RaidFacade.handleP12CombatReport(h.ctx, s, p),` | `OP_REBIRTH_POS` 一次性令牌校验 + 死亡态地板/觉醒上报阻断 |
| 5 | `server-source/src/main/java/org/jfzr/handler/GameHandler.java:L1325` | `runDisconnectCleanup("raid", session, characterId, () -> RaidInstanceService.onDisconnect(dao, characterId));` | `runDisconnectCleanup("raid", session, characterId, () -> org.jfzr.expansion.l008.L008RaidFacade.onDisconnect(dao, session));` | 进行中团本断线延迟保护与 `0xFA8B` 广播，非进行中回退基线 |
| 6 | `server-source/src/main/java/org/jfzr/feature/PartyAndRankActivity.java:L235` | `org.jfzr.pvp.RaidInstanceService.handlePacket(stateDao, characterId, clientSession, packet, overrides);` | 在该行前插入：`if (org.jfzr.expansion.l008.L008RaidFacade.beforeRaidPacket(stateDao, characterId, clientSession, packet, overrides)) { return; }` | `0x57F0` 战力权威覆写、`0xD9CF` 队长与 180s 宽限钳制、反黑兜底 |

> **说明**：`L008RaidFacade` 内部已消除全部 4 处跨子模块互锁：
> 1. **防黑踢人顺序**：`dispatchKick` 强制先执行 `L008AntiKickPolicyEngine.checkKickPolicyBeforeWire`，放行后才进入 `L008KickWireAdapter.handlePacket`。
> 2. **翻牌双门禁串联**：`guardStageSettlementClaim`/`guardStageSettlementOpen` 按「`L008SettlementClaimGuard.checkAliveOrReject` -> `L008RaidSettlementCoordinator` -> `StageSettlementSync`」严格串联。
> 3. **复合事件监听链**：`installEventListeners` 幂等组合 4 类子监听器与基线监听器，禁止各子模块裸调 `setEventListener` 互相覆盖。
> 4. **复活重生令牌闭环**：`L008RaidReviveCoordinator.completePersonalClaim` 在 `P12CombatReports.authorizeRebirth` 前同步签发 `L008RebirthTokenRegistry.issueToken`，与 `L008P12ReportGuard` 闭环联动。

---

## 3. JVM 开关与零代码紧急回滚

| JVM 参数 | 默认值 | 作用范围 |
|---|---|---|
| `-Djfzr.l008.enabled` | `true` | **全局总控开关**；设为 `false` 时 `L008RaidFacade` 全部入口瞬时回退至存量基线实现 |
| `-Djfzr.l008.kick.enabled` | `true` | 双轨踢人与 `0xF20B` 简略信息路由开关（与总开关取逻辑与） |
| `-Djfzr.l008.antikick.enabled` | `true` | Boss 残血/结算/最终阶段硬锁与 2 人防秒踢策略开关 |
| `-Djfzr.l008.delay.enabled` | `true` | 团本断线延迟保护与 `0x555D` 无损重连开关 |
| `-Djfzr.l008.kick.allowLegacy1Byte` | `false` | 是否允许 1 字节旧踢人投票载荷（生产环境必须保持 `false`） |
| `-Djfzr.l008.disconnectGraceMs` | `180000` | 断线超时宽限期（下限钳制为 180s，客户端传参永久忽略） |
| `-Djfzr.l008.minContribDamage` | `1000` | 反套利贡献封存最低伤害门槛 |

### 紧急回滚步骤
1. 启动参数加入 `-Djfzr.l008.enabled=false` 并重启服务端，立即零代码回退至存量主链路逻辑（或在运行期调用 `L008RaidFacade.uninstallEventListeners()` 摘除事件监听链）。
2. 所有 L008 持久化数据均隔离在独立扩展表（`l008_*`），不改动存量表结构，**回滚无需执行任何 DDL 或数据迁移**。

---

## 4. 接线后验收命令

### 4.1 全仓编译
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
```

### 4.2 全量 L008 单元测试与门面串联测试
```bash
mkdir -p /tmp/l008-verify-tests
CP="server-source/build/server.jar:$(python3 -c 'import sys; sys.path.insert(0, "server-source"); import build; print(build.lib_classpath())')"
javac --release 21 -encoding UTF-8 -cp "$CP" -d /tmp/l008-verify-tests server-source/src/test/java/org/jfzr/expansion/L008*Test.java
for cls in \
  L008AntiKickAndVoteGuardTest \
  L008ContributionAndPendingLootTest \
  L008DeadStateGateTest \
  L008DisconnectDelayRejoinTest \
  L008KickOpcodeAndBroadcastTest \
  L008ReviveQuotaTest \
  L008RaidFacadeWiringTest; do
  java -Xmx256m -cp "/tmp/l008-verify-tests:$CP" "org.jfzr.expansion.$cls"
done
```

### 4.3 基线回归与次日合流后红队探针验收

基线回归（`RecoveryRegression` 等）：
```bash
python3 server-source/test.py --skip-probes
```

次日合流完成上述 2 行主注册 + 6 处单行委派后运行红队探针，目标 `SUMMARY: BREACHED=0/8`：
```bash
java -Xmx512m -cp "$CP" org.jfzr.tools.L008RedTeamProbe
```

# L047 跨模块接入审计记录：GameHandler.dispatchTarget() 场景归属防火墙接线建议

## 1. 背景与写锁边界说明

在 L047 独占写锁下，本批次仅修改 `org/jfzr/gateway/SceneOwnership.java` 与 `org/jfzr/gateway/UnifiedOpcodeDispatcher.java`，构建了全阶段场景生命周期模型（`ScenePhase`）、零分配位掩码策略矩阵（`ScenePolicy`）、只读 `Session` 阶段推导（`resolvePhase`）以及 727 条活跃路由 100% 覆盖的默认拒绝优先映射表。

`server-source/src/main/java/org/jfzr/handler/GameHandler.java` 位于 L047 写锁边界之外，因此本批次**严禁直接修改 `GameHandler.java`**，将主分派链路的一行接线方案记录于本文档，供跨模块整合阶段合入。

## 2. 建议接线位置

目标文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`  
目标方法：`GameHandler.dispatchTarget(Session session, Packet packet, Target<GameHandler> target, boolean solo)`（基线提交 `7762519c` 第 519–558 行）。

当前逻辑在第 534–546 行依次执行了：
1. 会话非空、未撤销、活跃账号拥有者校验；
2. `target.requiresCharacter() && session.characterId() <= 0` 选角前拦截；
3. `session.gate() != null && session.gate().isOpen() && !target.allowDuringLoading()` LoadingGate 拦截；
4. 随后直接进入 `TownServiceRouter.notePosition` / `SessionPreparation.prepareSession` / `target.action().run(...)`，缺少场景归属策略校验。

## 3. 建议补丁（跨模块整合阶段合入）

在 `GameHandler.dispatchTarget()` 第 546 行（LoadingGate 校验之后、`try` 执行业务之前）插入：

```java
    if (!org.jfzr.gateway.SceneOwnership.allows(session, target)) {
      recordScenePolicyBlocked(session, packet, target);
      return;
    }
```

配套限频脱敏审计方法（复用既有 `OpcodeRateLimiter` 与 `AUDIT_LOG_WINDOW_MS`，避免日志洪泛且不打印敏感载荷）：

```java
  private final AtomicLong scenePolicyBlockedHits = new AtomicLong();
  private final OpcodeRateLimiter scenePolicyLogLimiter =
      new OpcodeRateLimiter(MAX_TRACKED_AUDIT_OPCODES);

  long scenePolicyBlockedHits() {
    return this.scenePolicyBlockedHits.get();
  }

  private void recordScenePolicyBlocked(
      Session session, Packet packet, Target<GameHandler> target) {
    long hits = this.scenePolicyBlockedHits.incrementAndGet();
    if (this.scenePolicyLogLimiter.tryAcquire(
        packet.opcode(), System.currentTimeMillis(), AUDIT_LOG_WINDOW_MS)) {
      var phase = org.jfzr.gateway.SceneOwnership.resolvePhase(session);
      log.warn(
          "[Game] blocked cross-scene packet route={} op={} phase={} policy={} session={} charId={} hits={}",
          target.name(),
          packet.opcodeHex(),
          phase,
          target.scenePolicy(),
          sessionId(session),
          session == null ? -1 : session.characterId(),
          hits);
    }
  }
```

## 4. 性能与原版机制兼容性核对

- **零分配快速路径**：正常放行路径仅调用 `SceneOwnership.allows(session, target)`，内部全为只读字段访问与位掩码运算，不产生任何堆分配；仅在被拒包且通过 `OpcodeRateLimiter` 窗口时记录脱敏告警日志。
- **原版机制保留**：
  - `OP_SWITCH_CHANNEL` 在 `GameHandler.onPacket()` 第 138–151 行先完成 `claimSwitch` 绑定账号后再进入 `dispatchTarget()`，此时 `resolvePhase` 判定为 `LOBBY`，与 `LOADING_ALLOWED` 策略兼容；
  - `0x80EA`、`0x7593` 及 6 条选角前二次密码 `binary` 路由策略为 `ANY_AUTHENTICATED`，选角大厅与游戏内均可正常放行；
  - `OpcodeCatalog.isAllowedDuringLoading` 14 条切图读条白名单路由策略为 `LOADING_ALLOWED`，切图期间不误杀；
  - 邮件（`character.mail`）、仓库（`character.bank`）、交易/分解/强化订单（`economy.order`）在城镇（`TOWN`）正常放行，在选角大厅/副本/Loading 期间 100% 拦截；
  - 副本战斗（`combat.*`）、结算（`stage.clear`/`stage.reward`）、切区（`stage.sector`）与拾取（`inventory.pickup`）在副本（`DUNGEON`）正常放行，在城镇/大厅/Loading 期间 100% 拦截。

## 5. 整合阶段验证清单

1. `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 退出码 0；
2. `org.jfzr.handler.ZenithDispatchRegression` 全量 65536 × 4 模式与 `allocated=0` 断言通过；
3. `ZenithIdentityRegression` 30 项断言通过；
4. `org.jfzr.zenith.L047SceneSmugglingMatrixTest` 全矩阵通过；
5. 新增/复跑 `GameHandler.dispatchTarget()` 实机跨场景拒包单测，验证 `scenePolicyBlockedHits()` 递增且目标 `Action` 未被调用。

# L047 跨模块发现与整合接线说明（Cross-Module Findings）

## 1. 写锁边界说明
依据 L047 独占写锁约束，本次变更严格限定于网关包与测试/审计文档：
- `server-source/src/main/java/org/jfzr/gateway/SceneOwnership.java`
- `server-source/src/main/java/org/jfzr/gateway/UnifiedOpcodeDispatcher.java`
- `server-source/src/test/java/org/jfzr/zenith/L047SceneSmugglingMatrixTest.java`
- `docs/redteam_audit/L047_cross_findings.md`

主分派处理器 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 位于 L047 写锁范围之外，**未在本提交中修改**。以下记录跨模块整合阶段需要补齐的一行核心接线点与审计建议。

## 2. 待接线位置：`GameHandler.dispatchTarget()`
- **目标文件**：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`
- **参考行号**：`L519-L558`（位于账号归属检查、`requiresCharacter` 检查与 `LoadingGate` 拦截之后，业务 `target.action().run(...)` 之前）
- **现状缺陷**：当前 `dispatchTarget()` 仅校验 `session.isRevoked()`、`isActiveAccountOwner(session)`、`target.requiresCharacter()` 与 `session.gate().isOpen()`，尚未按 `target.scenePolicy()` 执行城镇/副本/大厅跨场景拦截。

## 3. 建议接线补丁（跨模块整合阶段实施）
在 `GameHandler.dispatchTarget()` 中完成 `LoadingGate` 校验之后、执行 `TownServiceRouter.notePosition` / `SessionPreparation.prepareSession` / `target.action().run` 之前，插入零分配场景防火墙守卫：

```java
if (!org.jfzr.gateway.SceneOwnership.allows(session, target)) {
  var decision = org.jfzr.gateway.SceneOwnership.evaluate(session, target);
  recordScenePolicyBlocked(session, packet, decision);
  return;
}
```

### 配套脱敏审计与限流建议
1. **零分配热路径**：正常合法请求仅调用 `SceneOwnership.allows(session, target)`（纯位掩码判断，无临时对象分配），仅在被拦截的异常走私分支调用 `SceneOwnership.evaluate(session, target)` 生成结构化 `Decision`。
2. **复用限流器**：在 `GameHandler` 中仿照 `loadingGateBlockedHits` / `loadingGateLogLimiter` 新增 `scenePolicyBlockedHits` 与 `scenePolicyLogLimiter`（复用 `AUDIT_LOG_WINDOW_MS`），避免恶意客户端高频发包刷爆磁盘日志。
3. **脱敏日志字段**：记录 `route`、`op`（16 进制）、`phase`（当前权威 `ScenePhase`）、`policy`（路由声明 `ScenePolicy`）、`session`（连接 ID）与 `hits`，禁止打印敏感载荷原文。

## 4. 整合前需复核的边界点
1. **频道移交首包（`0xB685` / `gateway.enter`）**：`GameHandler.onPacket()` 在调用 `handlePacket()` 之前已通过 `claimSwitch` 绑定 `session.account()`，因此进入 `dispatchTarget()` 时 `SceneOwnership.resolvePhase(session)` 返回 `LOBBY`，与 `gateway.enter` 的 `ANY_AUTHENTICATED` 策略完全兼容。
2. **读条白名单（14 条）**：`OpcodeCatalog.isAllowedDuringLoading` 全部 14 条 Opcode 已在 `SceneOwnership` 中映射为 `LOADING_ALLOWED` 或 `ANY_AUTHENTICATED`，接线后不会误杀切图读条与回城握手。
3. **原版只读查询与设置**：邮件查询（`0xF150` / `0x9CCC`）与角色设置（`0xF969` / `0x80EA`）、选角前二次密码（6 条 `binary` Opcode）均保留原版合法阶段，接线后需配合 `gameplay_e2e.py` 与 `ZenithDispatchRegression` 复测确认零回归。

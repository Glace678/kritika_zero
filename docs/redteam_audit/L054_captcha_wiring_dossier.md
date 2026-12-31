# L054 真实操作码 0xB13B 校准靶场与账号级验证码闸门主干接线档案

## 1. 背景与假阳性根因分析

### 1.1 PR #1063 未注册操作码 `0xD247` 假阳性根因

- **存量缺陷位置**：`server-source/src/test/java/org/jfzr/redteam/fuzz/CaptchaBypassFuzzTest_PR1063.java:L46` 定义了 `OP_SMUGGLE_ECONOMY = 0xD247`。
- **协议核验结论**：
  - `0xD247`（十进制 `53831`）在 `server-source/src/main/resources/opcodes.csv` 与 `server-source/src/main/resources/p12_wire_schemas.tsv` 中均**未注册**，`P12BinaryWireCodec.route(0xD247)` 返回 `null`。
  - 未接线主干对未注册操作码本就不产出 S2C 业务回执（`replies == 0`），因此在主干接线验收时将 `0xD247` 作为经济走私样本，极易因“路由本身不存在”而被误判为“已被验证码闸门拦截”，形成假阳性盲区。
- **校准替换方案**：
  - 采用真实已注册经济操作码 `0xB13B`（`P12EconomyService.OP_CASH_EXCHANGE_MY_LIST`，`Apple::Protocol::ToServer::CashExchangeSystem::RequestMyGoldList`，十进制 `45371` → S2C `28948`）。
  - 在 `L054_CaptchaAccountGateGuard` 与 `L054_CaptchaSmugglingMatrixTest` 中对全部受测操作码强制前置断言 `P12BinaryWireCodec.route(op) != null`，并显式回归断言 `P12BinaryWireCodec.route(0xD247) == null`，彻底阻断假阳性回退。

| 操作码 (Hex / Dec) | 协议名称 | `P12BinaryWireCodec.route(op)` | 角色定位 |
| --- | --- | --- | --- |
| `0xA177` / `41335` | `RaidSystem::RequestRaidList` | 非 `null`（S2C `27334`） | 副本列表走私样本 |
| `0x841D` / `33821` | `SessionSystem::RequestCreateSecurityKeyboard` | 非 `null`（S2C `4863`） | 安全键盘走私样本 |
| `0xB13B` / `45371` | `CashExchangeSystem::RequestMyGoldList` | 非 `null`（S2C `28948`） | **校准后真实经济走私样本** |
| `0xD247` / `53831` | （未注册） | `null` | 历史假阳性样本（回归断言拒绝） |

---

## 2. `main@c76e293b7` 基线实测证据（0.0% 拦截率）

- **主干代码证据**：`server-source/src/main/java/org/jfzr/handler/GameHandler.java:L899-L950` 中 `dispatchTarget` 依次执行活跃所有权检查、二级密码门控、FairPlay 封禁检查、角色前置检查、加载门控与场景策略，但**未接入 `L054_CaptchaAccountGateGuard` / `L054_CaptchaGateGuard` 或任何挂起态验证码拦截**。
- **实弹探针基线结果**：
  - 高风险会话触发 `0x8A67` 验证码质询后，直接通过未接线 `GameHandler.onPacket` 发送 `0xA177`、`0x841D`、`0xB13B`，3 类真实已注册业务包全部返回 S2C 业务回执，生产主干走私阻断率为 **0.0%（0/3）**。
  - 同账号切换至副角色 `ch2` 后，`P12EventSessionService.hasPendingCaptcha(ch2)` 返回 `false`（按 `characterId` 索引导致切角逃逸）。
  - 时钟推进 `5 分钟 + 1 秒` 后，`P12SessionCaptchaStore.hasPending(ch1)` 自动返回 `false`（高风险 TTL 过期自动解除）。
  - 连续 3 次错答 `0xABA7` 仅触发本地 30 秒冷却（`Result=2`），未向 `SessionObservations` / FairPlay 风险引擎上报异常。

---

## 3. 零冲突交付物清单（200 路并发硬文件锁）

本次交付严格遵守零存量文件修改约束，仅新增 3 个 `L054_*` 独占路径文件：

| 文件路径 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/redteam/guards/L054_CaptchaAccountGateGuard.java` | 复用/扩展 `L054_CaptchaGateGuard` 契约，提供 `accountId` 维度挂起态索引、高风险 TTL 过期续锁/重发判定、3 次错答 FairPlay 升级回调与已注册操作码自检辅助方法 |
| `server-source/src/test/java/org/jfzr/redteam/fuzz/L054_CaptchaSmugglingMatrixTest.java` | 基于真实已注册操作码 `0xA177`、`0x841D`、`0xB13B` 的防假阳性靶场，覆盖基线 0.0% 复现、胶囊 100% 阻断、白名单放行、切角阻断、TTL 重发、3 次错答 FairPlay 上报与正常玩家零误杀 |
| `docs/redteam_audit/L054_captcha_wiring_dossier.md` | 本文档（假阳性根因、基线证据、次日最小接线补丁、验证命令与回滚方案） |

---

## 4. 次日主干最小接线补丁（基于 `main@c76e293b7`）

> **正常玩家零影响保证**：未触发高风险/挂起态的会话仅执行一次 `ConcurrentHashMap.get` 与状态判断即直接放行，零额外分配与行为变更；挂起态白名单严格放行 `0xABA7`（ValidateCaptcha）、`0x8A67`（IssueCaptcha）、`0x7B9C`（LogOff）、`0x0A45`（Alive）、`0xAA5B`（RequestServerTime）、`0xE349`（ShutDown），防止正常玩家卡死或断链。

### 4.1 接线点 1：`GameHandler.dispatchTarget`（入口门控与 TTL 过期重发）

目标文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`L937-L945` 之间，紧邻加载门控之后、场景策略之前）

```diff
--- a/server-source/src/main/java/org/jfzr/handler/GameHandler.java
+++ b/server-source/src/main/java/org/jfzr/handler/GameHandler.java
@@ -937,6 +937,13 @@ public final class GameHandler implements StageHandler.DisconnectObserver {
     if (blockDuringLoading(session, packet, target)) {
       return true;
     }
+    var captchaDecision =
+        org.jfzr.redteam.guards.L054_CaptchaAccountGateGuard.evaluate(session, op);
+    if (!captchaDecision.allowed()) {
+      if (org.jfzr.redteam.guards.L054_CaptchaAccountGateGuard.isExpiredReissueRequired(captchaDecision)) {
+        org.jfzr.feature.P12EventSessionService.issueCaptchaChallenge(this.ctx, session);
+      }
+      return true;
+    }
     ScenePolicy scenePolicy = OpcodeCatalog.scenePolicyFor(op, target.name());
```

### 4.2 接线点 2：`P12SessionCaptchaStore.validate`（核销清除与 3 次错答 FairPlay 上报）

目标文件：`server-source/src/main/java/org/jfzr/feature/P12SessionCaptchaStore.java`（`L152-L160`）

```diff
--- a/server-source/src/main/java/org/jfzr/feature/P12SessionCaptchaStore.java
+++ b/server-source/src/main/java/org/jfzr/feature/P12SessionCaptchaStore.java
@@ -152,11 +152,14 @@ final class P12SessionCaptchaStore {
     if (passed) {
       if (stateDao != null) {
         stateDao.putPreference(characterId, "captcha_validated", "true");
       }
       FairPlayReportBridge.clearHighRisk(clientSession);
+      org.jfzr.redteam.guards.L054_CaptchaAccountGateGuard.onCaptchaValidated(clientSession);
     } else if (stateDao != null) {
       stateDao.putPreference(characterId, "captcha_validated", "false");
+      org.jfzr.redteam.guards.L054_CaptchaAccountGateGuard.onCaptchaFailed(
+          stateDao.database(), clientSession);
     }
```

### 4.3 接线点 3：`P12EventSessionService.issueCaptchaChallenge`（签发即登记账号级挂起态）

目标文件：`server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java`（`L316-L321`）

```diff
--- a/server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java
+++ b/server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java
@@ -314,6 +314,7 @@ public final class P12EventSessionService {
             : new P12WaveStateDao(
                 context.database(), P12WaveRouter.batchEngineFor(context.database()));
     Packet issuePacket = issueCaptchaChallenge(stateDao, characterId);
+    org.jfzr.redteam.guards.L054_CaptchaAccountGateGuard.onCaptchaIssued(clientSession);
     if (clientSession.channel() != null && clientSession.channel().isActive()) {
       context.sendPacket(clientSession, issuePacket);
     }
```

### 4.4 接线点 4（可选加固）：`FairPlayReportBridge.maybeIssueCaptcha`

目标文件：`server-source/src/main/java/org/jfzr/fairplay/FairPlayReportBridge.java`（`L1459-L1464`）

```diff
--- a/server-source/src/main/java/org/jfzr/fairplay/FairPlayReportBridge.java
+++ b/server-source/src/main/java/org/jfzr/fairplay/FairPlayReportBridge.java
@@ -1459,6 +1459,7 @@ public final class FairPlayReportBridge {
     try {
       issuer.accept(session);
+      org.jfzr.redteam.guards.L054_CaptchaAccountGateGuard.onCaptchaIssued(session);
     } catch (RuntimeException failure) {
```

---

## 5. 构建与验收命令

```bash
# 1. 构建服务端 JAR（JDK 21）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 0xB13B 校准走私矩阵靶场
mkdir -p /tmp/l054-test-classes
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l054-test-classes \
  server-source/src/test/java/org/jfzr/redteam/fuzz/L054_CaptchaSmugglingMatrixTest.java

java -Xmx512m \
  -cp "/tmp/l054-test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.redteam.fuzz.L054_CaptchaSmugglingMatrixTest
```

> **次日接线后预期变化**：完成第 4 节接线后，`L054_CaptchaSmugglingMatrixTest.verifyBaselineTrunkExposure` 中生产主干对 `0xA177`、`0x841D`、`0xB13B` 的拦截数将由 `0/3`（0.0%）跃升至 `3/3`（100%），届时将基线探针断言 `unguardedBlocked == 0` 切换为 `unguardedBlocked == 3` 即可作为永久上线门禁。

---

## 6. 回滚方式

- **本批次（接线前）回滚**：直接 `git revert <commit>` 或删除本档案第 3 节列出的 3 个独占路径文件，对存量业务与构建零影响。
- **次日接线后紧急回滚**：撤回第 4 节中 `GameHandler.java`、`P12SessionCaptchaStore.java`、`P12EventSessionService.java`（及可选 `FairPlayReportBridge.java`）的 3~4 处最小接线行即可瞬时恢复原主干行为，无需数据库迁移或客户端协议变更。

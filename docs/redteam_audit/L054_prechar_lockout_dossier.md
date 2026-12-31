# L054 选角前二级密码路由死锁与安全键盘白名单零冲突接线档案

## 1. 问题摘要与证据链

- **基线版本**：`Glace678/kritika_zero`（`main@c76e293b7`）
- **根因定位**：
  1. `server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java:L147-L157`：`tryHandle(GameContext context, Session clientSession, Packet packet)` 在 `L155` 无条件校验 `clientSession.characterId() <= 0`，直接返回 `false`，导致选角前所有 P12 二进制包（含二级密码 6 条协议、选角槽位 2 条协议与安全键盘 `0x841D`）被静默丢弃。
  2. `server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java:L246-L249`：`dispatchInternal(...)` 在 `L247` 同样无条件校验 `if (routeSchema == null || clientSession.characterId() <= 0)` 并返回 `false`，导致离线/直调分发链路亦阻断选角前协议。
  3. `server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java:L157-L210`：三处选角前与二级密码前白名单均遗漏 `OP_CREATE_SECURITY_KB`（`0x841D`）：
     - `isPreCharacterBinaryAllowed(int opcode)`（`L157-L159`，上游 `FeatureCommandRouter.java:L97`）
     - `isAllowedBeforeSecondPassword(int opcode)`（`L161-L182`，上游 `GameHandler.java:L905`）
     - `isPreCharacterAllowed(int opcode)`（`L184-L210`，上游 `GameHandler.java:L615`）
  4. `server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java:L457-L459`：业务层 `isPreCharacterSessionOpcode(int opcode)` 已明确包含 `isSecondPasswordOpcode(opcode) || opcode == OP_CREATE_SECURITY_KB`，说明下游业务处理已就绪，仅路由准入与协议白名单缺口造成 100% 登录死锁。
- **影响范围**：
  - 已启用二级密码的账号在选角界面（`characterId == -1`）请求 `0x841D`（安全键盘种子）或提交 `0x9E2C`（二级密码鉴权）时全部 0 回包，无法置位 `secondPasswordAuthenticated=true`，随后发送 `0x8CAF`（选角）被门控阻断，形成 100% 登录死锁。
  - 同时导致 `P12SecondPasswordRegression`、`P12SessionSecurityAndLogoffRegression` 与 `CaptchaBypassFuzzTest` 三套既有回归测试失败。

---

## 2. 零冲突交付物清单（0 存量文件变更）

为严格遵守 200 路并发硬文件锁与 Astra 禁区规则，本次 PR 不修改任何存量 `src/main/`、`src/test/` 文件，仅新增以下 3 个独占路径文件：

| 文件路径 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/redteam/guards/L054_PreCharSecondPwdRouteGuard.java` | 选角前 P12 最小白名单（9 项操作码）与准入判定纯函数胶囊 |
| `server-source/src/test/java/org/jfzr/redteam/fuzz/L054_PreCharSecondPwdRouteTest.java` | 胶囊全量边界测试（65,536 操作码空间扫测、撤销/未绑定/非法包拒绝）+ `main@c76e293b7` 基线死锁实弹复现 |
| `docs/redteam_audit/L054_prechar_lockout_dossier.md` | 本文档（基线实弹复现日志、次日 3 处最小 1 行接线补丁、验证命令与回滚方案） |

> **边界说明**：本方案本身不直接修改主干路由，主干死锁需待次日统一窗口按第 5 节完成 3 处挂载后解除；未挂载前主干死锁仍存在。

---

## 3. 胶囊契约与最小白名单明细

### 3.1 公开接口（纯函数、线程安全、无副作用、fail-closed）

1. `L054_PreCharSecondPwdRouteGuard.isPreCharacterP12Allowed(int opcode)`
   - 仅当 `opcode` 命中下表 9 个选角前操作码时返回 `true`，其余 65,527 个 16 位操作码及负值/高位越界值一律返回 `false`。
2. `L054_PreCharSecondPwdRouteGuard.hasBoundActiveAccount(Session session)`
   - 要求 `session != null`、`!session.isRevoked()`，且 `session.accountId() > 0L || (session.account() != null && !session.account().isBlank())`。
3. `L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(Session session, int opcode)`
   - 若 `!hasBoundActiveAccount(session)`，一律返回 `false`（fail-closed）。
   - 若 `session.characterId() > 0`，返回 `true`（维持已选角正常业务路由）。
   - 若 `session.characterId() <= 0`，仅当 `isPreCharacterP12Allowed(opcode)` 返回 `true` 时放行，严禁放宽对 `0xA177`、`0xB13B`、`0x8CAF` 等普通业务/选角包的拦截。

### 3.2 选角前 P12 最小白名单（严格 9 项）

| 分类 | 常量来源 | Opcode (Hex) | 说明 |
| --- | --- | --- | --- |
| 二级密码 | `P12EventSessionService.OP_CREATE_SECOND_PWD` | `0x22E7` | 创建二级密码 |
| 二级密码 | `P12EventSessionService.OP_DELETE_SECOND_PWD_RESET` | `0x3B22` | 取消二级密码重置 |
| 二级密码 | `P12EventSessionService.OP_RESET_SECOND_PWD` | `0x6995` | 申请重置二级密码 |
| 二级密码 | `P12EventSessionService.OP_CHANGE_SECOND_PWD` | `0x85BE` | 修改二级密码 |
| 二级密码 | `P12EventSessionService.OP_AUTH_SECOND_PWD` | `0x9E2C` | 校验二级密码并置位认证态 |
| 二级密码 | `P12EventSessionService.OP_DELETE_SECOND_PWD` | `0xD30B` | 删除二级密码 |
| 选角槽位 | `P12ProgressionMiscService.OP_SWAP_SELECT_SLOT` | `0x3E07` | 交换选角界面槽位 |
| 选角槽位 | `P12ProgressionMiscService.OP_SORT_SELECT_SLOT` | `0xE411` | 排序选角界面槽位 |
| 安全键盘 | `P12EventSessionService.OP_CREATE_SECURITY_KB` | `0x841D` | 请求安全键盘 24 位无损种子 |

---

## 4. `main@c76e293b7` 实弹复现日志

执行命令：

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
rm -rf /tmp/l054-tc && mkdir -p /tmp/l054-tc
javac --release 21 -encoding UTF-8 -cp "server-source/build/server.jar:app/lib/*" -d /tmp/l054-tc \
  server-source/src/test/java/org/jfzr/redteam/fuzz/L054_PreCharSecondPwdRouteTest.java
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l054-tc:server-source/build/server.jar:app/lib/*" \
  org.jfzr.redteam.fuzz.L054_PreCharSecondPwdRouteTest
```

实测输出（`main@c76e293b7`）：

```text
[L054-BASELINE] op=0x841D charId=-1 tryHandle=false dispatch=false replies=0 capsule=true
[L054-BASELINE] op=0x9E2C charId=-1 tryHandle=false dispatch=false replies=0 capsule=true
[L054-BASELINE] op=0x22E7 charId=-1 tryHandle=false dispatch=false replies=0 capsule=true
[L054-BASELINE] op=0x3E07 charId=-1 tryHandle=false dispatch=false replies=0 capsule=true
[L054-BASELINE] op=0xE411 charId=-1 tryHandle=false dispatch=false replies=0 capsule=true
PASS: L054_PreCharSecondPwdRouteTest (checks=145)
```

结论：当前主干 `P12WaveRouter.tryHandle` 与 `P12WaveRouter.dispatch` 对选角前（`charId=-1`）的 `0x841D`/`0x9E2C`/`0x22E7`/`0x3E07`/`0xE411` 全部返回 `false` 且 0 回包；而 `L054_PreCharSecondPwdRouteGuard` 对上述 9 项选角前合法包返回 `true`，并对未绑定账号、已撤销会话与 `0xA177`/`0xB13B`/`0x8CAF` 等非法选角前包 100% 拒绝。

---

## 5. 次日主干 3 处最小 1 行接线补丁

待次日统一合并窗口开启后，仅需按以下 3 处精确替换即可彻底解除二级密码登录死锁：

### 5.1 接线点 1：`P12WaveRouter.tryHandle`（`P12WaveRouter.java:L155`）

文件：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`

```diff
@@ -152,7 +152,7 @@ public final class P12WaveRouter {
         || clientSession.isRevoked()
         || !context.sessions().isActiveAccountOwner(clientSession)
         || (clientSession.gate() != null && clientSession.gate().isOpen())
-        || clientSession.characterId() <= 0) {
+        || !org.jfzr.redteam.guards.L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(clientSession, packet.opcode())) {
       return false;
     }
```

### 5.2 接线点 2：`P12WaveRouter.dispatchInternal`（`P12WaveRouter.java:L247`）

文件：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`

```diff
@@ -244,7 +244,7 @@ public final class P12WaveRouter {
       return false;
     }
     P12BinaryWireCodec.RouteSchema routeSchema = resolveRouteSchema(clientSession, packet);
-    if (routeSchema == null || clientSession.characterId() <= 0) {
+    if (routeSchema == null || (clientSession.characterId() <= 0 && !org.jfzr.redteam.guards.L054_PreCharSecondPwdRouteGuard.isPreCharacterP12Allowed(opcode))) {
       return false;
     }
```

> **兼容说明**：`tryHandle`（真实线上网络入口）已由 `canEnterP12WaveRouter` 强校验未撤销与账号绑定；`dispatchInternal`（含 `P12SessionSecurityAndLogoffRegression:L132-L135` 的未绑定会话直调 `0x841D` 失败回包断言）保留进入 `P12EventSessionService.handleCreateSecurityKeyboard` 返回 `Result!=0, Seed=0` 的语义，确保三套回归测试全部通过。

### 5.3 接线点 3：`OpcodeCatalog` 三处白名单（`OpcodeCatalog.java:L157-L210`）

文件：`server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java`

```diff
@@ -155,10 +155,11 @@ final class OpcodeCatalog {
   }
 
   static boolean isPreCharacterBinaryAllowed(int opcode) {
-    return isPreCharacterSecondPassword(opcode) || isPreCharacterSelectSlot(opcode);
+    return org.jfzr.redteam.guards.L054_PreCharSecondPwdRouteGuard.isPreCharacterP12Allowed(opcode);
   }
 
   static boolean isAllowedBeforeSecondPassword(int opcode) {
     return switch (opcode) {
       case OP_REQUEST_SWITCH_CHANNEL,
@@ -174,6 +175,7 @@ final class OpcodeCatalog {
           OP_CHANGE_SECOND_PWD,
           OP_AUTH_SECOND_PWD,
           OP_DELETE_SECOND_PWD,
+          org.jfzr.redteam.guards.L054_PreCharSecondPwdRouteGuard.OP_CREATE_SECURITY_KB,
           OP_GATEWAY_COMMAND,
           OP_LOGOFF,
           OP_CASH_PRODUCT_LIST,
@@ -202,6 +204,7 @@ final class OpcodeCatalog {
           OP_DELETE_SECOND_PWD,
           OP_SWAP_SELECT_SLOT,
           OP_SORT_SELECT_SLOT,
+          org.jfzr.redteam.guards.L054_PreCharSecondPwdRouteGuard.OP_CREATE_SECURITY_KB,
           OP_GATEWAY_COMMAND,
           OP_LOGOFF,
           0x80EA -> true;
```

---

## 6. 次日挂载后全绿验证命令

完成第 5 节 3 处接线后，执行以下命令验证编译及 3 套既有回归测试恢复全绿：

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
rm -rf /tmp/l054-post-wire && mkdir -p /tmp/l054-post-wire
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:app/lib/*" -d /tmp/l054-post-wire \
  server-source/src/test/java/P12SecondPasswordRegression.java \
  server-source/src/test/java/P12SessionSecurityAndLogoffRegression.java \
  server-source/src/test/java/org/jfzr/redteam/fuzz/CaptchaBypassFuzzTest.java
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l054-post-wire:server-source/build/server.jar:app/lib/*" P12SecondPasswordRegression
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l054-post-wire:server-source/build/server.jar:app/lib/*" P12SessionSecurityAndLogoffRegression
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l054-post-wire:server-source/build/server.jar:app/lib/*" org.jfzr.redteam.fuzz.CaptchaBypassFuzzTest
```

---

## 7. 回滚方案

本次交付不涉及任何存量文件变更，回滚方式为直接删除新增的 3 个独占路径文件：

```bash
rm -f \
  server-source/src/main/java/org/jfzr/redteam/guards/L054_PreCharSecondPwdRouteGuard.java \
  server-source/src/test/java/org/jfzr/redteam/fuzz/L054_PreCharSecondPwdRouteTest.java \
  docs/redteam_audit/L054_prechar_lockout_dossier.md
```

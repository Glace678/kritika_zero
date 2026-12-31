# L054 安全键盘 Fail-Closed 种子守卫与质询/二级密码输入加固接线档案

## 1. 基线实测证据（`Glace678/kritika_zero@main c76e293b7`）

在 `main@c76e293b7` 主干上，PR #1062 交付的 `L054_ChallengeInputGuard` 尚未接入生产链路，同时提交 `a344278f2` 新增的安全键盘种子核销逻辑采用 Fail-Open 返回，形成以下 3 处生产缺口：

| 缺口编号 | 存量位置 | 缺陷描述 | `main@c76e293b7` 实测基线 |
| --- | --- | --- | --- |
| L054-IN-1 | `server-source/src/main/java/org/jfzr/feature/P12SessionCaptchaStore.java:L140,L200-L202` | `normalizeKey` 仍使用 `raw.trim().toUpperCase(Locale.ROOT)`，放行控制字符包裹（`\u0001KEY123\u0002`）与德语 `ß` 折叠（`ABßEF -> ABSSEF`）；`L140` 仍为 `!submitted.isEmpty() && constantTimeEquals(...)` 变长字节比对分支。 | 畸形质询被静默归一化放行；总体 9 样本拒绝率仅 **33.3%（3/9）**。 |
| L054-IN-2 | `server-source/src/main/java/org/jfzr/data/dao/SessionValuesDao.java:L441,L531` | `createSecondPassword` 与 `changeSecondPassword` 在进入 65,536 轮 `PBKDF2WithHmacSHA256` 前仅判 `null` / 空串，放行纯空格、零宽字符、控制字符及 4096 字符超长口令。 | 放行 6/9 样本；4096 字符超长口令触发 **96ms–239ms** PBKDF2 CPU 算力放大（见工作区产物 `artifacts/l054-metrics-c76e293b7.txt:L19-L30`）。 |
| L054-KB-1 | `server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java:L528-L538` | `consumeSecurityKeyboardSeedIfPresent` 在 `key.isEmpty()` 或 `SECURITY_KB_SEEDS.remove(key) == null` 时返回 `true`（Fail-Open）。 | 攻击者可跳过 `0x841D`（`OP_CREATE_SECURITY_KB`）直接提交 `0x22E7` / `0x9E2C` / `0x85BE` / `0xD30B` 二级密码操作。 |

> **注意**：在次日主干完成下方 3 处单行接线前，生产主干对 9 类畸形样本的拒绝率仍维持基线 **33.3%（3/9）**。

---

## 2. 零冲突交付物清单（0 存量文件变更）

为严格遵守 200 路并发硬文件锁约束，本次 PR 仅新增以下 3 个独占 `L054_*` 路径文件，不修改任何存量 `src/main/`、`src/test/` 或 Astra 禁区文件：

1. **安全键盘 Fail-Closed 种子与输入组合守卫**：`server-source/src/main/java/org/jfzr/redteam/guards/L054_SecurityKeyboardSeedGuard.java`
   - `consumeSeedStrict(Map<String, ?> seeds, String key, boolean revoked, long nowMs, long expiresAtMs)`（及供单行接线使用的 `ToLongFunction<T>` 重载）：严格 Fail-Closed，空映射、空键/空白键、未签发种子、已撤销会话或已过期（`expiresAtMs <= 0 || nowMs > expiresAtMs`）一律返回 `false`，且原子移除已存在键防止重放。
   - 复用 `L054_ChallengeInputGuard` 提供 `normalizeCaptchaKeyStrict`（6 位严格 ASCII 字母数字，兼容合法 `KEY123` 且零 `trim()`/零 Unicode 折叠）、`isValidPrintableAsciiSecret`（可见 ASCII `[0x21, 0x7E]`，长度 `4..64`，O(1) 拦截 4096 字符超长串）、`constantTimeEquals`（定长域分隔 SHA-256 常量时间比对）与 `tryReadStrictWideString`。
2. **9 样本零冲突回归靶场**：`server-source/src/test/java/org/jfzr/redteam/fuzz/L054_SecKbAndInputHardeningTest.java`
   - 验证控制字符包裹（`\u0001KEY123\u0002`）、德语 `ß` 折叠（`ABßEF`）、畸形 UTF-16LE 宽串、全角字符、西里尔同形字、纯空格、零宽字符、控制字符口令、4096 字符超长口令（9/9 拒绝率 **100%**）以及跳过 `0x841D` 直发二级密码的 100% 拒绝；同时断言合法 `KEY123`、常规可见 ASCII 口令与已签发未过期种子一次通过零误杀。
3. **主干接线档案**：`docs/redteam_audit/L054_input_and_seckb_dossier.md`（本文档）。

---

## 3. 次日主干 3 处最小 1 行接线补丁

待非并发合入窗口开启后，按以下 3 处最小单行替换即可将生产主干加固至 100% 拒绝率：

### 3.1 `P12SessionCaptchaStore.java`（`L140`、`L200-L202`）

文件：`server-source/src/main/java/org/jfzr/feature/P12SessionCaptchaStore.java`

```diff
@@ -137,7 +137,7 @@ final class P12SessionCaptchaStore {
         String rotated = rotateKeyLocked(state, now);
         fillReply(overrides, RESULT_INVALID, state.failCount, 0, rotated);
         passed = false;
-      } else if (!submitted.isEmpty() && constantTimeEquals(state.expectedKey, submitted)) {
+      } else if (org.jfzr.redteam.guards.L054_SecurityKeyboardSeedGuard.constantTimeEquals(state.expectedKey, submitted)) {
         CHALLENGES.remove(characterId, state);
         state.expectedKey = "";
         state.failCount = 0;
@@ -198,7 +198,7 @@ final class P12SessionCaptchaStore {
   }
 
   private static String normalizeKey(String raw) {
-    return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
+    return org.jfzr.redteam.guards.L054_SecurityKeyboardSeedGuard.normalizeCaptchaKeyStrict(raw);
   }
```

### 3.2 `SessionValuesDao.java`（`L441`、`L531`）

文件：`server-source/src/main/java/org/jfzr/data/dao/SessionValuesDao.java`

```diff
@@ -438,7 +438,7 @@ public final class SessionValuesDao {
 
   public static SecondPasswordOutcome createSecondPassword(
       Connection connection, long accountId, String rawPassword, long nowMs) throws SQLException {
-    if (accountId <= 0L || rawPassword == null || rawPassword.isEmpty()) {
+    if (accountId <= 0L || !org.jfzr.redteam.guards.L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret(rawPassword)) {
       return new SecondPasswordOutcome(
           false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
     }
@@ -528,7 +528,7 @@ public final class SessionValuesDao {
     }
     int baseFailCount =
         (row.lockedUntilMs() > 0L && row.lockedUntilMs() <= nowMs) ? 0 : row.failCount();
-    if (newPassword == null || newPassword.isEmpty()) {
+    if (!org.jfzr.redteam.guards.L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret(newPassword)) {
       return new SecondPasswordOutcome(
           false, 1, baseFailCount, 0, SECOND_PASSWORD_STATE_CONFIGURED, resetMicros);
     }
```

### 3.3 `P12EventSessionService.java`（`L528-L538`）

文件：`server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java`

```diff
@@ -526,15 +526,7 @@ public final class P12EventSessionService {
   }
 
   private static boolean consumeSecurityKeyboardSeedIfPresent(Session clientSession, long nowMs) {
-    String key = securityKeyboardKey(clientSession);
-    if (key.isEmpty()) {
-      return true;
-    }
-    SecurityKeyboardSeed issued = SECURITY_KB_SEEDS.remove(key);
-    if (issued == null) {
-      return true;
-    }
-    return !clientSession.isRevoked() && nowMs <= issued.expiresAtMs();
+    return org.jfzr.redteam.guards.L054_SecurityKeyboardSeedGuard.consumeSeedStrict(SECURITY_KB_SEEDS, securityKeyboardKey(clientSession), clientSession == null || clientSession.isRevoked(), nowMs, SecurityKeyboardSeed::expiresAtMs);
   }
```

### 3.4 边界兼容说明（真实客户端 vs 存量单元测试无通道直调）

- **真实客户端流程**：所有真实客户端均先发送 `0x841D`（`OP_CREATE_SECURITY_KB`）签发一次性安全键盘种子，随后再发送 `0x22E7`（建密）/ `0x9E2C`（验密）/ `0x85BE`（改密）/ `0xD30B`（删密）。切换为 `consumeSeedStrict` 后完全零误杀。
- **存量单元测试兼容**：`P12SecondPasswordRegression.java`（约 `L386-L1197`）与 `P12SessionSecurityAndLogoffRegression.java`（约 `L159`）中存在未先发送 `0x841D` 即直接调用 `OP_CREATE_SECOND_PWD` / `OP_AUTH_SECOND_PWD` 的历史用例。次日接线时建议采用以下两种策略之一，避免破坏合法旧单测：
  1. **推荐**：在旧回归测试发送二级密码写/验包之前补齐显式 `0x841D` 签发步骤，确保全链路均走严格 Fail-Closed；
  2. **过渡方案**：若需分步迁移，可在 `consumeSecurityKeyboardSeedIfPresent` 中仅对无通道单测直调（`clientSession != null && clientSession.channel() == null && !SECURITY_KB_SEEDS.containsKey(key)`）保留短期豁免，但对所有带网络通道（`channel() != null`）的在线会话与已签发种子一律执行 `consumeSeedStrict`。
- **正常输入零误杀**：`normalizeCaptchaKeyStrict` 与 `isValidPrintableAsciiSecret` 完整放行含合法大小写 ASCII 字母数字（如 `KEY123`、`key123`、`AB23CD`）及 `4..64` 位可见 ASCII 口令（如 `135790`、`Ab12!@34`）。

---

## 4. 构建与验收命令

```bash
# 1. 全仓构建（JDK 21）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L054 安全键盘种子守卫与 9 样本回归胶囊
LIB_CP="$(echo app/lib/*.jar | tr ' ' ':')"
rm -rf /tmp/l054-seckb-tc && mkdir -p /tmp/l054-seckb-tc
javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:${LIB_CP}" \
  -d /tmp/l054-seckb-tc \
  server-source/src/test/java/org/jfzr/redteam/fuzz/L054_SecKbAndInputHardeningTest.java

LC_ALL=C.UTF-8 java -Xmx256m \
  -cp "/tmp/l054-seckb-tc:server-source/build/server.jar:${LIB_CP}" \
  org.jfzr.redteam.fuzz.L054_SecKbAndInputHardeningTest

# 3. 次日主干完成 3 处单行接线后的存量回归验收
javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:${LIB_CP}" \
  -d /tmp/l054-seckb-tc \
  server-source/src/test/java/P12SecondPasswordRegression.java \
  server-source/src/test/java/P12SessionSecurityAndLogoffRegression.java

LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l054-seckb-tc:server-source/build/server.jar:${LIB_CP}" \
  P12SecondPasswordRegression

LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l054-seckb-tc:server-source/build/server.jar:${LIB_CP}" \
  P12SessionSecurityAndLogoffRegression
```

---

## 5. 回滚方案

- **本 PR（零冲突胶囊）回滚**：直接删除本 PR 新增的 3 个 `L054_*` 文件即可瞬时回滚，对存量业务代码零影响。
- **次日接线回滚**：撤回第 3 节的 3 处单行调用即可恢复原逻辑，无需数据库迁移或协议变更。

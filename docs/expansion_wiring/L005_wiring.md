# L005 公会文本定长净化与公告/宣传幂等短路接线说明

## 1. 背景与目标

- **根因 1（转义后 5 倍膨胀与二次转义）**：`GuildGovernance.java:L20-L33` 的 `sanitizeText` 先按 `maxCodePoints` 校验原文本，再将 `&`/`<`/`>` 展开为 `&amp;`/`&lt;`/`&gt;`，未对转义后码点长度复检，导致宣传语（128→640）、公告正文（512→2560）和头衔（16→80）可膨胀 5 倍；同时客户端回显已转义文本再次提交会被二次转义为 `&amp;amp;`。
- **根因 2（重复提交写库与全公会广播）**：`GuildGovernance.java:L427-L482` 的 `editGuildNotice`（`0x6F91`）与 `editGuildPromotion`（`0x63DD`）未像 `editMemberMemo`（`L548`）那样做等值短路，重复提交相同内容仍执行 `UPDATE game_guild` 并返回 `changed=true`，触发 `GuildSync.refreshGuild` 全公会广播。
- **隔离模块**：`server-source/src/main/java/org/jfzr/expansion/l005/L005GuildTextGuard.java`。本次提交不修改任何存量共享文件。

## 2. 次日一键挂载（2 处委托接线）

在 `server-source/src/main/java/org/jfzr/data/dao/GuildGovernance.java` 中导入 `org.jfzr.expansion.l005.L005GuildTextGuard`，完成以下 2 处最小委托即可生效（`GuildHandler` 已有 `if (change5.changed()) GuildSync.refreshGuild(...)`，无需改动）：

### 接线 1：委托文本净化（`GuildGovernance.sanitizeText`）

```java
static String sanitizeText(String raw, int maxCodePoints, boolean allowNewline) {
  return L005GuildTextGuard.sanitizeBounded(raw, maxCodePoints, allowNewline);
}
```

### 接线 2：公告/宣传等值短路（`editGuildNotice` / `editGuildPromotion`）

在 `editGuildNotice`（`L444` 后、`UPDATE game_guild` 前）插入：

```java
if (!L005GuildTextGuard.isNoticeChanged(currentGuild, title, content)) {
  return new GuildDao.Change(0, currentGuild, editId, false);
}
```

在 `editGuildPromotion`（`L473` 后、`UPDATE game_guild` 前）插入：

```java
if (!L005GuildTextGuard.isPromotionChanged(currentGuild, promotion)) {
  return new GuildDao.Change(0, currentGuild, editId, false);
}
```

## 3. 挂载前边界核对

- `L005GuildTextGuard.sanitizeBounded` 强制要求**转义后码点数 `<= maxCodePoints`**。
- 次日挂载后复跑 `GuildTextAndHierarchyAdversarialRegression` 时，请核对 Case C 中两处测试夹具阈值：
  - 成员头衔 `rawTitle = "<b>A&B</b>"` 转义后为 26 码点（大于 `MAX_MEMBER_TITLE_CODE_POINTS = 16`）；
  - 公告标题 `HTML_PAYLOAD` 转义后为 61 码点（测试夹具 `MaxNoticeTitle = 60`）。
- 线上若需保持短 HTML 文本可保存，确认 `guild_rule` 阈值或调整对应测试夹具即可，所有合法中英文及转义后不超限的 `<script>`/`<font>` 短文本行为保持不变。

## 4. 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)"
mkdir -p /tmp/l005-tc
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/l005-tc \
  server-source/src/test/java/org/jfzr/expansion/L005GuildTextGuardTest.java \
  server-source/src/test/java/org/jfzr/game/GuildTextAndHierarchyAdversarialRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l005-tc:$CP" org.jfzr.expansion.L005GuildTextGuardTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l005-tc:$CP" org.jfzr.game.GuildTextAndHierarchyAdversarialRegression
```

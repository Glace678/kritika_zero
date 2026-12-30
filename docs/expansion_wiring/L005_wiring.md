# L005 扩展挂载说明：0xB263 公会贡献榜回包与账号级签到护栏

本扩展位于独立包 `org.jfzr.expansion.l005`，零侵入存量共享文件与 Astra 禁区（绝不触碰 `DailyTimer.java`、`Database.java`、`*Migration.java` 或 L004 公会 Boss/争霸榜单查询）。

## 次日一键挂载（仅需 2 行注册代码）

### 第 1 行：拦截 `0xB263`（`RequestContributionRank`）并返回 `0xBE91` 贡献榜回包

在 `server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java` 的 `binaryRequest(...)` 中、`P12WaveRouter.tryHandle(...)` 之前插入 1 行：

```java
if (org.jfzr.expansion.l005.L005GuildContributionHandler.tryHandle(game.ctx, session, packet)) { return; }
```

### 第 2 行：在公会登录/在线交互入口启用账号级跨日签到护栏

在 `server-source/src/main/java/org/jfzr/game/GuildSync.java` 的 `afterPacket(...)` 入口（以及需要在线跨日补偿的交互处）替换或前置 1 行：

```java
org.jfzr.expansion.l005.L005GuildAttendanceGuard.tryAttend(context.database(), session.characterId());
```

## 配套记账调用（按业务埋点按需接入）

当角色产生真实公会贡献行为时，调用带账号/角色归属校验的原子记账入口（同时更新 `guild_member.contribution` 与按东八区周四 06:00 对齐的 `guild_member_weekly_war`）：

```java
org.jfzr.expansion.l005.L005GuildContributionHandler.recordContribution(
    context.database(), session.accountId(), session.characterId(), delta);
```

## 回滚方式

移除上述 2 行调用即可立即回退至原行为；隔离表 `l005_guild_account_attendance` 不影响任何存量表结构与外键约束。

## 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/tc server-source/src/test/java/org/jfzr/expansion/L005ContribAndAttendanceBoundaryTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L005ContribAndAttendanceBoundaryTest
```

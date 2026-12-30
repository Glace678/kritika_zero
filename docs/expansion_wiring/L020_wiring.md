# L020 好友师徒零信任推帧桥接挂载清单

> **零冲突写锁声明**：本模块全部生产代码仅位于 `server-source/src/main/java/org/jfzr/expansion/l020/`，测试仅位于 `server-source/src/test/java/org/jfzr/expansion/L020FriendPrivacyAndStormTest.java`，挂载清单仅记录于本文件；不修改任何存量共享 `.java` 文件及禁区文件。

## 1. 生产启动期挂载调用行

在服务启动组装 `GameContext` 之后（例如 `org.jfzr.Bootstrap` 启动完成并持有 `GameContext gameContext` 时）执行：

```java
// 挂载好友/师徒零信任推帧桥接（内部只读调用 P12SocialService 与 P12FriendMentorService 静态注册口）
org.jfzr.expansion.l020.L020FriendMentorPushModule l020PushModule =
    org.jfzr.expansion.l020.L020FriendMentorPushModule.install(gameContext);
```

### 内部接线明细（由 `L020FriendMentorPushModule.mount()` 自动完成）

| 目标服务 | 调用方法 | 注入能力 |
| :--- | :--- | :--- |
| `org.jfzr.feature.P12SocialService` | `setSocialPresenceLookup(...)` | 基于 `SessionManager` 的在线角色/账号视图，自动屏蔽隐身目标，防止 `ChannelId`/`ChannelName`/`CurrentStageHash` 泄露 |
| `org.jfzr.feature.P12SocialService` | `setSocialPacketPusher(...)` | 零信任校验（双向现存好友 + 双向账号黑名单 + 隐身检查）+ 每角色 10 秒滑动冷却消抖 + 尾部状态合并 |
| `org.jfzr.feature.P12FriendMentorService` | `setPushHook(...)` | 接管师徒推帧钩子：`0xEBEA` 走逐字节编码器，`48288`/`57063` 走 `P12BinaryWireCodec`，并校验双向账号黑名单 |

### 角色上线与停机钩子

1. **角色进入游戏并完成会话绑定后**：
   ```java
   org.jfzr.feature.P12SocialService.onCharacterOnline(
       new org.jfzr.data.dao.P12WaveStateDao(gameContext.database()), session);
   ```
2. **定时刷新尾部合并态（可选，建议每 1 秒调度一次）**：
   ```java
   l020PushModule.flushDue();
   ```
3. **优雅停机清理**：
   ```java
   l020PushModule.uninstall();
   ```

## 2. S2C 协议闭环与零信任策略矩阵

| Opcode (Hex / Dec) | 协议名称 | 编解码来源 | 零信任过滤与消抖策略 |
| :--- | :--- | :--- | :--- |
| `0xFE6F` / `65135` | `FriendSystem::UpdateBestFriendOnLine` | `P12BinaryWireCodec` | 双向现存挚友 + 双向账号黑名单（`p12_social_block` + `p12_friend_relation`）+ 隐身拦截 + 每角色 10s 滑动冷却消抖 |
| `0x11B4` / `4532` | `FriendSystem::ChangeFriendInfo` | `P12BinaryWireCodec` | 双向现存好友 + 双向账号黑名单 + 隐身拦截 + `OnLine`/`Memo` 每角色 10s 滑动冷却消抖 |
| `0x6F0E` / `28430` | `FriendSystem::ChangeFriendApplyInfo` | `P12BinaryWireCodec` | 双向账号黑名单拦截 |
| `0xEBEA` / `60394` | `FriendSystem::MentoringInfoChange` | `L020MentoringInfoChangeCodec` (`Type:i32` + `Value:wstring`) | 双向账号黑名单拦截 + 逐字节对齐 `p12_s2c_catalog.tsv` 第 370 行 |
| `0x9E66` / `40550` | `FriendSystem::InitFriend` | `P12BinaryWireCodec` | 双向现存好友 + 双向账号黑名单 + 隐身拦截，严防泄露 `ChannelId`/`ChannelName`/`CurrentStageHash` |

## 3. 验证入口

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l020-tc server-source/src/test/java/org/jfzr/expansion/L020FriendPrivacyAndStormTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l020-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L020FriendPrivacyAndStormTest
```

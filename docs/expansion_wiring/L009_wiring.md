# L009 师徒和平解约（`0x394F`）、三推送闭环与上线水合挂载清单

本模块代码完全隔离在 `server-source/src/main/java/org/jfzr/expansion/l009/` 下，合入主干前对线上零影响。次日串行合入时仅需添加以下挂载调用，无任何数据库不可逆结构变更。

## 1. 次日 2 行核心挂载代码

### (1) 路由挂载 — `server-source/src/main/java/org/jfzr/handler/GameHandler.java`

在 `GameHandler.buildRoutes()` 中 `index.freeze(...)` 之前新增 1 行：

```java
org.jfzr.expansion.l009.L009ExtensionRegistrar.registerRoutes(index);
```

- 注册的 C2S 协议号：
  - `0x394F` (`14671`) — `FriendSystem::BreakMentorAgreeRequest`（IG5 公式真值）
  - `0xA7D6` (`42966`) — `FriendSystem::BreakMentorAgreeRequest`（存量回归兼容）
  - `0x1A76` (`6774`) — `FriendSystem::BreakMentor`（发起和平解约 / 单方强解，补齐提交后 `0xBCA0` + `0xEBEA` 推送）

### (2) 推送钩子装配 — 服务端初始化入口（`GameContext` 就绪后）

在服务端启动完成 `GameContext ctx` 初始化后新增 1 行：

```java
org.jfzr.expansion.l009.L009ExtensionRegistrar.bootstrapHooks(ctx);
```

- 效果：
  - 绑定 `GameContext` 到 `L009ExtensionRegistrar`。
  - 调用存量公开方法 `P12FriendMentorService.setPushHook(...)`，将师徒推送桥接到 `ctx.sessions()` 与 `ctx.sendPacket(...)`（角色离线时安全丢弃并记 `DEBUG` 日志，绝不抛异常）。

### (3) 角色上线水合（可选同行联动）

在角色登录完成会话绑定后（与 `P12SocialService.onCharacterOnline` 同处）调用：

```java
org.jfzr.expansion.l009.L009ExtensionRegistrar.onCharacterOnline(ctx, session);
```

- 效果：纯只读查询 `p12_mentor_binding` 与 `p12_mentor_penalty`，存在有效绑定、未过期待审 `BreakRequest` 或未过期强解惩罚时下发一条 `0xBCA0`（`TotalMentoringInfoChange`，Apple 微秒时间）覆盖 `RoleCreatedProjection` 的静态空占位；无状态时零下发。

## 2. 运行时开关与 `0x3DD6` 哈希碰撞核验

| 系统属性 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l009.enabled` | `true` | 紧急熔断开关，置为 `false` 立即停用 L009 扩展路由与上线水合 |
| `-Djfzr.l009.breakAgreeReplyOpcode` | `0xF2DE` | `BreakMentorAgreeRequest` S2C 回包协议号，默认与 `p12_s2c_catalog.tsv:L372`（`0x01b872c0`）一致 |

### 上线前实机抓包核验要点
1. `p12_wire_schemas.tsv:L139` 所录二进制地址（`0x02095960` / `0x01b872c0`）对应 `0xF2DE` (`62174`)，而 IG5 公式计算结果为 `0x3DD6` (`15830`)。
2. `0x3DD6` (`15830`) 与 `PartySystem::SetLeader`（`p12_s2c_catalog.tsv:L580`，字段 `NewLeader|wstring`）存在 16-bit 哈希碰撞。
3. 实机抓包确认客户端实际监听的 S2C 协议号后：
   - 若实收为 `0xF2DE`：保持默认配置即可。
   - 若实收为 `0x3DD6`：在启动参数显式加入 `-Djfzr.l009.breakAgreeReplyOpcode=0x3DD6`，`L009MentorBreakRouter` 会打印碰撞告警并显式按 4 字节 `Result|i32` 编码，防止误发 `NewLeader|wstring` 导致客户端解包错乱。

## 3. 回滚方案

1. **挂载前**：本模块未接入主路由与启动钩子，对线上零影响。
2. **挂载后紧急回滚**：
   - 零代码回滚：启动参数增加 `-Djfzr.l009.enabled=false` 重启即可停用。
   - 代码回滚：撤回上述 2 行挂载代码即可无损恢复既有行为，无任何不可逆表结构变更。

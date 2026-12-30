# L015 独立多槽位变身外观服务与 0xE093 同步挂载清单

## 1. 模块清单（零冲突文件锁）
- 存储层：`server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceCollectionStore.java`
- 校验层：`server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceValidator.java`
- 协议处理层：`server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceCollectionHandler.java`
- 编解码层：`server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceSyncCodec.java`
- 回归测试：`server-source/src/test/java/org/jfzr/expansion/L015AppearanceCollectionTest.java`

## 2. 次日挂载代码（2 行路由 + 登录/切图生命周期钩子）

### 2.1 上行变身协议族路由（`Phase9GameplayRouter.dispatchOutcome`）
在 `Phase9GameplayRouter.java` 解析 `var request = Phase9Wire.decode(inputPacket);` 之后插入 1 行分发拦截，将 `0xE292` / `0xE9F1` / `0x31E4` / `0x9631` / `0x70F6` 交由 `L015AppearanceCollectionHandler` 处理，并在 `syncRequired()` 时附带下发 `0xE093`（以及可选的 `aoiBroadcastPacket` 交房间广播）：

```java
if (org.jfzr.expansion.l015.L015AppearanceCollectionHandler.supportsOpcode(inputPacket.opcode())) {
  var l015 = org.jfzr.expansion.l015.L015AppearanceCollectionHandler.dispatch(game.db, game.who, actor, request, game.now());
  return new DispatchOutcome(l015.syncRequired() ? List.of(l015.reply(), l015.syncPacket()) : List.of(l015.reply()), l015.accepted());
}
```

### 2.2 登录与切图自动到期清理及 `0xE093` 初始同步钩子
在角色登录激活（`Phase9GameplayRouter.settleSessionIfNeeded` 或 `SessionGatewayRouter` 选角进城）及切图切换时插入 1 行生命周期同步与清理调用：

```java
var l015Snap = org.jfzr.expansion.l015.L015AppearanceCollectionHandler.loadLoginSyncSnapshot(ctx.database(), clientSession.characterId(), clock.instant().getEpochSecond());
org.jfzr.expansion.l015.L015AppearanceSyncCodec.encodeLoginSyncBundle(l015Snap, clientSession.playerSerial()).forEach(p -> ctx.sendPacket(clientSession, p));
```

- 场景层（`StageRoom`）AOI 广播与 `p3_worn` 外观投影过滤按需消费：
  - 切图清理：`L015AppearanceCollectionHandler.purgeExpiredOnLifecycle(db, characterId, nowEpochSec)`
  - 穿戴外观过期过滤：`L015AppearanceCollectionHandler.filterActiveWornVisuals(db, characterId, wornList, nowEpochSec)`
  - AOI 广播包：复用 `DispatchResult.aoiBroadcastPacket()`（标准 `0x7E74` `ChangeAppearance` 帧）。

## 3. 回滚路径
1. 移除上述 `Phase9GameplayRouter` 路由拦截与登录/切图钩子的 2 处调用即可无损回退至存量行为。
2. 独立扩展表 `l015_appearance_slots` 不修改存量 `p9_selection` 与 `p4_account_collection` 表结构，无需逆向 DDL 迁移。

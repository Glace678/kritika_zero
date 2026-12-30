# L015 扩展包挂载清单：时装快捷栏前置校验与冷却门禁拦截器

## 1. 模块清单
- `server-source/src/main/java/org/jfzr/expansion/l015/L015AvatarQuickSlotCooldownStore.java`
- `server-source/src/main/java/org/jfzr/expansion/l015/L015AvatarQuickSlotGuard.java`
- `server-source/src/test/java/org/jfzr/expansion/L015AvatarQuickSlotGuardTest.java`

## 2. 次日一键挂载（2 行前置拦截接入）

在 `server-source/src/main/java/org/jfzr/feature/P12InventoryTransformService.java` 的 `handleInventoryQuickSlotsAndStatus` 方法中，于 `0x2483`（`OP_REGIST_AVATAR_QUICKSLOT`）与 `0x951F`（`OP_EQUIP_AVATAR_QUICKSLOT`）分发入口接入前置拦截：

```java
// 1) 0x2483 登记入口：进入 P12TownConvenienceService.handleRegistAvatarQuickSlot 前置拦截
if (opcode == OP_REGIST_AVATAR_QUICKSLOT) {
  if (!L015AvatarQuickSlotGuard.guardRegistPacket(stateDao.database(), characterId, clientSession, packet, overrides)) return true;
  P12TownConvenienceService.handleRegistAvatarQuickSlot(stateDao, characterId, clientSession, packet, overrides);
  return true;
}

// 2) 0x951F 一键换装入口：进入 P12TownConvenienceService.handleEquipAvatarQuickSlot 前置拦截 + 成功后记录冷却与外观刷新标志
if (opcode == OP_EQUIP_AVATAR_QUICKSLOT) {
  if (!L015AvatarQuickSlotGuard.guardEquipPacket(stateDao.database(), characterId, clientSession, packet, overrides)) return true;
  P12TownConvenienceService.handleEquipAvatarQuickSlot(stateDao, characterId, clientSession, packet, overrides);
  L015AvatarQuickSlotGuard.onEquipCompleted(characterId, overrides);
  return true;
}
```

## 3. 可选配套钩子（路由层外观广播与离线清理）

1. **外观同步广播（`P12StockSyncSender.PostCommitSync`）**：
   在 `collect(Map<String, Object> overrides)` 中读取 `L015AvatarQuickSlotGuard.WEAR_SYNC_REQUIRED_KEY`，当为 `Boolean.TRUE` 时在 `flush(GameContext context, Session clientSession)` 内调用 `WearSync.publish(context, clientSession)`。
2. **角色离线冷却清理（会话断开 / 切换角色回调）**：
   在角色下线清理处调用 `L015AvatarQuickSlotGuard.onCharacterOffline(characterId)`。

## 4. 协议与回滚说明
- **协议兼容性**：100% 保持原版 `0x2483 -> 0x9031` 与 `0x951F -> 0x1E1F` 字段和错误码（拒绝返回 `Result=1`，`0x2483` 额外写入 `Index=0L`），不引入任何非原版线协议字段。
- **零 Schema 变更回滚**：移除上述 2 行 `L015AvatarQuickSlotGuard` 前置拦截调用与 `onEquipCompleted` 钩子即可完整回滚至存量逻辑。

# L012 扩展挂载指引：多预设卡组、协同被动引擎与 0x034B 拥有权白名单守卫

本模块位于 `org.jfzr.expansion.l012`，严格遵守 200 路零冲突写锁，不修改存量 `CardDeckSupport.java`、`CardSelection.java`、`CollectionPassiveService.java`、`Database.java` 或任何 `data/*Migration.java`。

## 1. 卡组预设与协同被动挂载（2 行接入）

在卡组入槽 / 卸槽 / 切换预设路由（如 `Phase9WireCardCollection`）中，将原单预设调用替换为 `L012CardDeckPresetService`：

```java
// 1) 入槽 / 卸槽按 presetIndex 写入 l012_card_deck_preset_slot，自动校验四重零信任并镜像 p9_card_deck_slot/summary
L012CardDeckPresetService.equipSlot(db, acct, presetIndex, slotIndex, cardId, resourceRoot, nowSec);
// 2) 切换激活预设时原子校验目标预设全部卡牌、镜像 p9_card_deck_slot 并按 Cards.xml 刷新协同被动缓存
L012CardDeckPresetService.switchActivePreset(db, acct, targetPresetIndex, resourceRoot, nowSec);
```

## 2. 协同被动只读查询挂载（1 行接入）

若界面或战力预览需单独获取当前激活卡组的单卡加成与同系列协同词条明细：

```java
L012CardSynergyCalculator.SynergyResult synergy = L012CardDeckPresetService.evaluateActiveSynergy(db, acct, resourceRoot);
```

## 3. 自动对战 `0x034B` 选牌拥有权守卫挂载（2 行接入）

在 `org.jfzr.pvp.arena.autobattle.CardSelection#select` 校验 `eligible(id)` 之后、写入 `p14_auto_card` 之前接入拥有权与白名单守卫：

```java
// 1) 传入当前事务连接与玩家 accountId，仅在 add==true 时强制校验 RandomCardInfo 白名单与 account_login_card.count>0
L012AutoBattleOwnershipGuard.verifySelectionAllowed(connection, player.account(), id, add);
// 2) 若在锁定整副卡组 (finish) 前做全量复核，可批量校验全部已选 cardId
L012AutoBattleOwnershipGuard.verifyOwnedCards(connection, player.account(), selectedCardIds);
```

## 4. 零数据损回滚指引

- 撤销上述 2 行挂载后，系统即刻恢复至原单预设 `CardDeckSupport` 与原 `CardSelection` 路径。
- `L012CardDeckPresetService` 每次变更激活预设均在同一 `WriteTxn` 内同步镜像至 `p9_card_deck_slot` 与 `p9_card_deck_summary`，回滚后存量表数据完全一致且可读，无需数据迁移；`l012_card_deck_*` 扩展表可保留或按需 `DROP TABLE`。

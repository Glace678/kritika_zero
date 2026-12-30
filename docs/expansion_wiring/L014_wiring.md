# L014 次日挂载委托清单：账号级宠物状态锁仲裁器与 0x9912 保管箱模块

本批次严守**零冲突文件锁**，仅在 `org.jfzr.expansion.l014` 新增独立权威模块：

- `server-source/src/main/java/org/jfzr/expansion/l014/L014PetMutexArbiter.java`
- `server-source/src/main/java/org/jfzr/expansion/l014/L014PetStorageService.java`
- `server-source/src/test/java/org/jfzr/expansion/L014PetMutexAndStorageTest.java`

以下列出次日合并阶段将既有宠物、远征、活动与商店入口切换委托到 `L014` 的精确挂接点。

## 1. 账号级宠物状态锁仲裁器（`L014PetMutexArbiter`）挂载点

| 存量文件与行号 | 当前缺陷 | 次日挂载替换方案 |
| --- | --- | --- |
| `server-source/src/main/java/org/jfzr/feature/PetAndServantLifecycleService.java:1267-1833,2076,2604-2667` | 10 处宠物改造/换形/恢复原形/天赋转移/重鉴定/洗属性方法及 `isPetInExpeditionInTx` 落入 2 参 `isPetInExpedition(conn, petSerial)`，漏检 `owner`、`pet_id`（图鉴态 `pet_serial == 0`）与 `summoned`/`riding` | 在各改造写事务内统一调用 `L014PetMutexArbiter.assertPetIdleForMutation(connection, characterId, petId, petSerial)`，捕获 `MutexViolationException` 并映射为 `LifecycleException(Reason.PET_ON_EXPEDITION, ...)` |
| `server-source/src/main/java/org/jfzr/feature/P12PetTransformBridge.java:313-321` | `requireOwnedIdlePet` 仅调用 2 参 `PetAndServantLifecycleService.isPetInExpeditionInTx(conn, petSerial)`，漏检账号级跨角色、`pet_id` 与出战/乘骑态 | 替换为 `L014PetMutexArbiter.assertPetIdleForMutation(conn, characterId, pet.petId(), petSerial)`，捕获 `MutexViolationException` 后抛出 `BusinessRejectionException` |
| `server-source/src/main/java/org/jfzr/feature/P12KriPetEventService.java:482-508` | `isPetInExpedition(conn, characterId, petIndex)` 将小整数 `petIndex` 直接与 64 位 `p9_explore_pet_binding.pet_serial` 比对，无法命中真实远征宠物 | 先调用 `L014PetMutexArbiter.resolvePetRefByIndex(connection, characterId, petIndex)` 解析真实 `(petSerial, petId)`，若存在再调用 `L014PetMutexArbiter.findAccountBusyState(...)` 拦截并返回 `RESULT_PET_ON_EXPEDITION` |
| `server-source/src/main/java/org/jfzr/feature/Phase9WirePetGarden.java:24-63` | `pickAvailablePet` 查询账号级图鉴 `p4_account_collection(account_id)`，但仅按当前 `character_id` 过滤 `p9_explore_pet_binding` / `p19_pet_instance` / `p19_servant_ride_state`，允许同账号另一角色复派 | 委托调用 `L014PetMutexArbiter.pickAccountAvailablePet(connection, owner)`，确保账号级跨角色严格互斥 |
| `server-source/src/main/java/org/jfzr/feature/P12TownConvenienceService.java:343-437` | `0xFA1F` `executeSingleSlotSaleInTx` 仅检查 `equipped = 0`，未拦截远征/出战/乘骑态宠物 | 在 `loadSellableSlotInTx` 后、扣减库存前调用 `L014PetMutexArbiter.assertInventorySlotSellable(connection, ctx.characterId(), slotRow.resolvedTab(), req.slotIndex())`，捕获 `MutexViolationException` 抛出 `BusinessRejectionException` |

## 2. 宠物保管箱与 `0x9912` / `0xDF8A` 闭环（`L014PetStorageService`）挂载点

| 存量文件与行号 | 当前缺陷 | 次日挂载替换方案 |
| --- | --- | --- |
| `server-source/src/main/java/org/jfzr/feature/Phase9WirePetGarden.java:352-379` | `claimPetStorage`（`0xDF8A`）未校验 `oid > 0` 与 `rewardReceive ∈ {0, 1}`、直接 `(int) one(...)` 存在整型截断风险，且仅写入 `p9_goods` 未直发 `character_inventory` | 委托 `L014PetStorageService.deleteOrClaimStorage0xDF8AInTx(connection, ctx.owner, request.oid(0), request.i(1))`；回复包按 `L014PetStorageService.encodeDeletePetStorageReply0x911E(...)` 编码，并在成功后追加推送 `L014PetStorageService.encodeUpdatePetStorage0x9912(listStorageEntries(...))` |
| `server-source/src/main/java/org/jfzr/feature/Phase9PetExpeditionLedger.java:277` | `0x54C1` 领取仅判断 `claimMode != 0`，未对 `claimMode` 做白名单校验；满包/离线结算时缺乏保管箱入库上限管控 | 入口处先调用 `L014PetStorageService.validateClaimMode(claimMode)`；需转入保管箱时调用 `L014PetStorageService.enqueueStorageReward(connection, owner, itemId, count, game.root)` 并检查 `StorageStatus.STORAGE_FULL` |
| `server-source/src/main/java/org/jfzr/protocol/RolePlayerInfoNativeCodec.java:345` | 角色登录包 `PetStorageInfos` 恒为空数组，客户端无法获知既有保管箱条目 | 角色进入城镇/登录同步后，查询 `L014PetStorageService.listStorageEntries(conn, characterId)` 并通过会话发送 `L014PetStorageService.encodeUpdatePetStorage0x9912(entries)` |

## 3. 挂载后回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L014PetMutexAndStorageTest.java \
  server-source/src/test/java/org/jfzr/feature/PetExpeditionMutexRegression.java \
  server-source/src/test/java/org/jfzr/feature/Phase9PetExpeditionRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" org.jfzr.expansion.L014PetMutexAndStorageTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" org.jfzr.feature.PetExpeditionMutexRegression
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" org.jfzr.feature.Phase9PetExpeditionRegression
```

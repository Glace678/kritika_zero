# L012 卡牌经济守卫与账号级三轨积分账本挂载说明

## 1. 模块定位与零冲突写锁边界

为解决 `main@7762519c` 基线下卡牌收藏系统的三项高危经济/账本缺陷，L012 扩展在独立包 `org.jfzr.expansion.l012` 中新增两个无侵入组件，不修改任何存量共享文件或 SQLite 表结构：

- `org.jfzr.expansion.l012.L012AccountPointLedger`
  - 直接以现存 `account_login_profile` 的三列作为唯一权威账本，与 `LoginBusinessFrames.java:L204-L208` 登录态读取天然对齐：
    - `card_collection_point` (`PointTrack.NORMAL`)
    - `card_collection_gold_point` (`PointTrack.GOLD`)
    - `card_collection_myth_point` (`PointTrack.MYTH`)
  - 在单次 `WriteTxn` 内原子执行加减、非负余额校验与整数溢出防护。
  - 提供幂等一次性历史数据迁入 `migrateLegacyPointsInTxn(Connection, long)`：首次读取或变更账号积分时，将同账号下所有角色遗留的 `p9_traits(k='points')` 汇总累加至 `account_login_profile.card_collection_point` 并将原行清零，杜绝重复加分。
  - 封装三轨积分回包序列化器 `writePointTriplet(PacketWriter, PointBalance)` 及完整回包编码器 `encodeCardPointReply(...)`，替代原先硬编码 `GoldPoint=0, MythPoint=0` 的回包写法。
- `org.jfzr.expansion.l012.L012CardEconomyGuard`
  - 从 `RandomCardInfo` 读取卡牌品级，并支持从只读目录 `Common/Database/Cards.xml` 加载品级积分规则覆盖（未提供时沿用原版三轨映射与数值契约）：
    - `LOW` / `MIDDLE` / `HIGH` -> `PointTrack.NORMAL`
    - `RARE` / `GOLD` / `LEGENDARY` -> `PointTrack.GOLD`
    - `MYTH` -> `PointTrack.MYTH`
  - `0xB5E2 (RedrawCard)`：先反查待定行 `account_login_redraw_card.card_hash` 对应的原卡 `Grade`，仅在同品级 `RandomCardInfo` 子池内随机抽取替换卡（存在多张同品级卡时排除当前卡），并扣除对应轨道重抽积分。
  - `0x7151 (MakeCard)` / `0x135B (MakeRandomCard)`：按目标卡或目标品级校验并扣除对应轨道积分（例如 `MYTH` 强制校验 `card_collection_myth_point`），余额不足或非法 `card_id` 立即回滚拒单。
  - `0x9510 (DisassembleCard)` / `0xF3B8 (DisassembleAllCard)`：分解重复卡后按卡牌品级精准入账至账号级对应轨道。

## 2. 后续合流挂载点（Integration Wiring）

在后续合并阶段解除零冲突写锁后，可按以下两处最小改动将 L012 接入在线路由：

1. **业务执行层 (`Phase9WireCardCollection.java`)**
   - `0xB5E2`：将原全表随机抽取与 `ctx.add(connection, "points", -1)` 替换为 `L012CardEconomyGuard.defaultGuard().redrawCardInTxn(connection, acct, request.oid(0), ThreadLocalRandom.current())`。
   - `0x7151`：将原统一 `ctx.add(connection, "points", -n * 3)` 替换为 `guard.makeCardInTxn(connection, acct, requested, n)`。
   - `0x135B`：替换为同品级三轨扣费制卡逻辑。
   - `0x9510` / `0xF3B8`：将原 `ctx.add(connection, "points", ...)` 替换为 `guard.disassembleCardInTxn(...)` / `guard.disassembleAllByGradeInTxn(...)`。
   - 若服务端带资源目录启动，可使用 `L012CardEconomyGuard.fromResourceRoot(Path.of(ctx.game.root))`。
2. **协议回包层 (`Phase9Replies.java`)**
   - 在 `cardReply(...)` 的 `0x9510 / 0xF3B8 / 0x7151 / 0x135B` 分支中，将原 `p9_traits` 查询与 `packetWriter.u32(points).u32(0).u32(0)` 替换为：
     ```java
     long accountId = L012AccountPointLedger.resolveAccountId(connection, phase9Endgame.who);
     L012AccountPointLedger.PointBalance balance =
         L012AccountPointLedger.readBalanceInTxn(connection, accountId);
     L012AccountPointLedger.writePointTriplet(packetWriter, balance);
     ```
   - 或直接由 `L012CardEconomyGuard.dispatchWire(db, who, request)` 统一执行事务与回包编码。

## 3. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
mkdir -p /tmp/l012-test-classes
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" \
  -d /tmp/l012-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L012EconomyAndLedgerTest.java \
  server-source/src/test/java/LoopG07CollectionSoulRegression.java
java -Xmx2g -cp "/tmp/l012-test-classes:server-source/build/classes:app/lib/*" \
  org.jfzr.expansion.L012EconomyAndLedgerTest
java -Xmx2g -cp "/tmp/l012-test-classes:server-source/build/classes:app/lib/*" \
  LoopG07CollectionSoulRegression
```

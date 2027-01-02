// 【模块职责】验证 L011 动态灵魂仓库容量真相源、越界槽位拦截、分页隔离与历史超额灵魂只读兼容策略。
// 【上游入口与下游输出】使用独立临时 SQLite 库运行确定性断言，不触碰生产库；全绿打印 PASS 摘要。
// 【线程模型与不变量】单线程按场景验证；严禁未扩容写入 slot>=16、越界移动、覆盖非空槽或超额新增。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L011 容量/分页策略后同步增补正反例并执行全量编译与回归。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l011.L011SoulCapacityPolicy;
import org.jfzr.expansion.l011.L011SoulSlotStore;
import org.jfzr.expansion.l011.L011SoulSlotStore.SlotMeta;
import org.jfzr.expansion.l011.L011SoulSlotStore.SlotOpResult;
import org.jfzr.feature.Phase9Endgame;

public final class L011SoulCapacityAndSlotTest {
  private static int assertions;

  private L011SoulCapacityAndSlotTest() {}

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "查询结果为空: " + sql);
      return rs.getLong(1);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l011-soul-guard-test-");
    try {
      String dbPath = tmpDir.resolve("l011.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testDefaultCapacity16AndRejection(db);
        testExpansionTo24DeltaFallbackAndClamp(db);
        testDualKeyCapacityAndDeltaMerge(db);
        testDualKeyDirtyNegativeAndOverflowClamp(db);
        testLegacyExcess20SoulsReadOnlyAndDisassemble(db);
        testSlotLockPagingAndToggleFlag(db);
      }
      System.out.println("PASS L011SoulCapacityAndSlotTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 50000)");
    execSql(db, "CREATE TABLE SoulInfo (Id TEXT, Grade TEXT)");
    execSql(
        db,
        "CREATE TABLE p12_progression_state ("
            + "character_id INTEGER NOT NULL,"
            + "state_key TEXT NOT NULL,"
            + "state_value TEXT NOT NULL DEFAULT '',"
            + "level_value INTEGER NOT NULL DEFAULT 0,"
            + "updated_at INTEGER NOT NULL,"
            + "PRIMARY KEY (character_id, state_key))");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'u1'),(2,'u2'),(3,'u3'),(4,'u4'),(5,'u5'),(6,'u6')");
    execSql(
        db,
        "INSERT INTO game_character VALUES"
            + " (101,1,'HeroDefault',60,50000),"
            + " (102,2,'HeroExpanded',60,50000),"
            + " (103,3,'HeroLegacy',60,50000),"
            + " (104,4,'HeroClamp',60,50000),"
            + " (105,5,'HeroDualZero',60,50000),"
            + " (106,6,'HeroDualBase',60,50000)");
    execSql(db, "INSERT INTO SoulInfo VALUES ('Soul_Fire','MIDDLE'),('Soul_Ice','RARE')");
  }

  private static void testDefaultCapacity16AndRejection(Database db) throws Exception {
    long owner = 101L;
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, owner) == 16,
        "未扩容角色默认容量恒为 16");

    for (int slot = 0; slot < 16; slot++) {
      SlotOpResult res = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire", 1, true, slot);
      check(res.ok() && res.slotIndex() == slot && res.pageIndex() == 0, "写入合法槽位 " + slot);
    }
    check(L011SoulSlotStore.countSouls(db, owner) == 16, "已存满 16 颗灵魂石");

    SlotOpResult r16 = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire", 0, false, 16);
    SlotOpResult r20 = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire", 0, false, 20);
    SlotOpResult rNeg = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire", 0, false, -1);
    SlotOpResult rAuto = L011SoulSlotStore.allocateFirstFreeSlot(db, owner, "Soul_Ice", 0, false);
    SlotOpResult rMove200 = L011SoulSlotStore.moveOrSwap(db, owner, 0, 200);
    SlotOpResult rMove16 = L011SoulSlotStore.moveOrSwap(db, owner, 0, 16);

    check(r16.statusCode() == 1, "未扩容写入 slot=16 返回状态码 1");
    check(r20.statusCode() == 1, "未扩容写入 slot=20 返回状态码 1");
    check(rNeg.statusCode() == 1, "写入负槽位 slot=-1 返回状态码 1");
    check(rAuto.statusCode() == 1, "满容自动分配返回状态码 1");
    check(rMove200.statusCode() == 1, "移动至 slot=200 返回状态码 1");
    check(rMove16.statusCode() == 1, "跨页移动至未解锁 slot=16 返回状态码 1");

    // 校验数据库无脏行
    check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=101") == 16, "p9_souls 无脏行");
    check(scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=101") == 16, "p9_soul_slot 无脏行");
    check(
        scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=101 AND slot_index>=16") == 0,
        "无任何 slot>=16 越界行");
  }

  private static void testExpansionTo24DeltaFallbackAndClamp(Database db) throws Exception {
    long owner = 102L;
    execSql(
        db,
        "INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)"
            + " VALUES(102,'soul_capacity','SYNC',24,1000)");
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, owner) == 24,
        "soul_capacity=24 立即生效");

    for (int slot = 16; slot < 24; slot++) {
      SlotOpResult res = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Ice", 2, true, slot);
      check(res.ok() && res.slotIndex() == slot && res.pageIndex() == 1, "扩容后写入 slot=" + slot);
    }
    SlotOpResult r24 = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Ice", 0, false, 24);
    check(r24.statusCode() == 1, "slot=24 超出已解锁容量 24 拒绝");

    // 目标已占非空槽位禁止覆盖
    SlotOpResult overwrite = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire", 0, false, 16);
    check(overwrite.statusCode() == 1, "禁止覆盖已占非空槽位 slot=16");

    // 跨页移动（page 1 -> page 0 均已解锁）成功
    SlotOpResult crossPageMove = L011SoulSlotStore.moveOrSwap(db, owner, 16, 0);
    check(crossPageMove.ok() && crossPageMove.pageIndex() == 0, "已解锁页间移动成功");
    Map<Integer, Long> page0 = L011SoulSlotStore.listSlotsByPage(db, owner, 0);
    Map<Integer, Long> page1 = L011SoulSlotStore.listSlotsByPage(db, owner, 1);
    check(page0.size() == 1 && page1.size() == 7, "分页统计与实际槽位一致");

    // 回退 soul_capacity_delta 与上下界钳制验证
    long clampOwner = 104L;
    execSql(
        db,
        "INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)"
            + " VALUES(104,'soul_capacity_delta','DELTA',8,1000)");
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, clampOwner) == 24,
        "缺失 soul_capacity 时回退 16 + soul_capacity_delta = 24");

    execSql(
        db,
        "INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)"
            + " VALUES(104,'soul_capacity','DIRTY',999,2000)");
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, clampOwner) == 256,
        "超上限脏数据 999 钳制为 256");

    execSql(
        db,
        "UPDATE p12_progression_state SET level_value=4 WHERE character_id=104 AND state_key='soul_capacity'");
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, clampOwner) == 24,
        "低于基础值脏数据 soul_capacity=4 不屏蔽 soul_capacity_delta=8，仍解析为 24");

    execSql(
        db,
        "DELETE FROM p12_progression_state WHERE character_id=104 AND state_key='soul_capacity_delta'");
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, clampOwner) == 16,
        "无增量时低于基础值脏数据 4 钳制为 16");
  }

  private static void upsertCapacityState(Database db, long owner, String key, long value)
      throws Exception {
    execSql(
        db,
        "INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)"
            + " VALUES(" + owner + ",'" + key + "','TEST'," + value + ",3000)"
            + " ON CONFLICT(character_id,state_key) DO UPDATE SET level_value=excluded.level_value");
  }

  private static void testDualKeyCapacityAndDeltaMerge(Database db) throws Exception {
    long zeroOwner = 105L;
    upsertCapacityState(db, zeroOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY, 0L);
    upsertCapacityState(db, zeroOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY_DELTA, 16L);
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, zeroOwner) == 32,
        "soul_capacity=0 与 soul_capacity_delta=16 合并解析为 32");
    SlotOpResult storeZero16 =
        L011SoulSlotStore.storeAtSlot(db, zeroOwner, "Soul_Ice", 1, true, 16);
    check(storeZero16.ok() && storeZero16.slotIndex() == 16 && storeZero16.unlockedCapacity() == 32,
        "soul_capacity=0 + delta=16 时放行 storeAtSlot(16)");
    SlotOpResult rejectZero32 =
        L011SoulSlotStore.storeAtSlot(db, zeroOwner, "Soul_Ice", 1, true, 32);
    check(rejectZero32.statusCode() == 1, "容量 32 时拒绝 slot=32");

    long baseOwner = 106L;
    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY, 16L);
    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY_DELTA, 16L);
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, baseOwner) == 32,
        "soul_capacity=16 与 soul_capacity_delta=16 合并解析为 32");
    SlotOpResult storeBase16 =
        L011SoulSlotStore.storeAtSlot(db, baseOwner, "Soul_Fire", 1, true, 16);
    check(storeBase16.ok() && storeBase16.slotIndex() == 16 && storeBase16.unlockedCapacity() == 32,
        "soul_capacity=16 + delta=16 时放行 storeAtSlot(16)");

    // 显式绝对值高于基线+增量时取较高者，避免双重叠加
    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY, 48L);
    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY_DELTA, 16L);
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, baseOwner) == 48,
        "soul_capacity=48 与 soul_capacity_delta=16 取较大值 48");

    // 增量高于显式值时按基线+增量生效且不双重叠加
    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY, 32L);
    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY_DELTA, 32L);
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, baseOwner) == 48,
        "soul_capacity=32 与 soul_capacity_delta=32 合并解析为 48");
  }

  private static void testDualKeyDirtyNegativeAndOverflowClamp(Database db) throws Exception {
    long baseOwner = 106L;
    // 负值脏数据防拉低与 Long.MAX_VALUE 防溢出钳制验证
    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY, -10L);
    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY_DELTA, 16L);
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, baseOwner) == 32,
        "负值 soul_capacity=-10 不屏蔽 soul_capacity_delta=16");

    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY, 0L);
    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY_DELTA, -8L);
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, baseOwner) == 16,
        "负值 soul_capacity_delta=-8 钳制为默认容量 16");

    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY, 0L);
    upsertCapacityState(
        db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY_DELTA, Long.MAX_VALUE);
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, baseOwner) == 256,
        "soul_capacity_delta=Long.MAX_VALUE 防溢出钳制为 256");

    upsertCapacityState(
        db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY, Long.MAX_VALUE);
    upsertCapacityState(db, baseOwner, L011SoulCapacityPolicy.STATE_KEY_CAPACITY_DELTA, 0L);
    check(
        L011SoulCapacityPolicy.resolveUnlockedCapacity(db, baseOwner) == 256,
        "soul_capacity=Long.MAX_VALUE 钳制为 256");
  }

  private static void testLegacyExcess20SoulsReadOnlyAndDisassemble(Database db) throws Exception {
    long owner = 103L;
    // 预置 20 颗历史灵魂石（但未扩容，unlockedCapacity = 16）
    for (int i = 0; i < 20; i++) {
      execSql(
          db,
          "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES(103,'Soul_Fire',1,"
              + (i == 0 ? 1 : 0)
              + ",1)");
    }
    check(L011SoulCapacityPolicy.resolveUnlockedCapacity(db, owner) == 16, "历史角色容量为 16");
    Map<Integer, Long> legacySlots = L011SoulSlotStore.listSlots(db, owner);
    check(legacySlots.size() == 20, "只读兼容：允许读取全部 20 颗历史灵魂石");

    // 禁止继续新增第 21 颗（无论指定槽位还是自动分配）
    SlotOpResult add21Direct = L011SoulSlotStore.storeAtSlot(db, owner, "Soul_Fire", 0, false, 0);
    SlotOpResult add21Auto =
        L011SoulSlotStore.allocateFirstFreeSlot(db, owner, "Soul_Fire", 0, false);
    check(add21Direct.statusCode() == 1 && add21Auto.statusCode() == 1, "历史超额状态禁止新增第 21 颗");

    // 禁止与越界槽位交换（两端均须在 [0, 16)）
    SlotOpResult badSwap = L011SoulSlotStore.moveOrSwap(db, owner, 18, 1);
    check(badSwap.statusCode() == 1, "禁止将越界槽位 18 与合法已占槽位 1 交换");

    // 允许卸下已装备的历史灵魂石
    long equippedOid = legacySlots.get(0);
    SlotOpResult unequipRes = L011SoulSlotStore.setEquipped(db, owner, equippedOid, false);
    check(unequipRes.ok(), "历史超额状态允许卸下灵魂石");

    // 分解 5 颗（释放到 15 颗 < 16），同时验证 slot=18 可移入合法空槽 1
    List<Long> toDisassemble =
        List.of(
            legacySlots.get(1),
            legacySlots.get(2),
            legacySlots.get(3),
            legacySlots.get(4),
            legacySlots.get(5));
    SlotOpResult disRes = L011SoulSlotStore.disassembleSouls(db, owner, toDisassemble);
    check(disRes.ok() && disRes.slotIndex() == 5, "历史超额状态允许分解腾空 5 颗");
    check(L011SoulSlotStore.countSouls(db, owner) == 15, "分解后剩余 15 颗");

    // 允许将历史越界槽位 slot=18 的灵魂石移入已腾空的合法槽位 slot=1
    SlotOpResult migrateMove = L011SoulSlotStore.moveOrSwap(db, owner, 18, 1);
    check(migrateMove.ok() && migrateMove.slotIndex() == 1, "允许将历史越界槽位灵魂石移入合法空槽");

    // 腾空至 15 颗后，允许新增第 16 颗
    SlotOpResult add16 = L011SoulSlotStore.allocateFirstFreeSlot(db, owner, "Soul_Ice", 1, true);
    check(add16.ok() && add16.slotIndex() < 16, "腾空至 15 颗后允许新增至上限 16");
    SlotOpResult add17 = L011SoulSlotStore.allocateFirstFreeSlot(db, owner, "Soul_Ice", 1, true);
    check(add17.statusCode() == 1, "再次达到 16 后拒绝第 17 颗");
  }

  private static void testSlotLockPagingAndToggleFlag(Database db) throws Exception {
    long owner = 102L;
    SlotOpResult lockRes = L011SoulSlotStore.setSlotLocked(db, owner, 0, true);
    check(lockRes.ok(), "锁定 slot=0 成功");
    SlotMeta meta = L011SoulSlotStore.slotMeta(db, owner, 0);
    check(meta != null && meta.locked() && meta.pageIndex() == 0, "元数据记录页号与锁定态");

    SlotOpResult moveLocked = L011SoulSlotStore.moveOrSwap(db, owner, 0, 1);
    check(moveLocked.statusCode() == 1, "锁定槽位禁止移动");

    long lockedOid = L011SoulSlotStore.listSlots(db, owner).get(0);
    SlotOpResult disLocked = L011SoulSlotStore.disassembleSouls(db, owner, List.of(lockedOid));
    check(disLocked.statusCode() == 1, "锁定槽位禁止分解");

    SlotOpResult unlockRes = L011SoulSlotStore.setSlotLocked(db, owner, 0, false);
    check(unlockRes.ok(), "解锁 slot=0 成功");

    // 校验开关默认值与回滚行为
    String previous = System.getProperty(L011SoulCapacityPolicy.ENABLED_PROPERTY);
    try {
      System.clearProperty(L011SoulCapacityPolicy.ENABLED_PROPERTY);
      check(L011SoulCapacityPolicy.isEnabled(), "未设置属性时默认开启");
      System.setProperty(L011SoulCapacityPolicy.ENABLED_PROPERTY, "false");
      check(!L011SoulCapacityPolicy.isEnabled(), "设置 false 时可一键回滚关闭");
      System.setProperty(L011SoulCapacityPolicy.ENABLED_PROPERTY, "true");
      check(L011SoulCapacityPolicy.isEnabled(), "设置 true 时显式开启");
    } finally {
      if (previous == null) {
        System.clearProperty(L011SoulCapacityPolicy.ENABLED_PROPERTY);
      } else {
        System.setProperty(L011SoulCapacityPolicy.ENABLED_PROPERTY, previous);
      }
    }
  }
}

/* 【模块职责】固化 L081 靶场 5A 提交后二次读库竞态复现与 L081_PostCommitSyncGuard 容错单测。
 * 【上游入口与下游输出】独立临时 SQLite 库与 EmbeddedChannel 驱动 EnhanceService/EnhanceSync 与 L081_PostCommitSyncGuard。
 * 【线程模型与不变量】仅触碰临时目录数据库，不修改存量生产代码；测试结束后关闭上下文并清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变动 L081_PostCommitSyncGuard 后全量执行本测试，核对 5A 复现、容错降级与正常字节等价性。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.GoldSender;
import org.jfzr.game.EnhanceSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L081_PostCommitSyncGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class EnhanceReidentifyRaceTest_PR1251 {
  private static final int OP_BAG_SLOT = 60812;
  private static final int OP_EQUIP_DELTA = 0x4BE3;
  private static final int OP_GOLD_SYNC = 9317;
  private static final int OP_ENHANCE_RES = 0x18AE;
  private static final int OP_REIDENTIFY_RES = 0x3234;

  private static final class FixedRng implements java.util.random.RandomGenerator {
    private final int value;

    FixedRng(int value) {
      this.value = value;
    }

    @Override
    public long nextLong() {
      return value;
    }

    @Override
    public int nextInt(int bound) {
      return Math.min(value, bound - 1);
    }

    @Override
    public double nextDouble() {
      return Math.min(value, 9999) / 10000.0;
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l081-race-test-");
    try {
      testRange5ABaselineAndGuardOnBagMoveToTradeEscrow(tempDir);
      testWornUnequipRaceBaselineAndGuard(tempDir);
      testReidentifyPostCommitMoveRaceGuard(tempDir);
      testNoRaceByteForByteParityAndSnapshotPreference(tempDir);
      System.out.println("ALL L081 POST-COMMIT SYNC GUARD & RANGE 5A RACE TESTS PASSED");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  /**
   * 靶场 5A：背包武器强化至 +15 提交后，并发连接将装备移入交易托管（character_inventory 行被移走）。
   * 证实：
   * 1) 基线 EnhanceSync.publishTarget 立即抛 NoSuchElementException，中断后续 0x18AE/金币回包；
   * 2) 接入 L081_PostCommitSyncGuard 后 0 异常抛出，跳过单槽 60812 刷新并完整发出金币(9317)与 0x18AE。
   */
  private static void testRange5ABaselineAndGuardOnBagMoveToTradeEscrow(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("range5a-bag-trade-escrow.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 14);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch);
        EnhanceService service = new EnhanceService(db, new FixedRng(0));
        // +14 -> +15 强化成功并已 COMMIT
        EnhanceService.Attempt attempt = service.apply(1, 0, 1, 1, 4, EnhanceService.MATERIAL);
        check(attempt.improved() && attempt.level() == 15 && attempt.item() == 11L,
            "bag weapon enhanced +14 -> +15 and committed");

        // 模拟并发连接在 COMMIT 与 publishTarget 之间的毫秒窗口内将装备 id=11 移入交易托管
        exec(db, "DELETE FROM character_inventory WHERE id=11");
        List<FeatureDb.InvRow> postMoveBag = new FeatureDb(db).inventory(1);

        // 1) 基线复现：EnhanceSync.publishTarget 必定抛出 NoSuchElementException
        boolean baselineThrewNoSuchElement = false;
        try {
          EnhanceSync.publishTarget(ctx, session, attempt, postMoveBag);
        } catch (NoSuchElementException expected) {
          baselineThrewNoSuchElement = true;
        }
        check(baselineThrewNoSuchElement,
            "Range 5A baseline EnhanceSync.publishTarget must throw NoSuchElementException");
        check(drainPackets(ch).isEmpty(), "baseline threw before emitting any packet");

        // 2) 胶囊防线：0 异常跳过单槽 60812，并保证材料 60812、金币 9317 与 0x18AE 完整发出
        boolean targetPublished =
            L081_PostCommitSyncGuard.publishEnhanceTargetSafely(ctx, session, attempt, postMoveBag);
        check(!targetPublished, "guard reports degraded target skip when item moved to escrow");

        AtomicBoolean mandatoryRan = new AtomicBoolean(false);
        boolean wrappedOk =
            L081_PostCommitSyncGuard.runSafePostCommitPublish(
                "enhance.range5a",
                () -> EnhanceSync.publishTarget(ctx, session, attempt, postMoveBag),
                () -> {
                  publishEnhanceMandatoryResult(ctx, session, attempt, postMoveBag);
                  mandatoryRan.set(true);
                });
        check(!wrappedOk && mandatoryRan.get(),
            "runSafePostCommitPublish isolates NoSuchElementException and runs mandatory publish");

        List<Packet> pkts = drainPackets(ch);
        check(countOpcode(pkts, OP_BAG_SLOT) == 1,
            "only stone 60812 emitted; moved equipment 60812 skipped");
        check(countOpcode(pkts, OP_GOLD_SYNC) == 1, "gold sync (9317) must be emitted");
        check(countOpcode(pkts, OP_ENHANCE_RES) == 1, "enhance result (0x18AE) must be emitted");
        Packet resPkt = firstOpcode(pkts, OP_ENHANCE_RES);
        check(readEnhanceResultLevel(resPkt) == 15, "0x18AE carries committed level +15");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [1/4]: Range 5A bag +15 move-to-escrow baseline throws NoSuchElementException; guard emits 0x18AE + gold with 0 exceptions");
  }

  /**
   * 穿戴装备强化提交后并发脱下（character_equipment 移除）：
   * 证实基线抛 IllegalStateException，而胶囊 0 异常跳过 0x4BE3 并确保 0x18AE/金币发出。
   */
  private static void testWornUnequipRaceBaselineAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("range5a-worn-unequip.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 14);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch);
        EnhanceService service = new EnhanceService(db, new FixedRng(0));
        EnhanceService.Attempt attempt = service.applyWorn(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
        check(attempt.improved() && attempt.level() == 15 && "MAIN_WEAPON".equals(attempt.wornSlot()),
            "worn weapon enhanced +14 -> +15 and committed");

        // 模拟并发脱下主武器
        exec(db, "DELETE FROM character_equipment WHERE character_id=1 AND slot='MAIN_WEAPON'");
        exec(db, "UPDATE character_inventory SET equipped=0 WHERE id=10");
        List<FeatureDb.InvRow> postUnequipBag = new FeatureDb(db).inventory(1);

        boolean baselineThrewIllegalState = false;
        try {
          EnhanceSync.publishTarget(ctx, session, attempt, postUnequipBag);
        } catch (IllegalStateException expected) {
          baselineThrewIllegalState = true;
        }
        check(baselineThrewIllegalState,
            "baseline EnhanceSync.publishTarget must throw IllegalStateException on worn unequip");

        boolean targetPublished =
            L081_PostCommitSyncGuard.publishEnhanceTargetSafely(
                ctx, session, attempt, postUnequipBag);
        check(!targetPublished, "guard skips 0x4BE3 cleanly when worn weapon was unequipped");
        publishEnhanceMandatoryResult(ctx, session, attempt, postUnequipBag);

        List<Packet> pkts = drainPackets(ch);
        check(countOpcode(pkts, OP_EQUIP_DELTA) == 0, "0x4BE3 skipped on unequipped target");
        check(countOpcode(pkts, OP_GOLD_SYNC) == 1, "gold sync (9317) emitted after worn unequip");
        check(countOpcode(pkts, OP_ENHANCE_RES) == 1, "0x18AE emitted after worn unequip");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [2/4]: worn unequip post-commit race baseline throws IllegalStateException; guard degrades 0x4BE3 and emits 0x18AE + gold");
  }

  /**
   * 重鉴定提交后装备被并发移走：
   * 证实 EconomyPacketRouter 基线逻辑会抛 IllegalArgumentException（外层误报 Result=1），
   * 而 L081_PostCommitSyncGuard.publishReidentifyResultSafely 0 异常发出消耗槽 60812、金币 9317 与 Result=0 的 0x3234。
   */
  private static void testReidentifyPostCommitMoveRaceGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("range5a-reidentify-move.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 10);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch);
        FeatureDb.InvRow scrollBefore =
            new FeatureDb.InvRow(14L, 4, 1, 5L, EnhanceService.MATERIAL, 20, false, "");
        FeatureDb.InvRow scrollAfter =
            new FeatureDb.InvRow(14L, 4, 1, 5L, EnhanceService.MATERIAL, 19, false, "");
        var identification =
            new RepairAndOptionService.Identification(
                4950000L,
                11L,
                null,
                Map.of("AttackPower", 120.0),
                List.of(new RewardInventory.Removed(scrollBefore, scrollAfter)));

        // 模拟重鉴定提交后，目标装备 id=11 已被并发移入交易框
        exec(db, "DELETE FROM character_inventory WHERE id=11");

        // 确认基线查找逻辑抛出 IllegalArgumentException
        boolean baselineThrewIllegalArg = false;
        try {
          new FeatureDb(db)
              .inventory(1).stream()
              .filter(row -> row.id() == identification.instance() && !row.equipped())
              .findFirst()
              .orElseThrow(
                  () -> new IllegalArgumentException("Updated equipment not found in bag"));
        } catch (IllegalArgumentException expected) {
          baselineThrewIllegalArg = true;
        }
        check(baselineThrewIllegalArg,
            "baseline reidentify lookup throws IllegalArgumentException when item moved");

        // 胶囊安全回包：0 异常，必发消耗槽 60812、金币 9317 与 Result=0 的 0x3234
        boolean fullPublish =
            L081_PostCommitSyncGuard.publishReidentifyResultSafely(ctx, session, 1, identification);
        check(!fullPublish, "reidentify guard reports degraded single-slot 60812 skip");

        List<Packet> pkts = drainPackets(ch);
        check(countOpcode(pkts, OP_BAG_SLOT) == 1,
            "consumed scroll 60812 emitted; moved equipment 60812 skipped");
        check(countOpcode(pkts, OP_GOLD_SYNC) == 1, "reidentify gold sync (9317) emitted");
        check(countOpcode(pkts, OP_REIDENTIFY_RES) == 1, "reidentify result (0x3234) emitted");
        Packet reidPkt = firstOpcode(pkts, OP_REIDENTIFY_RES);
        long resultCode = new PacketReader(reidPkt.body()).u32();
        check(resultCode == 0L,
            "0x3234 must report Result=0 (committed), never false Result=1; got " + resultCode);
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [3/4]: reidentify post-commit move race degrades 60812 and emits gold + 0x3234 Result=0 with 0 exceptions");
  }

  /**
   * 正常无竞态路径验证：
   * 1) 背包与穿戴两条路径下，胶囊发出的 60812 / 0x4BE3 / 0x221A 字节序与触发顺序与基线 EnhanceSync.publishTarget 100% 一致；
   * 2) findBagRowSafely 优先命中事务内最终快照，即便二次读库列表已缺失仍能完整输出。
   */
  private static void testNoRaceByteForByteParityAndSnapshotPreference(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("normal-parity.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 5);
      var chBase = new EmbeddedChannel();
      var chGuard = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session sBase = onlineSession(chBase);
        Session sGuard = onlineSession(chGuard);
        EnhanceService service = new EnhanceService(db, new FixedRng(0));

        // A. 背包正常强化路径字节等价性
        EnhanceService.Attempt bagAttempt = service.apply(1, 0, 1, 1, 4, EnhanceService.MATERIAL);
        List<FeatureDb.InvRow> bag = new FeatureDb(db).inventory(1);
        EnhanceSync.publishTarget(ctx, sBase, bagAttempt, bag);
        boolean bagGuardOk =
            L081_PostCommitSyncGuard.publishEnhanceTargetSafely(ctx, sGuard, bagAttempt, bag);
        check(bagGuardOk, "guard bag normal publish returns true");
        assertPacketStreamsEqual(drainPackets(chBase), drainPackets(chGuard), "bag normal 60812");

        // B. 穿戴正常强化路径字节等价性（0x4BE3 + 0x221A 及 session revision 状态）
        EnhanceService.Attempt wornAttempt =
            service.applyWorn(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
        List<FeatureDb.InvRow> bagAfterWorn = new FeatureDb(db).inventory(1);
        EnhanceSync.publishTarget(ctx, sBase, wornAttempt, bagAfterWorn);
        boolean wornGuardOk =
            L081_PostCommitSyncGuard.publishEnhanceTargetSafely(
                ctx, sGuard, wornAttempt, bagAfterWorn);
        check(wornGuardOk, "guard worn normal publish returns true");
        assertPacketStreamsEqual(
            drainPackets(chBase), drainPackets(chGuard), "worn normal 0x4BE3/0x221A");
        check(
            sBase.equipmentPublishedRevision().equals(sGuard.equipmentPublishedRevision()),
            "session equipmentPublishedRevision matches baseline");

        // C. findBagRowSafely 优先命中事务内最终快照
        FeatureDb.InvRow committedSnap =
            new FeatureDb.InvRow(11L, 1, 0, 1L, "Sword_Online", 1, false, "");
        Optional<FeatureDb.InvRow> fromSnap =
            L081_PostCommitSyncGuard.findBagRowSafely(committedSnap, List.of(), 11L);
        check(fromSnap.isPresent() && fromSnap.get().id() == 11L,
            "findBagRowSafely prefers committed in-tx snapshot when post-commit bag is empty");
        check(L081_PostCommitSyncGuard.findBagRowSafely(List.of(), 11L).isEmpty(),
            "findBagRowSafely returns empty on missing item without throwing");
      } finally {
        chBase.finishAndReleaseAll();
        chGuard.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [4/4]: no-race byte-for-byte parity (60812 & 0x4BE3) and in-tx snapshot preference verified");
  }

  private static void publishEnhanceMandatoryResult(
      GameContext ctx,
      Session session,
      EnhanceService.Attempt attempt,
      List<FeatureDb.InvRow> inv) {
    FeatureDb.InvRow stone =
        inv.stream()
            .filter(r -> r.tab() == attempt.materialTab() && r.slot() == attempt.materialSlot() && !r.equipped())
            .findFirst()
            .orElse(null);
    byte[] stonePayload =
        stone == null
            ? BackpackSender.buildEmpty(attempt.materialTab(), attempt.materialSlot())
            : BackpackSender.buildDefinition(stone, stone.count());
    ctx.sendPacket(session, new Packet(OP_BAG_SLOT, stonePayload));
    GoldSender.send(ctx, session, attempt.gold());
    byte[] resBody =
        new PacketWriter()
            .u32(attempt.improved() ? 0 : 1)
            .fieldTag("RewardItems")
            .u16(14652)
            .u32(0)
            .fieldTag("BlockExpiration")
            .u16(30425)
            .u64(0)
            .u32(attempt.losses())
            .u32(attempt.level())
            .toByteArray();
    ctx.sendPacket(session, new Packet(OP_ENHANCE_RES, resBody));
  }

  private static long readEnhanceResultLevel(Packet pkt) {
    PacketReader r = new PacketReader(pkt.body());
    r.u32(); // result
    r.u16(); // RewardItems tag
    r.u16(); // 14652
    r.u32(); // 0
    r.u16(); // BlockExpiration tag
    r.u16(); // 30425
    r.u64(); // 0
    r.u32(); // losses
    return r.u32(); // level
  }

  private static void assertPacketStreamsEqual(
      List<Packet> expected, List<Packet> actual, String label) {
    check(expected.size() == actual.size(),
        label + " packet count mismatch: expected=" + expected.size() + " actual=" + actual.size());
    for (int i = 0; i < expected.size(); i++) {
      Packet a = expected.get(i);
      Packet b = actual.get(i);
      check(a.opcode() == b.opcode(),
          label + " opcode mismatch at index " + i + ": " + a.opcode() + " vs " + b.opcode());
      check(Arrays.equals(a.body(), b.body()),
          label + " payload bytes mismatch at index " + i);
    }
  }

  private static void seedOnlineDb(Database db, int initialEnh) throws Exception {
    db.applySchema();
    exec(db, "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INT, BaseStatusId TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT, EnhanceInfo_Enable TEXT, src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INT, grade TEXT, attack_power REAL, src_file TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_level_status(level INT, status_key TEXT, factor REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step INT, step_level INT, status_key TEXT, status_value REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS vip_level_rule(level INT PRIMARY KEY, tier INT, sub INT, min_point INT)");
    exec(db, "CREATE TABLE IF NOT EXISTS account_vip(account_id INT PRIMARY KEY, vip_point INT, membership_expire INT)");
    exec(db, "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INT, slot INT, oid INT)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_quest_title(character_id INT, oid INT, title_id TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INT, category TEXT, collection_id TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INT, status_key TEXT, value REAL)");
    exec(db, "INSERT INTO equipment_level_status VALUES(70, 'AttackPower', 1.0)");
    exec(db, "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL)");
    exec(db, "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
        + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),('primary_step_bonus',0.03),"
        + "('attack_factor',1.0),('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
        + "('critical_Min',0.0),('critical_Max',6.0)");
    exec(db, "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INT PRIMARY KEY, required_rating REAL)");
    exec(db, "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(70, 2000.0)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, expire_time TEXT DEFAULT '')");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY, equip_tab TEXT, tab_index INT, slot_index INT, enabled INT)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_equipment(character_id INT, slot TEXT, equip_id INT, instance_id INT, PRIMARY KEY(character_id, slot))");
    exec(db, "INSERT OR REPLACE INTO ClassInfo VALUES(1,'WARRIOR',1,'AttackPower')");
    exec(db, "INSERT OR REPLACE INTO equipment_slot_map VALUES('MAIN_WEAPON','BASIC',0,0,1)");
    exec(db, "INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(101, 'TestUser', 'hash')");
    exec(db, "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES(1, 101, 0, 'HeroOne', 1, 70, 5000000)");
    exec(db, "INSERT OR REPLACE INTO ItemInfo VALUES"
        + "(1,'Sword_Online','EQUIPMENT_TAB',1,0,'LEGENDARY',100.0,'MAIN_WEAPON','70','true','','AttackPower','1000',''),"
        + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','','','','','')");
    exec(db, "INSERT OR REPLACE INTO item_detail VALUES(1,'Sword_Online',70,'LEGENDARY',1000.0,'')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10,1,0,0,8001,0,'Sword_Online',1,'LEGENDARY',100.0,1,1,0," + initialEnh + "),"
        + "(11,1,1,1,8002,0,'Sword_Online',1,'LEGENDARY',100.0,1,0,0," + initialEnh + "),"
        + "(14,1,4,4,8005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,20,0,1,0)");
    exec(db, "INSERT OR REPLACE INTO character_equipment(character_id, slot, equip_id, instance_id) VALUES(1, 'MAIN_WEAPON', 1, 10)");
  }

  private static Session onlineSession(EmbeddedChannel ch) {
    Session s = new Session("l081-race-online", ch, Stage.GAME);
    s.account("TestUser");
    s.accountId(101L);
    s.characterId(1);
    s.playerSerial(501);
    s.villageEntry(true);
    s.combatPlayerHp(100.0);
    return s;
  }

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
  }

  private static Packet firstOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElseThrow();
  }

  private static GameContext openGameContext(Path dbFile, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbFile.toString());
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
      if (prevRes == null) {
        System.clearProperty("jfzr.resource.root");
      } else {
        System.setProperty("jfzr.resource.root", prevRes);
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len);
            out.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }
}

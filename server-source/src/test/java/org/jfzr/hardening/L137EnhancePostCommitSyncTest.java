// 【模块职责】验证 EnhanceSync.publishTarget 提交后目标槽位漂移时安全降级，并保障材料 60812、金币 9317 与 0x18AE 回包。
// 【上游入口与下游输出】经 EnhanceSync.publishTarget 与 EnhanceSync.handle(0xE61E) 驱动隔离 SQLite 与 EmbeddedChannel，核验出站帧。
// 【线程模型与不变量】单线程隔离临时 SQLite 库，使用触发器确定性复现提交后目标移位/卸下竞态，不触碰生产存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留背包缺失、穿戴卸下/变更/快照异常、端到端 executeRequest 竞态与正常未移位四组回归。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.EnhanceSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L137EnhancePostCommitSyncTest {
  private static final int OP_ENHANCE_REQ = 0xE61E;
  private static final int OP_ENHANCE_RES = 0x18AE;
  private static final int OP_EQUIP_DELTA = 0x4BE3;
  private static final int OP_GOLD_SYNC = 9317;
  private static final int OP_BAG_SLOT = 60812;

  private L137EnhancePostCommitSyncTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l137-enhance-post-commit-");
    try {
      testPublishTargetDegradesWhenBagItemMissing(work);
      testPublishTargetDegradesWhenWornItemChangedOrMissing(work);
      testExecuteRequestBagMovedPostCommitStillSendsGoldAnd18AE(work);
      testExecuteRequestWornUnequippedPostCommitStillSendsGoldAnd18AE(work);
      testNormalBagAndWornEnhanceFlowUnchanged(work);
    } finally {
      deleteTree(work);
    }
    System.out.println("L137EnhancePostCommitSyncTest PASS");
  }

  private static void testPublishTargetDegradesWhenBagItemMissing(Path work) throws Exception {
    Path dbPath = work.resolve("bag-missing-direct.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 0);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch, 1);
        EnhanceService.Attempt attempt =
            new EnhanceService(db, new FixedRng()).apply(1, 0, 1, 1, 4, EnhanceService.MATERIAL);
        need(attempt.improved() && attempt.level() == 1 && attempt.item() == 11L,
            "bag item +0 -> +1 should commit");

        exec(db, "DELETE FROM character_inventory WHERE id=11");
        List<FeatureDb.InvRow> postMoveBag = new FeatureDb(db).inventory(1);
        EnhanceSync.publishTarget(ctx, session, attempt, postMoveBag);
        need(drainPackets(ch).isEmpty(),
            "missing bag row should skip 60812 without throwing NoSuchElementException");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void testPublishTargetDegradesWhenWornItemChangedOrMissing(Path work)
      throws Exception {
    Path dbPath = work.resolve("worn-changed-direct.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 0);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch, 1);
        EnhanceService.Attempt attempt =
            new EnhanceService(db, new FixedRng()).applyWorn(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
        need(attempt.improved() && "MAIN_WEAPON".equals(attempt.wornSlot()),
            "worn item +0 -> +1 should commit");

        // 1) 装备被卸下
        exec(db, "DELETE FROM character_equipment WHERE character_id=1 AND slot='MAIN_WEAPON'");
        exec(db, "UPDATE character_inventory SET equipped=0 WHERE id=10");
        EnhanceSync.publishTarget(ctx, session, attempt, new FeatureDb(db).inventory(1));
        need(countOpcode(drainPackets(ch), OP_EQUIP_DELTA) == 0,
            "unequipped worn target should skip 0x4BE3 without throwing");

        // 2) 槽位被替换为其他装备实例
        exec(db, "UPDATE character_inventory SET equipped=1 WHERE id=11");
        exec(db, "INSERT OR REPLACE INTO character_equipment VALUES(1, 'MAIN_WEAPON', 1, 11)");
        EnhanceSync.publishTarget(ctx, session, attempt, new FeatureDb(db).inventory(1));
        need(countOpcode(drainPackets(ch), OP_EQUIP_DELTA) == 0,
            "swapped worn target should skip 0x4BE3 without throwing");

        // 3) 角色不存在导致角色查询为 null 或槽位缺失
        Session ghostSession = onlineSession(ch, 9999);
        EnhanceSync.publishTarget(ctx, ghostSession, attempt, List.of());
        need(countOpcode(drainPackets(ch), OP_EQUIP_DELTA) == 0,
            "missing owner should skip 0x4BE3 without throwing");

        // 4) 装备快照读取抛 IllegalStateException 时安全降级
        exec(db, "DROP TABLE character_equipment");
        EnhanceSync.publishTarget(ctx, session, attempt, List.of());
        need(countOpcode(drainPackets(ch), OP_EQUIP_DELTA) == 0,
            "equipment snapshot IllegalStateException should skip 0x4BE3 without throwing");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void testExecuteRequestBagMovedPostCommitStillSendsGoldAnd18AE(Path work)
      throws Exception {
    Path dbPath = work.resolve("exec-bag-moved.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 0);
      exec(db, "CREATE TRIGGER tr_move_bag_after_enhance "
          + "AFTER INSERT ON solo_enhance_blessing "
          + "WHEN NEW.instance_id = 11 "
          + "BEGIN "
          + "UPDATE character_inventory SET equipped = 1 WHERE id = 11; "
          + "END");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch, 1);
        byte[] req = buildEnhancePacket(0, 1, Map.of(), 4, 1, 0, false, EnhanceService.MATERIAL);
        need(EnhanceSync.handle(ctx, session, new Packet(OP_ENHANCE_REQ, req)),
            "EnhanceSync.handle should succeed when bag target disappears post-commit");
        List<Packet> pkts = drainPackets(ch);
        need(countOpcode(pkts, OP_BAG_SLOT) == 1,
            "expected only stone 60812 when bag target moved, got " + countOpcode(pkts, OP_BAG_SLOT));
        need(countOpcode(pkts, OP_GOLD_SYNC) == 1, "gold 9317 must be sent after bag target move");
        need(countOpcode(pkts, OP_ENHANCE_RES) == 1, "0x18AE must be sent after bag target move");
        Packet res = firstOpcode(pkts, OP_ENHANCE_RES);
        need(readEnhanceResultCode(res) == 0L && readEnhanceResultLevel(res) == 1L,
            "0x18AE must report SUCCESS(0) and committed level +1");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void testExecuteRequestWornUnequippedPostCommitStillSendsGoldAnd18AE(Path work)
      throws Exception {
    Path dbPath = work.resolve("exec-worn-unequipped.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 0);
      exec(db, "CREATE TRIGGER tr_unequip_worn_after_enhance "
          + "AFTER UPDATE OF enhance_level ON character_inventory "
          + "WHEN NEW.id = 10 AND NEW.enhance_level > OLD.enhance_level "
          + "BEGIN "
          + "DELETE FROM character_equipment WHERE character_id = 1 AND slot = 'MAIN_WEAPON'; "
          + "UPDATE character_inventory SET equipped = 0 WHERE id = 10; "
          + "END");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch, 1);
        byte[] req = buildEnhancePacket(0, 0, Map.of(), 4, 1, 1, false, EnhanceService.MATERIAL);
        need(EnhanceSync.handle(ctx, session, new Packet(OP_ENHANCE_REQ, req)),
            "EnhanceSync.handle should succeed when worn target unequipped post-commit");
        List<Packet> pkts = drainPackets(ch);
        need(countOpcode(pkts, OP_EQUIP_DELTA) == 0,
            "stale 0x4BE3 must be skipped after worn target unequip");
        need(countOpcode(pkts, OP_BAG_SLOT) == 1,
            "stone 60812 must still be sent after worn target unequip");
        need(countOpcode(pkts, OP_GOLD_SYNC) == 1,
            "gold 9317 must still be sent after worn target unequip");
        need(countOpcode(pkts, OP_ENHANCE_RES) == 1,
            "0x18AE must still be sent after worn target unequip");
        Packet res = firstOpcode(pkts, OP_ENHANCE_RES);
        need(readEnhanceResultCode(res) == 0L && readEnhanceResultLevel(res) == 1L,
            "0x18AE must report SUCCESS(0) and committed level +1");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void testNormalBagAndWornEnhanceFlowUnchanged(Path work) throws Exception {
    Path dbPath = work.resolve("normal-flow.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 0);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch, 1);

        byte[] bagReq = buildEnhancePacket(0, 1, Map.of(), 4, 1, 0, false, EnhanceService.MATERIAL);
        need(EnhanceSync.handle(ctx, session, new Packet(OP_ENHANCE_REQ, bagReq)),
            "normal bag enhance should succeed");
        List<Packet> bagPkts = drainPackets(ch);
        need(countOpcode(bagPkts, OP_BAG_SLOT) == 2,
            "normal bag enhance must emit target + stone 60812");
        need(countOpcode(bagPkts, OP_GOLD_SYNC) == 1, "normal bag enhance must emit gold 9317");
        need(countOpcode(bagPkts, OP_ENHANCE_RES) == 1, "normal bag enhance must emit 0x18AE");
        need(queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=11") == 1L,
            "bag item enhanced to +1");

        byte[] wornReq = buildEnhancePacket(0, 0, Map.of(), 4, 1, 1, false, EnhanceService.MATERIAL);
        need(EnhanceSync.handle(ctx, session, new Packet(OP_ENHANCE_REQ, wornReq)),
            "normal worn enhance should succeed");
        List<Packet> wornPkts = drainPackets(ch);
        need(countOpcode(wornPkts, OP_EQUIP_DELTA) == 1,
            "normal worn enhance must emit 0x4BE3");
        need(countOpcode(wornPkts, OP_BAG_SLOT) == 1,
            "normal worn enhance must emit stone 60812");
        need(countOpcode(wornPkts, OP_GOLD_SYNC) == 1, "normal worn enhance must emit gold 9317");
        need(countOpcode(wornPkts, OP_ENHANCE_RES) == 1, "normal worn enhance must emit 0x18AE");
        need(session.equipmentSnapshot() != null, "normal worn enhance must refresh snapshot");
        need(queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10") == 1L,
            "worn item enhanced to +1");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static byte[] buildEnhancePacket(
      int tab, int slot, Map<Integer, Integer> runes, int stoneSlot, int materialTab,
      int targetScope, boolean protectFlag, String stoneId) {
    var w = new PacketWriter()
        .u32(tab)
        .u32(slot)
        .fieldTag("RuneIndexes")
        .u16(52878)
        .u32(runes.size());
    for (var entry : runes.entrySet()) {
      w.u32(entry.getKey()).u32(entry.getValue());
    }
    return w.u32(stoneSlot)
        .u32(Integer.toUnsignedLong(materialTab))
        .u32(Integer.toUnsignedLong(targetScope))
        .u8(protectFlag ? 1 : 0)
        .bytes(RoleListBuilder.wstr(stoneId))
        .u8(0)
        .toByteArray();
  }

  private static long readEnhanceResultCode(Packet pkt) {
    return new PacketReader(pkt.body()).u32();
  }

  private static long readEnhanceResultLevel(Packet pkt) {
    PacketReader r = new PacketReader(pkt.body());
    r.u32();
    r.u16();
    r.u16();
    r.u32();
    r.u16();
    r.u16();
    r.u64();
    r.u32();
    return r.u32();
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

  private static Session onlineSession(EmbeddedChannel ch, int characterId) {
    Session s = new Session("l137-enhance-post-commit", ch, Stage.GAME);
    s.account("TestUser");
    s.accountId(101L);
    s.characterId(characterId);
    s.playerSerial(501);
    s.villageEntry(true);
    s.combatPlayerHp(100.0);
    return s;
  }

  private static GameContext openGameContext(Path dbPath, Database db) throws Exception {
    Path resourceRoot = resolveResourceRoot();
    ServerConfig config = new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
        false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", db.solo());
    var ctor = GameContext.class.getDeclaredConstructor(
        ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()));
  }

  private static Path resolveResourceRoot() {
    for (Path candidate : List.of(Path.of("resource-minimal"), Path.of("../resource-minimal"))) {
      if (Files.isDirectory(candidate)) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    throw new IllegalStateException("Cannot locate resource-minimal directory");
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        decodeFramedPackets(buf, out);
      }
    }
    return out;
  }

  private static void decodeFramedPackets(ByteBuf buf, List<Packet> out) {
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

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
  }

  private static Packet firstOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElseThrow();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      need(rs.next(), "query returned no row: " + sql);
      return rs.getLong(1);
    }
  }

  private static void need(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }

  private static final class FixedRng implements java.util.random.RandomGenerator {
    @Override
    public long nextLong() {
      return 0L;
    }

    @Override
    public int nextInt(int bound) {
      return 0;
    }

    @Override
    public double nextDouble() {
      return 0.0;
    }
  }
}

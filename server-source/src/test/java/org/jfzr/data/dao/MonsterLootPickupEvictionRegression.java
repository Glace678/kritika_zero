// 【模块职责】验证 MonsterLootSync.publishPickupResult 在顶号驱逐、会话重绑、缺失角色与正常拾取场景下的归属守卫与空指针防护。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 与 EmbeddedChannel，驱动 MonsterLootDao 与 MonsterLootSync 验证出站帧与数据库一致。
// 【线程模型与不变量】单线程确定性复现 claim 落库后与 publishPickupResult 之间的会话状态变化；驱逐或重绑时零异常且零错发帧。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 MonsterLootSync.publishPickupResult 守卫逻辑后运行本类 main 核对 4 组回归用例。

package org.jfzr.data.dao;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class MonsterLootPickupEvictionRegression {
  private static final int HERO_A_ID = 101;
  private static final int HERO_B_ID = 202;
  private static final int MISSING_CHAR_ID = 999999;
  private static final int OP_PLAYER_INFO = 9317; // 0x2465
  private static final int OP_PICKUP_RESULT = 51373; // 0xC8AD
  private static final int OP_GROUND_REMOVE = 63424; // 0xF7C0
  private static final String SECTOR_ID = "Sector01";

  private record WireFrame(int opcode, byte[] body) {}

  private MonsterLootPickupEvictionRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("monster-loot-pickup-eviction-");
    Path dbPath = root.resolve("eviction.db");
    Path resources = root.resolve("res");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    GameContext ctx = null;
    Database db = null;
    try {
      Files.createDirectories(resources);
      db = new Database(dbPath.toString(), solo);
      seedDatabase(db);
      ctx = constructContext(buildConfig(dbPath, resources.toString(), solo), db);
      QuestSync quests = new QuestSync(ctx);

      verifyCaseAEvictedSessionZeroCharacterId(ctx, quests, db);
      verifyCaseBReboundSessionToHeroB(ctx, quests, db);
      verifyCaseCNormalNonEvictedPickup(ctx, quests, db);
      verifyCaseDMissingCharacterNullGuard(ctx, quests);
      System.out.println(
          "PASS: MonsterLootPickupEvictionRegression all 4 cases passed (A=eviction, B=rebind,"
              + " C=normal, D=missing-char)");
    } finally {
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyCaseAEvictedSessionZeroCharacterId(
      GameContext ctx, QuestSync quests, Database db) throws Exception {
    String runId = "run-case-a-evict";
    int serial = MonsterLootDao.SERIAL_BASE + 1;
    insertGoldDrop(db, HERO_A_ID, runId, SECTOR_ID, 701, 1, 50L);

    MonsterLootDao.Claim claim =
        new MonsterLootDao(db).claim(HERO_A_ID, runId, SECTOR_ID, serial, 10f, 0f, 10f);
    require(claim.result() == 0 && claim.afterGold() == 150L && claim.beforeGold() == 100L,
        "Case A setup claim failed: " + claim);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newCombatSession("case-a", channel, HERO_A_ID, runId);
      // Simulate concurrent eviction clearing characterId to 0 right after DB commit.
      session.characterId(0);
      invokePublishPickupResult(ctx, quests, session, HERO_A_ID, serial, claim);

      List<WireFrame> frames = drainFrames(channel);
      require(frames.isEmpty(),
          "Case A evicted session must receive 0 outbound packets, got " + opcodesOf(frames));
      require(scalar(db, "SELECT gold FROM game_character WHERE id=" + HERO_A_ID) == 150L,
          "Case A committed gold must remain intact in DB");
      System.out.println("  [OK] Case A: evicted session (characterId=0) -> no NPE, 0 outbound packets");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyCaseBReboundSessionToHeroB(
      GameContext ctx, QuestSync quests, Database db) throws Exception {
    String runId = "run-case-b-rebind";
    int serial = MonsterLootDao.SERIAL_BASE + 2;
    insertGoldDrop(db, HERO_A_ID, runId, SECTOR_ID, 702, 2, 75L);

    MonsterLootDao.Claim claim =
        new MonsterLootDao(db).claim(HERO_A_ID, runId, SECTOR_ID, serial, 10f, 0f, 10f);
    require(claim.result() == 0 && claim.afterGold() == 225L && claim.beforeGold() == 150L,
        "Case B setup claim failed: " + claim);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newCombatSession("case-b", channel, HERO_A_ID, runId);
      // Simulate session rebound to HeroB before publishPickupResult executes.
      session.characterId(HERO_B_ID);
      invokePublishPickupResult(ctx, quests, session, HERO_A_ID, serial, claim);

      List<WireFrame> frames = drainFrames(channel);
      require(frames.isEmpty(),
          "Case B rebound session must not leak any packets to HeroB, got " + opcodesOf(frames));
      require(scalar(db, "SELECT gold FROM game_character WHERE id=" + HERO_A_ID) == 225L,
          "Case B HeroA gold must remain committed");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=" + HERO_B_ID) == 500L,
          "Case B HeroB gold must remain untouched");
      System.out.println("  [OK] Case B: rebound session (HeroA -> HeroB) -> 0 leaked packets");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyCaseCNormalNonEvictedPickup(
      GameContext ctx, QuestSync quests, Database db) throws Exception {
    String runId = "run-case-c-normal";
    int serial = MonsterLootDao.SERIAL_BASE + 3;
    insertGoldDrop(db, HERO_A_ID, runId, SECTOR_ID, 703, 3, 60L);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newCombatSession("case-c", channel, HERO_A_ID, runId);
      session.markLootActorSent(serial);
      byte[] request = new PacketWriter().u32(serial).toByteArray();

      MonsterLootSync.pickup(ctx, quests, session, request);

      List<WireFrame> frames = drainFrames(channel);
      List<Integer> opcodes = opcodesOf(frames);
      require(opcodes.equals(List.of(OP_PLAYER_INFO, OP_PICKUP_RESULT, OP_GROUND_REMOVE)),
          "Case C expected [0x2465, 0xC8AD, 0xF7C0], got " + opcodes);

      WireFrame goldFrame = frames.get(0);
      PacketReader reader = new PacketReader(goldFrame.body());
      String charName = QuestCodec.readString(reader);
      long fieldIndex = reader.u32();
      String afterGoldStr = QuestCodec.readString(reader);
      String beforeGoldStr = QuestCodec.readString(reader);
      require("HeroA".equals(charName), "Case C 0x2465 must carry HeroA, got " + charName);
      require(fieldIndex == 3L, "Case C 0x2465 field index must be 3 (GOLD), got " + fieldIndex);
      require("285".equals(afterGoldStr) && "225".equals(beforeGoldStr),
          "Case C 0x2465 gold delta mismatch: " + beforeGoldStr + " -> " + afterGoldStr);
      require(Arrays.equals(frames.get(1).body(), GroundLootCodec.result(serial, 0)),
          "Case C 0xC8AD result payload mismatch");
      require(Arrays.equals(frames.get(2).body(), GroundLootCodec.remove(serial)),
          "Case C 0xF7C0 remove payload mismatch");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=" + HERO_A_ID) == 285L,
          "Case C HeroA DB gold mismatch");
      System.out.println("  [OK] Case C: normal pickup emits 0x2465 (HeroA) + 0xC8AD + 0xF7C0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyCaseDMissingCharacterNullGuard(GameContext ctx, QuestSync quests)
      throws Exception {
    int serial = MonsterLootDao.SERIAL_BASE + 4;
    MonsterLootDao.Claim syntheticClaim =
        new MonsterLootDao.Claim(0, false, null, List.of(), 100L, 180L, Set.of());

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newCombatSession("case-d", channel, MISSING_CHAR_ID, "run-case-d-missing");
      invokePublishPickupResult(ctx, quests, session, MISSING_CHAR_ID, serial, syntheticClaim);

      List<WireFrame> frames = drainFrames(channel);
      List<Integer> opcodes = opcodesOf(frames);
      require(opcodes.equals(List.of(OP_PICKUP_RESULT, OP_GROUND_REMOVE)),
          "Case D missing character must skip 0x2465 and emit [0xC8AD, 0xF7C0], got " + opcodes);
      System.out.println("  [OK] Case D: missing character skips 0x2465 without NPE and finishes 0xC8AD/0xF7C0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void invokePublishPickupResult(
      GameContext ctx,
      QuestSync quests,
      Session session,
      int owner,
      int serial,
      MonsterLootDao.Claim claim)
      throws Exception {
    Method method =
        MonsterLootSync.class.getDeclaredMethod(
            "publishPickupResult",
            GameContext.class,
            QuestSync.class,
            Session.class,
            int.class,
            int.class,
            MonsterLootDao.Claim.class);
    method.setAccessible(true);
    try {
      method.invoke(null, ctx, quests, session, owner, serial, claim);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (cause instanceof Exception ex) {
        throw ex;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      throw wrapped;
    }
  }

  private static Session newCombatSession(
      String id, EmbeddedChannel channel, int characterId, String runId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.characterId(characterId);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.combatSector(SECTOR_ID);
    session.combatPlayerHp(100.0);
    session.scenePosition(new float[] {10.0f, 0.0f, 10.0f});
    return session;
  }

  private static List<WireFrame> drainFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<WireFrame> frames = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int off = 0; off + 6 <= bytes.length; ) {
          int len = (bytes[off] & 255) | ((bytes[off + 1] & 255) << 8);
          if (len < 6 || len > bytes.length - off) {
            break;
          }
          int opcode = (bytes[off + 4] & 255) | ((bytes[off + 5] & 255) << 8);
          byte[] body = Arrays.copyOfRange(bytes, off + 6, off + len);
          frames.add(new WireFrame(opcode, body));
          off += len;
        }
      } finally {
        buf.release();
      }
    }
    return frames;
  }

  private static List<Integer> opcodesOf(List<WireFrame> frames) {
    return frames.stream().map(WireFrame::opcode).toList();
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : List.of(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))",
          "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, ordinal INTEGER NOT NULL, run_serial INTEGER, item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL, grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, npc_rank INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'GROUND', inventory_id INTEGER, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal), UNIQUE(character_id,run_id,run_serial))",
          "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL REFERENCES monster_ground_loot(id) ON DELETE CASCADE, status_key TEXT NOT NULL, value REAL NOT NULL, PRIMARY KEY(loot_id, status_key))",
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))",
          "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL, definition_xml TEXT NOT NULL)")) {
        st.execute(sql);
      }
      st.execute("INSERT OR IGNORE INTO account(id, login, password_hash, cash_point) VALUES(1, 'evictUser', 'x', 0)");
      st.execute("INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold) VALUES(" + HERO_A_ID + ", 1, 0, 'HeroA', 1, 10, 0, 100)");
      st.execute("INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold) VALUES(" + HERO_B_ID + ", 1, 1, 'HeroB', 1, 10, 0, 500)");
    }
  }

  private static void insertGoldDrop(
      Database db,
      int charId,
      String runId,
      String sectorId,
      int npcSerial,
      int runSerial,
      long gold)
      throws Exception {
    String sql =
        "INSERT INTO monster_ground_loot("
            + "character_id, run_id, sector_id, npc_serial, ordinal, run_serial,"
            + " item_id, quantity, gold, grade, status_xml, x, y, z, npc_rank,"
            + " enhance_level, state)"
            + " VALUES(?, ?, ?, ?, 0, ?, 'Gold', 1, ?, 'LOW', '', 10.0, 0.0, 10.0, 0, 0, 'GROUND')";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, runId);
      ps.setString(3, sectorId);
      ps.setInt(4, npcSerial);
      ps.setInt(5, runSerial);
      ps.setLong(6, gold);
      ps.executeUpdate();
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      require(rs.next(), "missing scalar row for: " + sql);
      return rs.getLong(1);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}

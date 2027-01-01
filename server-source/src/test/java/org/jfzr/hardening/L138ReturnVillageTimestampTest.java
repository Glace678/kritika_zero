// 【模块职责】无头回归测试：验证 0x943F 回城 u32 秒级时间戳编码、后置清理完整执行以及前置编码失败零状态污染。
// 【上游入口与下游输出】基于 EmbeddedChannel 与临时 SQLite 库，覆盖 GameHandler、StageLifecycleRouter、TownServiceRouter 与 VillageReturnCodec。
// 【线程模型与不变量】所有状态隔离在临时目录与内存 Channel，结束后清理临时文件并还原全局状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整回城编码、时间戳单位或后置清理顺序后，须同步运行本测试与 VillageReturnCodecTest。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.VillageReturnCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class L138ReturnVillageTimestampTest {
  private static final int OP_RETURN_VILLAGE = 0x943F;
  private static int checks;

  private L138ReturnVillageTimestampTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("l138-return-village-ts-");
    ServerConfig config = buildConfig(dir.resolve("test.db"), dir.toString());
    Database db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedTempResources(dir);
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      testNormalReturnEmitsU32SecondsAndRunsCleanup(handler, ctx, channel, db);
      testEncodingFailureLeavesStateUnpolluted(handler, ctx, channel, db, "V".repeat(65), "Sector01", "overlong-village");
      testEncodingFailureLeavesStateUnpolluted(handler, ctx, channel, db, "VillageBadSector", "Sector01", "control-char-sector");

      System.out.println("PASS L138ReturnVillageTimestampTest checks=" + checks);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      NpcClassifier.bindDatabase(null);
      deleteTempDir(dir);
    }
  }

  private static void testNormalReturnEmitsU32SecondsAndRunsCleanup(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    clearDungeonEntries(db, 1L);
    TradeModels.TradeSession trade = createEscrowedTrade(db, 7001L, 7002L, 200L, 100L);
    seedWarpPresenceRow(db, 1L);

    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-u32-ts-ok");
    Set<Session> entryLocks = entryInProgressSet();
    entryLocks.add(session);

    long beforeSec = Integer.toUnsignedLong((int) (System.currentTimeMillis() / 1000L));
    handler.onPacket(session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
    long afterSec = Integer.toUnsignedLong((int) (System.currentTimeMillis() / 1000L));

    List<Packet> outbound = drainPackets(channel);
    Packet returnOk = outbound.stream()
        .filter(p -> p.opcode() == VillageReturnCodec.RESULT)
        .findFirst()
        .orElse(null);
    check(returnOk != null, "0x943F must emit 0x2B67 ReturnVillage packet");

    PacketReader reader = new PacketReader(returnOk.body());
    String village = QuestCodec.readString(reader);
    String sector = QuestCodec.readString(reader);
    long timestamp = reader.u32();
    check("VillageUnlocked".equals(village), "decoded village mismatch: " + village);
    check("Sector01".equals(sector), "decoded sector mismatch: " + sector);
    check(timestamp >= 0L && timestamp <= VillageReturnCodec.MAX_TIMESTAMP_U32,
        "decoded timestamp must fit u32: " + timestamp);
    check(timestamp >= beforeSec && timestamp <= afterSec,
        "decoded timestamp must be Unix seconds in [" + beforeSec + "," + afterSec + "], got " + timestamp);
    check(reader.remaining() == 0, "0x2B67 payload must have no trailing bytes: " + reader.remaining());

    check(session.villageEntry(), "session must enter village mode");
    check(session.dungeonRunId() == null, "session dungeonRunId must be cleared");
    check("VillageUnlocked".equals(session.currentStage()), "session currentStage updated");
    check("Sector01".equals(session.combatSector()), "session combatSector updated");
    check(session.gate().isOpen(), "LoadingGate must open after valid 0x943F");

    TradeTransactionService tradeService = P12SocialService.tradeService(db);
    check("ROLLED_BACK".equals(tradeService.getSession(trade.tradeId()).status()),
        "active trade must be cancelled on return village");
    check(tradeService.getActiveTradeForCharacter(1L) == null, "character 1 must have no active trade");
    check(!entryLocks.contains(session), "ENTRY_IN_PROGRESS lock must be cleared on return village");
    check(warpPresenceCount(db, 1L) == 0, "StageWarpPresence rows must be cleared on return village");
  }

  private static void testEncodingFailureLeavesStateUnpolluted(
      GameHandler handler,
      GameContext ctx,
      EmbeddedChannel channel,
      Database db,
      String badVillage,
      String badSector,
      String label)
      throws Exception {
    clearDungeonEntries(db, 1L);
    insertDungeonEntry(db, 1L, badVillage, badSector);
    CharacterProgressDao.Progress beforeProgress = ctx.progress().find(1L);
    int enterCountBefore = beforeProgress == null ? 0 : beforeProgress.enterCount();

    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-keep-intact-" + label);
    session.pendingVillageReturn(null);
    check(!session.gate().isOpen(), label + ": precondition gate closed");

    IllegalArgumentException thrown = invokeStageReturnExpectingIllegal(handler, session);
    check(thrown != null, label + ": must throw IllegalArgumentException from VillageReturnCodec");

    List<Packet> outbound = drainPackets(channel);
    check(outbound.isEmpty(), label + ": must emit no packets on encoding failure, got " + outbound.size());
    check(("run-keep-intact-" + label).equals(session.dungeonRunId()),
        label + ": dungeonRunId must remain intact");
    check(!session.villageEntry(), label + ": villageEntry must remain false");
    check("StageA".equals(session.currentStage()), label + ": currentStage must remain StageA");
    check("Sector01".equals(session.combatSector()), label + ": combatSector must remain Sector01");
    check(session.pendingVillageReturn() == null, label + ": pendingVillageReturn must remain null");
    check(!session.gate().isOpen(), label + ": LoadingGate must remain closed");
    CharacterProgressDao.Progress afterProgress = ctx.progress().find(1L);
    int enterCountAfter = afterProgress == null ? 0 : afterProgress.enterCount();
    check(enterCountAfter == enterCountBefore,
        label + ": character_progress enter_count must remain unchanged");
  }

  private static IllegalArgumentException invokeStageReturnExpectingIllegal(
      GameHandler handler, Session session) throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method method =
        router.getDeclaredMethod("onReturnVillage", GameHandler.class, Session.class, Packet.class);
    method.setAccessible(true);
    try {
      method.invoke(null, handler, session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
      return null;
    } catch (InvocationTargetException ex) {
      if (ex.getCause() instanceof IllegalArgumentException illegal) {
        return illegal;
      }
      throw ex;
    }
  }

  private static TradeModels.TradeSession createEscrowedTrade(
      Database db, long itemUidA, long itemUidB, long goldA, long goldB) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET gold=1000, dia=500 WHERE id IN (1, 2)");
      st.execute("DELETE FROM character_inventory WHERE character_id IN (1, 2)");
      insertTradableItem(conn, 1L, 0, itemUidA);
      insertTradableItem(conn, 2L, 0, itemUidB);
    }
    TradeTransactionService service = P12SocialService.tradeService(db);
    TradeModels.TradeSession trade = service.beginOpenTrade(1L, 2L, "PartnerHero");
    service.putItem(1L, trade.tradeId(), 0, 0, 1, itemUidA);
    service.putItem(2L, trade.tradeId(), 0, 0, 1, itemUidB);
    service.putCurrency(1L, trade.tradeId(), "GOLD", goldA);
    service.putCurrency(2L, trade.tradeId(), "GOLD", goldB);
    return trade;
  }

  private static void insertTradableItem(Connection conn, long charId, int slot, long uid)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
            + "VALUES(?,?,?,?,?,?,?,?,?,1,0,0,0,'')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, uid & 0xFFFFFFFFL);
      ps.setLong(5, uid >>> 32);
      ps.setString(6, "TestTradeSword");
      ps.setLong(7, 101L);
      ps.setString(8, "RARE");
      ps.setDouble(9, 100.0);
      ps.executeUpdate();
    }
  }

  private static void clearDungeonEntries(Database db, long charId) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement("DELETE FROM character_dungeon_entry WHERE character_id=?")) {
      ps.setLong(1, charId);
      ps.executeUpdate();
    }
  }

  private static void insertDungeonEntry(Database db, long charId, String originVillage, String originSector)
      throws Exception {
    String sql =
        "INSERT INTO character_dungeon_entry("
            + "character_id,stage_id,difficulty,origin_village,origin_sector,origin_x,origin_y,origin_z,entered_at) "
            + "VALUES(?,'StageA','NORMAL',?,?,0,0,0,1)";
    try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setString(2, originVillage);
      ps.setString(3, originSector);
      ps.executeUpdate();
    }
  }

  private static void seedWarpPresenceRow(Database db, long charId) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_location_effect_state("
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, sector_id TEXT NOT NULL,"
              + " gate_id TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1, updated_at INTEGER DEFAULT 0,"
              + " PRIMARY KEY(character_id, stage_id, sector_id, gate_id))");
      s.execute(
          "INSERT OR REPLACE INTO character_location_effect_state"
              + "(character_id,stage_id,sector_id,gate_id,active,updated_at) "
              + "VALUES(" + charId + ",'StageA','Sector01','WarpGate01',1,1)");
    }
  }

  private static int warpPresenceCount(Database db, long charId) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static Set<Session> entryInProgressSet() throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Field field = router.getDeclaredField("ENTRY_IN_PROGRESS");
    field.setAccessible(true);
    return (Set<Session>) field.get(null);
  }

  private static Session newSelectedSession(GameContext ctx, EmbeddedChannel channel, long charId) {
    Session session = new Session("l138-ret-ts-" + charId, channel, Stage.GAME);
    session.account("retTsUser" + charId);
    session.accountId(charId);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1001);
    var role = ctx.characters().findById(charId);
    check(role != null, "seeded character exists id=" + charId);
    session.selectCharacter(role);
    session.dungeonDifficulty(1);
    return session;
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    TradeTransactionService.installSchema(db);
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MaxStackCount INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, stage_id TEXT, difficulty TEXT, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");

      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','VillageUnlocked'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','')");
      s.execute("INSERT OR IGNORE INTO ItemInfo VALUES(101,'TestTradeSword','NONE','EQUIPMENT_TAB',1)");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'StageA','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'VillageUnlocked','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'VillageBadSector','VILLAGE','Sector' || char(10) || 'Bad','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','sector_1','false')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','Sector01','(0,0,0)','sector_2','false')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('StageA','NORMAL')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'retTsUser1','x',0)");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(2,'retTsUser2','x',0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) VALUES(1,1,0,'HeroTs',1,5,0,1000,500)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) VALUES(2,2,0,'PartnerHero',1,5,0,1000,500)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'VillageUnlocked')");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(2,1,'VillageUnlocked')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageA','NORMAL',1,0,'TEST')");
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Packet> result = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int offset = 0; offset + FrameCodec.HEADER_LEN <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < FrameCodec.HEADER_LEN || length > bytes.length - offset) {
            break;
          }
          int opcode = (bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8);
          byte[] body = new byte[length - FrameCodec.HEADER_LEN];
          System.arraycopy(bytes, offset + FrameCodec.HEADER_LEN, body, 0, body.length);
          result.add(new Packet(opcode, body));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return result;
  }

  private static void seedTempResources(Path root) throws Exception {
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 10;\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (java.io.IOException ex) {
          throw new java.io.UncheckedIOException(ex);
        }
      });
    }
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}

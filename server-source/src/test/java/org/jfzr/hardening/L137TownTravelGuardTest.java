/* 【模块职责】回归验证 TownTravelSync.onPacket 的空串、精确场景名防碰撞与起始扇区前置校验。
 * 【上游入口与下游输出】独立 main 入口构造隔离 SQLite 与 EmbeddedChannel，向 TownTravelSync.onPacket 投递 59232/60968 包并核对回包与落盘状态。
 * 【线程模型与不变量】仅使用临时目录与隔离数据库，不修改生产资源，结束后自动清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 TownTravelSync 校验顺序或错误码后运行本回归与 RecoveryRegression。
 */

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownTravelSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L137TownTravelGuardTest {
  private static final String START_VILLAGE = "Ep01Village01";
  private static final String TARGET_VILLAGE = "Ep02Village01";
  private static final String TARGET_SECTOR = "Sector01";
  private static final String COLLIDING_FORGED_NAME = "BYekQT";
  private static final String NO_SECTOR_VILLAGE = "Ep02VillageNoSector";
  private static final String BLANK_SECTOR_VILLAGE = "Ep02VillageBlankSector";
  private static final String WARP_TO_VALID = "GateToEp02";
  private static final String WARP_TO_NO_SECTOR = "GateToNoSector";

  private L137TownTravelGuardTest() {}

  public static void main(String[] args) throws Exception {
    check(
        ItemHash.of(COLLIDING_FORGED_NAME) == ItemHash.of(TARGET_VILLAGE)
            && !COLLIDING_FORGED_NAME.equals(TARGET_VILLAGE),
        "测试前提失效：需要真实的 32 位 ItemHash 碰撞串");
    Path tempRoot = Files.createTempDirectory("l137-town-travel-guard-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      prepareCatalogSchemaAndRows(dbPath);
      ServerConfig config = buildConfig(dbPath, resRoot);
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      prepareRuntimeTables(db);
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (GameContext ctx = openIsolatedContext(config, db, view)) {
        verifyEmptyAndBlankVillageRejected(ctx);
        verifyHashCollisionAndCaseMismatchRejected(ctx);
        verifyMissingAndBlankStartingSectorRejected(ctx);
        verifyValidUnlockedVillageTravelSucceeds(ctx);
      }
      System.out.println("L137TownTravelGuardTest OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void verifyEmptyAndBlankVillageRejected(GameContext ctx) throws Exception {
    long charId = seedCharacter(ctx, 201L, "EmptyGuard", 10);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildVillageSession(channel, charId);
      for (String invalid : List.of("", "   ")) {
        boolean handled =
            TownTravelSync.onPacket(ctx, session, new Packet(59232, RoleListBuilder.wstr(invalid)));
        check(handled, "空/空白村庄名应被 TownTravelSync 消费而不抛异常");
        List<Packet> frames = drain(channel);
        assertFailed59232(frames, "空/空白村庄名");
        assertUnchanged(ctx, charId, session, 1, START_VILLAGE);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyHashCollisionAndCaseMismatchRejected(GameContext ctx) throws Exception {
    long charId = seedCharacter(ctx, 202L, "CollisionGuard", 10);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildVillageSession(channel, charId);
      for (String forged : List.of(COLLIDING_FORGED_NAME, TARGET_VILLAGE.toLowerCase())) {
        boolean handled =
            TownTravelSync.onPacket(ctx, session, new Packet(59232, RoleListBuilder.wstr(forged)));
        check(handled, "碰撞伪造名/大小写不一致名应返回失败回执");
        List<Packet> frames = drain(channel);
        assertFailed59232(frames, "碰撞伪造名=" + forged);
        assertUnchanged(ctx, charId, session, 1, START_VILLAGE);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMissingAndBlankStartingSectorRejected(GameContext ctx)
      throws Exception {
    long charId = seedCharacter(ctx, 203L, "SectorGuard", 10);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildVillageSession(channel, charId);
      for (String village : List.of(NO_SECTOR_VILLAGE, BLANK_SECTOR_VILLAGE)) {
        boolean handled =
            TownTravelSync.onPacket(ctx, session, new Packet(59232, RoleListBuilder.wstr(village)));
        check(handled, "缺失起始扇区应拦截并返回失败回执");
        List<Packet> frames = drain(channel);
        assertFailed59232(frames, "缺失起始扇区=" + village);
        assertUnchanged(ctx, charId, session, 1, START_VILLAGE);
      }
      boolean warpHandled =
          TownTravelSync.onPacket(
              ctx, session, new Packet(60968, RoleListBuilder.wstr(WARP_TO_NO_SECTOR)));
      check(warpHandled, "60968 缺失起始扇区应拦截并返回失败回执");
      List<Packet> warpFrames = drain(channel);
      assertFailed60968(warpFrames, "60968 缺失起始扇区");
      assertUnchanged(ctx, charId, session, 1, START_VILLAGE);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyValidUnlockedVillageTravelSucceeds(GameContext ctx) throws Exception {
    long charId59232 = seedCharacter(ctx, 204L, "ValidTravel59232", 10);
    EmbeddedChannel ch59232 = new EmbeddedChannel();
    try {
      Session session = buildVillageSession(ch59232, charId59232);
      boolean handled =
          TownTravelSync.onPacket(
              ctx, session, new Packet(59232, RoleListBuilder.wstr(TARGET_VILLAGE)));
      check(handled, "合法已解锁村庄 59232 传送应成功");
      List<Packet> frames = drain(ch59232);
      check(frames.size() == 2, "59232 成功应返回 2 帧，实际=" + frames.size());
      check(frames.get(0).opcode() == 58399, "首帧应为 58399");
      check(readU32(frames.get(0)) == 0L, "58399 成功状态码应为 0");
      assertSuccessReply18557(frames.get(1), TARGET_VILLAGE, TARGET_SECTOR);
      assertPersisted(ctx, charId59232, session, 2, TARGET_VILLAGE);
    } finally {
      ch59232.finishAndReleaseAll();
    }

    long charId60968 = seedCharacter(ctx, 205L, "ValidTravel60968", 10);
    EmbeddedChannel ch60968 = new EmbeddedChannel();
    try {
      Session session = buildVillageSession(ch60968, charId60968);
      boolean handled =
          TownTravelSync.onPacket(
              ctx, session, new Packet(60968, RoleListBuilder.wstr(WARP_TO_VALID)));
      check(handled, "合法已解锁村庄 60968 传送应成功");
      List<Packet> frames = drain(ch60968);
      check(frames.size() == 1, "60968 成功应返回 1 帧，实际=" + frames.size());
      assertSuccessReply18557(frames.get(0), TARGET_VILLAGE, TARGET_SECTOR);
      assertPersisted(ctx, charId60968, session, 2, TARGET_VILLAGE);
    } finally {
      ch60968.finishAndReleaseAll();
    }
  }

  private static void assertFailed59232(List<Packet> frames, String label) {
    check(frames.size() == 2, label + " 应返回 3695 + 58399，实际帧数=" + frames.size());
    check(frames.get(0).opcode() == 3695, label + " 首帧应为 3695，实际=" + frames.get(0).opcode());
    check(frames.get(1).opcode() == 58399, label + " 次帧应为 58399，实际=" + frames.get(1).opcode());
    long status = readU32(frames.get(1));
    check(status == 5L, label + " 58399 错误码应为 5，实际=" + status);
  }

  private static void assertFailed60968(List<Packet> frames, String label) {
    check(frames.size() == 2, label + " 应返回 3695 + 18557，实际帧数=" + frames.size());
    check(frames.get(0).opcode() == 3695, label + " 首帧应为 3695，实际=" + frames.get(0).opcode());
    check(frames.get(1).opcode() == 18557, label + " 次帧应为 18557，实际=" + frames.get(1).opcode());
    PacketReader reader = new PacketReader(frames.get(1).body());
    check(reader.u32() == 1L, label + " 18557 失败状态码应为 1");
    check("".equals(QuestCodec.readString(reader)), label + " 18557 失败村庄应为空串");
    check("".equals(QuestCodec.readString(reader)), label + " 18557 失败扇区应为空串");
  }

  private static void assertSuccessReply18557(Packet packet, String village, String sector) {
    check(packet.opcode() == 18557, "成功回执应为 18557，实际=" + packet.opcode());
    PacketReader reader = new PacketReader(packet.body());
    check(reader.u32() == 0L, "18557 成功状态码应为 0");
    String actualVillage = QuestCodec.readString(reader);
    String actualSector = QuestCodec.readString(reader);
    check(village.equals(actualVillage), "18557 村庄应为 " + village + "，实际=" + actualVillage);
    check(sector.equals(actualSector), "18557 扇区应为 " + sector + "，实际=" + actualSector);
  }

  private static void assertUnchanged(
      GameContext ctx, long charId, Session session, int expectedCount, String expectedVillage) {
    var progress = ctx.progress().find(charId);
    check(progress != null, "角色进度行应存在");
    check(
        progress.enterCount() == expectedCount,
        "非法请求不应修改 enter_count，期望=" + expectedCount + " 实际=" + progress.enterCount());
    check(
        expectedVillage.equals(progress.currentVillage()),
        "非法请求不应修改 current_village，期望=" + expectedVillage + " 实际=" + progress.currentVillage());
    check(
        expectedVillage.equals(session.currentStage()),
        "非法请求不应切换会话场景，实际=" + session.currentStage());
  }

  private static void assertPersisted(
      GameContext ctx, long charId, Session session, int expectedCount, String expectedVillage) {
    var progress = ctx.progress().find(charId);
    check(progress != null, "成功传送后角色进度行应存在");
    check(
        progress.enterCount() == expectedCount,
        "成功传送应递增 enter_count，期望=" + expectedCount + " 实际=" + progress.enterCount());
    check(
        expectedVillage.equals(progress.currentVillage()),
        "成功传送应写入规范村庄名，期望=" + expectedVillage + " 实际=" + progress.currentVillage());
    check(
        expectedVillage.equals(session.currentStage()),
        "成功传送应切换会话场景，实际=" + session.currentStage());
  }

  private static long readU32(Packet packet) {
    return new PacketReader(packet.body()).u32();
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    List<Packet> result = new ArrayList<>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        check(length == data.readableBytes() + FrameCodec.HEADER_LEN, "帧长与载荷一致");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static Session buildVillageSession(EmbeddedChannel channel, long charId) {
    Session session = new Session("l137-town-" + charId, channel, Stage.GAME);
    session.characterId((int) charId);
    session.currentStage(START_VILLAGE);
    session.combatSector(TARGET_SECTOR);
    session.villageEntry(true);
    return session;
  }

  private static long seedCharacter(GameContext ctx, long charId, String name, int level)
      throws Exception {
    long accountId = ctx.accounts().findOrCreate("l137_town_guard_acc", "").id();
    try (Connection conn = ctx.database().open()) {
      try (PreparedStatement insertChar =
          conn.prepareStatement(
              "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level)"
                  + " VALUES(?,?,?,?,?,?)")) {
        insertChar.setLong(1, charId);
        insertChar.setLong(2, accountId);
        insertChar.setInt(3, (int) (charId % 10));
        insertChar.setString(4, name);
        insertChar.setInt(5, 1);
        insertChar.setInt(6, level);
        insertChar.executeUpdate();
      }
      try (PreparedStatement insertProgress =
          conn.prepareStatement(
              "INSERT INTO character_progress"
                  + "(character_id, enter_count, tutorial_done, tutorial_stage, current_village)"
                  + " VALUES(?,1,1,?,?)")) {
        insertProgress.setLong(1, charId);
        insertProgress.setString(2, "Ep01Stage01");
        insertProgress.setString(3, START_VILLAGE);
        insertProgress.executeUpdate();
      }
    }
    return charId;
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39038, 39036, 39035,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(
        formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(a, b) return a + b; end\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(
        dbDir.resolve("GeneralInfo.xml"),
        "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("ExpTable.xml"),
        "<allm><ExpTable><item value=\"100\"/><item value=\"200\"/></ExpTable></allm>");
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<allm><GeneralInfo><MaxLevel value=\"2\"/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
  }

  private static void prepareCatalogSchemaAndRows(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
              + " StartingSectorId TEXT, MinimumLevelToGetLicense TEXT,"
              + " OpenAllDifficultiesByLevelUp TEXT, Level TEXT, IsStageLevelByPlayer TEXT,"
              + " EnterLevelRange TEXT, MaxDailyPlayCount TEXT, RandomSector_Enable TEXT,"
              + " src_file TEXT)");
      st.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT,"
              + " IsBossSector TEXT DEFAULT 'false')");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute(
          "CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
              + " AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
      st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 1, 'WARRIOR')");
      st.execute(
          "INSERT INTO StageInfo(row_id, Id, StageType, StartingSectorId, MinimumLevelToGetLicense,"
              + " OpenAllDifficultiesByLevelUp, EnterLevelRange) VALUES"
              + "(1, '" + START_VILLAGE + "', 'VILLAGE', '" + TARGET_SECTOR + "', '1', 'false', '1-70'),"
              + "(2, '" + TARGET_VILLAGE + "', 'VILLAGE', '" + TARGET_SECTOR + "', '1', 'false', '1-70'),"
              + "(3, '" + NO_SECTOR_VILLAGE + "', 'VILLAGE', NULL, '1', 'false', '1-70'),"
              + "(4, '" + BLANK_SECTOR_VILLAGE + "', 'VILLAGE', '   ', '1', 'false', '1-70')");
      st.execute(
          "INSERT INTO WarpGateLinkInfo(row_id, _parent_table, _parent_row_id, Id) VALUES"
              + "(1, 'StageInfo', '1', 'LinkValid'),"
              + "(2, 'StageInfo', '1', 'LinkNoSector')");
      st.execute(
          "INSERT INTO WarpGate(row_id, _parent_table, _parent_row_id, StageId, SectorId, WarpGateId) VALUES"
              + "(1, 'WarpGateLinkInfo', '1', '" + START_VILLAGE + "', '" + TARGET_SECTOR + "', '" + WARP_TO_VALID + "'),"
              + "(2, 'WarpGateLinkInfo', '1', '" + TARGET_VILLAGE + "', '" + TARGET_SECTOR + "', 'DestValid'),"
              + "(3, 'WarpGateLinkInfo', '2', '" + START_VILLAGE + "', '" + TARGET_SECTOR + "', '" + WARP_TO_NO_SECTOR + "'),"
              + "(4, 'WarpGateLinkInfo', '2', '" + NO_SECTOR_VILLAGE + "', '', 'DestNoSector')");
    }
  }

  private static GameContext openIsolatedContext(
      ServerConfig config, Database db, WaveSpawner.View view) throws Exception {
    var ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, view);
  }

  private static void prepareRuntimeTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_default_license("
              + "class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule("
              + "stage_id TEXT, difficulty TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum("
              + "name TEXT PRIMARY KEY, wire_value INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward("
              + "stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS gameplay_setting("
              + "key TEXT PRIMARY KEY, value TEXT, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_license("
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL,"
              + " difficulty TEXT NOT NULL, oid INTEGER NOT NULL DEFAULT 0,"
              + " license_type INTEGER NOT NULL DEFAULT 0, source TEXT,"
              + " PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 0)");
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

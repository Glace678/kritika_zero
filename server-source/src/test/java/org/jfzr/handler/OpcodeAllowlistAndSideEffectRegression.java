// 【模块职责】验证 OpcodeCatalog 双白名单运行时拦截放行及 dispatchTarget 前置副作用隔离。
// 【上游入口与下游输出】经 GameHandler.onPacket/dispatchTarget 与隔离临时 SQLite 核验加载门禁、未选角门禁与回购清理。
// 【线程模型与不变量】单 JVM 嵌入式通道顺序执行；加载期与未选角态不得触发 notePosition 或误清回购记录。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时隔离数据库；修改白名单或 dispatchTarget 守卫后必须全量重跑。
package org.jfzr.handler;

import static org.jfzr.handler.OpcodeCatalog.*;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.RebuyWire;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class OpcodeAllowlistAndSideEffectRegression {
  private static final String VILLAGE = "Ep01Village01";
  private static final String STAGE = "Ep01Stage01";

  private OpcodeAllowlistAndSideEffectRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("opcode-allowlist-guard-");
    Path dbPath = tempDir.resolve("fixture.db");
    Path resRoot = Path.of("resource-minimal").toAbsolutePath();
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    ServerConfig config = ServerConfig.load();
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      bootstrapMinimalTables(db);
      try (GameContext ctx = openTestContext(config, db)) {
        var account = new AccountDao(db).findOrCreate("allowlist_acc", "");
        CharacterDao.Character actor =
            new CharacterDao(db).create(account.id(), 0, "AllowlistHero", 1);
        check(actor.id() > 0, "fixture character creation failed");
        seedCharacterState(ctx, actor.id());
        GameHandler handler = new GameHandler(ctx);
        try {
          verifyLoadingGateBlockingAndAllowance(ctx, handler, account.id(), actor);
          verifyPreCharacterAllowlistAndChannelSwitch(ctx, handler, account.id());
          verifyNotePositionSideEffectEliminated(ctx, handler, account.id(), actor);
          verifyBeforeStageRebuyGuard(ctx, handler, account.id(), actor);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    }
    System.out.println("PASS: OpcodeAllowlistAndSideEffectRegression");
  }

  private static void verifyLoadingGateBlockingAndAllowance(
      GameContext ctx, GameHandler handler, long accountId, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSelectedSession(ctx, channel, "loading-gate-check", accountId, actor);
      session.currentStage(STAGE);
      session.combatSector("Sector01");
      session.villageEntry(false);
      check(session.gate().open("sector_load"), "LoadingGate must open");

      int[] blockedDuringLoading = {
        OP_GATEWAY_COMMAND,
        OP_REQUEST_SWITCH_CHANNEL,
        OP_GATEWAY_SELECTION_D102,
        OP_GATEWAY_SELECTION_F707,
        OP_LIST_PLAYERS
      };
      long beforeHits = handler.loadingGateBlockedHits();
      for (int op : blockedDuringLoading) {
        handler.onPacket(session, new Packet(op, new byte[0]));
      }
      var switchTarget = GameHandler.buildRoutes().resolve(OP_SWITCH_CHANNEL, true, false);
      handler.dispatchTarget(session, new Packet(OP_SWITCH_CHANNEL, new byte[0]), switchTarget, true);
      check(
          handler.loadingGateBlockedHits() == beforeHits + blockedDuringLoading.length + 1L,
          "every removed opcode including 0xB685 must be 100% blocked while LoadingGate is open");
      check(drainOutbound(channel).isEmpty(), "blocked loading opcodes must emit 0 outbound frames");
      check(
          session.characterId() == actor.id(),
          "blocked loading opcodes must not unbind active character");

      long hitsBeforeAllowed = handler.loadingGateBlockedHits();
      handler.onPacket(session, new Packet(OP_STAGE_ENTER_MID, buildStartStageBody(STAGE, 1, true)));
      check(
          handler.loadingGateBlockedHits() == hitsBeforeAllowed,
          "0xD20F must pass LoadingGate during loading");
      drainOutbound(channel);

      if (!session.gate().isOpen()) {
        check(session.gate().open("sector_load_return"), "LoadingGate must reopen for return test");
      }
      handler.onPacket(session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
      check(
          handler.loadingGateBlockedHits() == hitsBeforeAllowed,
          "37951 ReturnVillage must pass LoadingGate dispatcher allowlist during loading");
      check(session.gate().isOpen(), "in-flight 37951 ReturnVillage must keep open LoadingGate intact");
      List<Integer> blockedReturnOps = drainOutboundOpcodes(channel);
      check(
          blockedReturnOps.contains(3695) && !blockedReturnOps.contains(11111),
          "in-flight 37951 ReturnVillage must emit 3695 rejection instead of 0x2B67: " + blockedReturnOps);

      // Complete loading to release ENTRY_IN_PROGRESS and close LoadingGate, then legal 0x943F succeeds.
      handler.onPacket(session, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
      handler.onPacket(session, new Packet(OP_ACTORS_LOADED, new byte[0]));
      drainOutbound(channel);
      session.villageEntry(false);
      session.currentStage(STAGE);
      session.dungeonRunId("allowlist-run-1");
      handler.onPacket(session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
      List<Integer> legalReturnOps = drainOutboundOpcodes(channel);
      check(
          legalReturnOps.contains(11111),
          "non-loading 37951 ReturnVillage must emit 0x2B67 village return frame: " + legalReturnOps);
      check(session.gate().isOpen(), "legal 37951 ReturnVillage must open LoadingGate for village transition");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyPreCharacterAllowlistAndChannelSwitch(
      GameContext ctx, GameHandler handler, long accountId) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newUnselectedSession(ctx, channel, "pre-char-check", accountId);
      handler.onPacket(session, new Packet(OP_GATEWAY_COMMAND, new byte[0]));
      handler.onPacket(session, new Packet(OP_CASH_PRODUCT_LIST, new byte[0]));
      check(
          drainOutbound(channel).isEmpty(),
          "0x97DB and 0x7593 must be blocked before character selection");
      check(!session.keepAliveStarted(), "blocked pre-character opcodes must not enter prepareSession");

      handler.onPacket(session, new Packet(OP_REQUEST_SWITCH_CHANNEL, new byte[0]));
      check(
          !drainOutbound(channel).isEmpty(),
          "0x1299 channel switch must remain allowed at character selection when LoadingGate closed");
      handler.onPacket(session, new Packet(0x80EA, signedEmptyEnvelope(0x80EA)));
      check(
          !drainOutbound(channel).isEmpty(),
          "0x80EA read-only account option query must remain allowed before character selection");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNotePositionSideEffectEliminated(
      GameContext ctx, GameHandler handler, long accountId, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session unselected = newUnselectedSession(ctx, channel, "note-pos-unselected", accountId);
      unselected.villageEntry(true);
      unselected.identityFrameSent(true);
      unselected.playerSerial(101);
      unselected.currentStage(VILLAGE);
      unselected.combatSector("Sector01");
      AtomicInteger calls = new AtomicInteger();
      Target<GameHandler> preCharPosTarget =
          new Target<>("test.preCharPos", Preparation.POSITION, (h, s, p) -> calls.incrementAndGet(), false, true);
      Packet posPacket = buildPositionPacket(101, 12.5f, 1.0f, 24.5f);
      handler.dispatchTarget(unselected, posPacket, preCharPosTarget, true);
      check(calls.get() == 1, "target action should run for pre-char test");
      check(
          VillageReturnSync.departure(unselected) == null,
          "unselected session must not trigger TownServiceRouter.notePosition");

      Session loading = newSelectedSession(ctx, channel, "note-pos-loading", accountId, actor);
      loading.villageEntry(true);
      loading.identityFrameSent(true);
      loading.playerSerial(202);
      loading.currentStage(VILLAGE);
      loading.combatSector("Sector01");
      check(loading.gate().open("note_pos_gate"), "LoadingGate must open");
      Packet loadingPosPacket = buildPositionPacket(202, 33.0f, 2.0f, 44.0f);
      handler.dispatchTarget(loading, loadingPosPacket, preCharPosTarget, true);
      check(
          VillageReturnSync.departure(loading) == null,
          "open LoadingGate must suppress TownServiceRouter.notePosition");

      loading.gate().close(loading, null, "note_pos_close");
      handler.dispatchTarget(loading, loadingPosPacket, preCharPosTarget, true);
      check(
          VillageReturnSync.departure(loading) != null,
          "closed LoadingGate with selected character must allow TownServiceRouter.notePosition");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyBeforeStageRebuyGuard(
      GameContext ctx, GameHandler handler, long accountId, CharacterDao.Character actor)
      throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSelectedSession(ctx, channel, "rebuy-guard", accountId, actor);
      session.currentStage(VILLAGE);
      session.combatSector("Sector01");
      session.villageEntry(true);

      seedRebuyView(session, Math.toIntExact(actor.id()));
      check(hasRebuyView(session), "rebuy fixture must be seeded");

      check(session.gate().open("rebuy_loading"), "LoadingGate must open");
      handler.onPacket(session, new Packet(OP_STAGE_ENTER_MID, new byte[0]));
      check(hasRebuyView(session), "empty 0xD20F during loading must not clear rebuy");

      session.gate().close(session, null, "rebuy_close");
      handler.onPacket(session, new Packet(OP_STAGE_ENTER_MID, new byte[10]));
      check(hasRebuyView(session), "truncated 0xD20F must not clear rebuy");

      handler.onPacket(session, new Packet(OP_STAGE_ENTER, new byte[0]));
      check(hasRebuyView(session), "replay 0x67EE when already in village must not clear rebuy");

      handler.onPacket(session, new Packet(OP_STAGE_ENTER_MID, buildStartStageBody(STAGE, 1, false)));
      check(!hasRebuyView(session), "valid 0xD20F payload must clear rebuy before stage entry");

      Session fresh = newSelectedSession(ctx, channel, "rebuy-fresh-enter", accountId, actor);
      seedRebuyView(fresh, Math.toIntExact(actor.id()));
      handler.onPacket(fresh, new Packet(OP_STAGE_ENTER, new byte[0]));
      check(!hasRebuyView(fresh), "valid initial 0x67EE must clear rebuy before stage entry");
      drainOutbound(channel);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Packet buildPositionPacket(int serial, float x, float y, float z) {
    byte[] body =
        new PacketWriter()
            .u32(serial)
            .f32(x)
            .f32(y)
            .f32(z)
            .u32(0)
            .toByteArray();
    return new Packet(43186, body);
  }

  private static byte[] signedEmptyEnvelope(int opcode) {
    int total = FrameCodec.HEADER_LEN + 3;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] bytes = {
      total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF, 0
    };
    for (int b : bytes) {
      int value = ((crc >>> 8) ^ b) << 8;
      for (int bit = 0; bit < 8; bit++) {
        boolean msb = (value & 0x8000) != 0;
        value = (value << 1) & 0xFFFF;
        if (msb) {
          value ^= 0x8005;
        }
      }
      crc = ((crc << 8) & 0xFFFF) ^ value;
    }
    return new byte[] {0, (byte) ((crc >>> 8) & 0xFF), (byte) (crc & 0xFF)};
  }

  private static byte[] buildStartStageBody(String stageId, int difficulty, boolean restart) {
    return new PacketWriter()
        .u32(ItemHash.of(stageId))
        .u32(difficulty)
        .u8(restart ? 0 : 1)
        .bytes(RoleListBuilder.wstr(""))
        .u8(restart ? 1 : 0)
        .u8(0)
        .u8(0)
        .u8(0)
        .u32(0)
        .u32(0)
        .toByteArray();
  }

  @SuppressWarnings("unchecked")
  private static void seedRebuyView(Session session, int owner) throws Exception {
    Field viewField = RebuyWire.class.getDeclaredField("VIEW");
    viewField.setAccessible(true);
    Map<Session, Object> view = (Map<Session, Object>) viewField.get(null);
    Class<?> shownClass = Class.forName("org.jfzr.economy.RebuyWire$Shown");
    Constructor<?> ctor = shownClass.getDeclaredConstructor(int.class, String.class, List.class);
    ctor.setAccessible(true);
    view.put(session, ctor.newInstance(owner, "TestMerchant", List.of(1L)));
  }

  @SuppressWarnings("unchecked")
  private static boolean hasRebuyView(Session session) throws Exception {
    Field viewField = RebuyWire.class.getDeclaredField("VIEW");
    viewField.setAccessible(true);
    Map<Session, Object> view = (Map<Session, Object>) viewField.get(null);
    return view.containsKey(session);
  }

  private static Session newUnselectedSession(
      GameContext ctx, EmbeddedChannel channel, String id, long accountId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account("allowlist_acc");
    session.accountId(accountId);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static Session newSelectedSession(
      GameContext ctx,
      EmbeddedChannel channel,
      String id,
      long accountId,
      CharacterDao.Character actor) {
    Session session = newUnselectedSession(ctx, channel, id, accountId);
    session.selectCharacter(actor);
    return session;
  }

  private static void bootstrapMinimalTables(Database db) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      bootstrapStageTables(stmt);
      bootstrapAccountTables(stmt);
    }
  }

  private static void bootstrapStageTables(Statement stmt) throws Exception {
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, DefaultStage TEXT)");
    stmt.execute(
        "INSERT INTO ClassInfo(ClassType, Id, DefaultStage) VALUES ('1', 'WARRIOR', '" + STAGE + "')");
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS StageInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT,"
            + " StartingSectorId TEXT, DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER,"
            + " MinimumLevelToGetLicense TEXT, RecommandLevel TEXT, EnterLevelRange TEXT,"
            + " PlayCountLimit INTEGER, Fatigue INTEGER, IsTutorial TEXT,"
            + " OpenAllDifficultiesByLevelUp TEXT, StageClearExp INTEGER, StageClearGold INTEGER)");
    stmt.execute(
        "INSERT INTO StageInfo(Id, src_file, StageType, StartingSectorId, DefaultSector, ClearExp, ClearGold,"
            + " MinimumLevelToGetLicense, RecommandLevel, EnterLevelRange, PlayCountLimit, Fatigue, IsTutorial,"
            + " OpenAllDifficultiesByLevelUp)"
            + " VALUES ('" + VILLAGE + "', 'v.xml', 'VILLAGE', 'Sector01', 'Sector01', 0, 0, '1', '1', '(1,70)', 0, 0, 'false', 'false')");
    stmt.execute(
        "INSERT INTO StageInfo(Id, src_file, StageType, StartingSectorId, DefaultSector, ClearExp, ClearGold,"
            + " MinimumLevelToGetLicense, RecommandLevel, EnterLevelRange, PlayCountLimit, Fatigue, IsTutorial,"
            + " OpenAllDifficultiesByLevelUp)"
            + " VALUES ('" + STAGE + "', 's.xml', 'STAGE', 'Sector01', 'Sector01', 100, 100, '1', '1', '(1,70)', 0, 0, 'false', 'false')");
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS Sector("
            + "row_id INTEGER PRIMARY KEY, parent_type TEXT, parent_row TEXT, list_idx TEXT,"
            + " Id TEXT, StartPos TEXT, MapName TEXT, IsBoss TEXT)");
    stmt.execute(
        "INSERT INTO Sector(parent_type, parent_row, list_idx, Id, StartPos, MapName, IsBoss)"
            + " VALUES ('StageInfo', '1', '0', 'Sector01', '(0,0,0)', 'v1', 'false')");
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT, wire_value INTEGER, note TEXT)");
    stmt.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL', 1, 'fixture')");
  }

  private static void bootstrapAccountTables(Statement stmt) throws Exception {
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS Quest("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
    stmt.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    stmt.execute(
        "INSERT OR IGNORE INTO gameplay_setting(key, value) VALUES ('default_village', '" + VILLAGE + "')");
    stmt.execute(
        "INSERT OR IGNORE INTO gameplay_setting(key, value) VALUES ('default.channel.id', 'local-game')");
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT)");
    stmt.execute(
        "INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id', 'local-game')");
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS login_channel("
            + "id TEXT PRIMARY KEY, number INTEGER, title TEXT, enabled INTEGER)");
    stmt.execute("INSERT OR IGNORE INTO login_channel VALUES('local-game', 1, 'Ch1', 1)");
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS class_skill("
            + "class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)");
    stmt.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS account_protocol_option(account_id INTEGER PRIMARY KEY,"
            + " json_value TEXT NOT NULL, input_command_reset INTEGER NOT NULL DEFAULT 0,"
            + " source TEXT, updated_at TEXT)");
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS account_secondary_password_state("
            + "account_id INTEGER PRIMARY KEY, is_configured INTEGER NOT NULL DEFAULT 0)");
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS input_command_default(ordinal INTEGER PRIMARY KEY,"
            + " binding_id TEXT NOT NULL, key_name TEXT NOT NULL, command_name TEXT NOT NULL,"
            + " key_state TEXT NOT NULL, active_state TEXT NOT NULL, with_key TEXT NOT NULL,"
            + " enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)");
    stmt.execute(
        "INSERT OR IGNORE INTO input_command_default"
            + " VALUES(0,'MOVE_UP','W','MOVE_UP','DOWN','ALL','',1,'test')");
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS character_dungeon_entry("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL,"
            + " origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL,"
            + " entered_at TEXT DEFAULT CURRENT_TIMESTAMP)");
  }

  private static void seedCharacterState(GameContext ctx, long characterId) {
    ctx.progress().upsert(characterId, VILLAGE, STAGE, true);
  }

  private static GameContext openTestContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Integer> drainOutboundOpcodes(EmbeddedChannel channel) {
    List<Integer> ops = new ArrayList<>();
    for (byte[] raw : drainOutbound(channel)) {
      for (int off = 0; off + 6 <= raw.length; ) {
        int len = (raw[off] & 0xFF) | ((raw[off + 1] & 0xFF) << 8);
        if (len < 6 || len > raw.length - off) {
          break;
        }
        ops.add((raw[off + 4] & 0xFF) | ((raw[off + 5] & 0xFF) << 8));
        off += len;
      }
    }
    return ops;
  }

  private static List<byte[]> drainOutbound(EmbeddedChannel channel) {
    List<byte[]> frames = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          frames.add(bytes);
        } finally {
          buf.release();
        }
      }
    }
    return frames;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

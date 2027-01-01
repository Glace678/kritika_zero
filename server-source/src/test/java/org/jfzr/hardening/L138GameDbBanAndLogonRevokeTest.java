// 【模块职责】验证网关登录异常吊销、选角与角色生命周期/选区库封禁拦截、以及局内节流库封禁复检与断连清理。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上构造真实 GameContext、GameHandler 与 GatewayHandler。
// 【线程模型与不变量】仅使用临时目录与内存通道，不修改真实存档，结束后恢复系统属性并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改双源封禁复检、角色生命周期门禁或网关登录异常吊销后须运行本用例。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L138GameDbBanAndLogonRevokeTest {
  private static final int OP_LOGON = 28971;
  private static final int OP_SELECT_PLAYER = 36015;
  private static final int OP_CREATE_PLAYER = 52247;
  private static final int OP_DELETE_PLAYER = 14686;
  private static final int OP_RESTORE_PLAYER = 27262;
  private static final int OP_GATEWAY_SELECTION_D102 = 0xD102;
  private static final int OP_GATEWAY_SELECTION_F707 = 0xF707;
  private static final int OP_REQUEST_SERVER_TIME = 43611;
  private static final int OP_GATEWAY_COMMAND = 0x97DB;
  private static final int OP_AOI_MOVEMENT = 0x66DC;
  private static final String LIVE_BAN_RECHECK_PROP = "jfzr.p9.liveBanRecheckMs";
  private static final String LOGIN = "l138_db_ban_acc";
  private static int checks;

  private L138GameDbBanAndLogonRevokeTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l138-game-db-ban-");
    Path dbPath = workDir.resolve("l138-db-ban.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    String prevResCamel = System.getProperty("jfzr.resourceRoot");
    String prevFrameMode = System.getProperty("jfzr.frame.mode");
    String prevRecheck = System.getProperty(LIVE_BAN_RECHECK_PROP);
    System.setProperty("jfzr.db.path", dbPath.toString());
    String resRoot = resolveResourceRoot().toString();
    System.setProperty("jfzr.resource.root", resRoot);
    System.setProperty("jfzr.resourceRoot", resRoot);
    System.setProperty("jfzr.frame.mode", "framed");
    try (GameContext ctx = openIsolatedContext(dbPath)) {
      long accountId = ctx.accounts().findOrCreate(LOGIN, "hash").id();
      CharacterDao.Character activeChar =
          ctx.characters().create(LOGIN, 0, "BanActiveHero", 1, 20, null, null);
      CharacterDao.Character pendingChar =
          ctx.characters().create(LOGIN, 1, "BanPendingHero", 1, 15, null, null);
      require(activeChar != null && pendingChar != null, "seed characters");
      setDeleteAt(
          ctx.database(),
          LOGIN,
          pendingChar.name(),
          LocalDateTime.now().plusHours(48).toString());

      GameHandler game = new GameHandler(ctx);
      GatewayHandler gateway = new GatewayHandler(ctx);
      verifyScenarioALogOnParseFailureRevokes(gateway, accountId);
      verifyScenarioBLifecycleAndSelectionGuards(ctx, game, accountId, activeChar, pendingChar);
      verifyScenarioCInGameThrottledRecheckAndCleanup(ctx, game, accountId, activeChar);
      System.out.println("L138_GAME_DB_BAN_AND_LOGON_REVOKE_OK checks=" + checks);
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      restoreProp("jfzr.resourceRoot", prevResCamel);
      restoreProp("jfzr.frame.mode", prevFrameMode);
      restoreProp(LIVE_BAN_RECHECK_PROP, prevRecheck);
      deleteTree(workDir);
    }
  }

  private static void verifyScenarioALogOnParseFailureRevokes(
      GatewayHandler gateway, long accountId) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l138-sc-a-logon", channel, Stage.GATEWAY);
    try {
      gateway.onPacket(session, new Packet(OP_LOGON, new byte[] {1, 2}));
      require(session.isRevoked(), "Scenario A: malformed OP_LOGON must revoke session");
      require(!channel.isOpen(), "Scenario A: malformed OP_LOGON must close channel");

      session.account(LOGIN);
      session.accountId(accountId);
      drainPackets(channel);
      gateway.onPacket(session, new Packet(OP_GATEWAY_COMMAND, new byte[0]));
      require(
          drainPackets(channel).isEmpty(),
          "Scenario A: revoked session must not emit packets on subsequent frames");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyScenarioBLifecycleAndSelectionGuards(
      GameContext ctx,
      GameHandler game,
      long accountId,
      CharacterDao.Character activeChar,
      CharacterDao.Character pendingChar)
      throws Exception {
    System.setProperty(LIVE_BAN_RECHECK_PROP, "60000");
    verifyBannedEntryRejected(
        ctx,
        game,
        accountId,
        "onSelectPlayer",
        null,
        new Packet(OP_SELECT_PLAYER, RoleListBuilder.wstr(activeChar.name())),
        session -> require(session.characterId() <= 0, "Scenario B: banned select must not bind character"));

    verifyBannedEntryRejected(
        ctx,
        game,
        accountId,
        "onCreatePlayer",
        null,
        new Packet(OP_CREATE_PLAYER, buildCreateBody("BannedNewHero", 1)),
        session ->
            require(
                ctx.characters().findByName(LOGIN, "BannedNewHero") == null,
                "Scenario B: banned create must not insert character"));

    verifyBannedEntryRejected(
        ctx,
        game,
        accountId,
        "onDeletePlayer",
        null,
        new Packet(OP_DELETE_PLAYER, RoleListBuilder.wstr(activeChar.name())),
        session ->
            require(
                !ctx.characters().isDeletePending(LOGIN, activeChar.name()),
                "Scenario B: banned delete must not mark character deleted"));

    verifyBannedEntryRejected(
        ctx,
        game,
        accountId,
        "onRestorePlayer",
        null,
        new Packet(OP_RESTORE_PLAYER, RoleListBuilder.wstr(pendingChar.name())),
        session ->
            require(
                ctx.characters().isDeletePending(LOGIN, pendingChar.name()),
                "Scenario B: banned restore must not clear delete cooldown"));

    verifyBannedEntryRejected(
        ctx,
        game,
        accountId,
        "gateway.selection.D102",
        activeChar,
        new Packet(OP_GATEWAY_SELECTION_D102, new byte[0]),
        session -> {});

    verifyBannedEntryRejected(
        ctx,
        game,
        accountId,
        "gateway.selection.F707",
        activeChar,
        new Packet(OP_GATEWAY_SELECTION_F707, new byte[0]),
        session -> {});
  }

  private static void verifyBannedEntryRejected(
      GameContext ctx,
      GameHandler game,
      long accountId,
      String label,
      CharacterDao.Character boundChar,
      Packet packet,
      java.util.function.Consumer<Session> extraCheck)
      throws Exception {
    setAccountBanned(ctx.database(), LOGIN, false);
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "l138-sc-b-" + label, channel, accountId);
    try {
      if (boundChar != null) {
        session.selectCharacter(boundChar);
      }
      // 预热 dispatchTarget 节流窗口，确保本次断言验证的是入口自身的 rejectIfBanned
      game.onPacket(session, new Packet(OP_REQUEST_SERVER_TIME, new byte[0]));
      require(!session.isRevoked() && channel.isOpen(), "Scenario B warmup active: " + label);
      drainPackets(channel);

      setAccountBanned(ctx.database(), LOGIN, true);
      game.onPacket(session, packet);

      require(session.isRevoked(), "Scenario B: " + label + " must revoke session");
      require(!channel.isOpen(), "Scenario B: " + label + " must close channel");
      require(drainPackets(channel).isEmpty(), "Scenario B: " + label + " must emit no reply");
      extraCheck.accept(session);
    } finally {
      game.onDisconnect(session);
      ctx.sessions().remove(session);
      channel.finishAndReleaseAll();
      setAccountBanned(ctx.database(), LOGIN, false);
    }
  }

  private static void verifyScenarioCInGameThrottledRecheckAndCleanup(
      GameContext ctx, GameHandler game, long accountId, CharacterDao.Character activeChar)
      throws Exception {
    Map<?, ?> recheckMap = lastAccountBanRecheckMapOf(game);
    PartyRuntimeService party = partyServiceOf(game);

    // 1. 节流期内不重复查库，窗口到期（设为 0ms）后立即命中库封禁并解绑/吊销/断连/清理映射
    setAccountBanned(ctx.database(), LOGIN, false);
    System.setProperty(LIVE_BAN_RECHECK_PROP, "60000");
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "l138-sc-c-live", channel, accountId);
    try {
      session.selectCharacter(activeChar);
      session.currentStage("Village_LiveBan");
      session.villageEntry(true);
      party.createParty(session, "LiveBanParty", "R1", 1, "S1", 1, 4, "", true);
      require(!party.memberIdsOf((int) activeChar.id()).isEmpty(), "Scenario C: char joined party");

      game.onPacket(session, new Packet(OP_AOI_MOVEMENT, new byte[0]));
      require(!session.isRevoked() && channel.isOpen(), "Scenario C: unbanned dispatch succeeds");
      require(recheckMap.containsKey(session), "Scenario C: recheck timestamp recorded");

      setAccountBanned(ctx.database(), LOGIN, true);
      game.onPacket(session, new Packet(OP_AOI_MOVEMENT, new byte[0]));
      require(!session.isRevoked() && channel.isOpen(), "Scenario C: throttled window skips DB recheck");

      System.setProperty(LIVE_BAN_RECHECK_PROP, "0");
      game.onPacket(session, new Packet(OP_AOI_MOVEMENT, new byte[0]));
      require(session.isRevoked(), "Scenario C: due live recheck must revoke session");
      require(!channel.isOpen(), "Scenario C: due live recheck must close channel");
      require(
          party.memberIdsOf((int) activeChar.id()).isEmpty(),
          "Scenario C: due live recheck must detach shared party state");
      require(
          !recheckMap.containsKey(session),
          "Scenario C: hit live recheck must clear session throttle entry");
    } finally {
      game.onDisconnect(session);
      ctx.sessions().remove(session);
      channel.finishAndReleaseAll();
      setAccountBanned(ctx.database(), LOGIN, false);
    }

    // 2. 正常会话断连后 onDisconnect 必须清理 lastAccountBanRecheckMs，防止内存泄漏
    System.setProperty(LIVE_BAN_RECHECK_PROP, "60000");
    EmbeddedChannel cleanChannel = new EmbeddedChannel();
    Session cleanSession = newBoundSession(ctx, "l138-sc-c-disconnect", cleanChannel, accountId);
    try {
      game.onPacket(cleanSession, new Packet(OP_REQUEST_SERVER_TIME, new byte[0]));
      require(recheckMap.containsKey(cleanSession), "Scenario C: clean session recorded before disconnect");
      game.onDisconnect(cleanSession);
      require(
          !recheckMap.containsKey(cleanSession),
          "Scenario C: onDisconnect must remove throttle entry");
    } finally {
      ctx.sessions().remove(cleanSession);
      cleanChannel.finishAndReleaseAll();
    }
  }

  private static Map<?, ?> lastAccountBanRecheckMapOf(GameHandler game) throws Exception {
    Field field = GameHandler.class.getDeclaredField("lastAccountBanRecheckMs");
    field.setAccessible(true);
    return (Map<?, ?>) field.get(game);
  }

  private static PartyRuntimeService partyServiceOf(GameHandler game) throws Exception {
    Field field = GameHandler.class.getDeclaredField("partyService");
    field.setAccessible(true);
    return (PartyRuntimeService) field.get(game);
  }

  private static Session newBoundSession(
      GameContext ctx, String id, EmbeddedChannel channel, long accountId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(LOGIN);
    session.accountId(accountId);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void setAccountBanned(Database db, String login, boolean banned) throws Exception {
    try (var conn = db.open();
        PreparedStatement ps = conn.prepareStatement("UPDATE account SET banned = ? WHERE login = ?")) {
      ps.setInt(1, banned ? 1 : 0);
      ps.setString(2, login);
      ps.executeUpdate();
    }
  }

  private static void setDeleteAt(Database db, String login, String name, String value)
      throws Exception {
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE game_character SET delete_at = ? WHERE name = ? "
                    + "AND account_id = (SELECT id FROM account WHERE login = ?)")) {
      ps.setString(1, value);
      ps.setString(2, name);
      ps.setString(3, login);
      ps.executeUpdate();
    }
  }

  private static byte[] buildCreateBody(String name, int classType) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(64);
    out.writeBytes(RoleListBuilder.wstr(name));
    writeU32(out, 0);
    writeU32(out, classType);
    writeU16(out, OpcodeHash.hash16("CustomizingData"));
    writeU16(out, OpcodeHash.hash16("Apple::CustomizingData"));
    writeU16(out, OpcodeHash.hash16("CustomizingPartDatas"));
    writeU16(out, 14652);
    writeU32(out, 0);
    writeU32(out, 0);
    return out.toByteArray();
  }

  private static void writeU16(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >>> 8) & 0xFF);
  }

  private static void writeU32(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >>> 8) & 0xFF);
    out.write((value >>> 16) & 0xFF);
    out.write((value >>> 24) & 0xFF);
  }

  private static Path resolveResourceRoot() {
    Path direct = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(direct)) {
      return direct;
    }
    return Path.of("../resource-minimal").toAbsolutePath().normalize();
  }

  private static GameContext openIsolatedContext(Path dbPath) throws Exception {
    ServerConfig config = ServerConfig.load();
    Database db = new Database(dbPath.toString(), config.soloBalance());
    try {
      db.applySchema();
      try (var input = Database.class.getResourceAsStream("/gameplay_defaults.sql");
          var conn = db.open();
          var st = conn.createStatement()) {
        require(input != null, "missing /gameplay_defaults.sql");
        st.executeUpdate(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS ClassInfo("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT,"
                + " IsCreateableClass TEXT, BaseStatusId TEXT,"
                + " ActionListId TEXT, StageDefaultActionId TEXT,"
                + " VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER)");
        st.executeUpdate(
            "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, IsCreateableClass, BaseStatusId,"
                + " ActionListId, StageDefaultActionId, VillageDefaultActionId,"
                + " DefaultCustomizing_SelectedSkinColorIndex)"
                + " VALUES(1, 'WARRIOR', '1', 'true', 'Strength', 'WARRIOR_ACT', 'STAND', 'STAND', 0)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS DefaultStatusData("
                + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
        st.executeUpdate(
            "INSERT OR IGNORE INTO DefaultStatusData(row_id, Key, StatusType, Range)"
                + " VALUES(1, 'AttackPower', 'FLOAT', ''),(2, 'CriticalRating', 'FLOAT', '')");
        st.executeUpdate("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
                + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
        st.executeUpdate("INSERT OR IGNORE INTO StageInfo(row_id, Id) VALUES(1, 'S1')");
        st.executeUpdate(
            "INSERT OR IGNORE INTO Sector(row_id, Id, _parent_table, _parent_row_id, _ordinal)"
                + " VALUES(1, 'Sec1', 'StageInfo', '1', 0)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT, IsCatalapisSkill TEXT)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS equipment_slot_map("
                + "slot TEXT PRIMARY KEY, equip_tab TEXT, tab_index INTEGER, slot_index INTEGER)");
        st.executeUpdate("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS guild_member("
                + "guild_id INTEGER, character_id INTEGER, grade TEXT)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_novice_guild("
                + "character_id INTEGER PRIMARY KEY, state TEXT)");
        st.executeUpdate("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT)");
        st.executeUpdate(
            "INSERT OR IGNORE INTO guild_rule(key, value) VALUES"
                + "('novice_leave_level','999'),('novice_join_level','999')");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
                + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
                + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
        st.executeUpdate(
            "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS fatigue_rule("
                + "id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 70)");
        st.executeUpdate("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_fatigue("
                + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL DEFAULT '',"
                + " base_spent INTEGER NOT NULL DEFAULT 0,"
                + " membership_spent INTEGER NOT NULL DEFAULT 0,"
                + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_progression("
                + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0)");
        st.executeUpdate("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
        st.executeUpdate("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
        st.executeUpdate("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
        st.executeUpdate("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0");
        st.executeUpdate("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0");
        st.executeUpdate("ALTER TABLE game_character ADD COLUMN daily_time TEXT");
      }
      org.jfzr.data.EquipmentMigration.apply(db, config.resourceRoot());
      org.jfzr.data.RoleProtocolMigration.apply(db, config.resourceRoot());
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    channel.runPendingTasks();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= FrameCodec.HEADER_LEN) {
            int totalLen = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE();
            int opcode = buf.readUnsignedShortLE();
            int bodyLen =
                Math.min(Math.max(0, totalLen - FrameCodec.HEADER_LEN), buf.readableBytes());
            byte[] body = new byte[bodyLen];
            buf.readBytes(body);
            packets.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static void require(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("L138GameDbBanAndLogonRevokeTest failed: " + label);
    }
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}

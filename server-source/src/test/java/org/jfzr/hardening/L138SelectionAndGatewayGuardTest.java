// 【模块职责】验证选角删除冷静期不误解绑、局内创恢复与删他角拦截、pushRoleList 异常快照恢复与网关守卫。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上构造真实 GameContext、GameHandler 与 GatewayHandler。
// 【线程模型与不变量】仅使用临时目录与内存通道，不修改真实存档，结束后释放上下文并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整选角时序、角色生命周期门禁或网关会话吊销逻辑后必须运行本套件。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class L138SelectionAndGatewayGuardTest {
  private static final int OP_LOGON = 28971;
  private static final int OP_INPUT_RESET_ACK = 38875;
  private static final int OP_SELECT_PLAYER = 36015;
  private static final int OP_CREATE_PLAYER = 52247;
  private static final int OP_DELETE_PLAYER = 14686;
  private static final int OP_RESTORE_PLAYER = 27262;
  private static final int OP_REQUEST_SERVER_TIME = 43611;
  private static final int OP_LOGOFF = 0x7B9C;
  private static final int F_LOGOFF = 0xD925;
  private static final int F_CREATE_PLAYER = 1230;
  private static final int F_DELETE_PLAYER = 43570;
  private static final int F_RESTORE_PLAYER = 11629;
  private static final String LOGIN = "l138_guard_acc";
  private static int checks;

  private L138SelectionAndGatewayGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l138-selection-gateway-guard-");
    Path dbPath = workDir.resolve("l138.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    String prevResCamel = System.getProperty("jfzr.resourceRoot");
    String prevFrameMode = System.getProperty("jfzr.frame.mode");
    System.setProperty("jfzr.db.path", dbPath.toString());
    String resRoot = resolveResourceRoot().toString();
    System.setProperty("jfzr.resource.root", resRoot);
    System.setProperty("jfzr.resourceRoot", resRoot);
    System.setProperty("jfzr.frame.mode", "framed");
    try (GameContext ctx = openIsolatedContext(dbPath)) {
      long accountId = ctx.accounts().findOrCreate(LOGIN, "hash").id();
      CharacterDao.Character activeChar =
          ctx.characters().create(LOGIN, 0, "ActiveHero", 1, 20, null, null);
      CharacterDao.Character pendingChar =
          ctx.characters().create(LOGIN, 1, "PendingHero", 1, 15, null, null);
      CharacterDao.Character otherChar =
          ctx.characters().create(LOGIN, 2, "OtherHero", 1, 12, null, null);
      require(activeChar != null && pendingChar != null && otherChar != null, "seed characters");
      setDeleteAt(ctx.database(), LOGIN, pendingChar.name(), LocalDateTime.now().plusHours(48).toString());

      GameHandler game = new GameHandler(ctx);
      GatewayHandler gateway = new GatewayHandler(ctx);
      verifySelectPendingKeepsActiveCharacter(ctx, game, accountId, activeChar, pendingChar);
      verifyInGameLifecycleGuards(ctx, game, accountId, activeChar, pendingChar, otherChar);
      verifyPushRoleListExceptionRestoresSnapshot(ctx, game, accountId, activeChar, otherChar);
      verifyGatewayCase38875MalformedKeepsAlive(ctx, gateway, accountId);
      verifyLogOnFailureAndLogOffRevokeSessions(ctx, game, gateway, accountId, activeChar);
      System.out.println("L138_SELECTION_GATEWAY_GUARD_OK checks=" + checks);
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      restoreProp("jfzr.resourceRoot", prevResCamel);
      restoreProp("jfzr.frame.mode", prevFrameMode);
      deleteTree(workDir);
    }
  }

  private static void verifySelectPendingKeepsActiveCharacter(
      GameContext ctx,
      GameHandler game,
      long accountId,
      CharacterDao.Character activeChar,
      CharacterDao.Character pendingChar)
      throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "l138-select", channel, accountId);
    try {
      session.selectCharacter(activeChar);
      session.currentStage("Village_Guard");
      session.combatSector("Sec1");
      session.villageEntry(true);
      StageRoom originalRoom = session.stageRoom();
      PartyRuntimeService party = partyServiceOf(game);
      party.createParty(session, "GuardParty", "R1", 1, "S1", 1, 4, "", true);
      require(!party.memberIdsOf((int) activeChar.id()).isEmpty(), "active char joined party");

      game.onPacket(session, new Packet(OP_SELECT_PLAYER, RoleListBuilder.wstr(pendingChar.name())));

      require(session.characterId() == activeChar.id(), "rejected pending select keeps active characterId");
      require("Village_Guard".equals(session.currentStage()), "rejected pending select keeps stage");
      require(session.stageRoom() == originalRoom, "rejected pending select keeps StageRoom");
      require(!party.memberIdsOf((int) activeChar.id()).isEmpty(), "rejected pending select keeps party");
      party.onDisconnect(session);
    } finally {
      ctx.sessions().remove(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyInGameLifecycleGuards(
      GameContext ctx,
      GameHandler game,
      long accountId,
      CharacterDao.Character activeChar,
      CharacterDao.Character pendingChar,
      CharacterDao.Character otherChar) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "l138-lifecycle", channel, accountId);
    try {
      session.selectCharacter(activeChar);
      drainPackets(channel);

      // 1. 局内创角被拒：回 1230 NG(6)，不写库、不推送角色列表
      game.onPacket(session, new Packet(OP_CREATE_PLAYER, buildCreateBody("InGameNew", 1)));
      List<Packet> createReplies = drainPackets(channel);
      require(createReplies.size() == 1, "in-game create must emit single NG packet without pushRoleList");
      require(
          createReplies.get(0).opcode() == F_CREATE_PLAYER
              && Arrays.equals(createReplies.get(0).body(), CreateReplyBuilder.buildNg(6)),
          "in-game create must return 1230 buildNg(6)");
      require(ctx.characters().findByName(LOGIN, "InGameNew") == null, "in-game create must not write DB");

      // 2. 局内恢复角被拒：回 11629 NG(1)，不清除 delete_at、不推送角色列表
      game.onPacket(session, new Packet(OP_RESTORE_PLAYER, RoleListBuilder.wstr(pendingChar.name())));
      List<Packet> restoreReplies = drainPackets(channel);
      require(restoreReplies.size() == 1, "in-game restore must emit single NG packet without pushRoleList");
      require(
          restoreReplies.get(0).opcode() == F_RESTORE_PLAYER
              && new PacketReader(restoreReplies.get(0).body()).u32() == 1L,
          "in-game restore must return 11629 result=1");
      require(
          ctx.characters().isDeletePending(LOGIN, pendingChar.name()),
          "in-game restore must not clear delete cooldown");

      // 3. 局内删除同账号其他角色被拒：回 43570 NG(1)，不标记删除、不解绑当前角色、不推送角色列表
      game.onPacket(session, new Packet(OP_DELETE_PLAYER, RoleListBuilder.wstr(otherChar.name())));
      List<Packet> deleteReplies = drainPackets(channel);
      require(deleteReplies.size() == 1, "in-game delete other must emit single NG packet without pushRoleList");
      require(
          deleteReplies.get(0).opcode() == F_DELETE_PLAYER
              && new PacketReader(deleteReplies.get(0).body()).u32() == 1L,
          "in-game delete other must return 43570 result=1");
      require(
          !ctx.characters().isDeletePending(LOGIN, otherChar.name()),
          "in-game delete other must not mark target deleted");
      require(session.characterId() == activeChar.id(), "in-game delete other must keep active character");
    } finally {
      ctx.sessions().remove(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyPushRoleListExceptionRestoresSnapshot(
      GameContext ctx,
      GameHandler game,
      long accountId,
      CharacterDao.Character activeChar,
      CharacterDao.Character otherChar)
      throws Exception {
    // 场景 A：已绑定 otherChar 时，pushRoleList 先遍历到 activeChar 并覆盖 snapshot，中途抛错后必须恢复为 otherChar 快照
    try (var conn = ctx.database().open();
        var st = conn.createStatement()) {
      st.executeUpdate(
          "INSERT OR IGNORE INTO character_progression(character_id, skill_points)"
              + " SELECT id, 0 FROM game_character");
    }
    EquipmentSnapshot activeSnap =
        new org.jfzr.protocol.RoleBusinessFrames(ctx).listSnapshot(LOGIN, activeChar, true).equipment();
    require(activeSnap.characterId() == activeChar.id(), "activeChar listSnapshot must belong to activeChar");
    // 在后续槽位插入异常职业角色，确保遍历先成功处理 activeChar（覆写 equipmentSnapshot）再在中途抛错
    CharacterDao.Character brokenChar =
        ctx.characters().create(LOGIN, 3, "BrokenHero", 999, 1, null, null);
    require(brokenChar != null, "seed broken-class character for mid-traversal failure");
    EquipmentSnapshot expectedBound = ctx.equipment().snapshot(otherChar.id());
    runFailingPushRoleList(ctx, game, accountId, otherChar, expectedBound);

    // 场景 B：未选角会话（characterId == -1）pushRoleList 中途抛错后必须恢复为 null，不残留任何角色快照
    runFailingPushRoleList(ctx, game, accountId, null, null);
  }

  private static void runFailingPushRoleList(
      GameContext ctx,
      GameHandler game,
      long accountId,
      CharacterDao.Character boundChar,
      EquipmentSnapshot expectedAfterFailure)
      throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "l138-rolelist-" + (boundChar == null ? "none" : boundChar.id()), channel, accountId);
    try {
      if (boundChar != null) {
        session.selectCharacter(boundChar);
        session.equipmentSnapshot(expectedAfterFailure);
      } else {
        session.equipmentSnapshot(null);
      }
      boolean threw = false;
      try {
        invokePushRoleList(game, session, LOGIN);
      } catch (RuntimeException expected) {
        threw = true;
      }
      require(threw, "pushRoleList should propagate mid-traversal failure");
      EquipmentSnapshot actual = session.equipmentSnapshot();
      if (boundChar == null) {
        require(actual == null, "unbound pushRoleList failure must restore equipmentSnapshot to null");
      } else {
        require(
            actual != null && actual.characterId() == boundChar.id(),
            "bound pushRoleList failure must restore active character equipmentSnapshot");
      }
    } finally {
      ctx.sessions().remove(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyGatewayCase38875MalformedKeepsAlive(
      GameContext ctx, GatewayHandler gateway, long accountId) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l138-gw-38875", channel, Stage.GATEWAY);
    session.account(LOGIN);
    session.accountId(accountId);
    try {
      gateway.onPacket(session, new Packet(OP_INPUT_RESET_ACK, new byte[] {1, 2}));
      require(channel.isOpen() && channel.isActive(), "malformed 0x97DB len=2 must keep channel alive");
      require(!session.isRevoked(), "malformed 0x97DB len=2 must not revoke session");

      gateway.onPacket(session, new Packet(OP_INPUT_RESET_ACK, new byte[] {1, 2, 3, 4}));
      require(channel.isOpen() && channel.isActive(), "malformed 0x97DB len=4 must keep channel alive");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLogOnFailureAndLogOffRevokeSessions(
      GameContext ctx,
      GameHandler game,
      GatewayHandler gateway,
      long accountId,
      CharacterDao.Character activeChar) {
    // 1. GatewayHandler.handleLogOn 异常分支立即吊销会话并拦截后续粘包帧
    EmbeddedChannel gwChannel = new EmbeddedChannel();
    Session gwSession = new Session("l138-gw-logon-err", gwChannel, Stage.GATEWAY);
    try {
      gateway.onPacket(gwSession, new Packet(OP_LOGON, new byte[] {1, 2}));
      require(gwSession.isRevoked(), "handleLogOn RuntimeException must revoke session");
      require(!gwChannel.isOpen(), "handleLogOn RuntimeException must close channel");

      gwSession.account(LOGIN);
      gwSession.accountId(accountId);
      drainPackets(gwChannel);
      gateway.onPacket(gwSession, new Packet(2151, new byte[0]));
      require(drainPackets(gwChannel).isEmpty(), "revoked gateway session must drop coalesced packets");
    } finally {
      gwChannel.finishAndReleaseAll();
    }

    // 2. SessionGatewayRouter.onLogOff 立即吊销会话、正常下发 0xD925 并拦截同批后续粘包帧
    EmbeddedChannel gameChannel = new EmbeddedChannel();
    Session gameSession = newBoundSession(ctx, "l138-game-logoff", gameChannel, accountId);
    try {
      gameSession.selectCharacter(activeChar);
      drainPackets(gameChannel);

      game.onPacket(gameSession, new Packet(OP_LOGOFF, new byte[0]));
      require(gameSession.shutdownRequested(), "onLogOff must set shutdownRequested");
      require(gameSession.isRevoked(), "onLogOff must immediately revoke session");
      List<Packet> logoffReplies = drainPackets(gameChannel);
      require(
          logoffReplies.stream().anyMatch(p -> p.opcode() == F_LOGOFF),
          "onLogOff must still emit 0xD925 reply before closing");

      game.onPacket(gameSession, new Packet(OP_REQUEST_SERVER_TIME, new byte[0]));
      require(
          drainPackets(gameChannel).isEmpty(),
          "revoked game session after onLogOff must drop subsequent coalesced packets");
    } finally {
      ctx.sessions().remove(gameSession);
      gameChannel.finishAndReleaseAll();
    }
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
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS vip_effect_status("
                + "vip_step TEXT NOT NULL, step_level INTEGER NOT NULL,"
                + "source_min_point INTEGER NOT NULL, status_key TEXT NOT NULL,"
                + "status_value REAL NOT NULL, source TEXT NOT NULL,"
                + "PRIMARY KEY(vip_step, step_level, status_key))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
                + "character_id INTEGER NOT NULL, status_key TEXT NOT NULL,"
                + "value INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY(character_id, status_key))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS p4_selected_title("
                + "character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL,"
                + "PRIMARY KEY(character_id, slot))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS quest_title_definition("
                + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_quest_title("
                + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
                + "title_id TEXT NOT NULL, source_quest TEXT NOT NULL,"
                + "UNIQUE(character_id, title_id))");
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
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS p4_avatar_visibility("
                + "character_id INTEGER, tab INTEGER, slot INTEGER, visible INTEGER)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS p3_worn("
                + "character_id INTEGER, tab INTEGER, slot INTEGER, instance INTEGER, visible INTEGER)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS p4_hidden_equipment("
                + "character_id INTEGER, selector INTEGER, hidden INTEGER)");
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

  private static Session newBoundSession(
      GameContext ctx, String id, EmbeddedChannel channel, long accountId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(LOGIN);
    session.accountId(accountId);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static PartyRuntimeService partyServiceOf(GameHandler game) throws Exception {
    Field field = GameHandler.class.getDeclaredField("partyService");
    field.setAccessible(true);
    return (PartyRuntimeService) field.get(game);
  }

  private static void invokePushRoleList(GameHandler game, Session session, String loginId)
      throws Exception {
    Class<?> routerClass = Class.forName("org.jfzr.handler.SessionGatewayRouter");
    Method method =
        routerClass.getDeclaredMethod("pushRoleList", GameHandler.class, Session.class, String.class);
    method.setAccessible(true);
    try {
      method.invoke(null, game, session, loginId);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw wrapped;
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
            int bodyLen = Math.min(Math.max(0, totalLen - FrameCodec.HEADER_LEN), buf.readableBytes());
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
      throw new AssertionError("L138SelectionAndGatewayGuardTest failed: " + label);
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

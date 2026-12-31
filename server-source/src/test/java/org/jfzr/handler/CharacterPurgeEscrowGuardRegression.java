/* 【模块职责】验证软删托管守卫、到期清理未领邮件清算账本守恒及非邮件托管隔离契约。
 * 【上游入口与下游输出】在隔离临时 SQLite 库上调用 CharacterDao、CharacterLifecycle、SessionGatewayRouter 与 MailService。
 * 【线程模型与不变量】仅使用临时库与 EmbeddedChannel，不触碰真实存档、监听端口或修改数据库防删触发器。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整删角守卫或邮件清算契约后运行本回归核对 A/B/C 三类场景。
 */

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailService.AttachmentSpec;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CharacterPurgeEscrowGuardRegression {
  private static final int OP_DELETE_REPLY = 43570;

  private CharacterPurgeEscrowGuardRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("char-purge-escrow-");
    Path dbPath = workDir.resolve("escrow-purge.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    try (GameContext ctx = openMinimalContext(ServerConfig.load())) {
      initEconomySchemas(ctx.database());
      GameHandler game = new GameHandler(ctx);
      verifyScenarioASoftDeleteBlocksAllEscrowSources(ctx, game);
      verifyScenarioBExpiredPurgeLiquidatesMailAndConservesLedger(ctx, game);
      verifyScenarioCExpiredPurgeIsolatesNonMailEscrow(ctx, game);
      System.out.println("CHARACTER_PURGE_ESCROW_GUARD_OK: scenario-a, scenario-b, scenario-c");
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(workDir);
    }
  }

  private static void verifyScenarioASoftDeleteBlocksAllEscrowSources(
      GameContext ctx, GameHandler game) throws Exception {
    Database db = ctx.database();
    CharacterDao dao = ctx.characters();
    MailService mailSvc = new MailService(db);
    long senderAcc = ctx.accounts().findOrCreate("scena_sender", "").id();
    long targetAcc = ctx.accounts().findOrCreate("scena_target", "").id();
    CharacterDao.Character sender = dao.create(senderAcc, 0, "ScenASender", 1);
    CharacterDao.Character mailRole = dao.create(targetAcc, 0, "ScenAMail", 1);
    CharacterDao.Character cashRole = dao.create(targetAcc, 1, "ScenACash", 1);
    CharacterDao.Character aucRole = dao.create(targetAcc, 2, "ScenAAuc", 1);
    CharacterDao.Character tradeRole = dao.create(targetAcc, 3, "ScenATrade", 1);
    exec(db, "UPDATE game_character SET gold = 5000, dia = 500 WHERE id = " + sender.id());
    seedInventoryEquip(db, sender.id(), 0, 81001L, 11, "Equip_Guard_01");
    mailSvc.sendMail(
        sender.id(), "ScenAMail", "GuardMail", "assets", 100L, 10L, 0L,
        List.of(new AttachmentSpec(0, 0, 1)));
    exec(
        db,
        "INSERT INTO p12_cash_exchange_order(character_id,gold_amount,exchange_rate,"
            + "status,updated_at) VALUES(" + cashRole.id() + ",1000,1.0,'LISTED',1000)");
    exec(
        db,
        "INSERT INTO auction_listings(seller_id,status) VALUES(" + aucRole.id() + ",'ACTIVE')");
    exec(
        db,
        "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,status) VALUES('tr-scena-1',"
            + tradeRole.id() + "," + sender.id() + ",'OPEN')");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(ctx, channel, "scena-sess", "scena_target", targetAcc);
      assertSoftDeleteRejected(dao, game, session, channel, db, "scena_target", "ScenAMail");
      assertSoftDeleteRejected(dao, game, session, channel, db, "scena_target", "ScenACash");
      assertSoftDeleteRejected(dao, game, session, channel, db, "scena_target", "ScenAAuc");
      assertSoftDeleteRejected(dao, game, session, channel, db, "scena_target", "ScenATrade");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertSoftDeleteRejected(
      CharacterDao dao, GameHandler game, Session session, EmbeddedChannel channel,
      Database db, String login, String name) throws Exception {
    require(!dao.markDeleted(login, name), "markDeleted must return false for " + name);
    require(rawDeleteAt(db, login, name) == null, "delete_at must stay NULL after markDeleted for " + name);
    drainPackets(channel);
    CharacterLifecycle.onDeletePlayer(game, session, new Packet(0, RoleListBuilder.wstr(name)));
    List<Packet> replies = drainPackets(channel);
    require(
        replies.size() == 1 && hasReplyCode(replies, OP_DELETE_REPLY, 1),
        "onDeletePlayer must reply single NG(1) for " + name);
    require(rawDeleteAt(db, login, name) == null, "delete_at must stay NULL after onDeletePlayer for " + name);
  }

  private static void verifyScenarioBExpiredPurgeLiquidatesMailAndConservesLedger(
      GameContext ctx, GameHandler game) throws Exception {
    Database db = ctx.database();
    CharacterDao dao = ctx.characters();
    MailService mailSvc = new MailService(db);
    long aliceAcc = ctx.accounts().findOrCreate("scenb_alice", "").id();
    long bobAcc = ctx.accounts().findOrCreate("scenb_bob", "").id();
    CharacterDao.Character alice = dao.create(aliceAcc, 0, "ScenBAlice", 1);
    CharacterDao.Character bob = dao.create(bobAcc, 0, "ScenBBob", 1);
    exec(db, "UPDATE game_character SET gold = 5000, dia = 200 WHERE id = " + alice.id());
    long equipUid = 91001L;
    seedInventoryEquip(db, alice.id(), 0, equipUid, 10, "Equip_Blade_01");

    var sent = mailSvc.sendMail(
        alice.id(), "ScenBBob", "PlayerAssets", "1000g+50d+equip", 1000L, 50L, 0L,
        List.of(new AttachmentSpec(0, 0, 1)));
    require(sent.goldAfter() == 4000L && sent.diaAfter() == 150L, "Alice debited 1000g and 50d");
    String past = LocalDateTime.now().minusHours(2).toString();
    setDeleteAt(db, "scenb_bob", "ScenBBob", past);

    int purged = dao.purgeExpiredByLogin("scenb_bob");
    require(purged == 1, "purgeExpiredByLogin must physically purge Bob, got " + purged);
    require(dao.findById(bob.id()) == null, "Bob must be physically deleted");

    String bobEscrow = "escrow:mail:" + bob.id() + ":" + sent.mailId();
    require(ledgerNet(db, bobEscrow, "GOLD") == 0L, "Bob mail GOLD escrow must net to 0");
    require(ledgerNet(db, bobEscrow, "DIA") == 0L, "Bob mail DIA escrow must net to 0");
    require(ledgerNet(db, bobEscrow, "ITEM:Equip_Blade_01") == 0L, "Bob mail ITEM escrow must net to 0");

    var aliceInbox = mailSvc.listDetailed(alice.id());
    require(
        aliceInbox.size() == 1 && "MAIL_RETURN".equals(aliceInbox.getFirst().mailKind()),
        "Alice must receive 1 MAIL_RETURN message");
    long returnMailId = aliceInbox.getFirst().message().id();
    var claimed = mailSvc.claimDetailed(alice.id(), returnMailId);
    require(claimed.gold() == 5000L && claimed.dia() == 200L, "Alice GOLD and DIA 100% restored");
    require(
        scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=" + equipUid)
            == alice.id(),
        "Alice equipment UID must be 100% restored");
    String returnEscrow = "escrow:mail:" + alice.id() + ":" + returnMailId;
    require(ledgerNet(db, returnEscrow, "GOLD") == 0L, "Return GOLD escrow must net to 0 after claim");
    require(ledgerNet(db, returnEscrow, "DIA") == 0L, "Return DIA escrow must net to 0 after claim");

    verifySystemMailAndEntrypointPurge(ctx, game, bobAcc, "scenb_bob", past);
  }

  private static void verifySystemMailAndEntrypointPurge(
      GameContext ctx, GameHandler game, long accId, String login, String past) throws Exception {
    Database db = ctx.database();
    CharacterDao dao = ctx.characters();
    CharacterDao.Character sysRole = dao.create(accId, 0, "ScenBSysRole", 1);
    TradeModels.runImmediate(
        db,
        conn -> MailService.deliverCurrencyMail(
            conn, sysRole.id(), "sys:escrow:" + sysRole.id(), "SystemGift", "sys gold",
            300, 20L, 0L, "System", "SYSTEM"));
    setDeleteAt(db, login, "ScenBSysRole", past);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(ctx, channel, "scenb-sess", login, accId);
      SessionGatewayRouter.pushRoleList(game, session, login);
      require(dao.findById(sysRole.id()) == null, "pushRoleList must purge expired role with system mail");

      CharacterDao.Character createRole = dao.create(accId, 0, "ScenBCreateRole", 1);
      TradeModels.runImmediate(
          db,
          conn -> MailService.deliverCurrencyMail(
              conn, createRole.id(), "sys:create:" + createRole.id(), "SystemGift2", "sys gold",
              150, 0L, 0L, "System", "SYSTEM"));
      setDeleteAt(db, login, "ScenBCreateRole", past);
      int freeSlot = CharacterLifecycle.availableCreationSlot(game, session, login, "ScenBNewHero", 1);
      require(freeSlot == 0, "availableCreationSlot must purge expired role and reclaim slot 0");
      require(dao.findById(createRole.id()) == null, "createRole must be physically deleted");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyScenarioCExpiredPurgeIsolatesNonMailEscrow(
      GameContext ctx, GameHandler game) throws Exception {
    Database db = ctx.database();
    CharacterDao dao = ctx.characters();
    String login = "scenc_multi";
    long accId = ctx.accounts().findOrCreate(login, "").id();
    CharacterDao.Character charlie = dao.create(accId, 0, "ScenCCharlie", 1);
    CharacterDao.Character dave = dao.create(accId, 1, "ScenCDave", 1);
    exec(
        db,
        "INSERT INTO p12_cash_exchange_order(order_id,character_id,gold_amount,exchange_rate,"
            + "status,updated_at) VALUES(7001," + charlie.id() + ",2000,1.0,'LISTED',1000)");
    String past = LocalDateTime.now().minusHours(2).toString();
    setDeleteAt(db, login, "ScenCCharlie", past);
    setDeleteAt(db, login, "ScenCDave", past);

    int purged = dao.purgeExpiredByLogin(login);
    require(purged == 1, "purgeExpiredByLogin must purge Dave while skipping Charlie, got " + purged);
    require(dao.findById(dave.id()) == null, "Dave must be physically purged");
    require(dao.findById(charlie.id()) != null, "Charlie with LISTED cash order must be preserved");
    require(
        scalar(db, "SELECT COUNT(*) FROM p12_cash_exchange_order WHERE order_id=7001 AND status='LISTED'")
            == 1L,
        "Charlie's LISTED order must remain intact with no orphan");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(ctx, channel, "scenc-sess", login, accId);
      SessionGatewayRouter.pushRoleList(game, session, login);
      int freeSlot = CharacterLifecycle.availableCreationSlot(game, session, login, "ScenCNewHero", 1);
      require(freeSlot == 1, "availableCreationSlot must succeed and return Dave's freed slot 1, got " + freeSlot);
    } finally {
      channel.finishAndReleaseAll();
    }

    exec(db, "UPDATE p12_cash_exchange_order SET status='CANCELLED' WHERE order_id=7001");
    int secondPurge = dao.purgeExpiredByLogin(login);
    require(secondPurge == 1, "Charlie must be purged once LISTED order settles, got " + secondPurge);
    require(dao.findById(charlie.id()) == null, "Charlie must be physically deleted after order cancels");
    require(dao.nextFreeSlot(login) == 0, "slot 0 must be reclaimed after Charlie is purged");
  }

  private static void initEconomySchemas(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      MailService.ensureSchema(conn);
      new P12WaveStateDao(db).ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "PRIMARY KEY(owner,source_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS auction_listings("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, seller_id INTEGER NOT NULL, status TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS trade_sessions("
              + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL,"
              + "target_name TEXT, status TEXT NOT NULL)");
    }
  }

  private static void seedInventoryEquip(
      Database db, long charId, int slot, long uid, int itemRowId, String itemId) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "enhance_level,option_choice) VALUES("
            + charId + "," + (charId * 100 + slot) + "," + slot + "," + uid + ",0,'" + itemId
            + "'," + itemRowId + ",'RARE',100.0,1,0,0,5,'ATK+5')");
  }

  private static long ledgerNet(Database db, String account, String asset) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(CASE WHEN side = 1 AND sink_account = ? THEN delta_amount "
            + "WHEN side = -1 AND source_account = ? THEN delta_amount ELSE 0 END), 0) "
            + "FROM economy_double_entry_journal WHERE asset_type = ? "
            + "AND (sink_account = ? OR source_account = ?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, account);
      ps.setString(2, account);
      ps.setString(3, asset);
      ps.setString(4, account);
      ps.setString(5, account);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static Session newSession(
      GameContext ctx, EmbeddedChannel ch, String id, String login, long accId) {
    Session session = new Session(id, ch, Stage.GAME);
    session.account(login);
    session.accountId(accId);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static GameContext openMinimalContext(ServerConfig config) throws Exception {
    Database database = new Database(config.databasePath(), config.soloBalance());
    try {
      database.applySchema();
      try (var input = Database.class.getResourceAsStream("/gameplay_defaults.sql");
          var connection = database.open();
          var schema = connection.createStatement()) {
        require(input != null, "missing /gameplay_defaults.sql");
        schema.executeUpdate(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        seedMinimalProtocolFixtures(schema);
      }
      org.jfzr.data.EquipmentMigration.apply(database, config.resourceRoot());
      var constructor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      constructor.setAccessible(true);
      return constructor.newInstance(config, database);
    } catch (Exception failure) {
      database.close();
      throw failure;
    }
  }

  private static void seedMinimalProtocolFixtures(Statement st) throws Exception {
    st.executeUpdate(
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " ClassType TEXT, IsCreateableClass TEXT)");
    st.executeUpdate(
        "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, IsCreateableClass)"
            + " VALUES (1, 'WARRIOR', '1', 'true')");
    st.executeUpdate(
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " BindType TEXT, InventoryTab TEXT)");
    st.executeUpdate(
        "INSERT OR IGNORE INTO ItemInfo(row_id, Id, BindType, InventoryTab) VALUES"
            + " (10, 'Equip_Blade_01', 'NONE', 'EQUIPMENT'),"
            + " (11, 'Equip_Guard_01', 'NONE', 'EQUIPMENT')");
    st.executeUpdate("CREATE TABLE IF NOT EXISTS character_progress(character_id INTEGER PRIMARY KEY, tutorial_end_at TEXT)");
    st.executeUpdate("CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL UNIQUE, source TEXT NOT NULL)");
    st.executeUpdate("CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY, slot_count INTEGER NOT NULL, source TEXT NOT NULL)");
    st.executeUpdate("INSERT OR IGNORE INTO role_protocol_equipment_group VALUES(0,22,'test'),(1,15,'test'),(2,15,'test'),(3,20,'test')");
    st.executeUpdate("CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id,tab,slot))");
    st.executeUpdate("CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id,tab,slot))");
    st.executeUpdate("CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER NOT NULL, selector INTEGER NOT NULL, hidden INTEGER NOT NULL, PRIMARY KEY(character_id,selector))");
    st.executeUpdate("CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER NOT NULL, part_type TEXT NOT NULL, mesh_index INTEGER NOT NULL, color1_index INTEGER NOT NULL, color2_index INTEGER NOT NULL, source TEXT NOT NULL, PRIMARY KEY(character_id,part_type))");
    st.executeUpdate("CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER PRIMARY KEY, skin_index INTEGER NOT NULL, source TEXT NOT NULL)");
    st.executeUpdate("CREATE TABLE IF NOT EXISTS role_protocol_default(scope TEXT NOT NULL, field_path TEXT NOT NULL, value_type TEXT NOT NULL, value TEXT NOT NULL, source TEXT NOT NULL, PRIMARY KEY(scope,field_path))");
    st.executeUpdate("CREATE TABLE IF NOT EXISTS character_protocol_value(character_id INTEGER NOT NULL, scope TEXT NOT NULL, field_path TEXT NOT NULL, value_type TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(character_id,scope,field_path))");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void setDeleteAt(Database db, String login, String name, String value) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE game_character SET delete_at = ? WHERE name = ? "
                + "AND account_id = (SELECT id FROM account WHERE login = ?)")) {
      ps.setString(1, value);
      ps.setString(2, name);
      ps.setString(3, login);
      ps.executeUpdate();
    }
  }

  private static String rawDeleteAt(Database db, String login, String name) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT ch.delete_at FROM game_character ch JOIN account a ON a.id = ch.account_id "
                + "WHERE a.login = ? AND ch.name = ?")) {
      ps.setString(1, login);
      ps.setString(2, name);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            int totalLen = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE();
            int opcode = buf.readUnsignedShortLE();
            byte[] body = new byte[Math.min(Math.max(0, totalLen - 6), buf.readableBytes())];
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

  private static boolean hasReplyCode(List<Packet> packets, int opcode, int expectedResult) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode && packet.body().length >= 4
          && RoleSelection.readU32(packet.body(), 0) == expectedResult) {
        return true;
      }
    }
    return false;
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}

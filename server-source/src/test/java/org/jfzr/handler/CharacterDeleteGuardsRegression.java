/* 【模块职责】验证选角、删角、恢复与建角入口对删除冷静期及已到期角色的门禁与惰性清理。
 * 【上游入口与下游输出】在临时隔离 SQLite 库上通过 GameContext 与 GameHandler 直接调用包内入口。
 * 【线程模型与不变量】仅使用临时库与 EmbeddedChannel，不触碰真实存档或网络监听端口。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展删除状态机门禁时同步补充正反场景断言并保持零残留。
 */

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayOutputStream;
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
import org.jfzr.game.GameContext;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import java.sql.SQLException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class CharacterDeleteGuardsRegression {
  private static final int OP_CREATE_REPLY = 1230;
  private static final int OP_DELETE_REPLY = 43570;
  private static final int OP_RESTORE_REPLY = 11629;

  private CharacterDeleteGuardsRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("character-delete-guards-");
    Path dbPath = workDir.resolve("guards.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    try (GameContext ctx = openMinimalContext(ServerConfig.load())) {
      GameHandler game = new GameHandler(ctx);
      verifySelectionAndLifecycleGuards(ctx, game);
      verifyLazyPurgeInCreationAndRoleList(ctx, game);
      verifyCreateClassValidation(ctx, game);
      verifyCrossAccountActiveNameUniqueness(ctx, game);
      verifyConcurrentCrossAccountCreationRace(ctx);
      verifyDeleteEscrowGuardAndPurgeFlow(ctx, game);
      System.out.println(
          "CHARACTER_DELETE_GUARDS_OK: select-pending, select-expired, delete-expired, restore-expired, create-purge, rolelist-purge, create-class-validation, cross-account-unique-name, concurrent-create-race, escrow-guard-and-mail-purge");
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(workDir);
    }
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
        seedClassInfoFixture(schema);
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

  private static void verifySelectionAndLifecycleGuards(GameContext ctx, GameHandler game)
      throws Exception {
    String login = "guard_acc";
    long accountId = ctx.accounts().findOrCreate(login, "").id();
    CharacterDao dao = ctx.characters();
    dao.create(accountId, 0, "PendingHero", 1);
    dao.create(accountId, 1, "ExpiredHero", 1);
    String future = LocalDateTime.now().plusHours(48).toString();
    String past = LocalDateTime.now().minusHours(2).toString();
    setDeleteAt(ctx.database(), login, "PendingHero", future);
    setDeleteAt(ctx.database(), login, "ExpiredHero", past);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("guard-session", channel, Stage.GAME);
      session.account(login);
      session.accountId(accountId);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);

      // 1. SelectPlayer must reject DELETE_PENDING and DELETE_EXPIRED without selecting character
      RoleSelection.onSelectPlayer(game, session, new Packet(0, wstrPacket("PendingHero")));
      require(session.characterId() == -1, "DELETE_PENDING character must not be selected");

      RoleSelection.onSelectPlayer(game, session, new Packet(0, wstrPacket("ExpiredHero")));
      require(session.characterId() == -1, "DELETE_EXPIRED character must not be selected");

      // 2. DeletePlayer on DELETE_EXPIRED must reply NG (result=1) and preserve past delete_at
      drainPackets(channel);
      CharacterLifecycle.onDeletePlayer(game, session, new Packet(0, wstrPacket("ExpiredHero")));
      List<Packet> deleteReplies = drainPackets(channel);
      require(
          hasReplyCode(deleteReplies, OP_DELETE_REPLY, 1),
          "DeletePlayer on expired character must reply NG (1)");
      require(
          past.equals(rawDeleteAt(ctx.database(), login, "ExpiredHero")),
          "DeletePlayer on expired character must not extend delete_at");

      // 3. RestorePlayer on DELETE_EXPIRED must reply NG (result=1) and keep delete_at unchanged
      drainPackets(channel);
      CharacterLifecycle.onRestorePlayer(game, session, new Packet(0, wstrPacket("ExpiredHero")));
      List<Packet> restoreReplies = drainPackets(channel);
      require(
          hasReplyCode(restoreReplies, OP_RESTORE_REPLY, 1),
          "RestorePlayer on expired character must reply NG (1)");
      require(
          past.equals(rawDeleteAt(ctx.database(), login, "ExpiredHero")),
          "RestorePlayer on expired character must not clear delete_at");
      require(
          restoreReplies.size() == 1,
          "RestorePlayer on expired character must not push role list");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLazyPurgeInCreationAndRoleList(GameContext ctx, GameHandler game)
      throws Exception {
    String createLogin = "full_expired_create";
    long createAccId = ctx.accounts().findOrCreate(createLogin, "").id();
    CharacterDao dao = ctx.characters();
    String past = LocalDateTime.now().minusHours(5).toString();
    for (int slot = 0; slot < CharacterDao.MAX_ROLE_PER_ACCOUNT; slot++) {
      String name = "OldChar" + slot;
      dao.create(createAccId, slot, name, 1);
      setDeleteAt(ctx.database(), createLogin, name, past);
    }
    require(dao.nextFreeSlot(createLogin) == -1, "all 8 slots must be occupied before purge");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("create-purge-session", channel, Stage.GAME);
      session.account(createLogin);
      session.accountId(createAccId);

      int slot = CharacterLifecycle.availableCreationSlot(game, session, createLogin, "OldChar0", 1);
      require(slot == 0, "availableCreationSlot must lazily purge expired rows and return slot 0, got " + slot);
      require(dao.listByLogin(createLogin).isEmpty(), "all 8 expired rows must be physically purged");
    } finally {
      channel.finishAndReleaseAll();
    }

    String listLogin = "expired_rolelist_acc";
    long listAccId = ctx.accounts().findOrCreate(listLogin, "").id();
    dao.create(listAccId, 0, "PurgeMe", 1);
    setDeleteAt(ctx.database(), listLogin, "PurgeMe", past);

    EmbeddedChannel listChannel = new EmbeddedChannel();
    try {
      Session session = new Session("list-purge-session", listChannel, Stage.GAME);
      session.account(listLogin);
      session.accountId(listAccId);
      SessionGatewayRouter.pushRoleList(game, session, listLogin);
      require(
          dao.findByName(listLogin, "PurgeMe") == null,
          "pushRoleList must lazily purge expired characters");
      require(
          dao.nextFreeSlot(listLogin) == 0,
          "pushRoleList must reclaim slot 0 after purging expired character");
    } finally {
      listChannel.finishAndReleaseAll();
    }
  }

  private static void seedClassInfoFixture(java.sql.Statement schema) throws Exception {
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, IsCreateableClass TEXT)");
    schema.executeUpdate(
        "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, IsCreateableClass) VALUES "
            + "(1, 'WARRIOR', '1', 'true'),"
            + "(2, 'BERSERKER', '2', 'false'),"
            + "(3, 'SHADOW_MAGE', '3', '0'),"
            + "(25, 'F_SCYTHE_00', '25', '1')");
  }

  private static void verifyCreateClassValidation(GameContext ctx, GameHandler game)
      throws Exception {
    String login = "create_class_guard_acc";
    long accountId = ctx.accounts().findOrCreate(login, "").id();
    CharacterDao dao = ctx.characters();
    byte[] expectedNg = CreateReplyBuilder.buildNg(6);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("create-class-guard", channel, Stage.GAME);
      session.account(login);
      session.accountId(accountId);

      assertCreateRejected(game, session, channel, dao, login, "GhostClass", 29, expectedNg);
      assertCreateRejected(game, session, channel, dao, login, "EarlyPromoted", 2, expectedNg);
      assertCreateRejected(game, session, channel, dao, login, "ZeroFlagClass", 3, expectedNg);

      drainPackets(channel);
      int warriorSlot = CharacterLifecycle.availableCreationSlot(game, session, login, "BaseWarrior", 1);
      require(warriorSlot == 0, "creatable base class (true) must be accepted, got " + warriorSlot);
      int sideClassSlot = CharacterLifecycle.availableCreationSlot(game, session, login, "SideScythe", 25);
      require(sideClassSlot == 0, "creatable base class (1) must be accepted, got " + sideClassSlot);
      require(drainPackets(channel).isEmpty(), "valid base classes must not emit NG replies");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertCreateRejected(
      GameHandler game,
      Session session,
      EmbeddedChannel channel,
      CharacterDao dao,
      String login,
      String name,
      int classType,
      byte[] expectedNg) {
    drainPackets(channel);
    CharacterLifecycle.onCreatePlayer(game, session, new Packet(0, buildCreatePacketBody(name, classType)));
    List<Packet> replies = drainPackets(channel);
    require(
        replies.size() == 1
            && replies.get(0).opcode() == OP_CREATE_REPLY
            && Arrays.equals(replies.get(0).body(), expectedNg),
        "invalid classType=" + classType + " must reply with CreateReplyBuilder.buildNg(6)");
    require(
        dao.findByName(login, name) == null && dao.listByLogin(login).isEmpty(),
        "rejected classType=" + classType + " must not persist to game_character");
  }

  private static byte[] buildCreatePacketBody(String name, int classType) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(64);
    out.writeBytes(RoleListBuilder.wstr(name));
    CharacterLifecycle.writeU32(out, 0);
    CharacterLifecycle.writeU32(out, classType);
    writeU16(out, OpcodeHash.hash16("CustomizingData"));
    writeU16(out, OpcodeHash.hash16("Apple::CustomizingData"));
    writeU16(out, OpcodeHash.hash16("CustomizingPartDatas"));
    writeU16(out, 14652);
    CharacterLifecycle.writeU32(out, 0);
    CharacterLifecycle.writeU32(out, 0);
    return out.toByteArray();
  }

  private static void writeU16(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >>> 8) & 0xFF);
  }

  private static byte[] wstrPacket(String value) {
    return RoleListBuilder.wstr(value);
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            int totalLen = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE(); // flags
            int opcode = buf.readUnsignedShortLE();
            int bodyLen = Math.min(Math.max(0, totalLen - 6), buf.readableBytes());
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

  private static boolean hasReplyCode(List<Packet> packets, int opcode, int expectedResult) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode && packet.body().length >= 4) {
        int result = RoleSelection.readU32(packet.body(), 0);
        if (result == expectedResult) {
          return true;
        }
      }
    }
    return false;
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

  private static String rawDeleteAt(Database db, String login, String name) throws Exception {
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT ch.delete_at FROM game_character ch JOIN account a ON a.id = ch.account_id "
                    + "WHERE a.login = ? AND ch.name = ?")) {
      ps.setString(1, login);
      ps.setString(2, name);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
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

  private static void verifyCrossAccountActiveNameUniqueness(GameContext ctx, GameHandler game)
      throws Exception {
    String loginA = "dup_acc_a";
    String loginB = "dup_acc_b";
    String loginC = "dup_acc_c";
    long accAId = ctx.accounts().findOrCreate(loginA, "").id();
    long accBId = ctx.accounts().findOrCreate(loginB, "").id();
    long accCId = ctx.accounts().findOrCreate(loginC, "").id();
    CharacterDao dao = ctx.characters();

    CharacterDao.Character heroA = dao.create(loginA, 0, "SharedHero", 1, 1, null, null);
    require(heroA != null, "account A must create SharedHero");
    require(dao.nameExists("SharedHero"), "global nameExists must see active SharedHero");
    require(dao.nameExists(loginB, "SharedHero"), "2-arg nameExists must see other account active SharedHero");

    EmbeddedChannel chB = new EmbeddedChannel();
    EmbeddedChannel chA = new EmbeddedChannel();
    try {
      Session sessionB = new Session("dup-b-session", chB, Stage.GAME);
      sessionB.account(loginB);
      sessionB.accountId(accBId);
      int slotB = CharacterLifecycle.availableCreationSlot(game, sessionB, loginB, "SharedHero", 1);
      require(slotB == -1, "account B availableCreationSlot must reject duplicate active name");
      List<Packet> createReplies = drainPackets(chB);
      require(
          hasExactPayload(createReplies, OP_CREATE_REPLY, CreateReplyBuilder.buildNg(6)),
          "account B duplicate name must reply OP_CREATE_REPLY with buildNg(6)");

      require(
          dao.create(accBId, 0, "SharedHero", 1) == null,
          "CharacterDao.create(long) must reject cross-account duplicate active name");
      require(
          dao.create(loginB, 0, "SharedHero", 1, 1, null, null) == null,
          "CharacterDao.create(login) must reject cross-account duplicate active name");
      require(
          countActiveByName(ctx.database(), "SharedHero") == 1,
          "active SharedHero row count must remain 1");
      assertRawDuplicateActiveInsertFails(ctx.database(), accBId, "SharedHero");

      // Account A enters 72h delete cooldown -> Account B can create SharedHero -> Account A restore must fail cleanly
      require(dao.markDeleted(loginA, "SharedHero"), "account A markDeleted must succeed");
      require(!dao.nameExists("SharedHero"), "pending-delete character must not block active nameExists");
      CharacterDao.Character heroB = dao.create(loginB, 0, "SharedHero", 1, 1, null, null);
      require(heroB != null, "account B must be able to create SharedHero while A is pending delete");
      require(countActiveByName(ctx.database(), "SharedHero") == 1, "active SharedHero count must stay 1");

      Session sessionA = new Session("dup-a-session", chA, Stage.GAME);
      sessionA.account(loginA);
      sessionA.accountId(accAId);
      drainPackets(chA);
      CharacterLifecycle.onRestorePlayer(game, sessionA, new Packet(0, wstrPacket("SharedHero")));
      List<Packet> restoreConflictReplies = drainPackets(chA);
      require(
          hasReplyCode(restoreConflictReplies, OP_RESTORE_REPLY, 1),
          "RestorePlayer with active name conflict must reply NG (1)");
      require(
          restoreConflictReplies.size() == 1,
          "RestorePlayer with active name conflict must not push role list");
      require(
          rawDeleteAt(ctx.database(), loginA, "SharedHero") != null,
          "conflicted restore must keep account A delete_at intact");

      // After account B expires and is purged, account A can restore; after A expires and is purged, account C can create
      String past = LocalDateTime.now().minusHours(2).toString();
      setDeleteAt(ctx.database(), loginB, "SharedHero", past);
      require(dao.purgeExpiredByLogin(loginB) == 1, "expired account B character must be purged");
      require(
          dao.restore(loginA, "SharedHero"),
          "CharacterDao.restore must succeed once conflicting active character is purged");
      require(
          rawDeleteAt(ctx.database(), loginA, "SharedHero") == null
              && countActiveByName(ctx.database(), "SharedHero") == 1,
          "restored account A character must be the single active SharedHero");

      setDeleteAt(ctx.database(), loginA, "SharedHero", past);
      require(dao.purgeExpiredByLogin(loginA) == 1, "expired account A character must be purged");
      CharacterDao.Character heroC = dao.create(accCId, 0, "SharedHero", 1);
      require(heroC != null && countActiveByName(ctx.database(), "SharedHero") == 1,
          "account C must be able to reuse SharedHero after full purge");
    } finally {
      chB.finishAndReleaseAll();
      chA.finishAndReleaseAll();
    }
  }

  private static void verifyConcurrentCrossAccountCreationRace(GameContext ctx) throws Exception {
    int threads = 6;
    String[] logins = new String[threads];
    for (int i = 0; i < threads; i++) {
      logins[i] = "race_acc_" + i;
      ctx.accounts().findOrCreate(logins[i], "");
    }
    CharacterDao dao = ctx.characters();
    CyclicBarrier barrier = new CyclicBarrier(threads);
    AtomicInteger successes = new AtomicInteger();
    AtomicReference<Throwable> unexpected = new AtomicReference<>();
    Thread[] workers = new Thread[threads];
    for (int i = 0; i < threads; i++) {
      final String login = logins[i];
      workers[i] =
          new Thread(
              () -> {
                try {
                  barrier.await();
                  CharacterDao.Character created =
                      dao.create(login, 0, "RaceHero", 1, 1, null, null);
                  if (created != null) {
                    successes.incrementAndGet();
                  }
                } catch (Throwable failure) {
                  unexpected.compareAndSet(null, failure);
                }
              });
      workers[i].start();
    }
    for (Thread worker : workers) {
      worker.join(10_000L);
      require(!worker.isAlive(), "concurrent creation worker timed out");
    }
    if (unexpected.get() != null) {
      throw new AssertionError("concurrent creation threw unexpected error", unexpected.get());
    }
    require(successes.get() == 1, "exactly 1 concurrent creation must succeed, got " + successes.get());
    require(
        countActiveByName(ctx.database(), "RaceHero") == 1,
        "concurrent creation must leave exactly 1 active RaceHero row");
  }

  private static boolean hasExactPayload(List<Packet> packets, int opcode, byte[] expected) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode && Arrays.equals(packet.body(), expected)) {
        return true;
      }
    }
    return false;
  }

  private static int countActiveByName(Database db, String name) throws Exception {
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM game_character WHERE name = ? AND delete_at IS NULL")) {
      ps.setString(1, name);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void assertRawDuplicateActiveInsertFails(Database db, long accountId, String name)
      throws Exception {
    boolean rejected = false;
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character(account_id, slot_index, name) VALUES(?, 0, ?)")) {
      ps.setLong(1, accountId);
      ps.setString(2, name);
      ps.executeUpdate();
    } catch (SQLException expected) {
      rejected = true;
    }
    require(rejected, "idx_character_active_name must reject raw duplicate active insert");
  }

  private static void verifyDeleteEscrowGuardAndPurgeFlow(GameContext ctx, GameHandler game)
      throws Exception {
    Database db = ctx.database();
    CharacterDao dao = ctx.characters();
    var mailSvc = new org.jfzr.economy.MailService(db);
    var waveDao = new org.jfzr.data.dao.P12WaveStateDao(db);
    try (var conn = db.open(); var st = conn.createStatement()) {
      waveDao.ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "PRIMARY KEY(owner,source_key))");
    }

    String aliceLogin = "escrow_alice";
    String bobLogin = "escrow_bob";
    String bobMultiLogin = "escrow_bob_multi";
    long aliceAccId = ctx.accounts().findOrCreate(aliceLogin, "").id();
    long bobAccId = ctx.accounts().findOrCreate(bobLogin, "").id();
    long bobMultiAccId = ctx.accounts().findOrCreate(bobMultiLogin, "").id();
    CharacterDao.Character alice = dao.create(aliceAccId, 0, "EscrowAlice", 1);
    CharacterDao.Character bob = dao.create(bobAccId, 0, "EscrowBob", 1);
    CharacterDao.Character bobMulti = dao.create(bobMultiAccId, 0, "EscrowBobMulti", 1);
    CharacterDao.Character bobAlt = dao.create(bobMultiAccId, 1, "EscrowBobAlt", 1);
    require(
        alice != null && bob != null && bobMulti != null && bobAlt != null,
        "seed escrow characters failed");
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET gold = 1000 WHERE id = " + alice.id());
    }
    mailSvc.sendMail(alice.id(), "EscrowBob", "OneGoldDos", "1g", 1L, 0L, 0L, List.of());
    mailSvc.sendMail(alice.id(), "EscrowBobMulti", "OneGoldDos2", "1g", 1L, 0L, 0L, List.of());

    EmbeddedChannel bobChannel = new EmbeddedChannel();
    try {
      Session bobSession = new Session("escrow-bob-session", bobChannel, Stage.GAME);
      bobSession.account(bobLogin);
      bobSession.accountId(bobAccId);
      ctx.sessions().add(bobSession);
      ctx.sessions().claimAccountOwnership(bobSession);

      // 1. DeletePlayer on character holding unclaimed 1-gold mail replies NG (result=1) and keeps delete_at NULL
      drainPackets(bobChannel);
      CharacterLifecycle.onDeletePlayer(game, bobSession, new Packet(0, wstrPacket("EscrowBob")));
      List<Packet> replies = drainPackets(bobChannel);
      require(
          hasReplyCode(replies, OP_DELETE_REPLY, 1),
          "DeletePlayer with unclaimed mail must reply NG (1)");
      require(
          replies.size() == 1,
          "Rejected DeletePlayer must not push role list");
      require(
          rawDeleteAt(db, bobLogin, "EscrowBob") == null,
          "Rejected DeletePlayer must keep delete_at NULL");

      // 2. Expired Bob with 1-gold mail: pushRoleList must not throw, purges Bob, returns 1g to Alice
      String past = LocalDateTime.now().minusHours(2).toString();
      setDeleteAt(db, bobLogin, "EscrowBob", past);
      drainPackets(bobChannel);
      SessionGatewayRouter.pushRoleList(game, bobSession, bobLogin);
      require(dao.findByName(bobLogin, "EscrowBob") == null, "pushRoleList must purge expired Bob after mail return");
      require(dao.nextFreeSlot(bobLogin) == 0, "pushRoleList must free slot 0 after purging Bob");

      // 2b. Multi-role account: expired BobMulti purged while surviving BobAlt stays intact
      setDeleteAt(db, bobMultiLogin, "EscrowBobMulti", past);
      require(dao.purgeExpiredByLogin(bobMultiLogin) == 1, "purgeExpiredByLogin must purge BobMulti");
      require(dao.findByName(bobMultiLogin, "EscrowBobMulti") == null, "BobMulti must be physically deleted");
      require(dao.findByName(bobMultiLogin, "EscrowBobAlt") != null, "surviving BobAlt must be retained");
      var aliceReturn = mailSvc.listDetailed(alice.id());
      require(
          aliceReturn.size() == 2
              && aliceReturn.stream().allMatch(m -> "MAIL_RETURN".equals(m.mailKind())),
          "Alice must receive 2 MAIL_RETURN messages after Bob and BobMulti purge");

      // 3. Expired role with active p12_trade_escrow: pushRoleList skips purge, hides role, selection rejects;
      // once settled, next pushRoleList purges it and frees slot 0
      CharacterDao.Character skipRole = dao.create(bobAccId, 0, "EscrowSkip", 1);
      require(skipRole != null, "seed EscrowSkip failed");
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate(
            "INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,gold_a,gold_b,dia_a,dia_b,"
                + "items_a,items_b,state,updated_at) VALUES('p12-handler-skip',"
                + skipRole.id() + "," + alice.id() + ",50,0,0,0,'','','OPEN',1000)");
      }
      setDeleteAt(db, bobLogin, "EscrowSkip", past);
      SessionGatewayRouter.pushRoleList(game, bobSession, bobLogin);
      require(
          dao.findByName(bobLogin, "EscrowSkip") != null,
          "pushRoleList must skip purging expired character with active non-mail escrow");
      RoleSelection.onSelectPlayer(game, bobSession, new Packet(0, wstrPacket("EscrowSkip")));
      require(
          bobSession.characterId() == -1,
          "skipped expired character must still be rejected by SelectPlayer");

      try (var conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate(
            "UPDATE p12_trade_escrow SET state='COMMITTED' WHERE trade_id='p12-handler-skip'");
      }
      SessionGatewayRouter.pushRoleList(game, bobSession, bobLogin);
      require(
          dao.findByName(bobLogin, "EscrowSkip") == null && dao.nextFreeSlot(bobLogin) == 0,
          "pushRoleList must purge expired character once non-mail escrow settles");
    } finally {
      bobChannel.finishAndReleaseAll();
    }
  }
}

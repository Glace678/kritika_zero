// 【职责】验证 QuestAuxiliaryDao 永久攻击力发奖账本、称号有效期保护、缺组称号容错及 QuestAuxiliarySync 并发与切角重置。
// 【上下游】使用隔离临时 SQLite 数据库、GameContext 与 EmbeddedChannel 直接验证 DAO 与协议同步链路。
// 【不变量】同任务跨周期不叠加永久攻击力；永久或更长称号期限不被降级；坏称号不阻断其余下发；切角/清理后重发 0x23B5 与 0x2465。
// 【复核】编译运行 QuestAuxiliaryLedgerAndSyncRegression，确认 4 项核心断言及多线程并发测试全通过。
package org.jfzr.data.dao;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.protocol.QuestAuxiliarySync;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class QuestAuxiliaryLedgerAndSyncRegression {
  private static final int OP_ACTIVE_TITLE = 0x23B5;
  private static final int OP_EQUIP_UNLOCK = 0xF35E;
  private static final int OP_TIER_ATTACK_POWER = 0x2465;

  private QuestAuxiliaryLedgerAndSyncRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("quest-aux-ledger-sync-");
    Path dbPath = dir.resolve("test.db");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (!Files.isDirectory(resourceRoot)) {
      resourceRoot = dir;
    }
    var config = buildConfig(dbPath, resourceRoot.toString());
    var db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedSchema(db);
      verifyRepeatTierAttackPowerLedger(db);
      verifyTitleExpiryProtection(db);
      ctx = constructContext(config, db);
      verifyFaultTolerantTitlesAndSync(db, ctx);
      verifySyncClearResetAndConcurrency(ctx);
      System.out.println("PASS QuestAuxiliaryLedgerAndSyncRegression (4/4 scenarios)");
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteDir(dir);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " title_id TEXT NOT NULL, source_quest TEXT NOT NULL, UNIQUE(character_id, title_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
              + "character_id INTEGER NOT NULL, status_key TEXT NOT NULL,"
              + " value INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock("
              + "character_id INTEGER NOT NULL, equip_part TEXT NOT NULL,"
              + " source_quest TEXT NOT NULL, PRIMARY KEY(character_id, equip_part))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition("
              + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS TitleSubGroupInfo("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, TitleList TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS TitleGroupInfo("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, TitleSubGroupList TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_equip_part_enum("
              + "name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL, source TEXT NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO quest_equip_part_enum VALUES('DICE',19,'test'),('BELT',20,'test')");
      st.execute(
          "INSERT OR REPLACE INTO TitleSubGroupInfo(Id,TitleList,src_file) "
              + "VALUES('SUB_VALID','Title_Valid|Title_Perm|Title_Timed','Title/TitleSubGroupInfo_CN.xml')");
      st.execute(
          "INSERT OR REPLACE INTO TitleGroupInfo(Id,TitleSubGroupList,src_file) "
              + "VALUES('GRP_VALID','SUB_VALID','Title/TitleGroupInfo_CN.xml')");
      st.execute(
          "INSERT OR REPLACE INTO quest_title_definition VALUES"
              + "('Title_Valid','<Title><Status><item type=\"pair\"><key value=\"Atk\"/><value value=\"10\"/></item></Status></Title>'),"
              + "('Title_NoGroup','<Title><Status><item type=\"pair\"><key value=\"Atk\"/><value value=\"5\"/></item></Status></Title>'),"
              + "('Title_Perm','<Title><EventOptionList><item value=\"EV_PERM\"/></EventOptionList></Title>'),"
              + "('Title_Timed','<Title><PeriodOption><Seconds value=\"7200\"/></PeriodOption></Title>')");
      st.execute(
          "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(1,'tester','hash')");
      st.execute(
          "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level) "
              + "VALUES(1,1,0,'HeroOne',1,60)");
    }
  }

  private static void grantInTxn(Database db, long charId, String questId, String rewardXml)
      throws Exception {
    QuestRulesDao.Value parsed = QuestRulesDao.parse(rewardXml);
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      QuestAuxiliaryDao.grant(conn, charId, questId, parsed);
      tx.commit();
    }
  }

  private static void verifyRepeatTierAttackPowerLedger(Database db) throws Exception {
    long charId = 101L;
    String repeatReward = "<item><TierAttackPower value=\"100\"/></item>";
    // Cycle 1 and Cycle 2 of the same REPEAT quest must only credit once.
    grantInTxn(db, charId, "Q_REPEAT_100", repeatReward);
    grantInTxn(db, charId, "Q_REPEAT_100", repeatReward);

    QuestAuxiliaryDao dao = new QuestAuxiliaryDao(db);
    long actual = dao.statuses(charId).getOrDefault("TierAttackPower", 0L);
    check(actual == 100L, "REPEAT quest across 2 cycles must stay 100, got " + actual);

    // Distinct quest still accumulates, and re-running Q_REPEAT_100 near Integer.MAX_VALUE does not overflow.
    grantInTxn(db, charId, "Q_CAP_FILL", "<item><TierAttackPower value=\"2147483547\"/></item>");
    check(
        dao.statuses(charId).getOrDefault("TierAttackPower", 0L) == Integer.MAX_VALUE,
        "distinct quest should reach Integer.MAX_VALUE");
    grantInTxn(db, charId, "Q_REPEAT_100", repeatReward);
    check(
        dao.statuses(charId).getOrDefault("TierAttackPower", 0L) == Integer.MAX_VALUE,
        "re-running already-granted quest at cap must succeed without overflow");

    boolean overflowed = false;
    try {
      grantInTxn(db, charId, "Q_NEW_OVERFLOW", "<item><TierAttackPower value=\"1\"/></item>");
    } catch (IllegalStateException expected) {
      overflowed = expected.getMessage().contains("exceeds native range");
    }
    check(overflowed, "new quest exceeding Integer.MAX_VALUE must throw and roll back");
    System.out.println("PASS [1/4] TierAttackPower ledger deduplication and cap protection");
  }

  private static void verifyTitleExpiryProtection(Database db) throws Exception {
    long charId = 202L;
    QuestAuxiliaryDao dao = new QuestAuxiliaryDao(db);
    long now = System.currentTimeMillis() / 1000L;

    // Case A: Permanent title (expires_at = 0) must not be downgraded by a timed grant.
    grantInTxn(db, charId, "Q_PERM_1", "<item><Title value=\"Title_Perm\"/></item>");
    check(dao.titleMeta(charId, "Title_Perm").expiresAt() == 0L, "initial permanent expiresAt must be 0");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "UPDATE quest_title_definition SET definition_xml="
              + "'<Title><PeriodOption><Seconds value=\"300\"/></PeriodOption></Title>' "
              + "WHERE title_id='Title_Perm'");
    }
    grantInTxn(db, charId, "Q_PERM_2", "<item><Title value=\"Title_Perm\"/></item>");
    QuestAuxiliaryDao.TitleMeta permMeta = dao.titleMeta(charId, "Title_Perm");
    check(permMeta.expiresAt() == 0L, "permanent title must never downgrade, got " + permMeta.expiresAt());
    check(
        permMeta.eventOptions().equals(List.of("EV_PERM")),
        "existing event_options must be preserved when re-granted without events");

    // Case B: Timed title with longer expiry must not be shortened by a shorter timed grant.
    long farFuture = now + 86_400L;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "UPDATE quest_title_definition SET definition_xml="
              + "'<Title><PeriodOption value=\"" + farFuture + "\"/></Title>' "
              + "WHERE title_id='Title_Timed'");
    }
    grantInTxn(db, charId, "Q_TIMED_1", "<item><Title value=\"Title_Timed\"/></item>");
    check(dao.titleMeta(charId, "Title_Timed").expiresAt() == farFuture, "initial far expiry must be stored");

    long shorter = now + 600L;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "UPDATE quest_title_definition SET definition_xml="
              + "'<Title><PeriodOption value=\"" + shorter + "\"/></Title>' "
              + "WHERE title_id='Title_Timed'");
    }
    grantInTxn(db, charId, "Q_TIMED_2", "<item><Title value=\"Title_Timed\"/></item>");
    long afterShort = dao.titleMeta(charId, "Title_Timed").expiresAt();
    check(afterShort == farFuture, "longer expiry must not be shortened: expected " + farFuture + ", got " + afterShort);

    // Case C: Timed title upgraded to permanent (expires_at = 0).
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "UPDATE quest_title_definition SET definition_xml='<Title/>' WHERE title_id='Title_Timed'");
    }
    grantInTxn(db, charId, "Q_TIMED_3", "<item><Title value=\"Title_Timed\"/></item>");
    check(dao.titleMeta(charId, "Title_Timed").expiresAt() == 0L, "timed title must upgrade to permanent (0)");
    System.out.println("PASS [2/4] Title expires_at permanent-priority and monotonic merge");
  }

  private static void verifyFaultTolerantTitlesAndSync(Database db, GameContext ctx)
      throws Exception {
    long charId = 1L;
    // Grant 1 group-unmapped title, 1 valid title, 1 equip unlock, and TierAttackPower=100.
    grantInTxn(db, charId, "Q_BAD_TITLE", "<item><Title value=\"Title_NoGroup\"/></item>");
    grantInTxn(
        db,
        charId,
        "Q_GOOD_ALL",
        "<item><Title value=\"Title_Valid\"/><TierAttackPower value=\"100\"/>"
            + "<UnlockBasicEquipSlots type=\"array\"><item type=\"wstring\" value=\"DICE\"/></UnlockBasicEquipSlots>"
            + "</item>");

    QuestAuxiliaryDao dao = new QuestAuxiliaryDao(db);
    List<QuestAuxiliaryDao.Title> titles = dao.titles(charId, "");
    check(titles.size() == 1, "expected 1 valid title after skipping unmapped title, got " + titles.size());
    check("Title_Valid".equals(titles.get(0).id()), "expected Title_Valid, got " + titles.get(0).id());

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = boundSession(channel, charId);
      QuestAuxiliarySync.clear(session);
      QuestAuxiliarySync.publish(ctx, session);
      List<Integer> opcodes = drainOpcodes(channel);
      check(opcodes.contains(OP_ACTIVE_TITLE), "expected 0x23B5 title packet, got " + opcodes);
      check(opcodes.contains(OP_EQUIP_UNLOCK), "expected 0xF35E equip unlock packet, got " + opcodes);
      check(opcodes.contains(OP_TIER_ATTACK_POWER), "expected 0x2465 TierAttackPower packet, got " + opcodes);
    } finally {
      channel.finishAndReleaseAll();
    }
    System.out.println("PASS [3/4] Fault-tolerant title loading and complete auxiliary publish");
  }

  private static void verifySyncClearResetAndConcurrency(GameContext ctx) throws Exception {
    long charId = 1L;
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = boundSession(channel, charId);
      QuestAuxiliarySync.clear(session);

      // First publish sends 0x23B5 and 0x2465.
      QuestAuxiliarySync.publish(ctx, session);
      List<Integer> first = drainOpcodes(channel);
      check(first.contains(OP_ACTIVE_TITLE) && first.contains(OP_TIER_ATTACK_POWER),
          "first publish must send 0x23B5 and 0x2465: " + first);

      // Second publish without clear is deduplicated.
      QuestAuxiliarySync.publish(ctx, session);
      List<Integer> second = drainOpcodes(channel);
      check(!second.contains(OP_ACTIVE_TITLE) && !second.contains(OP_TIER_ATTACK_POWER),
          "repeat publish without clear must not resend: " + second);

      // Explicit clear(session) causes 0x23B5 and 0x2465 to be re-sent.
      QuestAuxiliarySync.clear(session);
      QuestAuxiliarySync.publish(ctx, session);
      List<Integer> afterClear = drainOpcodes(channel);
      check(afterClear.contains(OP_ACTIVE_TITLE) && afterClear.contains(OP_TIER_ATTACK_POWER),
          "publish after QuestAuxiliarySync.clear must resend 0x23B5 and 0x2465: " + afterClear);

      // Simulating return-to-select (SessionSelectionSync.reset) + re-entering same character.
      SessionSelectionSync.reset(session);
      session.characterId((int) charId);
      QuestAuxiliarySync.publish(ctx, session);
      List<Integer> afterReset = drainOpcodes(channel);
      check(afterReset.contains(OP_ACTIVE_TITLE) && afterReset.contains(OP_TIER_ATTACK_POWER),
          "publish after SessionSelectionSync.reset must resend 0x23B5 and 0x2465: " + afterReset);

      // Multi-threaded concurrency stress: no ConcurrentModificationException.
      int threads = 8;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> futures = new ArrayList<>();
      try {
        for (int t = 0; t < threads; t++) {
          final int worker = t;
          futures.add(
              pool.submit(
                  () -> {
                    start.await();
                    for (int i = 0; i < 40; i++) {
                      if (worker == 0 && i % 5 == 0) {
                        QuestAuxiliarySync.clear(session);
                      }
                      QuestAuxiliarySync.publish(ctx, session);
                    }
                    return null;
                  }));
        }
        start.countDown();
        for (Future<?> future : futures) {
          future.get(30, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }
      drainOpcodes(channel);
    } finally {
      channel.finishAndReleaseAll();
    }
    System.out.println("PASS [4/4] QuestAuxiliarySync clear/reset re-publish and concurrency safety");
  }

  private static Session boundSession(EmbeddedChannel channel, long charId) {
    Session session = new Session("aux-sync-test", channel, Stage.GAME);
    session.account("tester");
    session.accountId(1L);
    session.characterId((int) charId);
    return session;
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

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int offset = 0; offset + 6 <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < 6 || length > bytes.length - offset) {
            break;
          }
          opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static void deleteDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}

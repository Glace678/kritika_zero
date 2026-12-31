/* 【模块职责】端到端验证 L003DefaultClassChangeService 单事务编排器、V1/V2 券寻址、满包与 SQL 异常回滚及 32 线程并发重放。
 * 【上游入口与下游输出】在隔离临时 SQLite 与 EmbeddedChannel 上驱动 L003ClassChangeEndpoint.defaultEndpoint() 全链路。
 * 【线程模型与不变量】32 线程并发严格 1 成功 31 拒单、零双重扣券、零 SQLite 死锁；失败与回滚严禁触发提交后推送。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L003 编排顺序、V1/V2 寻址或错误码后必须运行本测试并保持全部断言通过。
 */

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.expansion.l003.L003CharacterLockTable;
import org.jfzr.expansion.l003.L003ClassChangeCodec;
import org.jfzr.expansion.l003.L003ClassChangeCodec.WireSchemaVersion;
import org.jfzr.expansion.l003.L003ClassChangeEndpoint;
import org.jfzr.expansion.l003.L003DefaultClassChangeService;
import org.jfzr.expansion.l003.L003PostCommitSync;
import org.jfzr.expansion.l003.L003SafeZoneGate;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class L003SingleTxOrchestratorTest {
  private static final int CLASS_BERSERKER = 11;
  private static final int CLASS_DOOMBLADE = 12;
  private static final int TAB_EQUIP = 0;
  private static final int TAB_CONSUME = 1;
  private static final int TAB_AVATAR = 2;
  private static final long V2_SERIAL_64 = (3L << 32) | 0x00ABCDEFL;
  private static int checks = 0;

  private L003SingleTxOrchestratorTest() {}

  public static void main(String[] args) throws Exception {
    verifyDefaultEndpointBinding();
    Path dir = Files.createTempDirectory("l003-single-tx-e2e-");
    Path dbPath = dir.resolve("l003-e2e.sqlite");
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig config = buildConfig(dbPath, resDir);
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      seedFixture(db);
      try (GameContext ctx = createGameContext(config, db)) {
        verifyV1EndToEndAndAoi(ctx, db);
        verifyV2SerialIdFallbackAndOwnership(ctx, db);
        verifyInventoryFullRollback(ctx, db);
        verifyInjectedSqlRollback(ctx, db);
        verify32ThreadConcurrentReplay(ctx, db, 107, true, 0L);
        verify32ThreadConcurrentReplay(ctx, db, 108, false, (5L << 32) | 0x108L);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
    verifyReconnectPersistence(dbPath);
    System.out.println("L003SingleTxOrchestratorTest PASS (" + checks + " checks)");
  }

  private static void verifyDefaultEndpointBinding() {
    check(
        L003ClassChangeEndpoint.defaultService() instanceof L003DefaultClassChangeService,
        "defaultService is L003DefaultClassChangeService");
    L003ClassChangeEndpoint ep = L003ClassChangeEndpoint.defaultEndpoint();
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = new Session("default-bind-check", ch, Stage.GAME);
      s.characterId(999);
      Packet req = L003ClassChangeCodec.encodeC2sV1(0x259A, 1, 0, "DOOMBLADE");
      Packet reply = ep.handlePacket(null, s, req);
      check(reply.opcode() == 0x2724, "defaultEndpoint emits 0x2724");
      check(L003ClassChangeCodec.decodeResult(reply) != 0, "null context fails closed");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyV1EndToEndAndAoi(GameContext ctx, Database db) throws Exception {
    int cid = 101;
    spendInitialSkills(db, cid);
    var aoi = new SpatialAoiGrid.Scenes();
    var posStream =
        new VillagePositionStream(ctx.sessions(), ctx::sendPacket, System::currentTimeMillis, 100.0);
    var service =
        new L003DefaultClassChangeService(
            new L003CharacterLockTable(), 0L, new L003SafeZoneGate((c, n) -> false),
            null, aoi, posStream);
    L003ClassChangeEndpoint.bindDefaultService(service);
    EmbeddedChannel mainCh = new EmbeddedChannel();
    EmbeddedChannel peerCh = new EmbeddedChannel();
    Session main = null;
    Session peer = null;
    try {
      main = townSession(ctx, mainCh, "v1-main", cid, 5001, 10f, 10f);
      peer = townSession(ctx, peerCh, "v1-peer", 201, 5002, 12f, 10f);
      aoi.update(main);
      aoi.update(peer);
      drainOpcodes(mainCh);
      drainOpcodes(peerCh);

      Packet req = L003ClassChangeCodec.encodeC2sV1(0x259A, TAB_CONSUME, 2, "DOOMBLADE");
      Packet reply = L003ClassChangeEndpoint.defaultEndpoint().handlePacket(ctx, main, req);
      check(reply.opcode() == 0x2724, "V1 reply opcode 0x2724");
      check(L003ClassChangeCodec.decodeResult(reply) == 0, "V1 committed Result=0");
      check(readInt(db, "SELECT class_id FROM game_character WHERE id=?", cid) == CLASS_DOOMBLADE, "V1 class switched");
      check(readInt(db, "SELECT stack_count FROM character_inventory WHERE id=5101", 0) == 1, "V1 voucher debited once (2->1)");
      check(readSp(db, cid) == 30, "V1 SP refunded to 30");
      check(AwakeningProgressionDao.read(db, cid).awakeningPoints() == 10, "V1 AP refunded to 10");
      check(readInt(db, "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND skill_id LIKE 'BK_%'", cid) == 0, "V1 old skills stripped");
      check(readInt(db, "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND skill_id='RoleSkill_Dash'", cid) == 1, "V1 RoleSkill preserved");
      check(readInt(db, "SELECT COUNT(*) FROM character_equipment WHERE character_id=? AND slot='WEAPON'", cid) == 0, "V1 incompatible weapon unequipped");
      check(readInt(db, "SELECT COUNT(*) FROM character_equipment WHERE character_id=? AND slot='RING'", cid) == 1, "V1 compatible ring kept");
      check(readInt(db, "SELECT COUNT(*) FROM p3_worn WHERE character_id=?", cid) == 0, "V1 incompatible avatar unequipped");
      check(readInt(db, "SELECT equipped FROM character_inventory WHERE id=6101", 0) == 0, "V1 weapon moved to bag");
      check(readInt(db, "SELECT slot_index FROM character_inventory WHERE id=6101", 0) >= 0, "V1 weapon has non-negative bag slot");
      check(readInt(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id=6101", 0) == 1, "V1 weapon aux status preserved");
      check(readInt(db, "SELECT COUNT(*) FROM p3_dye WHERE instance=6102", 0) == 1, "V1 avatar dye preserved");
      check(readInt(db, "SELECT revision FROM p3_status_revision WHERE character_id=?", cid) > 5, "V1 p3_status_revision incremented");

      List<Integer> mainOps = drainOpcodes(mainCh);
      check(mainOps.contains(L003PostCommitSync.OP_PLAYER_INFO), "V1 pushed 0x2465");
      check(mainOps.contains(L003PostCommitSync.OP_SKILL_RESET), "V1 pushed 0xFE35");
      check(mainOps.contains(L003PostCommitSync.OP_SKILL_LEVEL), "V1 pushed 0x1AA5");
      check(mainOps.contains(L003PostCommitSync.OP_INVENTORY_UPDATE), "V1 pushed 0xED8C");
      List<Integer> peerOps = drainOpcodes(peerCh);
      check(peerOps.contains(L003PostCommitSync.OP_DESTROY_ACTORS), "V1 AOI pushed 0xF7C0");
      check(peerOps.contains(L003PostCommitSync.OP_POSITION_SYNC), "V1 AOI pushed 0x0F20");
    } finally {
      L003ClassChangeEndpoint.bindDefaultService(L003DefaultClassChangeService.shared());
      if (main != null) {
        ctx.sessions().remove(main);
      }
      if (peer != null) {
        ctx.sessions().remove(peer);
      }
      mainCh.finishAndReleaseAll();
      peerCh.finishAndReleaseAll();
    }
  }

  private static void verifyV2SerialIdFallbackAndOwnership(GameContext ctx, Database db)
      throws Exception {
    spendInitialSkills(db, 102);
    EmbeddedChannel ch102 = new EmbeddedChannel();
    EmbeddedChannel ch103 = new EmbeddedChannel();
    EmbeddedChannel ch104 = new EmbeddedChannel();
    Session s102 = null;
    Session s103 = null;
    Session s104 = null;
    try {
      L003ClassChangeEndpoint v2Ep =
          L003ClassChangeEndpoint.defaultEndpoint(WireSchemaVersion.V2_ITEM_UID_TARGET_CLASS);

      // 1) V2 via 64-bit item_serial + item_serial_hi on 0xA970 -> 0x3768
      s102 = townSession(ctx, ch102, "v2-serial", 102, 5102, 10f, 10f);
      Packet p102 = L003ClassChangeCodec.encodeC2sV2(0xA970, V2_SERIAL_64, "DOOMBLADE");
      Packet r102 = v2Ep.handlePacket(ctx, s102, p102);
      check(r102.opcode() == 0x3768 && L003ClassChangeCodec.decodeResult(r102) == 0, "V2 serial 0xA970 committed");
      check(readInt(db, "SELECT class_id FROM game_character WHERE id=102", 0) == CLASS_DOOMBLADE, "V2 serial class switched");
      check(readInt(db, "SELECT COUNT(*) FROM character_inventory WHERE id=5102", 0) == 0, "V2 single voucher deleted");
      check(readInt(db, "SELECT revision FROM p3_status_revision WHERE character_id=102", 0) > 1, "V2 status revision incremented");
      check(drainOpcodes(ch102).contains(L003PostCommitSync.OP_INVENTORY_UPDATE), "V2 pushed 0xED8C");

      // 2) V2 primary-key id fallback (item_serial=0, uid=rowId 5103)
      s103 = townSession(ctx, ch103, "v2-id-fallback", 103, 5103, 10f, 10f);
      Packet p103 = L003ClassChangeCodec.encodeC2sV2(0x259A, 5103L, "DOOMBLADE");
      Packet r103 = v2Ep.handlePacket(ctx, s103, p103);
      check(L003ClassChangeCodec.decodeResult(r103) == 0, "V2 id fallback committed");
      check(readInt(db, "SELECT COUNT(*) FROM character_inventory WHERE id=5103", 0) == 0, "V2 id fallback voucher deleted");

      // 3) V2 cross-character ownership hijack rejected with zero side effects & zero post-commit frames
      s104 = townSession(ctx, ch104, "v2-hijack", 104, 5104, 10f, 10f);
      drainOpcodes(ch104);
      Packet pHijack = L003ClassChangeCodec.encodeC2sV2(0x259A, 900101L, "DOOMBLADE");
      Packet rHijack = v2Ep.handlePacket(ctx, s104, pHijack);
      check(L003ClassChangeCodec.decodeResult(rHijack) != 0, "V2 cross-owner voucher rejected");
      check(readInt(db, "SELECT class_id FROM game_character WHERE id=104", 0) == CLASS_BERSERKER, "V2 hijack class unchanged");
      check(readInt(db, "SELECT stack_count FROM character_inventory WHERE id=5101", 0) == 1, "V2 hijack victim voucher untouched");
      check(drainOpcodes(ch104).isEmpty(), "V2 rejected emits zero post-commit frames");
    } finally {
      if (s102 != null) {
        ctx.sessions().remove(s102);
      }
      if (s103 != null) {
        ctx.sessions().remove(s103);
      }
      if (s104 != null) {
        ctx.sessions().remove(s104);
      }
      ch102.finishAndReleaseAll();
      ch103.finishAndReleaseAll();
      ch104.finishAndReleaseAll();
    }
  }

  private static void verifyInventoryFullRollback(GameContext ctx, Database db) throws Exception {
    int cid = 105;
    spendInitialSkills(db, cid);
    int spBefore = readSp(db, cid);
    int revBefore = readInt(db, "SELECT revision FROM p3_status_revision WHERE character_id=?", cid);
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = null;
    try {
      s = townSession(ctx, ch, "inv-full", cid, 5105, 10f, 10f);
      drainOpcodes(ch);
      Packet req = L003ClassChangeCodec.encodeC2sV1(0x259A, TAB_CONSUME, 0, "DOOMBLADE");
      Packet reply = L003ClassChangeEndpoint.defaultEndpoint().handlePacket(ctx, s, req);
      check(
          L003ClassChangeCodec.decodeResult(reply) == L003DefaultClassChangeService.ERR_INVENTORY_FULL,
          "Inventory full rejected with ERR_INVENTORY_FULL");
      check(readInt(db, "SELECT stack_count FROM character_inventory WHERE id=5105", 0) == 1, "Full-bag rollback preserved voucher");
      check(readInt(db, "SELECT class_id FROM game_character WHERE id=?", cid) == CLASS_BERSERKER, "Full-bag rollback preserved class");
      check(readSp(db, cid) == spBefore, "Full-bag rollback preserved SP");
      check(readInt(db, "SELECT COUNT(*) FROM character_equipment WHERE character_id=? AND slot='WEAPON'", cid) == 1, "Full-bag rollback preserved weapon");
      check(readInt(db, "SELECT revision FROM p3_status_revision WHERE character_id=?", cid) == revBefore, "Full-bag rollback preserved revision");
      check(drainOpcodes(ch).isEmpty(), "Full-bag rollback pushed zero post-commit frames");
    } finally {
      if (s != null) {
        ctx.sessions().remove(s);
      }
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyInjectedSqlRollback(GameContext ctx, Database db) throws Exception {
    int cid = 106;
    spendInitialSkills(db, cid);
    int spBefore = readSp(db, cid);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TRIGGER l003_e2e_fail BEFORE INSERT ON character_class_change"
              + " WHEN NEW.character_id=" + cid
              + " BEGIN SELECT RAISE(ABORT, 'injected e2e sql failure'); END");
    }
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = null;
    try {
      s = townSession(ctx, ch, "sql-fail", cid, 5106, 10f, 10f);
      drainOpcodes(ch);
      Packet req = L003ClassChangeCodec.encodeC2sV1(0x259A, TAB_CONSUME, 0, "DOOMBLADE");
      Packet reply = L003ClassChangeEndpoint.defaultEndpoint().handlePacket(ctx, s, req);
      check(
          L003ClassChangeCodec.decodeResult(reply) == L003ClassChangeCodec.ERR_INTERNAL_ERROR,
          "Injected SQL failure returns ERR_INTERNAL_ERROR");
      check(readInt(db, "SELECT stack_count FROM character_inventory WHERE id=5106", 0) == 1, "SQL rollback preserved voucher");
      check(readInt(db, "SELECT class_id FROM game_character WHERE id=?", cid) == CLASS_BERSERKER, "SQL rollback preserved class");
      check(readSp(db, cid) == spBefore, "SQL rollback preserved SP");
      check(drainOpcodes(ch).isEmpty(), "SQL rollback pushed zero post-commit frames");
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS l003_e2e_fail");
      }
      if (s != null) {
        ctx.sessions().remove(s);
      }
      ch.finishAndReleaseAll();
    }
  }

  private static void verify32ThreadConcurrentReplay(
      GameContext ctx, Database db, int cid, boolean isV1, long v2Uid) throws Exception {
    var lockTable = new L003CharacterLockTable();
    var svc =
        new L003DefaultClassChangeService(
            lockTable, 250L, new L003SafeZoneGate((c, n) -> false), null, null, null);
    WireSchemaVersion version =
        isV1 ? WireSchemaVersion.V1_TAB_SLOT_TARGET_CLASS : WireSchemaVersion.V2_ITEM_UID_TARGET_CLASS;
    var endpoint = new L003ClassChangeEndpoint(svc, version);
    Packet packet =
        isV1
            ? L003ClassChangeCodec.encodeC2sV1(0x259A, TAB_CONSUME, 0, "DOOMBLADE")
            : L003ClassChangeCodec.encodeC2sV2(0xA970, v2Uid, "DOOMBLADE");

    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = townSession(ctx, ch, "replay-" + cid, cid, 5000 + cid, 10f, 10f);
    int threads = 32;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger rejCount = new AtomicInteger();
    AtomicReference<Throwable> unexpected = new AtomicReference<>();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      for (int i = 0; i < threads; i++) {
        pool.submit(() -> {
          ready.countDown();
          try {
            start.await();
            Packet reply = endpoint.handlePacket(ctx, session, packet);
            int code = L003ClassChangeCodec.decodeResult(reply);
            if (code == 0) {
              okCount.incrementAndGet();
            } else {
              rejCount.incrementAndGet();
            }
          } catch (Throwable err) {
            unexpected.compareAndSet(null, err);
          } finally {
            done.countDown();
          }
        });
      }
      check(ready.await(5, TimeUnit.SECONDS), "32 threads ready for cid=" + cid);
      start.countDown();
      check(done.await(20, TimeUnit.SECONDS), "32 threads done for cid=" + cid);
    } finally {
      pool.shutdownNow();
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
    if (unexpected.get() != null) {
      throw new AssertionError("Unexpected error in 32-thread replay", unexpected.get());
    }
    String mode = isV1 ? "V1" : "V2";
    check(okCount.get() == 1 && rejCount.get() == 31, mode + " 32-thread strictly 1 ok / 31 rejected");
    check(readInt(db, "SELECT class_id FROM game_character WHERE id=?", cid) == CLASS_DOOMBLADE, mode + " class switched");
    check(readInt(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=? AND tab=1", cid) == 0, mode + " voucher consumed once");
    check(readInt(db, "SELECT COUNT(*) FROM character_class_change WHERE character_id=?", cid) == 1, mode + " single class_change row");
    check(lockTable.activeLockCount() == 0, mode + " zero leaked locks");
  }

  private static void verifyReconnectPersistence(Path dbPath) throws Exception {
    try (Database reopened = new Database(dbPath.toString())) {
      check(readInt(reopened, "SELECT class_id FROM game_character WHERE id=101", 0) == CLASS_DOOMBLADE, "Reconnect V1 class persisted");
      check(readSp(reopened, 101) == 30, "Reconnect V1 SP persisted");
      check(AwakeningProgressionDao.read(reopened, 101).awakeningPoints() == 10, "Reconnect V1 AP persisted");
      check(readInt(reopened, "SELECT stack_count FROM character_inventory WHERE id=5101", 0) == 1, "Reconnect V1 remaining voucher=1");
      check(readInt(reopened, "SELECT equipped FROM character_inventory WHERE id=6101", 0) == 0, "Reconnect V1 unequipped weapon in bag");
      check(readInt(reopened, "SELECT class_id FROM game_character WHERE id=102", 0) == CLASS_DOOMBLADE, "Reconnect V2 class persisted");
      check(readInt(reopened, "SELECT COUNT(*) FROM character_inventory WHERE id=5102", 0) == 0, "Reconnect V2 voucher deleted");
    }
  }

  private static Session townSession(
      GameContext ctx, EmbeddedChannel ch, String id, int cid, int serial, float x, float z) {
    Session s = new Session(id, ch, Stage.GAME);
    s.account("acc-" + cid);
    s.characterId(cid);
    s.playerSerial(serial);
    s.villageEntry(true);
    s.identityFrameSent(true);
    s.combatPlayerHp(500.0);
    s.currentStage("TOWN_01");
    s.combatSector("SECTOR_1");
    s.scenePosition(new float[] {x, 0f, z});
    s.sceneDirection(new float[] {0f, 0f, 1f});
    s.sceneIdentity(
        new RoleBusinessFrames.Scene(
            serial, 1, 1, "player", x, 0f, z, 0f, 0f, 1f, 1f, 1f, 1f, 7, false, true));
    ctx.sessions().add(s);
    return s;
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel ch) {
    var ops = new ArrayList<Integer>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            ops.add(buf.getUnsignedShortLE(buf.readerIndex() + 4));
          }
        } finally {
          buf.release();
        }
      }
    }
    return ops;
  }

  private static void spendInitialSkills(Database db, long cid) throws Exception {
    new SkillLearningDao(db)
        .learn(
            cid,
            new SkillActionCodec.Request(
                0,
                List.of(
                    new SkillActionCodec.Target(SkillInstanceDao.hash("BK_ACTIVE_SLASH"), 3, 0),
                    new SkillActionCodec.Target(SkillInstanceDao.hash("BK_AWAKEN_FURY"), 2, 0))));
  }

  private static void seedFixture(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      seedCatalogTables(st);
      seedPostCommitTables(st);
      org.jfzr.data.dao.GuildDao.ensureLifecycleSchema(conn);
      seedCharactersAndInventories(conn, st);
    }
    SkillActionsMigration.apply(db);
  }

  private static void seedCatalogTables(Statement st) throws Exception {
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0,"
            + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
            + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
            + " grade INTEGER NOT NULL DEFAULT 0, durability INTEGER NOT NULL DEFAULT 100,"
            + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
            + " enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT DEFAULT '',"
            + " expire_time TEXT DEFAULT '')");
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_equipment("
            + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, instance_id INTEGER NOT NULL,"
            + " equip_id INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, slot))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_skill("
            + "character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1,"
            + " source TEXT DEFAULT '', slot_order INTEGER, created_at TEXT, updated_at TEXT,"
            + " PRIMARY KEY(character_id, skill_id))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, ActionListId TEXT,"
            + " StageDefaultActionId TEXT DEFAULT 'Stand', VillageDefaultActionId TEXT DEFAULT 'Stand',"
            + " DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0,"
            + " DefaultActionList TEXT DEFAULT 'WarriorActionList', DefaultAction TEXT DEFAULT 'Stand',"
            + " DefaultStage TEXT DEFAULT 'TownA', BaseStatusId TEXT DEFAULT '',"
            + " IsCreateableClass TEXT, EquipCategories TEXT, DefaultSkills TEXT, InitialSkills TEXT)");
    st.execute(
        "INSERT OR REPLACE INTO ClassInfo(row_id,Id,ClassType,ActionListId,IsCreateableClass,EquipCategories,DefaultSkills,InitialSkills) VALUES"
            + "(1,'WARRIOR','1','WARRIOR','true','SWORD|RING','',''),"
            + "(11,'GLADIBERSERKER','11','WARRIOR','false','GREAT_SWORD|BK_AVATAR|RING','BK_ACTIVE_SLASH',''),"
            + "(12,'DOOMBLADE','12','WARRIOR','false','KATANA|RING','DB_DEFAULT_SLASH','DB_INITIAL_STANCE')");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, EquipInfo_EquipCategory TEXT,"
            + " InventoryTab TEXT, Discardable TEXT, EquipInfo_MaxDurability INTEGER DEFAULT 100,"
            + " ItemLevel INTEGER DEFAULT 1, EquipInfo_EquipPart TEXT DEFAULT '',"
            + " src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '',"
            + " EquipInfo_Status_value TEXT DEFAULT '', EquipInfo_BaseStatusId TEXT DEFAULT '')");
    st.execute(
        "CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,name_key TEXT,"
            + "name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,"
            + "equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,"
            + "attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,"
            + "note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.execute(
        "INSERT OR REPLACE INTO ItemInfo(row_id,Id,EquipInfo_EquipCategory,InventoryTab,Discardable) VALUES"
            + "(101,'CN_Ticket_ClassChange_Group_WA_01_Bind','','CONSUME_TAB','false'),"
            + "(201,'ITEM_BK_GREATSWORD','GREAT_SWORD','EQUIPMENT_TAB','true'),"
            + "(202,'ITEM_BK_AVATAR','BK_AVATAR','AVATAR_TAB','false'),"
            + "(203,'ITEM_UNIVERSAL_RING','RING','EQUIPMENT_TAB','true'),"
            + "(204,'ITEM_FILLER_SWORD','SWORD','EQUIPMENT_TAB','true')");
    st.execute(
        "CREATE TABLE IF NOT EXISTS Skill("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT,"
            + " SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER,"
            + " SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_LimitedLevel INTEGER,"
            + " SkillDetailInfo_SpToLearn INTEGER, IncompatibleSkills TEXT, BeAwakenToLearn TEXT,"
            + " IsAwakeningSkill TEXT, IsDeadlySkill TEXT, IsOvercome TEXT,"
            + " SkillDetailInfo_AwakeningPointToLearn INTEGER,"
            + " SkillDetailInfo_TierAttackPowerToLearn INTEGER, IsCatalapisSkill TEXT,"
            + " UseEventOptionInPvp TEXT, SkillDetailInfo_AutoLearnSkillLevel INTEGER, SkillType TEXT)");
    st.execute(
        "INSERT OR REPLACE INTO Skill VALUES"
            + "(1,'RoleSkill_Dash','','',1,1,1,100,0,'','false','false','false','false',0,0,'false','false',0,'System'),"
            + "(2,'BK_ACTIVE_SLASH','GLADIBERSERKER','GLADIBERSERKER',10,1,1,100,2,'','false','false','false','false',0,0,'false','false',0,'Active'),"
            + "(3,'BK_AWAKEN_FURY','GLADIBERSERKER','GLADIBERSERKER',10,1,1,100,1,'','false','false','false','false',2,0,'false','false',0,'Active'),"
            + "(4,'DB_DEFAULT_SLASH','DOOMBLADE','DOOMBLADE',10,1,1,100,1,'','false','false','false','false',0,0,'false','false',0,'Active'),"
            + "(5,'DB_INITIAL_STANCE','DOOMBLADE','DOOMBLADE',10,1,1,100,1,'','false','false','false','false',0,0,'false','false',0,'Active')");
    st.execute("CREATE TABLE IF NOT EXISTS OverrideSkillInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,SpToLearn INT)");
    st.execute("CREATE TABLE IF NOT EXISTS PrecedingSkill(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillId TEXT,Level INT)");
    st.execute("CREATE TABLE IF NOT EXISTS EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_skill_growth_event(character_id INT,skill_id TEXT,old_level INT,new_level INT)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_protocol_skill("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INT,skill_id TEXT,"
            + "bonus_point INT DEFAULT 0,bonus_cooldown REAL DEFAULT 0,"
            + "catalapis_consume_count INT DEFAULT 0,overclock_point INT DEFAULT 0,"
            + "UNIQUE(character_id,skill_id))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_class_change("
            + "character_id INT NOT NULL,quest_id TEXT NOT NULL,old_class TEXT NOT NULL,"
            + "new_class TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
            + "PRIMARY KEY(character_id,quest_id))");
    st.execute("CREATE TABLE IF NOT EXISTS promotion_default_skill(class_id TEXT NOT NULL,skill_id TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, scope TEXT, tab_value INTEGER)");
    st.execute(
        "INSERT OR REPLACE INTO inventory_tab_map VALUES"
            + "('EQUIPMENT_TAB','ROLE',0),('CONSUME_TAB','ROLE',1),('AVATAR_TAB','AVATAR',2)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS equipment_slot_map("
            + "slot TEXT PRIMARY KEY, equip_tab TEXT, tab_index INTEGER, slot_index INTEGER,"
            + " inventory_tab TEXT, enabled INTEGER, required_unlock TEXT)");
    st.execute(
        "INSERT OR REPLACE INTO equipment_slot_map VALUES"
            + "('WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL),"
            + "('RING','BASIC',0,7,'EQUIPMENT_TAB',1,NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p3_worn("
            + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
            + " instance INTEGER NOT NULL DEFAULT 0, visible INTEGER NOT NULL DEFAULT 1,"
            + " PRIMARY KEY(character_id, tab, slot))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p3_dye("
            + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL,"
            + " PRIMARY KEY(instance, channel))");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(class_id TEXT, skill_id TEXT, slot INTEGER)");
    st.execute("INSERT OR REPLACE INTO promotion_default_quick_slot VALUES('DOOMBLADE','DB_DEFAULT_SLASH',1)");
    st.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER DEFAULT 0, updated_at TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory_capacity(character_id INTEGER, tab INTEGER, capacity INTEGER, PRIMARY KEY(character_id, tab))");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INT,paid_expand_level INT)");
    st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(src_file TEXT,ExpandLevel INT,SlotSize INT,CashInventoryNumber INT)");
    st.execute("INSERT INTO InventoryExtendLevelInfo(src_file,ExpandLevel,SlotSize,CashInventoryNumber) VALUES('GeneralInfo_CN.xml',1,4,0)");
    st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
    st.execute("INSERT OR REPLACE INTO guild_rule VALUES('novice_leave_level','1','test'),('novice_join_level','99','test')");
    st.execute("CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,state TEXT NOT NULL,updated_at INTEGER NOT NULL)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS game_guild("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,"
            + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,"
            + "level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,"
            + "novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
            + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
            + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,"
            + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS guild_member("
            + "character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',"
            + "title TEXT NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,"
            + "coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
  }

  private static void seedPostCommitTables(Statement st) throws Exception {
    st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER NOT NULL,status_key TEXT NOT NULL,factor REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(level,status_key))");
    st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL NOT NULL,source TEXT NOT NULL,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE IF NOT EXISTS character_equipment_visibility(character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,hidden INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(character_id,slot_key))");
    st.execute("CREATE TABLE IF NOT EXISTS role_protocol_default(scope TEXT, field_path TEXT, value_type TEXT, value TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_protocol_value(scope TEXT, character_id INTEGER, field_path TEXT, value_type TEXT, value TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL UNIQUE, source TEXT NOT NULL DEFAULT 'test', created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER NOT NULL, part_type TEXT NOT NULL, mesh_index INTEGER NOT NULL, color1_index INTEGER NOT NULL DEFAULT 0, color2_index INTEGER NOT NULL DEFAULT 0, color3_index INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, part_type))");
    st.execute("CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER PRIMARY KEY, skin_index INTEGER DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY, status_type TEXT)");
    st.execute("INSERT OR REPLACE INTO role_protocol_status_type VALUES('MaxHp','Int64'),('MaxMp','Int64'),('AttackPower','Float'),('AttackSpeed','Float')");
    st.execute("CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY KEY, status_type TEXT, value TEXT)");
    st.execute("INSERT OR REPLACE INTO role_protocol_actor_status_default VALUES('MaxHp','Int64','1000'),('MaxMp','Int64','500'),('AttackPower','Float','120.0')");
    st.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)");
    st.execute("INSERT OR REPLACE INTO class_actor_status_default VALUES('GLADIBERSERKER','AttackPower','Float','120.0'),('DOOMBLADE','AttackPower','Float','180.0')");
    st.execute("CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY, slot_count INTEGER)");
    List<Integer> eqSlots = org.jfzr.protocol.RoleProtocolDefaults.equipmentGroupSlots();
    for (int i = 0; i < eqSlots.size(); i++) {
      st.execute("INSERT OR REPLACE INTO role_protocol_equipment_group VALUES(" + i + "," + eqSlots.get(i) + ")");
    }
    st.execute("CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY, wire_value INTEGER)");
    st.execute("INSERT OR REPLACE INTO vip_scene_step_enum VALUES('NONE',0),('BRONZE',1),('SILVER',2),('GOLD',3),('PLATINUM',4),('DIAMOND',5)");
    st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, tier TEXT, sub INTEGER, min_point INTEGER)");
    st.execute("INSERT OR REPLACE INTO vip_level_rule VALUES(0,'NONE',0,0),(1,'BRONZE',1,100)");
    st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_title_slot(character_id INTEGER, slot INTEGER, title_id TEXT, PRIMARY KEY(character_id, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, title_id TEXT, source_quest TEXT, expire_at INTEGER DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER NOT NULL, selector INTEGER NOT NULL, hidden INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, selector))");
    st.execute("CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
    st.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL, PRIMARY KEY(character_id, tutorial_id))");
    st.execute("CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
    st.execute("INSERT OR REPLACE INTO stage_combat_power_setting VALUES('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
    st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
    st.execute("INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(1,100.0),(60,100.0)");
    st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL, PRIMARY KEY(character_id, status_key))");
    st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 70)");
    st.execute("INSERT OR REPLACE INTO fatigue_rule VALUES(1,70)");
    st.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS account_secondary_password_state(account_id INTEGER PRIMARY KEY, is_configured INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER)");
    st.execute("INSERT OR REPLACE INTO vip_fatigue_rule VALUES('NONE',0,0),('BRONZE',1,0)");
    st.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER DEFAULT 0");
    st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER DEFAULT 0");
    st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER DEFAULT 0");
    st.execute("ALTER TABLE game_character ADD COLUMN daily_time TEXT");
    st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
  }

  private static void seedCharactersAndInventories(Connection conn, Statement st) throws Exception {
    int[] cids = {101, 102, 103, 104, 105, 106, 107, 108, 201};
    for (int cid : cids) {
      st.execute("INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(" + cid + ",'acc-" + cid + "','')");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,exp) "
              + "VALUES(" + cid + "," + cid + ",0,'Hero" + cid + "'," + CLASS_BERSERKER + ",60,0)");
      st.execute("INSERT OR REPLACE INTO character_progression(character_id,skill_points) VALUES(" + cid + ",30)");
      AwakeningProgressionDao.setAwakened(conn, cid, true);
      AwakeningProgressionDao.setAwakeningPoints(conn, cid, 10);
      st.execute("INSERT OR REPLACE INTO p3_status_revision(character_id,revision) VALUES(" + cid + "," + (cid == 101 ? 5 : 1) + ")");
      st.execute("INSERT OR REPLACE INTO character_skill(character_id,skill_id,level,source) VALUES(" + cid + ",'RoleSkill_Dash',1,'system')");
      st.execute("INSERT OR REPLACE INTO character_inventory_capacity(character_id,tab,capacity) VALUES(" + cid + ",0,4)");
      st.execute("INSERT OR REPLACE INTO character_inventory_capacity(character_id,tab,capacity) VALUES(" + cid + ",2,4)");
    }
    // 101: V1 stack=2, incompatible weapon + avatar + compatible ring
    insertInv(st, 5101, 101, TAB_CONSUME, 2, 900101L, 0L, 101, "CN_Ticket_ClassChange_Group_WA_01_Bind", 2, 0);
    insertInv(st, 6101, 101, TAB_EQUIP, -1, 906101L, 0L, 201, "ITEM_BK_GREATSWORD", 1, 1);
    insertInv(st, 6102, 101, TAB_AVATAR, -1, 906102L, 0L, 202, "ITEM_BK_AVATAR", 1, 1);
    insertInv(st, 6103, 101, TAB_EQUIP, -1, 906103L, 0L, 203, "ITEM_UNIVERSAL_RING", 1, 1);
    st.execute("INSERT INTO character_equipment(character_id,slot,instance_id,equip_id) VALUES(101,'WEAPON',6101,201),(101,'RING',6103,203)");
    st.execute("INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(101,1,0,6102)");
    st.execute("INSERT INTO equipment_instance_status VALUES(6101,'STATUS','ATK',120.0,'ENHANCE')");
    st.execute("INSERT INTO p3_dye VALUES(6102,0,16711680)");
    // 102: V2 64-bit serial (item_serial + item_serial_hi)
    insertInv(st, 5102, 102, TAB_CONSUME, 4, V2_SERIAL_64 & 0xFFFFFFFFL, V2_SERIAL_64 >>> 32, 101, "CN_Ticket_ClassChange_Group_WA_01_Bind", 1, 0);
    // 103: V2 id fallback (item_serial=0)
    insertInv(st, 5103, 103, TAB_CONSUME, 0, 0L, 0L, 101, "CN_Ticket_ClassChange_Group_WA_01_Bind", 1, 0);
    // 105: Full equipment bag (capacity 4, slots 0..3 occupied) + incompatible weapon
    insertInv(st, 5105, 105, TAB_CONSUME, 0, 900105L, 0L, 101, "CN_Ticket_ClassChange_Group_WA_01_Bind", 1, 0);
    insertInv(st, 6105, 105, TAB_EQUIP, -1, 906105L, 0L, 201, "ITEM_BK_GREATSWORD", 1, 1);
    st.execute("INSERT INTO character_equipment(character_id,slot,instance_id,equip_id) VALUES(105,'WEAPON',6105,201)");
    for (int slot = 0; slot < 4; slot++) {
      insertInv(st, 7100 + slot, 105, TAB_EQUIP, slot, 907100L + slot, 0L, 204, "ITEM_FILLER_SWORD", 1, 0);
    }
    // 106: SQL trigger rollback
    insertInv(st, 5106, 106, TAB_CONSUME, 0, 900106L, 0L, 101, "CN_Ticket_ClassChange_Group_WA_01_Bind", 1, 0);
    // 107 (V1) & 108 (V2): 32-thread concurrent replay
    insertInv(st, 5107, 107, TAB_CONSUME, 0, 900107L, 0L, 101, "CN_Ticket_ClassChange_Group_WA_01_Bind", 1, 0);
    long uid108 = (5L << 32) | 0x108L;
    insertInv(st, 5108, 108, TAB_CONSUME, 3, uid108 & 0xFFFFFFFFL, uid108 >>> 32, 101, "CN_Ticket_ClassChange_Group_WA_01_Bind", 1, 0);
  }

  private static void insertInv(
      Statement st, long id, int cid, int tab, int slot, long serialLo, long serialHi,
      long itemRowId, String itemId, int stack, int equipped) throws Exception {
    int slotKey = slot >= 0 ? SlotKey.of(slot) : -1;
    st.execute(
        "INSERT INTO character_inventory(id,character_id,tab,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,stack_count,equipped) VALUES("
            + id + "," + cid + "," + tab + "," + slotKey + "," + slot + ","
            + serialLo + "," + serialHi + ",'" + itemId + "'," + itemRowId + ","
            + stack + "," + equipped + ")");
  }

  private static ServerConfig buildConfig(Path dbPath, Path resDir) {
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
        dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(),
        base.frameDumpLimit(), base.worldName(), base.worldStatusText(), base.advertiseHost(),
        base.logLevel(), base.worldStatusReplyEnabled(), base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(), base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(), base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(),
        base.keepAliveSec(), base.keepAliveEnabled(), base.worldStatusPushHex(), base.soloBalance());
  }

  private static GameContext createGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static int readSp(Database db, long cid) throws Exception {
    try (Connection conn = db.open()) {
      return CharacterProgressionDao.state(conn, cid).skillPoints();
    }
  }

  private static int readInt(Database db, String sql, int param) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      if (sql.contains("?")) {
        ps.setInt(1, param);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    checks++;
  }
}

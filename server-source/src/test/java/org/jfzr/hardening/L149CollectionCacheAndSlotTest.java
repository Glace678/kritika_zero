// 【模块职责】验证装备图鉴负槽位守卫、纹章/卡组写路径缓存失效与被动缓存单读快照一致性。
// 【上下游】测试 EquipmentCollectionSupport、CrestRegistration、CardDeckSupport 与 CollectionPassiveCache。
// 【线程模型与不变量】使用隔离临时 SQLite 与合成 SDB XML；验证缓存命中/失效计数及与冷重算面板偏差严格为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py。
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l012.L012CardSynergyCalculator;
import org.jfzr.feature.CardDeckSupport;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.CollectionPassiveService.Category;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.feature.Phase9WireCardCollection;
import org.jfzr.feature.Phase9WireEquipmentCollections;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class L149CollectionCacheAndSlotTest {
  private static int assertions;

  private L149CollectionCacheAndSlotTest() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L149 assertion failed: " + label);
    }
    assertions++;
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar row exists: " + sql);
      return rs.getLong(1);
    }
  }

  private static void assertZeroDeltaAgainstCold(
      Database db, String root, long charId, Map<String, Double> cached, String label) {
    CollectionPassiveService.invalidateAll();
    Map<String, Double> cold = CollectionPassiveService.bonuses(db, root, charId);
    check(
        cached.keySet().equals(cold.keySet()),
        label + " keys match cold: cached=" + cached + " cold=" + cold);
    for (var entry : cold.entrySet()) {
      double diff = Math.abs(cached.getOrDefault(entry.getKey(), 0.0) - entry.getValue());
      check(
          diff == 0.0,
          label + " zero delta for " + entry.getKey() + ": cached=" + cached + " cold=" + cold);
    }
  }

  private static Packet wirePacket(int op, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == op)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + framed.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte b : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (b & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(op, framed);
  }

  static Path prepareResources(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("PetCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Pet_NegOnly"/><TargetItemIds><item value="Item_NegOnly"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="10.0"/></item></RewardStatus>
          </item>
          <item><Id value="Pet_SlotZero"/><TargetItemIds><item value="Item_SlotZero"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="15.0"/></item></RewardStatus>
          </item>
          <item><Id value="Pet_SlotPos"/><TargetItemIds><item value="Item_SlotPos"/></TargetItemIds>
            <RewardStatus><item><key value="Defense"/><value value="20.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    Files.writeString(
        dbDir.resolve("CrestCollectionInfo_CN.xml"),
        """
        <allm><CrestCollectionInfo>
          <Crests>
            <item><key value="Crest_North"/><value/></item>
            <item><key value="Crest_South"/><value/></item>
          </Crests>
          <CollectionGroups><item><Collections><item>
            <Id value="Crest_Axis"/><Crests><item value="Crest_North"/><item value="Crest_South"/></Crests>
          </item></Collections></item></CollectionGroups>
          <CollectionEffects><item>
            <Id value="Crest_Axis"/><Crests><item value="Crest_North"/><item value="Crest_South"/></Crests>
            <Status>
              <item><key value="AttackPower"/><value value="25.0"/></item>
              <item><key value="CritRate"/><value value="4.0"/></item>
            </Status>
          </item></CollectionEffects>
        </CrestCollectionInfo></allm>
        """);
    Files.writeString(
        dbDir.resolve("CardCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Card_Alpha"/>
            <RewardStatus><item><key value="AttackPower"/><value value="12.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    return root;
  }

  static void compareBigEndianCatalog(Path root, Path mirror) throws Exception {
    Path source = root.resolve("Common/Database");
    Path target = Files.createDirectories(mirror.resolve("Common/Database"));
    try (var files = Files.list(source)) {
      for (Path file : files.toList()) {
        Files.writeString(target.resolve(file.getFileName()), "\uFEFF" + Files.readString(file),
            StandardCharsets.UTF_16BE);
      }
    }
    var collections = CollectionPassiveService.catalog(root.toString());
    var cards = L012CardSynergyCalculator.catalog(root.toString());
    check(!collections.isEmpty() && collections.equals(CollectionPassiveService.catalog(mirror.toString())),
        "UTF-16BE preserves every collection target and passive");
    check(!cards.cards().isEmpty() && cards.equals(L012CardSynergyCalculator.catalog(mirror.toString())),
        "UTF-16BE preserves card metadata and synergy rules");
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 50000)");
    execSql(
        db,
        "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL DEFAULT 1,"
            + " slot_index INTEGER DEFAULT 0, tab INTEGER DEFAULT 1,"
            + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
            + " item_row_id INTEGER NOT NULL DEFAULT 1, item_id TEXT NOT NULL,"
            + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER DEFAULT 0,"
            + " expire_time TEXT, option_choice TEXT)");
    execSql(
        db,
        "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL)");
    execSql(
        db,
        "CREATE TABLE p4_account_collection (account_id INTEGER NOT NULL,"
            + " category TEXT NOT NULL, collection_id TEXT NOT NULL,"
            + " PRIMARY KEY(account_id,category,collection_id))");
    execSql(
        db,
        "CREATE TABLE account_login_card (account_id INTEGER NOT NULL, card_id TEXT NOT NULL,"
            + " count INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 0,"
            + " win_count INTEGER NOT NULL DEFAULT 0, draw_count INTEGER NOT NULL DEFAULT 0,"
            + " lose_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,card_id))");
    execSql(db, "CREATE TABLE RandomCardInfo (Id TEXT, Grade TEXT)");
    execSql(
        db,
        "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
            + " MaxStackCount TEXT, UsableInfo_UseEffect TEXT,"
            + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO inventory_tab_map VALUES (1,'CONSUME_TAB')");
    execSql(db, "INSERT INTO account VALUES (1,'alice')");
    execSql(db, "INSERT INTO game_character VALUES (101,1,'HeroA',60,50000)");
    execSql(db, "INSERT INTO RandomCardInfo VALUES ('Card_Alpha','LOW')");
    execSql(
        db,
        "INSERT INTO ItemInfo VALUES"
            + " (10,'Item_Crest_North','CONSUME_TAB','10','REGISTER_CREST','CrestId','Crest_North'),"
            + " (11,'Item_Crest_South','CONSUME_TAB','10','REGISTER_CREST','CrestId','Crest_South')");
    execSql(
        db,
        "INSERT INTO character_inventory"
            + "(character_id,slot_key,slot_index,tab,item_serial,item_row_id,item_id,stack_count,equipped)"
            + " VALUES"
            + " (101,1,-1,0,1001,1,'Item_NegOnly',1,0),"
            + " (101,1,-2,0,1002,1,'Item_NegOnly',2,0),"
            + " (101,1,0,0,1003,1,'Item_SlotZero',1,0),"
            + " (101,1,5,0,1004,1,'Item_SlotPos',1,0),"
            + " (101,1,1,1,2001,10,'Item_Crest_North',1,0),"
            + " (101,1,2,1,2002,11,'Item_Crest_South',1,0)");
  }

  private static void testNegativeSlotGuard(Database db, String root) throws Exception {
    boolean rejected = false;
    try {
      Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Pet_NegOnly");
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected, "negative slot item (-1/-2) must be rejected by verifyTargetItems");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection WHERE collection_id='Pet_NegOnly'")
            == 0,
        "negative slot rejection writes zero rows");

    Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Pet_SlotZero");
    Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Pet_SlotPos");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection WHERE account_id=1 AND category='PET'")
            == 2,
        "non-negative slots (0 and 5) are accepted");
  }

  private static void testCrestRegistrationInvalidation(Database db, String root) throws Exception {
    CollectionPassiveService.invalidateAll();
    Map<String, Double> initial = CollectionPassiveService.bonuses(db, root, 101L);
    long hitsBefore = CollectionPassiveService.cacheHits();
    CollectionPassiveService.bonuses(db, root, 101L);
    check(CollectionPassiveService.cacheHits() == hitsBefore + 1, "cache primed before crest 0x5B01");

    Clock clock = Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC);
    Phase9Endgame game = new Phase9Endgame(db, 101L, root, clock);

    long missesBeforeFirst = CollectionPassiveService.cacheMisses();
    Packet firstReply = Phase9GameplayRouter.dispatch(game, wirePacket(0x5B01, 1), null, 1, 1L);
    check(firstReply != null, "first authoritative crest registration succeeds");
    Map<String, Double> afterFirst = CollectionPassiveService.bonuses(db, root, 101L);
    check(
        CollectionPassiveService.cacheMisses() == missesBeforeFirst + 1,
        "first crest registration invalidates account cache");
    assertZeroDeltaAgainstCold(db, root, 101L, afterFirst, "after first crest");
    check(
        afterFirst.getOrDefault("AttackPower", 0.0) == initial.getOrDefault("AttackPower", 0.0),
        "incomplete crest group does not grant group bonus yet");

    long missesBeforeSecond = CollectionPassiveService.cacheMisses();
    Packet secondReply = Phase9GameplayRouter.dispatch(game, wirePacket(0x5B01, 2), null, 1, 2L);
    check(secondReply != null, "second authoritative crest registration completes group");
    Map<String, Double> afterSecond = CollectionPassiveService.bonuses(db, root, 101L);
    check(
        CollectionPassiveService.cacheMisses() == missesBeforeSecond + 1,
        "second crest registration invalidates account cache");
    check(
        afterSecond.getOrDefault("AttackPower", 0.0)
            == initial.getOrDefault("AttackPower", 0.0) + 25.0,
        "completed crest group AttackPower immediately visible");
    check(afterSecond.getOrDefault("CritRate", 0.0) == 4.0, "completed crest group CritRate visible");
    assertZeroDeltaAgainstCold(db, root, 101L, afterSecond, "after completed crest group");
  }

  private static void testCardDeckInvalidation(Database db, String root) throws Exception {
    Phase9WireCardCollection.collectCards(db, 1L, "Card_Alpha", 5, root);
    Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Alpha", root, 1000L);

    CollectionPassiveService.invalidateAll();
    Map<String, Double> primed = CollectionPassiveService.bonuses(db, root, 101L);
    long hitsBefore = CollectionPassiveService.cacheHits();
    CollectionPassiveService.bonuses(db, root, 101L);
    check(CollectionPassiveService.cacheHits() == hitsBefore + 1, "cache primed before star upgrade");

    long missesBeforeUpgrade = CollectionPassiveService.cacheMisses();
    Phase9WireCardCollection.upgradeCardStar(db, 1L, "Card_Alpha", 1, root);
    Map<String, Double> afterUpgrade = CollectionPassiveService.bonuses(db, root, 101L);
    check(
        CollectionPassiveService.cacheMisses() == missesBeforeUpgrade + 1,
        "upgradeStarInTxn invalidates account cache");
    assertZeroDeltaAgainstCold(db, root, 101L, afterUpgrade, "after card star upgrade");
    check(afterUpgrade.equals(primed), "static card bonus preserved after star upgrade");

    long hitsBeforeBattle = CollectionPassiveService.cacheHits();
    CollectionPassiveService.bonuses(db, root, 101L);
    check(
        CollectionPassiveService.cacheHits() == hitsBeforeBattle + 1,
        "cache primed before battle outcome");

    long missesBeforeBattle = CollectionPassiveService.cacheMisses();
    Phase9WireCardCollection.recordBattleOutcome(
        db, 1L, "Card_Alpha", CardDeckSupport.BattleOutcome.WIN, root);
    Map<String, Double> afterBattle = CollectionPassiveService.bonuses(db, root, 101L);
    check(
        CollectionPassiveService.cacheMisses() == missesBeforeBattle + 1,
        "recordBattleOutcome invalidates account cache after commit");
    assertZeroDeltaAgainstCold(db, root, 101L, afterBattle, "after battle outcome");

    long hitsBeforeFailed = CollectionPassiveService.cacheHits();
    boolean failedRejected = false;
    try {
      Phase9WireCardCollection.recordBattleOutcome(
          db, 1L, "Card_NonExistent", CardDeckSupport.BattleOutcome.LOSS, root);
    } catch (IllegalArgumentException expected) {
      failedRejected = true;
    }
    check(failedRejected, "unowned card battle outcome rejected");
    CollectionPassiveService.bonuses(db, root, 101L);
    check(
        CollectionPassiveService.cacheHits() == hitsBeforeFailed + 1,
        "rolled-back recordBattleOutcome does not churn cache");
  }

  private static void testReadSnapshotAndOuterTransaction(Database db, String root)
      throws Exception {
    Class<?> cacheClass = Class.forName("org.jfzr.feature.CollectionPassiveCache");
    Method resolveOnConn =
        cacheClass.getDeclaredMethod(
            "resolveBonusesOnConnection",
            Connection.class,
            Path.class,
            Path.class,
            String.class,
            long.class,
            boolean.class);
    resolveOnConn.setAccessible(true);

    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try {
        @SuppressWarnings("unchecked")
        Map<String, Double> inOuterTxn =
            (Map<String, Double>)
                resolveOnConn.invoke(
                    null,
                    conn,
                    db.file().toAbsolutePath().normalize(),
                    Path.of(root).toAbsolutePath().normalize(),
                    root,
                    101L,
                    true);
        check(!conn.getAutoCommit(), "outer transaction autoCommit remains false");
        assertZeroDeltaAgainstCold(db, root, 101L, inOuterTxn, "inside outer txn");
      } finally {
        conn.rollback();
        conn.setAutoCommit(true);
      }
    }

    AtomicBoolean stop = new AtomicBoolean(false);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Callable<Void> reader =
          () -> {
            while (!stop.get()) {
              Map<String, Double> snap = CollectionPassiveService.bonuses(db, root, 101L);
              check(snap.getOrDefault("AttackPower", 0.0) >= 15.0, "concurrent snapshot valid");
            }
            return null;
          };
      Future<Void> readerFuture = pool.submit(reader);
      for (int i = 0; i < 20; i++) {
        Phase9WireCardCollection.recordBattleOutcome(
            db, 1L, "Card_Alpha", CardDeckSupport.BattleOutcome.WIN, root);
      }
      stop.set(true);
      readerFuture.get();
    } finally {
      pool.shutdownNow();
    }
    Map<String, Double> finalCached = CollectionPassiveService.bonuses(db, root, 101L);
    assertZeroDeltaAgainstCold(db, root, 101L, finalCached, "after concurrent read/write");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l149-collection-cache-slot-");
    try {
      Path resRoot = prepareResources(tmpDir.resolve("res"));
      compareBigEndianCatalog(resRoot, tmpDir.resolve("res-be"));
      String dbPath = tmpDir.resolve("l149.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testNegativeSlotGuard(db, resRoot.toString());
        testCrestRegistrationInvalidation(db, resRoot.toString());
        testCardDeckInvalidation(db, resRoot.toString());
        testReadSnapshotAndOuterTransaction(db, resRoot.toString());
      }
      System.out.println("PASS L149CollectionCacheAndSlotTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}

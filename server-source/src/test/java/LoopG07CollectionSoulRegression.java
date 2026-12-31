// 【模块职责】验证 Loop G07 卡片收藏升星/卡组、装备图鉴/里程碑、被动属性缓存失效与灵魂库容量/槽位/事务回滚。
// 【上下游】独立临时 SQLite 与合成 SDB XML 目录回归入口，不触碰生产库；全绿打印 PASS 摘要。
// 【线程模型与不变量】单线程按域验证；严禁扣卡不升星、重复领奖、缓存脏读、灵魂越界或回滚资产丢失。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 G07 业务时同步扩展正反例；运行前先执行 python3 server-source/build.py。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.CardDeckSupport;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.CollectionPassiveService.Category;
import org.jfzr.feature.EquipmentCollectionSupport;
import org.jfzr.feature.EquipmentCollectionSupport.MilestoneRule;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.feature.Phase9WireCardCollection;
import org.jfzr.feature.Phase9WireEquipmentCollections;
import org.jfzr.feature.Phase9WireSoulInventory;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class LoopG07CollectionSoulRegression {
  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static int assertions;

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void rejects(Action action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException | IllegalStateException | java.sql.SQLException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + msg + ": " + unexpected, unexpected);
    }
    throw new AssertionError("Should reject: " + msg);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static Packet wirePacket(int op, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == op)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] current = java.util.Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + current.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    current[current.length - 2] = (byte) (crc >>> 8);
    current[current.length - 1] = (byte) crc;
    return new Packet(op, current);
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("loop-g07-reg-");
    try {
      Path resRoot = prepareStaticResources(tmpDir.resolve("res"));
      String dbPath = tmpDir.resolve("g07.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testCardCollectionAndDeck(db, resRoot.toString());
        testEquipmentCollectionsAndMilestones(db, resRoot.toString());
        testPassiveCacheAndInvalidation(db, resRoot.toString());
        testSoulSlotBackfillEnhanceAndSynthesis(db, resRoot.toString());
        testSoulInventoryCapacitySlotsAndRollback(db, resRoot.toString());
        testOrphanSoulSlotSelfHealingAndReadFilter(db, resRoot.toString());
      }
      testFallbackCrestSyncValidationAndAppearanceBounds(tmpDir);
      System.out.println("PASS LoopG07CollectionSoulRegression assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static Path prepareStaticResources(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("PetCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="PetSet1"/><TargetItemIds><item value="Item_Pet_1"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="10.0"/></item></RewardStatus>
          </item>
          <item><Id value="PetSet2"/><TargetItemIds><item value="Item_Pet_2"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="15.0"/></item>
              <item><key value="CritRate"/><value value="2.5"/></item></RewardStatus>
          </item>
          <item><Id value="PetSet3"/><TargetItemIds><item value="Item_Pet_3"/></TargetItemIds>
            <RewardStatus><item><key value="MaxHp"/><value value="200.0"/></item></RewardStatus>
          </item>
          <item><Id value="PetSet4"/><TargetItemIds><item value="Item_Pet_4"/></TargetItemIds>
            <RewardStatus><item><key value="Defense"/><value value="30.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    Files.writeString(
        dbDir.resolve("CardCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Card_Alpha"/>
            <RewardStatus><item><key value="AttackPower"/><value value="12.0"/></item></RewardStatus>
          </item>
          <item><Id value="Card_Beta"/>
            <RewardStatus><item><key value="CritRate"/><value value="3.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    return root;
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(
        db,
        "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 50000)");
    execSql(
        db,
        "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, item_id TEXT NOT NULL,"
            + " stack_count INTEGER NOT NULL DEFAULT 1, slot_index INTEGER DEFAULT 0,"
            + " tab INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0)");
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
    execSql(
        db,
        "CREATE TABLE account_login_redraw_card (account_id INTEGER NOT NULL,"
            + " oid_card INTEGER NOT NULL, card_hash INTEGER NOT NULL, expiration_time TEXT,"
            + " redraw_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,oid_card))");
    execSql(db, "CREATE TABLE RandomCardInfo (Id TEXT, Grade TEXT)");
    execSql(db, "CREATE TABLE SoulInfo (Id TEXT, Grade TEXT)");
    execSql(
        db,
        "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
            + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'alice'),(2,'bob')");
    execSql(db, "INSERT INTO game_character VALUES (101,1,'HeroA',60,50000),(102,2,'HeroB',60,50000)");
    execSql(db, "INSERT INTO RandomCardInfo VALUES ('Card_Alpha','LOW'),('Card_Beta','RARE')");
    execSql(db, "INSERT INTO SoulInfo VALUES ('Soul_Fire','MIDDLE'),('Soul_Ice','RARE')");
    execSql(
        db,
        "INSERT INTO ItemInfo(Id,Grade,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + " ('Item_Soul_Fire','MIDDLE','SoulId','Soul_Fire'),"
            + " ('Crest_Item_A','MIDDLE','CrestId','Crest_A')");
    execSql(
        db,
        "INSERT INTO character_inventory(character_id,item_id,stack_count,slot_index,tab) VALUES"
            + " (101,'Item_Pet_1',1,10,1),(101,'Item_Pet_2',1,11,1),(101,'Item_Pet_3',1,12,1),"
            + " (101,'Crest_Item_A',2,20,1),(101,'Item_Soul_Fire',5,21,1)");
  }

  private static void testCardCollectionAndDeck(Database db, String root) throws Exception {
    Phase9WireCardCollection.collectCards(db, 1L, "Card_Alpha", 4, root);
    Phase9WireCardCollection.collectCards(db, 1L, "Card_Alpha", 2, root);
    check(scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'") == 6,
        "card count accumulated");

    Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Alpha", root, 1000L);
    rejects(() -> Phase9WireCardCollection.equipDeckSlot(db, 1L, 1, "Card_Alpha", root, 1001L),
        "duplicate card in second deck slot");
    rejects(() -> Phase9WireCardCollection.equipDeckSlot(db, 1L, 5, "Card_Alpha", root, 1001L),
        "out-of-bounds deck slot");
    rejects(() -> Phase9WireCardCollection.equipDeckSlot(db, 1L, 1, "Card_Beta", root, 1001L),
        "equip unowned card");

    // Star synthesis: level 0 -> 1 consumes 1, leaves 5
    Phase9WireCardCollection.upgradeCardStar(db, 1L, "Card_Alpha", 1, root);
    check(scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'") == 5
            && scalar(db, "SELECT level FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'") == 1,
        "star upgrade 0->1 atomic");
    // Wrong cost (need 2 for 1->2)
    rejects(() -> Phase9WireCardCollection.upgradeCardStar(db, 1L, "Card_Alpha", 1, root),
        "wrong consume count for level 1->2");

    // Atomic rollback test: fail deck summary refresh mid-transaction -> neither count nor level changes
    execSql(
        db,
        "CREATE TRIGGER abort_deck_summary BEFORE INSERT ON p9_card_deck_summary"
            + " BEGIN SELECT RAISE(ABORT,'simulated summary failure'); END");
    rejects(() -> Phase9WireCardCollection.upgradeCardStar(db, 1L, "Card_Alpha", 2, root),
        "star upgrade rollback on summary failure");
    execSql(db, "DROP TRIGGER abort_deck_summary");
    check(scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'") == 5
            && scalar(db, "SELECT level FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'") == 1,
        "card count and star level fully rolled back");

    // Retry succeeds: level 1 -> 2 consumes 2, leaves 3
    Phase9WireCardCollection.upgradeCardStar(db, 1L, "Card_Alpha", 2, root);
    check(scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'") == 3
            && scalar(db, "SELECT level FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'") == 2,
        "star upgrade 1->2 succeeded after trigger removal");

    // Battle outcome stats
    Phase9WireCardCollection.recordBattleOutcome(db, 1L, "Card_Alpha", CardDeckSupport.BattleOutcome.WIN, root);
    Phase9WireCardCollection.recordBattleOutcome(db, 1L, "Card_Alpha", CardDeckSupport.BattleOutcome.DRAW, root);
    Phase9WireCardCollection.recordBattleOutcome(db, 1L, "Card_Alpha", CardDeckSupport.BattleOutcome.LOSS, root);
    rejects(() -> Phase9WireCardCollection.recordBattleOutcome(db, 1L, "Card_Beta", CardDeckSupport.BattleOutcome.WIN, root),
        "battle outcome on unowned card");

    var summary = Phase9WireCardCollection.deckSummary(db, 1L);
    check(summary.equippedCount() == 1 && summary.totalStarLevel() == 2
            && summary.totalWins() == 1 && summary.totalDraws() == 1 && summary.totalLosses() == 1
            && Double.valueOf(12.0).equals(summary.staticPassiveStats().get("AttackPower")),
        "deck summary persisted accurately");

    // Equipped card cannot have its last copy disassembled via 0x9510
    var clock = Clock.fixed(Instant.ofEpochSecond(1_720_000_000L), ZoneOffset.UTC);
    var game = new Phase9Endgame(db, 101L, root, clock);
    Packet failDisassemble = Phase9GameplayRouter.dispatch(game, wirePacket(0x9510, "Card_Alpha", 3), null, 1, 1L);
    check(failDisassemble.body()[0] == 1, "cannot disassemble last copy of equipped card");

    Phase9WireCardCollection.unequipDeckSlot(db, 1L, 0, root);
    rejects(() -> Phase9WireCardCollection.unequipDeckSlot(db, 1L, 0, root), "unequip empty slot");
    check(Phase9WireCardCollection.deckSummary(db, 1L).equippedCount() == 0, "deck summary cleared after unequip");

    // Static catalog validation: collectCards rejects unknown card IDs
    rejects(() -> Phase9WireCardCollection.collectCards(db, 1L, "Card_Invalid_Bogus", 1, root),
        "reject card id absent from RandomCardInfo");
    check(scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=1 AND card_id='Card_Invalid_Bogus'") == 0,
        "unknown card id not persisted");

    // 0x135B random card mint with empty text and grade filter; 0x7151 still requires exact Id
    execSql(db, "INSERT INTO p9_traits(owner,k,v) VALUES(101,'points',20) ON CONFLICT(owner,k) DO UPDATE SET v=v+20");
    long totalBeforeRandom = scalar(db, "SELECT coalesce(sum(count),0) FROM account_login_card WHERE account_id=1");
    Packet emptyRandomCard = Phase9GameplayRouter.dispatch(game, wirePacket(0x135B, "", 1), null, 1, 2L);
    check(emptyRandomCard.body()[0] == 0, "0x135B empty text mints random card");
    check(scalar(db, "SELECT coalesce(sum(count),0) FROM account_login_card WHERE account_id=1") == totalBeforeRandom + 1,
        "0x135B empty text incremented card count");
    Packet gradeRandomCard = Phase9GameplayRouter.dispatch(game, wirePacket(0x135B, "RARE", 1), null, 1, 3L);
    check(gradeRandomCard.body()[0] == 0, "0x135B valid grade mints matching random card");
    long betaCount = scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Beta'");
    check(betaCount >= 1, "0x135B RARE minted Card_Beta");
    Packet emptyExactCard = Phase9GameplayRouter.dispatch(game, wirePacket(0x7151, "", 1), null, 1, 4L);
    check(emptyExactCard.body()[0] == 1, "0x7151 empty text rejected");

    // 0x9510 on unequipped card removes zero-inventory zombie row
    Packet fullDisassemble = Phase9GameplayRouter.dispatch(game, wirePacket(0x9510, "Card_Beta", (int) betaCount), null, 1, 5L);
    check(fullDisassemble.body()[0] == 0, "0x9510 disassembles all copies of unequipped card");
    check(scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=1 AND card_id='Card_Beta'") == 0,
        "0x9510 deleted unequipped card row at count=0");
    check(scalar(db, "SELECT count(*) FROM account_login_card WHERE count=0") == 0,
        "no count=0 zombie rows remain in account_login_card");
  }

  private static void testEquipmentCollectionsAndMilestones(Database db, String root) throws Exception {
    var m50 = new MilestoneRule("PET_50", 50, "P9_Essence", 10);
    var m75 = new MilestoneRule("PET_75", 75, "P9_Essence", 20);

    // Unknown entry and missing item rejected
    rejects(() -> Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "NoSuchPet"),
        "unknown collection entry");
    rejects(() -> Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "PetSet4"),
        "missing required target item");

    // Register 1/4 = 25%
    Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "PetSet1");
    rejects(() -> Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "PetSet1"),
        "duplicate collection registration");
    var p1 = Phase9WireEquipmentCollections.categoryProgress(db, root, 1L, Category.PET);
    check(p1.unlockedCount() == 1 && p1.totalCount() == 4 && p1.percentage() == 25.0, "progress 25%");
    rejects(() -> Phase9WireEquipmentCollections.claimMilestone(db, root, 101L, Category.PET, m50, 1000L),
        "milestone below threshold");

    // Register 2/4 = 50% with combined atomic milestone payout rollback check
    execSql(
        db,
        "CREATE TRIGGER abort_milestone_goods BEFORE INSERT ON p9_goods"
            + " BEGIN SELECT RAISE(ABORT,'simulated payout failure'); END");
    rejects(
        () -> Phase9WireEquipmentCollections.registerEntryAndClaimMilestones(
            db, root, 101L, Category.PET, "PetSet2", List.of(m50), 1000L),
        "combined register + milestone rollback on payout failure");
    execSql(db, "DROP TRIGGER abort_milestone_goods");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE account_id=1 AND collection_id='PetSet2'") == 0
            && scalar(db, "SELECT count(*) FROM p9_goods WHERE owner=101 AND item='P9_Essence'") == 0,
        "registration and milestone reward rolled back together");

    // Retry succeeds atomically
    List<String> granted =
        Phase9WireEquipmentCollections.registerEntryAndClaimMilestones(
            db, root, 101L, Category.PET, "PetSet2", List.of(m50, m75), 1000L);
    check(granted.equals(List.of("PET_50")), "50% milestone granted once");
    check(scalar(db, "SELECT n FROM p9_goods WHERE owner=101 AND item='P9_Essence'") == 10,
        "milestone reward credited");
    rejects(() -> Phase9WireEquipmentCollections.claimMilestone(db, root, 101L, Category.PET, m50, 1001L),
        "duplicate milestone claim rejected");

    // Non-authoritative 0x5B01 duplicate crest registration rejected
    var clock = Clock.fixed(Instant.ofEpochSecond(1_720_000_000L), ZoneOffset.UTC);
    var game = new Phase9Endgame(db, 101L, root, clock);
    Packet firstCrest = Phase9GameplayRouter.dispatch(game, wirePacket(0x5B01, 20), null, 1, 1L);
    Packet dupCrest = Phase9GameplayRouter.dispatch(game, wirePacket(0x5B01, 20), null, 1, 2L);
    check(firstCrest.body()[0] == 0 && dupCrest.body()[0] == 1, "fallback crest rejects duplicate");
  }

  private static void testPassiveCacheAndInvalidation(Database db, String root) throws Exception {
    CollectionPassiveService.invalidateAll();
    long missBefore = CollectionPassiveService.cacheMisses();
    long hitBefore = CollectionPassiveService.cacheHits();

    Map<String, Double> b1 = CollectionPassiveService.bonuses(db, root, 101L);
    check(Double.valueOf(25.0).equals(b1.get("AttackPower"))
            && Double.valueOf(2.5).equals(b1.get("CritRate")),
        "initial aggregated pet passive stats");
    check(CollectionPassiveService.cacheMisses() == missBefore + 1, "first read is cache miss");

    Map<String, Double> b2 = CollectionPassiveService.bonuses(db, root, 101L);
    check(b2.equals(b1) && CollectionPassiveService.cacheHits() == hitBefore + 1,
        "second read is cache hit");

    // Equip card with static bonus -> invalidates cache and reflects updated sum
    Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Alpha", root, 2000L);
    Map<String, Double> b3 = CollectionPassiveService.bonuses(db, root, 101L);
    check(Double.valueOf(37.0).equals(b3.get("AttackPower")),
        "card deck static bonus merged after cache invalidation");

    // Unequip card -> invalidates cache and removes card bonus
    Phase9WireCardCollection.unequipDeckSlot(db, 1L, 0, root);
    Map<String, Double> b4 = CollectionPassiveService.bonuses(db, root, 101L);
    check(Double.valueOf(25.0).equals(b4.get("AttackPower")),
        "card bonus removed after unequip invalidation");

    // Register PetSet3 via service -> invalidates cache and adds MaxHp=200
    Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "PetSet3");
    Map<String, Double> b5 = CollectionPassiveService.bonuses(db, root, 101L);
    check(Double.valueOf(200.0).equals(b5.get("MaxHp")), "new collection entry reflected immediately");

    // Direct SQL write to p4_account_collection (simulating external writer) -> fingerprint detects change
    execSql(db, "INSERT INTO p4_account_collection VALUES (1,'PET','PetSet4')");
    Map<String, Double> b6 = CollectionPassiveService.bonuses(db, root, 101L);
    check(Double.valueOf(30.0).equals(b6.get("Defense")),
        "direct DB mutation auto-detected without stale cache");
    check(CollectionPassiveService.bonuses(db, root, 102L).isEmpty(), "cross-account cache isolation");

    testMultiCharacterAccountCacheSharing(db, root);
    testCardDeckStatusRevisionInvalidation(db, root);
    testDeckSummaryEqualSumSubstitution(db, root);
    testCacheSqlExceptionContract(root);
  }

  private static void testMultiCharacterAccountCacheSharing(Database db, String root)
      throws Exception {
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS p3_status_revision"
            + " (character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
    execSql(db, "INSERT INTO game_character VALUES (103,1,'HeroA2',60,50000)");
    execSql(db, "INSERT OR REPLACE INTO p3_status_revision VALUES (101, 1), (103, 99)");
    CollectionPassiveService.invalidateAccount(1L);

    Map<String, Double> baseline = CollectionPassiveService.bonuses(db, root, 101L);
    long hitsBefore = CollectionPassiveService.cacheHits();
    long missesBefore = CollectionPassiveService.cacheMisses();
    for (int i = 0; i < 20; i++) {
      long charId = (i % 2 == 0) ? 103L : 101L;
      Map<String, Double> current = CollectionPassiveService.bonuses(db, root, charId);
      check(current.equals(baseline), "same-account character shares identical bonuses");
    }
    check(
        CollectionPassiveService.cacheHits() == hitsBefore + 20
            && CollectionPassiveService.cacheMisses() == missesBefore,
        "20 alternating multi-character queries achieve 100% cache hit rate");
  }

  private static void testCardDeckStatusRevisionInvalidation(Database db, String root)
      throws Exception {
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS account_vip"
            + " (account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
            + " membership_expire TEXT)");
    execSql(db, "INSERT OR REPLACE INTO p3_status_revision VALUES (101, 1), (102, 5), (103, 99)");

    // 1. 装配卡组：同账号全部角色 p3_status_revision 递增，Phase3Gear.revision() 变化，其他账号不受影响
    Phase3Gear.Revision rev101BeforeEquip = Phase3Gear.revision(db, 101L);
    Phase3Gear.Revision rev103BeforeEquip = Phase3Gear.revision(db, 103L);
    Phase3Gear.Revision rev102BeforeEquip = Phase3Gear.revision(db, 102L);
    Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Alpha", root, 3000L);
    Phase3Gear.Revision rev101AfterEquip = Phase3Gear.revision(db, 101L);
    Phase3Gear.Revision rev103AfterEquip = Phase3Gear.revision(db, 103L);
    Phase3Gear.Revision rev102AfterEquip = Phase3Gear.revision(db, 102L);
    check(
        rev101AfterEquip.sequence() > rev101BeforeEquip.sequence()
            && !rev101AfterEquip.equals(rev101BeforeEquip),
        "卡组装配后角色 101 的 p3_status_revision 与 Phase3Gear.revision 必须递增");
    check(
        rev103AfterEquip.sequence() > rev103BeforeEquip.sequence()
            && !rev103AfterEquip.equals(rev103BeforeEquip),
        "卡组装配后同账号角色 103 的 p3_status_revision 与 Phase3Gear.revision 必须同步递增");
    check(
        rev102AfterEquip.equals(rev102BeforeEquip),
        "卡组装配不得影响其他账号角色 102 的 p3_status_revision");
    check(
        Double.valueOf(37.0)
            .equals(CollectionPassiveService.bonuses(db, root, 101L).get("AttackPower")),
        "装配卡片后静态被动属性 AttackPower 生效");

    // 2. 卸下卡组：同账号全部角色 p3_status_revision 再次递增，不再残留已卸下卡片的静态被动属性
    Phase9WireCardCollection.unequipDeckSlot(db, 1L, 0, root);
    Phase3Gear.Revision rev101AfterUnequip = Phase3Gear.revision(db, 101L);
    Phase3Gear.Revision rev103AfterUnequip = Phase3Gear.revision(db, 103L);
    check(
        rev101AfterUnequip.sequence() > rev101AfterEquip.sequence()
            && !rev101AfterUnequip.equals(rev101AfterEquip),
        "卡组卸下后角色 101 的 p3_status_revision 与 Phase3Gear.revision 必须再次递增");
    check(
        rev103AfterUnequip.sequence() > rev103AfterEquip.sequence()
            && !rev103AfterUnequip.equals(rev103AfterEquip),
        "卡组卸下后同账号角色 103 的 p3_status_revision 与 Phase3Gear.revision 必须同步递增");
    check(
        Phase3Gear.revision(db, 102L).equals(rev102BeforeEquip),
        "卡组卸下不得影响其他账号角色 102 的 p3_status_revision");
    check(
        Double.valueOf(25.0)
            .equals(CollectionPassiveService.bonuses(db, root, 101L).get("AttackPower"))
            && Double.valueOf(25.0)
                .equals(CollectionPassiveService.bonuses(db, root, 103L).get("AttackPower")),
        "卡组卸下后同账号多角色均不再残留已卸下卡片的静态被动属性");

    // 3. 触发器覆盖 p9_card_deck_summary 直接 UPDATE / DELETE
    long revBeforeUpdate = Phase3Gear.revision(db, 101L).sequence();
    execSql(
        db,
        "UPDATE p9_card_deck_summary SET stat_value=stat_value+1"
            + " WHERE account_id=1 AND stat_key='total_wins'");
    long revAfterUpdate = Phase3Gear.revision(db, 101L).sequence();
    check(revAfterUpdate > revBeforeUpdate, "直接 UPDATE p9_card_deck_summary 触发修订号递增");

    // 4. 兜底路径：旧库无触发器时，recordBattleOutcome / upgradeCardStar 仍通过 persistSummary 同事务推进修订号
    execSql(db, "DROP TRIGGER IF EXISTS p9_rev_card_deck_summary_INSERT");
    execSql(db, "DROP TRIGGER IF EXISTS p9_rev_card_deck_summary_UPDATE");
    execSql(db, "DROP TRIGGER IF EXISTS p9_rev_card_deck_summary_DELETE");
    long rev101BeforeFallback = Phase3Gear.revision(db, 101L).sequence();
    long rev103BeforeFallback = Phase3Gear.revision(db, 103L).sequence();
    Phase9WireCardCollection.recordBattleOutcome(
        db, 1L, "Card_Alpha", CardDeckSupport.BattleOutcome.WIN, root);
    check(
        Phase3Gear.revision(db, 101L).sequence() == rev101BeforeFallback + 1
            && Phase3Gear.revision(db, 103L).sequence() == rev103BeforeFallback + 1,
        "无触发器旧库执行 recordBattleOutcome 时 persistSummary 兜底推进同账号全部角色修订号");

    // 5. 事务回滚原子性：汇总写入失败回滚时 p3_status_revision 不漂移
    long revBeforeAbort = Phase3Gear.revision(db, 101L).sequence();
    execSql(
        db,
        "CREATE TRIGGER abort_deck_rev_check BEFORE INSERT ON p9_card_deck_summary"
            + " BEGIN SELECT RAISE(ABORT,'simulated revision rollback'); END");
    rejects(
        () -> Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Alpha", root, 3001L),
        "卡组汇总写入失败应触发事务回滚");
    execSql(db, "DROP TRIGGER abort_deck_rev_check");
    check(
        Phase3Gear.revision(db, 101L).sequence() == revBeforeAbort,
        "卡组写事务回滚后 p3_status_revision 保持原值不漂移");
  }

  private static void testDeckSummaryEqualSumSubstitution(Database db, String root)
      throws Exception {
    execSql(db, "DELETE FROM p9_card_deck_summary WHERE account_id=1 AND is_static_stat=1");
    execSql(
        db,
        "INSERT INTO p9_card_deck_summary(account_id,stat_key,stat_value,is_static_stat)"
            + " VALUES (1,'AttackPower',20.0,1)");
    Map<String, Double> before = CollectionPassiveService.bonuses(db, root, 101L);
    check(Double.valueOf(45.0).equals(before.get("AttackPower"))
            && !before.containsKey("MagicPower"),
        "initial deck summary AttackPower=20 merged with pet AttackPower=25");

    // Equal count (1) and equal sum (20.0) key substitution without explicit invalidation
    execSql(db, "DELETE FROM p9_card_deck_summary WHERE account_id=1 AND is_static_stat=1");
    execSql(
        db,
        "INSERT INTO p9_card_deck_summary(account_id,stat_key,stat_value,is_static_stat)"
            + " VALUES (1,'MagicPower',20.0,1)");
    Map<String, Double> afterSwap = CollectionPassiveService.bonuses(db, root, 101L);
    check(Double.valueOf(25.0).equals(afterSwap.get("AttackPower"))
            && Double.valueOf(20.0).equals(afterSwap.get("MagicPower")),
        "equal-sum deck stat key swap detected without stale read");

    // Equal count (2) and equal sum (20.0) value redistribution without explicit invalidation
    execSql(db, "DELETE FROM p9_card_deck_summary WHERE account_id=1 AND is_static_stat=1");
    execSql(
        db,
        "INSERT INTO p9_card_deck_summary(account_id,stat_key,stat_value,is_static_stat)"
            + " VALUES (1,'AttackPower',10.0,1),(1,'MagicPower',10.0,1)");
    Map<String, Double> split1 = CollectionPassiveService.bonuses(db, root, 101L);
    check(Double.valueOf(35.0).equals(split1.get("AttackPower"))
            && Double.valueOf(10.0).equals(split1.get("MagicPower")),
        "two-stat deck summary applied");
    execSql(db, "DELETE FROM p9_card_deck_summary WHERE account_id=1 AND is_static_stat=1");
    execSql(
        db,
        "INSERT INTO p9_card_deck_summary(account_id,stat_key,stat_value,is_static_stat)"
            + " VALUES (1,'AttackPower',15.0,1),(1,'MagicPower',5.0,1)");
    Map<String, Double> split2 = CollectionPassiveService.bonuses(db, root, 101L);
    check(Double.valueOf(40.0).equals(split2.get("AttackPower"))
            && Double.valueOf(5.0).equals(split2.get("MagicPower")),
        "equal-sum value redistribution detected without stale read");

    // Clean up synthetic deck summary rows so downstream tests see clean state
    execSql(db, "DELETE FROM p9_card_deck_summary WHERE account_id=1 AND is_static_stat=1");
  }

  private static void testCacheSqlExceptionContract(String root) throws Exception {
    Path errDir = Files.createTempDirectory("loop-g07-err-");
    try (Database errDb =
        new Database(
            errDir.resolve("err.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      execSql(errDb, "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER)");
      execSql(errDb, "INSERT INTO game_character VALUES (201, 10)");
      execSql(errDb, "CREATE TABLE p9_card_deck_summary (broken_col INTEGER)");

      boolean threw = false;
      try {
        CollectionPassiveService.bonuses(errDb, root, 201L);
      } catch (IllegalStateException expected) {
        threw = expected.getCause() instanceof java.sql.SQLException;
      }
      check(threw, "SQLException throws IllegalStateException instead of returning empty map");

      // Repair schema -> cache must not have been polluted with an empty result
      execSql(errDb, "DROP TABLE p9_card_deck_summary");
      execSql(
          errDb,
          "CREATE TABLE p9_card_deck_summary (account_id INTEGER NOT NULL,"
              + " stat_key TEXT NOT NULL, stat_value REAL NOT NULL,"
              + " is_static_stat INTEGER NOT NULL DEFAULT 1)");
      execSql(errDb, "INSERT INTO p9_card_deck_summary VALUES (10, 'AttackPower', 7.0, 1)");
      Map<String, Double> recovered = CollectionPassiveService.bonuses(errDb, root, 201L);
      check(Double.valueOf(7.0).equals(recovered.get("AttackPower")),
          "failed query did not pollute cache and recovered cleanly after DB fix");
    } finally {
      try (var stream = Files.walk(errDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testSoulInventoryCapacitySlotsAndRollback(Database db, String root)
      throws Exception {
    long s0 = Phase9WireSoulInventory.storeSoulAtSlot(db, 101L, "Soul_Fire", 0, true, 0);
    long s1 = Phase9WireSoulInventory.storeSoulAtSlot(db, 101L, "Soul_Ice", 1, true, 1);
    long s2 = Phase9WireSoulInventory.storeSoulAtSlot(db, 101L, "Soul_Fire", 0, false, 2);

    // Slot move & swap + bounds/duplicate rejection
    Phase9WireSoulInventory.moveOrSwapSlot(db, 101L, 0, 5);
    check(Phase9WireSoulInventory.listSlots(db, 101L).get(5).equals(s0)
            && !Phase9WireSoulInventory.listSlots(db, 101L).containsKey(0),
        "move soul to empty slot");
    Phase9WireSoulInventory.moveOrSwapSlot(db, 101L, 5, 1);
    var slots = Phase9WireSoulInventory.listSlots(db, 101L);
    check(slots.get(1).equals(s0) && slots.get(5).equals(s1), "swap two occupied soul slots");
    rejects(() -> Phase9WireSoulInventory.moveOrSwapSlot(db, 101L, 1, 1), "self move");
    rejects(() -> Phase9WireSoulInventory.moveOrSwapSlot(db, 101L, 0, 3), "move from empty slot");
    rejects(() -> Phase9WireSoulInventory.moveOrSwapSlot(db, 101L, -1, 3), "negative slot");
    rejects(() -> Phase9WireSoulInventory.moveOrSwapSlot(db, 101L, 1, 256), "slot >= 256");

    // Equip / unequip & duplicate rejection
    rejects(() -> Phase9WireSoulInventory.equipSoul(db, 101L, s2), "equip unidentified soul");
    Phase9WireSoulInventory.equipSoul(db, 101L, s0);
    rejects(() -> Phase9WireSoulInventory.equipSoul(db, 101L, s0), "duplicate equip");
    rejects(() -> Phase9WireSoulInventory.disassembleSouls(db, 101L, List.of(s0)), "disassemble equipped soul");
    Phase9WireSoulInventory.equipSoul(db, 101L, s1);
    check(scalar(db, "SELECT equipped FROM p9_souls WHERE oid=" + s0) == 0
            && scalar(db, "SELECT equipped FROM p9_souls WHERE oid=" + s1) == 1,
        "equipping second soul unequips first");
    Phase9WireSoulInventory.unequipSoul(db, 101L, s1);
    rejects(() -> Phase9WireSoulInventory.unequipSoul(db, 101L, s1), "duplicate unequip");

    // Disassemble validation & rollback
    rejects(() -> Phase9WireSoulInventory.disassembleSouls(db, 101L, List.of(s0, s0)), "duplicate oid in batch");
    execSql(
        db,
        "CREATE TRIGGER abort_soul_essence BEFORE UPDATE ON p9_goods"
            + " BEGIN SELECT RAISE(ABORT,'simulated essence failure'); END");
    rejects(() -> Phase9WireSoulInventory.disassembleSouls(db, 101L, List.of(s0, s1)),
        "disassemble rollback on essence credit failure");
    execSql(db, "DROP TRIGGER abort_soul_essence");
    check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=101") == 3
            && Phase9WireSoulInventory.listSlots(db, 101L).size() == 3,
        "zero soul loss or slot drift on rollback");

    long essenceBefore = scalar(db, "SELECT n FROM p9_goods WHERE owner=101 AND item='P9_Essence'");
    check(Phase9WireSoulInventory.disassembleSouls(db, 101L, List.of(s0, s1)) == 2, "disassemble 2 souls");
    check(scalar(db, "SELECT n FROM p9_goods WHERE owner=101 AND item='P9_Essence'") == essenceBefore + 2
            && scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=101") == 1
            && Phase9WireSoulInventory.listSlots(db, 101L).size() == 1,
        "disassemble deleted souls, freed slots, credited essence");

    // Capacity limit 256 check on character 102
    for (int slot = 0; slot < Phase9WireSoulInventory.MAX_SOUL_CAPACITY; slot++) {
      Phase9WireSoulInventory.storeSoulAtSlot(db, 102L, "Soul_Fire", 0, false, slot);
    }
    check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=102") == 256, "filled to 256 capacity");
    rejects(() -> Phase9WireSoulInventory.storeSoulAtSlot(db, 102L, "Soul_Fire", 0, false, 0),
        "257th soul rejected at capacity");
  }

  private static Path prepareExtendedResources(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("CrestCollectionInfo_CN.xml"),
        """
        <allm><CrestCollectionInfo>
          <Crests>
            <item><key value="Crest_A"/><value value="1"/></item>
            <item><key value="Crest_B"/><value value="2"/></item>
          </Crests>
          <CollectionGroups><item><Collections>
            <item><Id value="CrestGroup_AB"/>
              <Crests><item value="Crest_A"/><item value="Crest_B"/></Crests>
            </item>
          </Collections></item></CollectionGroups>
          <CollectionEffects>
            <item><Id value="CrestGroup_AB"/>
              <Crests><item value="Crest_A"/><item value="Crest_B"/></Crests>
              <Status><item><key value="CriticalDamage"/><value value="18.5"/></item></Status>
            </item>
          </CollectionEffects>
        </CrestCollectionInfo></allm>
        """);
    Files.writeString(
        dbDir.resolve("PetCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="PetEquipped"/><TargetItemIds><item value="Item_Pet_Eq"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="10.0"/></item></RewardStatus>
          </item>
          <item><Id value="PetExpired"/><TargetItemIds><item value="Item_Pet_Exp"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="10.0"/></item></RewardStatus>
          </item>
          <item><Id value="PetValid"/><TargetItemIds><item value="Item_Pet_Ok"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="10.0"/></item></RewardStatus>
          </item>
          <item><Id value="PetEmpty"/>
            <RewardStatus><item><key value="AttackPower"/><value value="99.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    return root;
  }

  private static void seedExtendedSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 50000)");
    execSql(
        db,
        "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, item_id TEXT NOT NULL,"
            + " stack_count INTEGER NOT NULL DEFAULT 1, slot_index INTEGER DEFAULT 0,"
            + " tab INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, expire_time TEXT)");
    execSql(
        db,
        "CREATE TABLE p4_account_collection (account_id INTEGER NOT NULL,"
            + " category TEXT NOT NULL, collection_id TEXT NOT NULL,"
            + " PRIMARY KEY(account_id,category,collection_id))");
    execSql(
        db,
        "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
            + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'alice')");
    execSql(db, "INSERT INTO game_character VALUES (101,1,'HeroA',60,50000)");
    execSql(
        db,
        "INSERT INTO ItemInfo(Id,Grade,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + " ('Crest_Item_A','MIDDLE','CrestId','Crest_A'),"
            + " ('Crest_Item_B','MIDDLE','CrestId','Crest_B')");
    execSql(
        db,
        "INSERT INTO character_inventory(character_id,item_id,stack_count,slot_index,tab,equipped,expire_time)"
            + " VALUES"
            + " (101,'Crest_Item_A',1,1,1,0,NULL),"
            + " (101,'Crest_Item_B',1,2,1,0,NULL),"
            + " (101,'Item_Pet_Eq',1,10,1,1,NULL),"
            + " (101,'Item_Pet_Exp',1,11,1,0,'2000-01-01 00:00:00'),"
            + " (101,'Item_Pet_Ok',1,12,1,0,'2099-01-01 00:00:00')");
    execSql(db, "INSERT INTO p4_account_collection VALUES (1,'TRANSFORM','Transform_Hero')");
  }

  private static void testFallbackCrestSyncValidationAndAppearanceBounds(Path tmpDir)
      throws Exception {
    String extRoot = prepareExtendedResources(tmpDir.resolve("res-ext")).toString();
    String dbPath = tmpDir.resolve("g07-ext.db").toString();
    try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      seedExtendedSchema(db);
      var clock = Clock.fixed(Instant.ofEpochSecond(1_720_000_000L), ZoneOffset.UTC);
      var game = new Phase9Endgame(db, 101L, extRoot, clock);

      // 1. Fallback 0x5B01 syncs single crest and only settles group once all members are registered
      Packet first = Phase9GameplayRouter.dispatch(game, wirePacket(0x5B01, 1), null, 1, 10L);
      check(first.body()[0] == 0, "fallback first crest accepted");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_account_collection WHERE account_id=1"
                      + " AND category='CREST' AND collection_id='Crest_A'")
              == 1,
          "fallback single crest written to p4_account_collection");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_account_collection WHERE account_id=1"
                      + " AND category='CREST' AND collection_id='CrestGroup_AB'")
              == 0,
          "partial multi-member crest group not prematurely settled");
      var pPartial = Phase9WireEquipmentCollections.categoryProgress(db, extRoot, 1L, Category.CREST);
      check(
          pPartial.unlockedCount() == 0 && pPartial.totalCount() == 1,
          "CREST progress remains 0/1 before group completion");
      check(
          !CollectionPassiveService.bonuses(db, extRoot, 101L).containsKey("CriticalDamage"),
          "crest group passive not granted before completion");

      Packet second = Phase9GameplayRouter.dispatch(game, wirePacket(0x5B01, 2), null, 1, 11L);
      check(second.body()[0] == 0, "fallback second crest accepted");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_account_collection WHERE account_id=1"
                      + " AND category='CREST' AND collection_id='Crest_B'")
              == 1,
          "fallback second crest written to p4_account_collection");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_account_collection WHERE account_id=1"
                      + " AND category='CREST' AND collection_id='CrestGroup_AB'")
              == 1,
          "completed crest group settled into p4_account_collection");
      var pFull = Phase9WireEquipmentCollections.categoryProgress(db, extRoot, 1L, Category.CREST);
      check(
          pFull.unlockedCount() == 1 && pFull.totalCount() == 1 && pFull.percentage() == 100.0,
          "CREST progress updated to 1/1 immediately");
      check(
          Double.valueOf(18.5)
              .equals(CollectionPassiveService.bonuses(db, extRoot, 101L).get("CriticalDamage")),
          "CREST group passive stat active immediately after fallback 0x5B01");

      // 2. Reject equipped item, expired TEXT expire_time item, and empty-condition entry
      rejects(
          () -> Phase9WireEquipmentCollections.registerEntry(db, extRoot, 101L, Category.PET, "PetEquipped"),
          "equipped item rejected for collection registration");
      rejects(
          () -> Phase9WireEquipmentCollections.registerEntry(db, extRoot, 101L, Category.PET, "PetExpired"),
          "expired TEXT expire_time item rejected for collection registration");
      rejects(
          () -> Phase9WireEquipmentCollections.registerEntry(db, extRoot, 101L, Category.PET, "PetEmpty"),
          "empty-condition entry rejected for collection registration");
      Phase9WireEquipmentCollections.registerEntry(db, extRoot, 101L, Category.PET, "PetValid");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_account_collection WHERE account_id=1"
                      + " AND category='PET' AND collection_id='PetValid'")
              == 1,
          "unequipped non-expired item accepted");

      // 3. Reject negative and out-of-bounds 0xE9F1 appearance slots, accept valid slot
      Packet negSlot =
          Phase9GameplayRouter.dispatch(game, wirePacket(0xE9F1, "Transform_Hero", -5), null, 1, 12L);
      Packet overSlot =
          Phase9GameplayRouter.dispatch(game, wirePacket(0xE9F1, "Transform_Hero", 64), null, 1, 13L);
      check(negSlot.body()[0] == 1 && overSlot.body()[0] == 1, "0xE9F1 rejects negative and >=64 slots");
      check(scalar(db, "SELECT count(*) FROM p9_selection WHERE owner=101") == 0,
          "rejected 0xE9F1 wrote no selection row");
      Packet okSlot =
          Phase9GameplayRouter.dispatch(game, wirePacket(0xE9F1, "Transform_Hero", 0), null, 1, 14L);
      check(okSlot.body()[0] == 0, "0xE9F1 accepts valid slot 0");
      check(scalar(db, "SELECT kind FROM p9_selection WHERE owner=101") == 0,
          "0xE9F1 persisted valid slot 0");
    }
  }

  private static void testSoulSlotBackfillEnhanceAndSynthesis(Database db, String root)
      throws Exception {
    execSql(db, "INSERT OR REPLACE INTO game_character VALUES (103,1,'HeroC',60,50000),(104,2,'HeroD',60,50000)");
    execSql(db, "DELETE FROM character_inventory WHERE character_id IN (103,104)");
    execSql(db, "DELETE FROM p9_goods WHERE owner IN (103,104)");
    execSql(db, "DELETE FROM p9_souls WHERE owner IN (103,104)");
    execSql(
        db,
        "INSERT INTO character_inventory(character_id,item_id,stack_count,slot_index,tab)"
            + " VALUES (103,'Item_Soul_Fire',10,22,1)");
    execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES (103,'P9_Essence',20)");
    execSql(
        db,
        "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES (103,'Soul_Fire',0,0,0)");
    long legacyOid = scalar(db, "SELECT oid FROM p9_souls WHERE owner=103");

    // Read-only listSlots projects historical soul without creating p9_soul_slot table
    Map<Integer, Long> projected = Phase9WireSoulInventory.listSlots(db, 103L);
    check(projected.size() == 1 && Long.valueOf(legacyOid).equals(projected.get(0)),
        "read-only listSlots projects legacy soul to slot 0");
    check(scalar(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p9_soul_slot'")
            == 0,
        "read-only listSlots must not create p9_soul_slot");

    // 0x4496 open stones creates p9_soul_slot and backfills legacy soul + assigns new souls
    var clock = Clock.fixed(Instant.ofEpochSecond(1_720_000_000L), ZoneOffset.UTC);
    var game = new Phase9Endgame(db, 103L, root, clock);
    Packet opened = Phase9GameplayRouter.dispatch(game, wirePacket(0x4496, 22, 2), null, 1, 10L);
    check(opened.body()[0] == 0, "0x4496 open 2 soul stones");
    check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=103") == 3
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=103") == 3
            && Phase9WireSoulInventory.listSlots(db, 103L).size() == 3,
        "0x4496 backfills legacy soul and syncs all 3 slots");

    // Untracked soul backfilled before storeSoulAtSlot checks target slot occupancy
    execSql(
        db,
        "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES (103,'Soul_Fire',0,0,0)");
    rejects(() -> Phase9WireSoulInventory.storeSoulAtSlot(db, 103L, "Soul_Fire", 0, false, 3),
        "storeSoulAtSlot must backfill untracked soul before checking slot 3");
    long storedOid = Phase9WireSoulInventory.storeSoulAtSlot(db, 103L, "Soul_Fire", 0, false, 5);
    Map<Integer, Long> syncedSlots = Phase9WireSoulInventory.listSlots(db, 103L);
    check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=103") == 5
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=103") == 5
            && Long.valueOf(storedOid).equals(syncedSlots.get(5)),
        "storeSoulAtSlot keeps p9_souls and p9_soul_slot 1:1");

    // 0x0BA8 rejects unidentified soul and rolls back P9_Essence
    long essenceBefore = scalar(db, "SELECT n FROM p9_goods WHERE owner=103 AND item='P9_Essence'");
    Packet failEnhance =
        Phase9GameplayRouter.dispatch(game, wirePacket(0x0BA8, legacyOid), null, 1, 11L);
    check(failEnhance.body()[0] == 1, "0x0BA8 rejects unidentified soul");
    check(scalar(db, "SELECT lvl FROM p9_souls WHERE oid=" + legacyOid) == 0
            && scalar(db, "SELECT n FROM p9_goods WHERE owner=103 AND item='P9_Essence'")
                == essenceBefore,
        "unidentified 0x0BA8 leaves level unchanged and rolls back essence");

    // Identify then enhance succeeds
    Packet identified =
        Phase9GameplayRouter.dispatch(game, wirePacket(0x632F, List.of(legacyOid), 0), null, 1, 12L);
    check(identified.body()[0] == 0, "0x632F identify soul");
    Packet okEnhance =
        Phase9GameplayRouter.dispatch(game, wirePacket(0x0BA8, legacyOid), null, 1, 13L);
    check(okEnhance.body()[0] == 0
            && scalar(db, "SELECT lvl FROM p9_souls WHERE oid=" + legacyOid) == 1
            && scalar(db, "SELECT n FROM p9_goods WHERE owner=103 AND item='P9_Essence'")
                == essenceBefore - 1,
        "identified 0x0BA8 increments level and deducts 1 essence");

    // 0x24FC synthesis of 3 identified lvl=5 souls preserves lvl=5 and identified=1
    long hi1 = Phase9WireSoulInventory.storeSoulAtSlot(db, 103L, "Soul_Ice", 5, true, 10);
    long hi2 = Phase9WireSoulInventory.storeSoulAtSlot(db, 103L, "Soul_Ice", 5, true, 11);
    long hi3 = Phase9WireSoulInventory.storeSoulAtSlot(db, 103L, "Soul_Ice", 5, true, 12);
    Packet synthHigh =
        Phase9GameplayRouter.dispatch(
            game, wirePacket(0x24FC, Map.of(1, List.of(hi1, hi2, hi3))), null, 1, 14L);
    check(synthHigh.body()[0] == 0, "0x24FC high-level identified synthesis succeeds");
    long synthHighOid = scalar(db, "SELECT max(oid) FROM p9_souls WHERE owner=103 AND kind='Soul_Ice'");
    check(scalar(db, "SELECT lvl FROM p9_souls WHERE oid=" + synthHighOid) == 5
            && scalar(db, "SELECT identified FROM p9_souls WHERE oid=" + synthHighOid) == 1
            && scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=103")
                == scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=103"),
        "0x24FC preserves lvl=5 and identified=1 for 3 identified lvl=5 souls");

    // 0x24FC synthesis of 3 unidentified lvl=0 souls remains compatible (lvl=1, identified=0)
    long lo1 = Phase9WireSoulInventory.storeSoulAtSlot(db, 103L, "Soul_Ice", 0, false, 13);
    long lo2 = Phase9WireSoulInventory.storeSoulAtSlot(db, 103L, "Soul_Ice", 0, false, 14);
    long lo3 = Phase9WireSoulInventory.storeSoulAtSlot(db, 103L, "Soul_Ice", 0, false, 15);
    Packet synthLow =
        Phase9GameplayRouter.dispatch(
            game, wirePacket(0x24FC, Map.of(1, List.of(lo1, lo2, lo3))), null, 1, 15L);
    check(synthLow.body()[0] == 0, "0x24FC unidentified lvl=0 synthesis succeeds");
    long synthLowOid = scalar(db, "SELECT max(oid) FROM p9_souls WHERE owner=103 AND kind='Soul_Ice'");
    check(synthLowOid > synthHighOid
            && scalar(db, "SELECT lvl FROM p9_souls WHERE oid=" + synthLowOid) == 1
            && scalar(db, "SELECT identified FROM p9_souls WHERE oid=" + synthLowOid) == 0,
        "0x24FC keeps lvl=1 identified=0 compatibility for 3 unidentified lvl=0 souls");

    // 256 historical untracked souls: read-only projection returns 256, 257th write rejected
    for (int i = 0; i < Phase9WireSoulInventory.MAX_SOUL_CAPACITY; i++) {
      execSql(
          db,
          "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES (104,'Soul_Fire',0,0,0)");
    }
    check(Phase9WireSoulInventory.listSlots(db, 104L).size() == 256
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=104") == 0,
        "read-only listSlots projects 256 untracked souls without writing");
    rejects(() -> Phase9WireSoulInventory.storeSoulAtSlot(db, 104L, "Soul_Fire", 0, false, 0),
        "257th soul rejected after backfilling 256 historical souls");
    check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=104") == 256,
        "historical soul count remains 256 after capacity rejection");
  }

  private static void testOrphanSoulSlotSelfHealingAndReadFilter(Database db, String root)
      throws Exception {
    execSql(
        db,
        "INSERT OR REPLACE INTO game_character VALUES (105,1,'HeroE',60,50000),(106,2,'HeroF',60,50000)");
    execSql(db, "DELETE FROM character_inventory WHERE character_id IN (105,106)");
    execSql(db, "DELETE FROM p9_souls WHERE owner IN (105,106)");
    execSql(db, "DELETE FROM p9_soul_slot WHERE owner IN (105,106)");

    // 1. 注入孤儿槽位：只读 listSlots 过滤幽灵 oid 且不写库，正常灵魂槽位索引不变
    long realOid = Phase9WireSoulInventory.storeSoulAtSlot(db, 105L, "Soul_Fire", 1, true, 0);
    execSql(db, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES (105, 3, 999999)");
    Map<Integer, Long> readView = Phase9WireSoulInventory.listSlots(db, 105L);
    check(
        readView.size() == 1
            && Long.valueOf(realOid).equals(readView.get(0))
            && !readView.containsKey(3),
        "只读 listSlots 过滤孤儿槽位且保留正常灵魂原槽位");
    check(
        scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=105 AND oid=999999") == 1,
        "只读 listSlots 不修改数据库中的孤儿行");

    // 2. moveOrSwapSlot 写事务自愈：可正常移入孤儿槽位并清除孤儿行
    Phase9WireSoulInventory.moveOrSwapSlot(db, 105L, 0, 3);
    Map<Integer, Long> afterMove = Phase9WireSoulInventory.listSlots(db, 105L);
    check(
        afterMove.size() == 1
            && Long.valueOf(realOid).equals(afterMove.get(3))
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=105 AND oid=999999") == 0
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=105") == 1,
        "moveOrSwapSlot 清理孤儿行并成功移入目标槽位");

    // 3. storeSoulAtSlot 写事务自愈：再次注入孤儿行后可直接写入该槽位并保持 1:1
    execSql(db, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES (105, 4, 888888)");
    long storedAtOrphan = Phase9WireSoulInventory.storeSoulAtSlot(db, 105L, "Soul_Ice", 2, true, 4);
    Map<Integer, Long> afterStore = Phase9WireSoulInventory.listSlots(db, 105L);
    check(
        afterStore.size() == 2
            && Long.valueOf(realOid).equals(afterStore.get(3))
            && Long.valueOf(storedAtOrphan).equals(afterStore.get(4))
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=105 AND oid=888888") == 0
            && scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=105") == 2
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=105") == 2,
        "storeSoulAtSlot 清理孤儿行并成功写入原孤儿槽位");

    // 4. 孤儿行与未入槽历史灵魂共存：先删孤儿再补缺失，复用低编号空槽且保留正常灵魂原位
    execSql(db, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES (105, 0, 777777)");
    execSql(
        db,
        "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES (105,'Soul_Fire',0,0,0)");
    long legacyOid = scalar(db, "SELECT max(oid) FROM p9_souls WHERE owner=105");
    long extraOid = Phase9WireSoulInventory.storeSoulAtSlot(db, 105L, "Soul_Fire", 0, false, 6);
    Map<Integer, Long> afterCoexist = Phase9WireSoulInventory.listSlots(db, 105L);
    check(
        afterCoexist.size() == 4
            && Long.valueOf(legacyOid).equals(afterCoexist.get(0))
            && Long.valueOf(realOid).equals(afterCoexist.get(3))
            && Long.valueOf(storedAtOrphan).equals(afterCoexist.get(4))
            && Long.valueOf(extraOid).equals(afterCoexist.get(6))
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=105 AND oid=777777") == 0,
        "孤儿行与未入槽历史灵魂共存时先回收低编号孤儿槽并保持正常灵魂原位");

    // 5. 255 个真实灵魂 + 1 条孤儿槽位：0x4496 开魂石成功写入第 256 个灵魂且保持 256:256
    for (int slot = 0; slot < Phase9WireSoulInventory.MAX_SOUL_CAPACITY - 1; slot++) {
      Phase9WireSoulInventory.storeSoulAtSlot(db, 106L, "Soul_Fire", 0, false, slot);
    }
    execSql(db, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES (106, 255, 666666)");
    execSql(
        db,
        "INSERT INTO character_inventory(character_id,item_id,stack_count,slot_index,tab)"
            + " VALUES (106,'Item_Soul_Fire',1,30,1)");
    check(
        Phase9WireSoulInventory.listSlots(db, 106L).size() == 255
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=106") == 256,
        "255 真实灵魂加 1 孤儿槽位时 listSlots 仅暴露 255 个真实灵魂");
    var clock = Clock.fixed(Instant.ofEpochSecond(1_720_000_000L), ZoneOffset.UTC);
    var game = new Phase9Endgame(db, 106L, root, clock);
    Packet openLast = Phase9GameplayRouter.dispatch(game, wirePacket(0x4496, 30, 1), null, 1, 20L);
    check(openLast.body()[0] == 0, "255 真实灵魂加 1 孤儿槽位时 0x4496 开魂石成功写入第 256 个灵魂");
    check(
        scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=106") == 256
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=106") == 256
            && scalar(db, "SELECT count(*) FROM p9_soul_slot WHERE owner=106 AND oid=666666") == 0
            && Phase9WireSoulInventory.listSlots(db, 106L).size() == 256,
        "0x4496 自愈后 p9_souls 与 p9_soul_slot 保持 256:256");

    // 6. 无 p9_souls 表的极简库上调用只读 listSlots 不抛缺表异常
    Path minDir = Files.createTempDirectory("loop-g07-min-soul-");
    try (Database minDb =
        new Database(
            minDir.resolve("min.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      execSql(
          minDb,
          "CREATE TABLE p9_soul_slot(owner INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " oid INTEGER NOT NULL, PRIMARY KEY(owner,slot_index), UNIQUE(owner,oid))");
      execSql(minDb, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES (201, 2, 42)");
      Map<Integer, Long> minimalView = Phase9WireSoulInventory.listSlots(minDb, 201L);
      check(
          minimalView.size() == 1 && Long.valueOf(42L).equals(minimalView.get(2)),
          "无 p9_souls 表的极简测试库调用 listSlots 不抛缺表异常");
    } finally {
      try (var stream = Files.walk(minDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}

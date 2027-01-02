// 【模块职责】真实独立 SQLite 中复核家园、钓鱼、装备、阶段9奖励与正常回读。
// 【上下游】原生产业务入口和自有最小定义；不使用实际玩家存档或公开监听。
// 【不变量】原输入、数值、回复与事务保持确定；异常恢复必须核对持久内容。
// 【修改指南】只在隔离数据库验证实际业务回滚和正常重新提交。
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.feature.*;
import org.jfzr.physics.*;
import org.jfzr.protocol.*;

/**
 * Executes the production SQLite services, request parser, and backup/recovery code on new files
 * only.
 */
public final class Phase9EndgameAndWaterRegression {
  private static final class TestClock extends Clock {
    private long sec = 1_720_000_000L;

    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    public Clock withZone(ZoneId zoneId) {
      return Clock.fixed(instant(), zoneId);
    }

    public Instant instant() {
      return Instant.ofEpochSecond(sec);
    }
  }

  interface Operation {
    void run() throws Exception;
  }

  private static int count;

  private static void check(boolean pass) {
    if (!pass) {
      throw new AssertionError("Assertion " + (count + 1));
    }

    count++;
  }

  private static void rejects(Operation op) throws Exception {
    try {
      op.run();
    } catch (IllegalArgumentException denied) {
      count++;
      return;
    }
    throw new AssertionError("Should reject " + (count + 1));
  }

  static Packet request(int op, byte[] payload) {
    byte[] currentPayload = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + currentPayload.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    currentPayload[currentPayload.length - 2] = (byte) (crc >>> 8);
    currentPayload[currentPayload.length - 1] = (byte) crc;
    return new Packet(op, currentPayload);
  }

  static void prepare(Path dir, Database db) throws Exception {
    Path sdb = Files.createDirectories(dir.resolve("Common/Database"));
    Files.writeString(
        sdb.resolve("PetCollectionInfo_CN.xml"),
        """
            <allm><Collections><item><Id value="Pet1"/><TargetItemIds><item value="Pup"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="4.5"/></item></RewardStatus>
            </item></Collections></allm>""");
    Files.writeString(
        sdb.resolve("PlantInfo_CN.xml"),
        """
            <allm><Objects><item><Id value="Plant_Drogon_Egg"/></item></Objects></allm>""");
    Files.writeString(
        sdb.resolve("RaidInfo_CN.xml"),
        """
            <allm><RaidInfo><RegionInfos><item><key value="RgRd01"/><value><MaxMemberSize value="8"/>
            <StepInfos><item><key value="1"/><value><ClearLimitSeconds value="600"/><StageInfos>
            <item><key value="RgRd01_St01"/></item></StageInfos>
            </value></item></StepInfos></value></item></RegionInfos></RaidInfo></allm>""");
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Endgame.install(db);
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute(
          "INSERT INTO account(id,login,password_hash) VALUES(10,'player',''),(20,'guest','')");
      statement.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'A1',1,60,5000),(2,20,0,'B1',1,60,0)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id,category,collection_id,"
              + "PRIMARY KEY(account_id,category,collection_id))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(character_id,item_id,stack_count)");
      statement.execute(
          "INSERT INTO character_inventory(character_id,item_id,stack_count) VALUES(1,'Pup',1)");
      statement.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      statement.execute(
          "INSERT INTO ItemInfo(Id) VALUES('Avatar_Green'),('Material_A'),('Event_Bind_EnhanceStone')");
    }
  }

  private static void water(Path dir, Phase9Endgame game, TestClock clock) throws Exception {
    Path nav = dir.resolve("water_zones_nav.json");
    Files.writeString(
        nav,
        """
            {"version":1,"zones":[{"map":"test","polygon":[[0,0],[8,0],[8,8],[0,8]],
            "surfaceY":1,"limit":1.2,"drag":0.7,"depth":[0.3,0.6,0.8,0.5]}]}""");
    var serverPhysicsWorld =
        new ServerPhysicsWorld(
            true, List.of(), WaterZoneInteractionService.load(nav), true, event -> {});
    rejects(() -> game.prepare(serverPhysicsWorld, 4, 0));
    serverPhysicsWorld.observe(4, "test", new Vec(2, 1, 2), 1L);
    var prep =
        Phase9GameplayRouter.dispatch(game, request(0x5A69, new byte[0]), serverPhysicsWorld, 4, 2);
    check(prep.opcode() == 0x99D6 && prep.bodyLength() == 8 && prep.body()[0] == 0);
    rejects(() -> game.catchFish(serverPhysicsWorld, 4, 5));
    clock.sec += 4;
    rejects(() -> game.catchFish(serverPhysicsWorld, 5, 4_000_000_000L));
    var caught =
        Phase9GameplayRouter.dispatch(
            game, request(0x1893, new byte[0]), serverPhysicsWorld, 4, 4_000_000_000L);
    check(caught.opcode() == 0x92AD && caught.bodyLength() == 17 && caught.body()[0] == 0);
    rejects(() -> game.catchFish(serverPhysicsWorld, 4, 4_000_000_001L));
    check(game.count("P9_Essence") == 1);
    var bad = request(0x1893, new byte[0]);
    byte[] bytes = bad.body();
    bytes[2] ^= 1;
    rejects(
        () ->
            Phase9GameplayRouter.dispatch(
                game, new Packet(0x1893, bytes), serverPhysicsWorld, 4, 0));
    rejects(
        () ->
            Phase9GameplayRouter.dispatch(
                game, request(0x402B, new byte[1]), serverPhysicsWorld, 4, 0));
    rejects(
        () ->
            Phase9GameplayRouter.dispatch(
                game, request(0x3C1B, new byte[0]), serverPhysicsWorld, 4, 0));
    rejects(() -> game.prepare(serverPhysicsWorld, 4, 8_000_000_000L));
    System.out.println("PASS water, CRC, freshness, catch-once and opaque-structure refusal");
  }

  private static void lifecycle(Path dir, Database db, TestClock clock) throws Exception {
    var game = new Phase9Endgame(db, 1, dir.toString(), clock);
    var other = new Phase9Endgame(db, 2, dir.toString(), clock);
    rejects(() -> other.collect("Pet1"));
    game.bookmark("Pet1", true);
    check(game.collect("Pet1"));
    check(!game.collect("Pet1"));
    check(CollectionPassiveService.bonuses(db, dir.toString(), 1).get("AttackPower") == 4.5);
    check(CollectionPassiveService.bonuses(db, dir.toString(), 2).isEmpty());
    water(dir, game, clock);
    int force = (int) OpcodeHash.hash("Force01");
    rejects(() -> game.activate(force, 0));
    rejects(() -> game.unlock((int) OpcodeHash.hash("Force03")));
    Packet response =
        Phase9GameplayRouter.dispatch(
            game, request(0x1259, new PacketWriter().u32(force).toByteArray()), null, 0, 0);
    check(response.opcode() == 0xA342 && response.bodyLength() == 8 && response.body()[0] == 0);
    game.activate(force, 0);
    game.change(force, (int) OpcodeHash.hash("Force01_LOW"));
    game.save(force);
    check(game.enhance(0) == 1);
    rejects(() -> game.enhance(0));
    rejects(() -> game.sow("bad"));
    game.sow("Plant_Drogon_Egg");
    rejects(() -> game.sow("Plant_Drogon_Egg"));
    rejects(() -> game.harvest(0));
    game.explore(1, 0);
    rejects(() -> other.explore(1, 0));
    rejects(() -> game.returnPet(0));
    clock.sec += 601;
    game.harvest(0);
    check(game.returnPet(0) == 1);
    rejects(() -> game.harvest(0));
    rejects(() -> game.returnPet(0));
    check(game.count("P9_Essence") == 3);
    System.out.println(
        "PASS collection passive, force, garden, pet ownership and read-after-commit");
    marketAndRaid(game, other, clock, dir);
  }

  private static int query(Path file) throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
        var stmt = connection.createStatement();
        var row = stmt.executeQuery("SELECT n FROM p9_goods WHERE item='P9_Essence' AND owner=1")) {
      check(row.next());
      return row.getInt(1);
    }
  }

  private static void guard(Path file) throws Exception {
    check(query(file) == 3);
    try (var saveGuardianService = new SaveGuardianService(file, 2)) {
      check(!saveGuardianService.recoverIfNeeded());
      saveGuardianService.snapshot();
      Path second = saveGuardianService.snapshot();
      Path latest;
      try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
          var stmt = connection.createStatement()) {
        stmt.execute("PRAGMA wal_autocheckpoint=0");
        try (var mode = stmt.executeQuery("PRAGMA journal_mode")) {
          check(mode.next() && mode.getString(1).equalsIgnoreCase("wal"));
        }
        stmt.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        byte[] mainBefore = Files.readAllBytes(file);
        stmt.execute("BEGIN IMMEDIATE");
        stmt.executeUpdate("UPDATE p9_goods SET n=4 WHERE item='P9_Essence' AND owner=1");
        stmt.execute("COMMIT");
        check(Files.size(Path.of(file + "-wal")) > 32);
        check(Arrays.equals(mainBefore, Files.readAllBytes(file)));
        check(query(file) == 4);
        // Keep the writer open, with another uncommitted mutation invisible to online backup.
        stmt.execute("BEGIN IMMEDIATE");
        stmt.executeUpdate("UPDATE p9_goods SET n=9 WHERE item='P9_Essence' AND owner=1");
        latest = saveGuardianService.snapshot();
        check(Arrays.equals(mainBefore, Files.readAllBytes(file)));
        stmt.execute("ROLLBACK");
        check(query(file) == 4);
        System.out.println(
            "PASS live writer: committed 4 only in WAL; 9 uncommitted, bare DB unchanged");
      }
      try (var names = Files.list(second.getParent())) {
        check(names.filter(path -> path.toString().endsWith(".idx")).count() == 2);
      }
      Files.writeString(file, "deliberately truncated isolated test database");
      check(saveGuardianService.recoverIfNeeded());
      check(query(file) == 4);
      Files.writeString(latest, "invalid index");
      Files.writeString(file, "second simulated partial write");
      check(saveGuardianService.recoverIfNeeded());
      check(query(file) == 3);
      check(!saveGuardianService.recoverIfNeeded());
    }
    System.out.println(
        "PASS online backup, rotation, corruption quarantine, verified latest and previous fallback");
  }

  private static void checkSqlFailFast(Operation op) throws Exception {
    try {
      op.run();
    } catch (IllegalStateException ex) {
      check(ex.getCause() instanceof SQLException);
      return;
    }
    throw new AssertionError("Should fail fast with IllegalStateException " + (count + 1));
  }

  private static void collectionSqlFailFast(Path dir) throws Exception {
    Properties properties = new Properties();
    properties.setProperty("singleplayer.rebalance.enabled", "true");
    SoloBalance solo = SoloBalance.from(properties);

    try (var missingColDb = new Database(dir.resolve("col-missing.sqlite").toString(), solo)) {
      try (var connection = missingColDb.open();
          var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER)");
      }
      check(CollectionPassiveService.unlockedForCharacter(missingColDb, 1).isEmpty());
      check(CollectionPassiveService.bonuses(missingColDb, dir.toString(), 1).isEmpty());
    }

    try (var missingCharDb = new Database(dir.resolve("char-missing.sqlite").toString(), solo)) {
      try (var connection = missingCharDb.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "CREATE TABLE p4_account_collection(account_id INTEGER,category TEXT,collection_id TEXT)");
      }
      check(CollectionPassiveService.unlockedForCharacter(missingCharDb, 1).isEmpty());
      check(CollectionPassiveService.bonuses(missingCharDb, dir.toString(), 1).isEmpty());
    }

    try (var emptyDb = new Database(dir.resolve("col-empty.sqlite").toString(), solo)) {
      try (var connection = emptyDb.open();
          var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER)");
        statement.execute("INSERT INTO game_character(id,account_id) VALUES(1,10)");
        statement.execute(
            "CREATE TABLE p4_account_collection(account_id INTEGER,category TEXT,collection_id TEXT)");
      }
      check(CollectionPassiveService.unlockedForCharacter(emptyDb, 1).isEmpty());
      check(CollectionPassiveService.bonuses(emptyDb, dir.toString(), 1).isEmpty());
    }

    try (var brokenDb = new Database(dir.resolve("col-broken.sqlite").toString(), solo)) {
      try (var connection = brokenDb.open();
          var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER)");
        statement.execute("INSERT INTO game_character(id,account_id) VALUES(1,10)");
        statement.execute("CREATE TABLE p4_account_collection(account_id INTEGER,category TEXT)");
      }
      checkSqlFailFast(() -> CollectionPassiveService.unlockedForCharacter(brokenDb, 1));
      checkSqlFailFast(() -> CollectionPassiveService.bonuses(brokenDb, dir.toString(), 1));
    }
    System.out.println("PASS collection missing-table guard and SQL fail-fast");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-only");
    Path file = dir.resolve("test.sqlite");
    Properties properties = new Properties();
    properties.setProperty("singleplayer.rebalance.enabled", "true");
    try (var db = new Database(file.toString(), SoloBalance.from(properties))) {
      prepare(dir, db);
      lifecycle(dir, db, new TestClock());
    }
    collectionSqlFailFast(dir);
    guard(file);
    count += Phase9RoundTwoRegression.run();
    Phase9ForceToleranceRollbackRegression.runAll();
    Phase9LedgerPersistenceRegression.runAll();
    Phase9HomesteadInventoryRegression.runAll();
    SaveGuardianCanonicalChunksRegression.runAll();
    System.out.println("Phase9EndgameAndWaterRegression PASS assertions=" + count);
  }

  private static void marketAndRaid(
      Phase9Endgame game, Phase9Endgame other, TestClock clock, Path dir) throws Exception {
    var market = game.market();
    check(market.size() == 3 && market.equals(game.market()));
    var offer =
        market.stream()
            .filter(inputOffer -> inputOffer.item().equals("Material_A"))
            .findFirst()
            .orElseThrow();
    UUID receipt = UUID.randomUUID();
    rejects(() -> other.buy(offer.id(), 1, receipt));
    game.buy(offer.id(), 2, receipt);
    rejects(() -> game.buy(offer.id(), 2, receipt));
    check(game.count(offer.item()) == 2);
    check(
        game.market().stream()
            .anyMatch(localOffer -> localOffer.id() == offer.id() && localOffer.remaining() == 10));
    clock.sec += 1800;
    check(
        game.market().stream()
            .anyMatch(
                offer2 -> offer2.item().equals(offer.item()) && offer2.price() != offer.price()));
    rejects(() -> game.buy(offer.id(), 1, UUID.randomUUID()));
    var rule = SoloRaidDirector.catalog(dir).get("RgRd01_St01");
    check(rule.members() == 8 && rule.occupied(4, true) == 4 && rule.occupied(4, false) == 0);
    check(rule.share(800, 8, true) == 100 && rule.hpScale() < .25 && rule.attackScale() < .8);
    check(rule.phaseSupport(.2, 600) > rule.phaseSupport(.5, 0));
    System.out.println(
        "PASS escrow, stale offers, nonce replay, low balance rollback, raid support");
  }
}

// 【模块职责】验证宠物远征伴生绑定防重派、PET_TAB=6 串号解析、防重领回滚与原版目录只读查询。
// 【上下游】调用 Phase9GameplayRouter、Phase9WirePetGarden、StockPetExpeditions 与 StockPetInspector。
// 【不变量】仅使用临时目录与隔离 SQLite 库；退出前清理 StockPetExpeditions.CLOCK 系统属性。
// 【修改指南】新增远征规则时同步补充此回归用例，保持原版时长换算与零冲突文件边界。
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9PetExpeditionRegression {
  private static final class MutableClock extends Clock {
    long sec = 1_730_000_000L;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(sec);
    }
  }

  private record ExploreReply(int kind, int status, long serial, int petHash, int tier, boolean repeat) {}

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static int assertions;

  private Phase9PetExpeditionRegression() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Pet expedition assertion failed: " + label);
    }
    assertions++;
  }

  private static void rejects(Action action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected rejection: " + label);
  }

  private static void rejectsDispatch(
      Database db, Phase9Endgame game, int op, String label, Object... fields) throws Exception {
    long deniedBefore =
        scalar(
            db,
            "SELECT coalesce(sum(denied),0) FROM p9_wire_statistics WHERE owner=1 AND op=" + op);
    long acceptedBefore =
        scalar(
            db,
            "SELECT coalesce(sum(accepted),0) FROM p9_wire_statistics WHERE owner=1 AND op=" + op);
    ExploreReply reply = decodeExploreReply(send(game, op, fields));
    check(reply.status != 0, "non-zero error status for " + label);
    long deniedAfter =
        scalar(
            db,
            "SELECT coalesce(sum(denied),0) FROM p9_wire_statistics WHERE owner=1 AND op=" + op);
    long acceptedAfter =
        scalar(
            db,
            "SELECT coalesce(sum(accepted),0) FROM p9_wire_statistics WHERE owner=1 AND op=" + op);
    check(deniedAfter == deniedBefore + 1 && acceptedAfter == acceptedBefore, "denied stat for " + label);
  }

  private static Packet envelope(int op, byte[] payload) {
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

  private static Packet send(Phase9Endgame game, int op, Object... fields) throws Exception {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(candidate -> candidate.opcode() == op)
            .findFirst()
            .orElseThrow();
    byte[] body = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return Phase9GameplayRouter.dispatch(game, envelope(op, body), null, 1, 1L);
  }

  private static ExploreReply decodeExploreReply(Packet reply) {
    var reader = new PacketReader(reply.body());
    int kind = (int) reader.u32();
    int status = (int) reader.u32();
    // Phase9Payloads.object("Info", "PetExplorationInfo") -> two u16 field tags
    reader.u16();
    reader.u16();
    long serial = reader.u64();
    int petHash = (int) reader.u32();
    int tier = (int) reader.u32();
    // Phase9Payloads.time("CompleteTime", micros) -> two u16 field tags + u64 micros
    reader.u16();
    reader.u16();
    reader.u64();
    boolean repeat = reader.u8() == 1;
    return new ExploreReply(kind, status, serial, petHash, tier, repeat);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      check(rows.next(), "scalar row exists: " + sql);
      return rows.getLong(1);
    }
  }

  private static String textScalar(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      check(rows.next(), "text scalar row exists: " + sql);
      return rows.getString(1);
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'hero','')");
      statement.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'Hero',1,60,1000)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER,category TEXT,collection_id TEXT,"
              + "PRIMARY KEY(account_id,category,collection_id))");
      statement.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_B')");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,"
              + "name_cn TEXT NOT NULL,evidence TEXT)");
      statement.execute(
          "INSERT OR IGNORE INTO inventory_tab_map VALUES(6,'PET','PET_TAB','宠物背包','test')");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY,character_id INTEGER,slot_index INTEGER,"
              + "item_serial INTEGER DEFAULT 0,item_id TEXT,stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,tab INTEGER DEFAULT 0)");
      statement.execute(
          "INSERT INTO character_inventory(id,character_id,slot_index,item_serial,item_id,tab)"
              + " VALUES(1,1,0,6002,'Pet_B',6),(2,1,1,11999,'Pet_B',11)");
    }
  }

  private static void testLifecycleAndDuplicatePrevention(Database db, Phase9Endgame game, MutableClock clock)
      throws Exception {
    rejectsDispatch(db, game, 0xCCEF, "dispatch slot < 0", 1, -1, 0);
    rejectsDispatch(db, game, 0xCCEF, "dispatch slot >= 3", 1, 3, 0);

    ExploreReply dispatch = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(dispatch.status == 0 && dispatch.serial == 6002L, "PET_TAB=6 serial takes priority over 11");
    check(dispatch.petHash == ItemHash.of("Pet_B"), "dispatched Pet_B hash");
    check(scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1") == 1, "binding inserted");

    rejectsDispatch(db, game, 0xCCEF, "same single pet cannot dispatch to second slot", 1, 1, 0);
    rejectsDispatch(db, game, 0x54C1, "claim slot < 0", 1, Map.of(-1, 1));
    rejectsDispatch(db, game, 0x54C1, "claim slot >= 3", 1, Map.of(3, 1));
    rejectsDispatch(db, game, 0x54C1, "premature claim rejected", 1, Map.of(0, 1));
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1000L, "premature claim gold unchanged");
    check(game.count("P9_Essence") == 0L, "premature claim essence unchanged");

    try (var connection = db.open();
        var statement = connection.createStatement()) {
      boolean uniqueTriggered = false;
      try {
        statement.execute(
            "INSERT INTO p9_explore_pet_binding(owner,slot,pet_id,pet_serial,repeat_count)"
                + " VALUES(1,2,'Pet_B',6002,0)");
      } catch (SQLException expected) {
        uniqueTriggered = true;
      }
      check(uniqueTriggered, "UNIQUE(owner, pet_id) constraint enforced by SQLite");
    }

    clock.sec += 601;
    ExploreReply claim = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
    check(claim.status == 0 && claim.serial == 6002L && !claim.repeat, "claim returns bound Pet_B");
    check(scalar(db, "SELECT count(*) FROM p9_explore") == 0, "p9_explore cleared on claim");
    check(scalar(db, "SELECT count(*) FROM p9_explore_pet_binding") == 0, "binding cleared on claim");
    check(game.count("P9_Essence") == 1L, "essence granted once");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1025L, "gold granted once");

    rejectsDispatch(db, game, 0x54C1, "duplicate claim rejected", 1, Map.of(0, 1));
    check(game.count("P9_Essence") == 1L, "duplicate claim essence unchanged");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1025L, "duplicate claim gold unchanged");
  }

  private static void testCollectionReorderAndRollback(
      Database db, Phase9Endgame game, MutableClock clock) throws Exception {
    ExploreReply slot0 = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(slot0.petHash == ItemHash.of("Pet_B") && slot0.serial == 6002L, "slot 0 binds Pet_B");

    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_A')");
      statement.execute(
          "INSERT INTO character_inventory(id,character_id,slot_index,item_serial,item_id,tab)"
              + " VALUES(3,1,2,6001,'Pet_A',6)");
    }

    clock.sec += 100;
    ExploreReply slot1 = decodeExploreReply(send(game, 0xCCEF, 2, 1, 0));
    check(slot1.petHash == ItemHash.of("Pet_A") && slot1.serial == 6001L, "slot 1 binds unbound Pet_A");
    check(
        "Pet_B".equals(textScalar(db, "SELECT pet_id FROM p9_explore_pet_binding WHERE owner=1 AND slot=0")),
        "slot 0 binding unaffected by Pet_A insert");

    // Slot 0 ready at +600; slot 1 ready at +100+1200. Advance to +601 so only slot 0 is ready.
    clock.sec += 501;
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long essenceBefore = game.count("P9_Essence");
    Map<Integer, Integer> mixed = new LinkedHashMap<>();
    mixed.put(0, 1);
    mixed.put(1, 1);
    rejectsDispatch(db, game, 0x54C1, "multi-slot claim with unready slot rolls back", 1, mixed);
    check(scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1") == 2, "rollback preserves both explores");
    check(
        scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1") == 2,
        "rollback preserves both bindings");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore, "rollback preserves gold");
    check(game.count("P9_Essence") == essenceBefore, "rollback preserves essence");

    ExploreReply claimed0 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
    check(
        claimed0.petHash == ItemHash.of("Pet_B") && claimed0.serial == 6002L,
        "slot 0 claim still identifies Pet_B after collection reorder");

    clock.sec += 700;
    ExploreReply claimed1 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(1, 1)));
    check(claimed1.petHash == ItemHash.of("Pet_A") && claimed1.serial == 6001L, "slot 1 claim identifies Pet_A");
  }

  private static void testLegacyTabFallback(Database db, Phase9Endgame game, MutableClock clock)
      throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute("DELETE FROM p4_account_collection WHERE account_id=10 AND category='PET'");
      statement.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_Legacy')");
      statement.execute(
          "INSERT INTO character_inventory(id,character_id,slot_index,item_serial,item_id,tab)"
              + " VALUES(4,1,0,11005,'Pet_Legacy',11)");
    }
    ExploreReply reply = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(reply.serial == 11005L && reply.petHash == ItemHash.of("Pet_Legacy"), "legacy tab=11 fallback works");
    clock.sec += 601;
    send(game, 0x54C1, 1, Map.of(0, 1));
  }

  private static String sha256Hex(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static String writeStockFixture(Path dir) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("Common/Database"));
    String regXml =
        """
        <allm><DatabaseList>
          <PetExplorationInfoPath type="resource" value="/Database/PetExplorationInfo.xml"/>
        </DatabaseList></allm>
        """;
    String petXml =
        """
        <allm><PetExplorationInfo type="Apple::Sdb::PetExplorationInfo">
          <RepeatFactor value="2"/>
          <ReceiveSpecialRewardNeedItem value="Item_Pet_Special_Ticket"/>
          <ReceiveSpecialRewardNeedItemCount>
            <item><key value="HIGH"/><value value="3"/></item>
          </ReceiveSpecialRewardNeedItemCount>
          <RewardTable>
            <item><key value="Table_A1"/><value>
              <item><ItemId value="Reward_A1"/><Count value="2"/><Probability value="0.75"/>
                <IsSpecial value="false"/><IsShowing value="true"/></item>
            </value></item>
            <item><key value="Table_A2"/><value>
              <item><ItemId value="Reward_A2"/><Count value="1"/><Probability value="0.25"/>
                <IsSpecial value="true"/><IsShowing value="true"/></item>
            </value></item>
          </RewardTable>
          <Areas>
            <item><key value="1"/><value>
              <Duration value="120"/><!-- 분 -->
              <NeedCharm value="0"/><RewardTableId value="Table_A1"/><Name value="AREA_1"/>
            </value></item>
            <item><key value="2"/><value>
              <Duration value="240"/><!-- 분 -->
              <NeedCharm value="50"/><RewardTableId value="Table_A2"/><Name value="AREA_2"/>
            </value></item>
          </Areas>
        </PetExplorationInfo></allm>
        """;
    byte[] regBytes = regXml.getBytes(StandardCharsets.UTF_8);
    byte[] petBytes = petXml.getBytes(StandardCharsets.UTF_8);
    Files.write(dbDir.resolve("DBList.xml"), regBytes);
    Files.write(dbDir.resolve("PetExplorationInfo.xml"), petBytes);
    return sha256Hex(regBytes) + ":" + sha256Hex(petBytes);
  }

  private static void testStockCatalogAndRepeatCap(
      Path dir, Database db, Phase9Endgame game, MutableClock clock) throws Exception {
    String digestPair = writeStockFixture(dir);
    String[] parts = digestPair.split(":");
    StockPetExpeditions.Catalog catalog = StockPetExpeditions.load(dir, parts[0], parts[1]);
    check(catalog.hasArea(1) && catalog.hasArea(2) && !catalog.hasArea(9), "hasArea queries");
    check(catalog.area(1).seconds() == 7200L && catalog.area(2).seconds() == 14400L, "stock seconds unchanged");
    check(catalog.meetsCharm(1, 0) && !catalog.meetsCharm(2, 49) && catalog.meetsCharm(2, 50), "meetsCharm");
    rejects(() -> catalog.requireCharm(2, 49), "requireCharm rejects below threshold");
    catalog.requireCharm(2, 50);
    check(catalog.rewardsForArea(1).size() == 1, "rewardsForArea count");
    check("Reward_A1".equals(catalog.rewardsForArea(1).getFirst().item()), "rewardsForArea item");
    check(catalog.specialClaimCost("HIGH") == 3, "specialClaimCost lookup");
    rejects(() -> catalog.specialClaimCost("UNKNOWN"), "unknown grade rejected");
    check(catalog.canRepeat(0) && catalog.canRepeat(1) && !catalog.canRepeat(2), "canRepeat cap");

    StockPetInspector.Summary summary = StockPetInspector.validate(catalog);
    check(summary.areaCount() == 2 && summary.rewardRowCount() == 2 && summary.repeatFactor() == 2, "inspector summary");
    List<String> tsv = StockPetInspector.formatTsv(catalog);
    check(tsv.getFirst().equals("META\t2\tItem_Pet_Special_Ticket"), "inspector TSV META line");
    check(tsv.stream().anyMatch(line -> line.startsWith("AREA\t2\t240\t14400\t50\tTable_A2")), "inspector TSV AREA line");

    System.setProperty(StockPetExpeditions.CLOCK, digestPair);
    try {
      send(game, 0xCCEF, 1, 0, 1);
      check(scalar(db, "SELECT ready FROM p9_explore WHERE owner=1 AND slot=0") == clock.sec + 7200L, "stock ready");

      clock.sec += 7201L;
      ExploreReply r1 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
      check(r1.repeat && scalar(db, "SELECT repeat_count FROM p9_explore_pet_binding WHERE owner=1 AND slot=0") == 1, "repeat #1");

      clock.sec += 7201L;
      ExploreReply r2 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
      check(r2.repeat && scalar(db, "SELECT repeat_count FROM p9_explore_pet_binding WHERE owner=1 AND slot=0") == 2, "repeat #2");

      clock.sec += 7201L;
      ExploreReply r3 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
      check(!r3.repeat, "repeat stops once repeatFactor=2 cap is reached");
      check(scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1") == 0, "p9_explore cleared at cap");
      check(scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1") == 0, "binding cleared at cap");
      check(scalar(db, "SELECT count(*) FROM p9_pet_repeat WHERE owner=1") == 0, "repeat flag cleared at cap");
      rejectsDispatch(db, game, 0x54C1, "claim after cap rejected", 1, Map.of(0, 1));
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-pet-expedition-regression-");
    Path dbFile = dir.resolve("pet.sqlite");
    var clock = new MutableClock();
    var solo = SoloBalance.from(new Properties());
    try (var db = new Database(dbFile.toString(), solo)) {
      seedDatabase(db);
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);
      testLifecycleAndDuplicatePrevention(db, game, clock);
      testCollectionReorderAndRollback(db, game, clock);
      testLegacyTabFallback(db, game, clock);
      testStockCatalogAndRepeatCap(dir, db, game, clock);
    }
    System.out.println("Phase9PetExpeditionRegression PASS assertions=" + assertions);
  }
}

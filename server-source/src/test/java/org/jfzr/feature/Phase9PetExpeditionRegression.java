// 【模块职责】验证宠物远征伴生绑定防重派、PET_TAB=6 串号解析、防重领回滚与原版目录只读查询。
// 【上下游】调用 Phase9GameplayRouter、Phase9WirePetGarden、StockPetExpeditions 与 StockPetInspector。
// 【不变量】仅使用临时目录与隔离 SQLite 库；退出前清理 StockPetExpeditions.CLOCK 系统属性。
// 【修改指南】新增远征规则时同步补充此回归用例，保持原版时长换算与零冲突文件边界。
package org.jfzr.feature;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12ItemWireHelper;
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

  private record ExploreReply(
      int kind,
      int status,
      long serial,
      int petHash,
      int level,
      long completeTimeMicros,
      boolean repeat,
      List<P12ItemWireHelper.ItemData> rewards,
      List<P12ItemWireHelper.ItemData> specialRewards) {}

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

  private static List<Packet> sendAll(Phase9Endgame game, int op, Object... fields)
      throws Exception {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(candidate -> candidate.opcode() == op)
            .findFirst()
            .orElseThrow();
    byte[] body = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return Phase9GameplayRouter.dispatchAll(game, envelope(op, body), null, 1, 1L);
  }

  private static List<P12ItemWireHelper.ItemData> readRewardArray(PacketReader reader) {
    reader.u16();
    reader.u16();
    int count = (int) reader.u32();
    var items = new ArrayList<P12ItemWireHelper.ItemData>(count);
    for (int i = 0; i < count; i++) {
      items.add(P12ItemWireHelper.readTaggedItem(reader, "item_" + i));
    }
    return List.copyOf(items);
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
    int level = (int) reader.u32();
    // Phase9Payloads.time("CompleteTime", micros) -> two u16 field tags + u64 micros
    reader.u16();
    reader.u16();
    long completeTimeMicros = reader.u64();
    boolean repeat = reader.u8() == 1;
    var rewards = readRewardArray(reader);
    var specialRewards = readRewardArray(reader);
    check(reader.remaining() == 0, "0x9FD5 reply fully decoded");
    return new ExploreReply(
        kind, status, serial, petHash, level, completeTimeMicros, repeat, rewards, specialRewards);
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
      Path stockDir, Database db, Phase9Endgame stockGame, MutableClock clock) throws Exception {
    String digestPair = writeStockFixture(stockDir);
    String[] parts = digestPair.split(":");
    StockPetExpeditions.Catalog catalog = StockPetExpeditions.load(stockDir, parts[0], parts[1]);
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

    try {
      // 1) 未设置系统属性时自动加载原版目录并按 7200 秒倒计时与发放 0x9FD5 奖励。
      System.clearProperty(StockPetExpeditions.CLOCK);
      check(StockPetExpeditions.selected(stockDir.toString()) != null, "auto catalog activated without property");
      ExploreReply autoDispatch = decodeExploreReply(send(stockGame, 0xCCEF, 1, 0, 0));
      check(autoDispatch.status == 0, "auto catalog area 1 dispatch succeeds");
      check(
          scalar(db, "SELECT ready FROM p9_explore WHERE owner=1 AND slot=0") == clock.sec + 7200L,
          "auto catalog area 1 ready is now+7200");
      clock.sec += 7201L;
      ExploreReply autoClaim = decodeExploreReply(send(stockGame, 0x54C1, 1, Map.of(0, 1)));
      check(
          autoClaim.status == 0
              && autoClaim.rewards.size() == 1
              && autoClaim.rewards.getFirst().itemHash() == ItemHash.of("Reward_A1"),
          "auto catalog 0x54C1 returns non-empty Reward_A1");

      // 2) 错误 SHA-256 摘要拒绝加载；显式 off 回退 600 秒占位时钟。
      System.setProperty(StockPetExpeditions.CLOCK, "0000:1111");
      rejects(
          () -> StockPetExpeditions.selected(stockDir.toString()),
          "invalid explicit SHA-256 pair rejected");

      System.setProperty(StockPetExpeditions.CLOCK, "off");
      check(StockPetExpeditions.selected(stockDir.toString()) == null, "off token disables catalog");
      ExploreReply offDispatch = decodeExploreReply(send(stockGame, 0xCCEF, 1, 0, 0));
      check(offDispatch.status == 0, "off fallback dispatch succeeds");
      check(
          scalar(db, "SELECT ready FROM p9_explore WHERE owner=1 AND slot=0") == clock.sec + 600L,
          "off fallback uses 600s placeholder clock");
      clock.sec += 601L;
      send(stockGame, 0x54C1, 1, Map.of(0, 1));

      // 3) 显式正确 SHA-256 摘要对生效并严格执行 repeatFactor=2 上限。
      System.setProperty(StockPetExpeditions.CLOCK, digestPair);
      send(stockGame, 0xCCEF, 1, 0, 1);
      check(scalar(db, "SELECT ready FROM p9_explore WHERE owner=1 AND slot=0") == clock.sec + 7200L, "stock ready");

      clock.sec += 7201L;
      ExploreReply r1 = decodeExploreReply(send(stockGame, 0x54C1, 1, Map.of(0, 1)));
      check(r1.repeat && scalar(db, "SELECT repeat_count FROM p9_explore_pet_binding WHERE owner=1 AND slot=0") == 1, "repeat #1");

      clock.sec += 7201L;
      ExploreReply r2 = decodeExploreReply(send(stockGame, 0x54C1, 1, Map.of(0, 1)));
      check(r2.repeat && scalar(db, "SELECT repeat_count FROM p9_explore_pet_binding WHERE owner=1 AND slot=0") == 2, "repeat #2");

      clock.sec += 7201L;
      ExploreReply r3 = decodeExploreReply(send(stockGame, 0x54C1, 1, Map.of(0, 1)));
      check(!r3.repeat, "repeat stops once repeatFactor=2 cap is reached");
      check(scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1") == 0, "p9_explore cleared at cap");
      check(scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1") == 0, "binding cleared at cap");
      check(scalar(db, "SELECT count(*) FROM p9_pet_repeat WHERE owner=1") == 0, "repeat flag cleared at cap");
      rejectsDispatch(db, stockGame, 0x54C1, "claim after cap rejected", 1, Map.of(0, 1));
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
  }

  private static void testCrossPathOfflineAndOnline(
      Database db, Phase9Endgame game, MutableClock clock) throws Exception {
    // 1) Offline explore -> writes p9_explore_pet_binding -> online 0x54C1 claims cleanly.
    game.explore(1, 0);
    check(
        scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1 AND slot=0") == 1,
        "offline explore writes binding");
    rejects(() -> game.explore(1, 1), "offline explore rejects when only pet is already bound");
    clock.sec += 601;
    ExploreReply onlineClaim = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
    check(
        onlineClaim.status == 0 && onlineClaim.petHash == ItemHash.of("Pet_Legacy"),
        "online 0x54C1 claims offline-dispatched pet");
    check(scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1") == 0, "p9_explore cleared");
    check(
        scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1") == 0,
        "binding cleared");

    // 2) Legacy unbound p9_explore row -> online 0x54C1 gracefully cleans up without deadlocking.
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute(
          "INSERT INTO p9_explore VALUES(1, 0, 1, " + (clock.sec - 10) + ")");
    }
    long essenceBeforeLegacy = game.count("P9_Essence");
    ExploreReply legacyClaim = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
    check(
        legacyClaim.status == 0 && legacyClaim.serial == 0L && legacyClaim.petHash == 0,
        "legacy unbound row gracefully claimed online");
    check(
        scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1") == 0,
        "legacy unbound p9_explore cleaned");
    check(game.count("P9_Essence") == essenceBeforeLegacy + 1, "legacy fallback essence granted");

    // 3) Online 0xCCEF (repeat=1) -> offline returnPet clears explore, binding, and repeat flag.
    ExploreReply onlineDispatch = decodeExploreReply(send(game, 0xCCEF, 1, 0, 1));
    check(onlineDispatch.status == 0 && onlineDispatch.repeat, "online repeat dispatch succeeds");
    check(
        scalar(db, "SELECT count(*) FROM p9_pet_repeat WHERE owner=1 AND slot=0") == 1,
        "repeat row present");
    clock.sec += 601;
    check(game.returnPet(0) == 1, "offline returnPet completes online-dispatched slot");
    check(scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1") == 0, "explore cleared");
    check(
        scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1") == 0,
        "binding cleared by offline returnPet");
    check(
        scalar(db, "SELECT count(*) FROM p9_pet_repeat WHERE owner=1") == 0,
        "repeat flag cleared by offline returnPet");

    // Pet can be immediately re-dispatched online after offline returnPet.
    ExploreReply redispatch = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(redispatch.status == 0, "pet immediately re-dispatchable after offline return");
    clock.sec += 601;
    send(game, 0x54C1, 1, Map.of(0, 1));
  }

  private static void testMultiSlotClaimAndRealPetLevel(
      Database db, Phase9Endgame game, MutableClock clock) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      PetAndServantLifecycleService.ensureSchema(connection);
      statement.execute("DELETE FROM p4_account_collection WHERE account_id=10 AND category='PET'");
      statement.execute("DELETE FROM character_inventory WHERE character_id=1");
      statement.execute(
          "INSERT INTO p4_account_collection VALUES"
              + "(10,'PET','Pet_M1'),(10,'PET','Pet_M2'),(10,'PET','Pet_M3')");
      statement.execute(
          "INSERT INTO character_inventory(id,character_id,slot_index,item_serial,item_id,tab)"
              + " VALUES(10,1,0,7001,'Pet_M1',6),(11,1,1,7002,'Pet_M2',6),(12,1,2,7003,'Pet_M3',6)");
      statement.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES"
              + "(7001,1,'Pet_M1',12,0,100,100,0,0,'',1),"
              + "(7002,1,'Pet_M2',27,0,100,100,0,0,'',1),"
              + "(7003,1,'Pet_M3',45,0,100,100,0,0,'',1)");
    }

    ExploreReply d0 = decodeExploreReply(send(game, 0xCCEF, 1, 0, 1));
    ExploreReply d1 = decodeExploreReply(send(game, 0xCCEF, 2, 1, 0));
    ExploreReply d2 = decodeExploreReply(send(game, 0xCCEF, 3, 2, 1));
    check(d0.level == 12 && d0.serial == 7001L, "slot 0 Level is real pet level 12, not tier 1");
    check(d1.level == 27 && d1.serial == 7002L, "slot 1 Level is real pet level 27, not tier 2");
    check(d2.level == 45 && d2.serial == 7003L, "slot 2 Level is real pet level 45, not tier 3");

    clock.sec += 1801;
    Map<Integer, Integer> allThree = new LinkedHashMap<>();
    allThree.put(0, 1);
    allThree.put(1, 1);
    allThree.put(2, 1);
    List<Packet> replies = sendAll(game, 0x54C1, 1, allThree);
    check(replies.size() == 3, "multi-slot 0x54C1 emits one 0x9FD5 packet per slot");

    ExploreReply c0 = decodeExploreReply(replies.get(0));
    ExploreReply c1 = decodeExploreReply(replies.get(1));
    ExploreReply c2 = decodeExploreReply(replies.get(2));
    check(
        c0.status == 0
            && c0.serial == 7001L
            && c0.petHash == ItemHash.of("Pet_M1")
            && c0.level == 12
            && c0.repeat
            && c0.completeTimeMicros > 0L,
        "slot 0 repeat state and CompleteTime preserved");
    check(
        c1.status == 0
            && c1.serial == 7002L
            && c1.petHash == ItemHash.of("Pet_M2")
            && c1.level == 27
            && !c1.repeat
            && c1.completeTimeMicros == 0L,
        "slot 1 non-repeat state and zero CompleteTime preserved");
    check(
        c2.status == 0
            && c2.serial == 7003L
            && c2.petHash == ItemHash.of("Pet_M3")
            && c2.level == 45
            && c2.repeat
            && c2.completeTimeMicros > 0L,
        "slot 2 repeat state and CompleteTime preserved");

    // Clean up repeating slots 0 and 2 via offline returnPet.
    clock.sec += 1801;
    check(game.returnPet(0) == 1 && game.returnPet(2) == 3, "cleanup repeating slots");
  }

  private static void testStockCharmAndCatalogRewards(
      Path stockDir, Database db, Phase9Endgame stockGame, MutableClock clock) throws Exception {
    String digestPair = writeStockFixture(stockDir);
    System.setProperty(StockPetExpeditions.CLOCK, digestPair);
    try {
      // Area 1 (NeedCharm=0) normal reward Reward_A1 x2 + 结算后魅力成长持久化。
      long a1Before = stockGame.count("Reward_A1");
      ExploreReply d1 = decodeExploreReply(send(stockGame, 0xCCEF, 1, 0, 0));

      // Area 1 (NeedCharm=0) normal reward Reward_A1 x2.
      long a1InvBefore =
          scalar(
              db,
              "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                  + " WHERE character_id=1 AND item_id='Reward_A1'");
      check(d1.status == 0, "area 1 dispatch succeeds at charm 0");
      clock.sec += 7201L;
      ExploreReply c1 = decodeExploreReply(send(stockGame, 0x54C1, 1, Map.of(0, 1)));
      check(c1.status == 0, "area 1 claim succeeds");
      check(c1.rewards.size() == 1 && c1.specialRewards.isEmpty(), "area 1 emits 1 normal reward");
      check(
          c1.rewards.getFirst().itemHash() == ItemHash.of("Reward_A1")
              && c1.rewards.getFirst().stackCount() == 2,
          "area 1 0x9FD5 Rewards carries Reward_A1 x2");
      check(stockGame.count("Reward_A1") == a1Before + 2, "Reward_A1 x2 persisted in p9_goods");
      check(
          scalar(db, "SELECT v FROM p9_traits WHERE owner=1 AND k='pet_charm:Pet_M1'") == 7L,
          "area 1 claim grows Pet_M1 charm from derived 6 to 7 in p9_traits");

      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Reward_A1'")
              == a1InvBefore + 2,
          "Reward_A1 x2 persisted in character_inventory");
      check(stockGame.count("Reward_A1") == 0L, "Reward_A1 not double-written to p9_goods");

      // Area 2 (NeedCharm=50) rejects below charm 50 and accepts at charm 50.
      rejectsDispatch(db, stockGame, 0xCCEF, "area 2 rejected with charm below 50", 2, 0, 0);
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "INSERT OR REPLACE INTO p9_traits(owner,k,v) VALUES(1,'pet_charm:Pet_M1',49)");
      }
      rejectsDispatch(db, stockGame, 0xCCEF, "area 2 rejected with charm 49", 2, 0, 0);
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "INSERT OR REPLACE INTO p9_traits(owner,k,v) VALUES(1,'pet_charm:Pet_M1',50)");
      }

      // 普通领奖（claimMode=1）即使背包/p9_goods 存在 3 张特殊券，也绝不扣券且不发特殊奖励。
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "INSERT OR REPLACE INTO p9_goods(owner,item,n) VALUES(1,'Item_Pet_Special_Ticket',3)");
      }
      ExploreReply d2Normal = decodeExploreReply(send(stockGame, 0xCCEF, 2, 0, 0));
      check(d2Normal.status == 0, "area 2 dispatch succeeds with charm 50 (normal claim check)");
      clock.sec += 14401L;
      rejectsDispatch(db, stockGame, 0x54C1, "invalid claimMode=3 rejected", 1, Map.of(0, 3));
      ExploreReply c2Normal = decodeExploreReply(send(stockGame, 0x54C1, 1, Map.of(0, 1)));
      check(
          c2Normal.status == 0 && c2Normal.specialRewards.isEmpty(),
          "claimMode=1 returns empty specialRewards");
      check(
          stockGame.count("Item_Pet_Special_Ticket") == 3L,
          "claimMode=1 leaves 3 special tickets untouched");

      // Area 2 显式特殊领奖（claimMode=2）缺券回滚，有 3 张券时扣除并发放 Reward_A2。
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute("DELETE FROM p9_goods WHERE owner=1 AND item='Item_Pet_Special_Ticket'");
      }
      ExploreReply d2 = decodeExploreReply(send(stockGame, 0xCCEF, 2, 0, 0));
      check(d2.status == 0, "area 2 dispatch succeeds with charm 50");

      clock.sec += 14401L;
      rejectsDispatch(
          db, stockGame, 0x54C1, "explicit special claim rejected without tickets", 1, Map.of(0, 2));
      check(
          scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1 AND slot=0") == 1,
          "failed special claim rolls back p9_explore");

      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "INSERT OR REPLACE INTO p9_goods(owner,item,n) VALUES(1,'Item_Pet_Special_Ticket',3)");
      }
      ExploreReply c2 = decodeExploreReply(send(stockGame, 0x54C1, 1, Map.of(0, 2)));
      check(c2.status == 0, "special claim succeeds with 3 tickets");
      check(c2.rewards.isEmpty() && c2.specialRewards.size() == 1, "area 2 emits 1 special reward");
      check(
          c2.specialRewards.getFirst().itemHash() == ItemHash.of("Reward_A2")
              && c2.specialRewards.getFirst().stackCount() == 1,
          "area 2 0x9FD5 SpecialRewards carries Reward_A2 x1");
      check(stockGame.count("Item_Pet_Special_Ticket") == 0L, "3 special claim tickets consumed");
      check(stockGame.count("Reward_A2") == 1L, "Reward_A2 x1 persisted in p9_goods");

      check(stockGame.count("Item_Pet_Special_Ticket") == 0L, "3 special claim tickets consumed");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Reward_A2'")
              == 1L,
          "Reward_A2 x1 persisted in character_inventory");
      check(stockGame.count("Reward_A2") == 0L, "Reward_A2 not double-written to p9_goods");
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
  }

  private static void testDerivedCharmAndBestFitSelection(
      Database db, Phase9Endgame stockGame, MutableClock clock) throws Exception {
    System.clearProperty(StockPetExpeditions.CLOCK);
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute("DELETE FROM p9_traits WHERE owner=1");
      statement.execute("DELETE FROM p4_account_collection WHERE account_id=10 AND category='PET'");
      statement.execute("DELETE FROM character_inventory WHERE character_id=1");
      statement.execute("DELETE FROM p19_pet_instance WHERE character_id=1");
      statement.execute(
          "INSERT INTO p4_account_collection VALUES(10,'PET','Pet_A'),(10,'PET','Pet_B')");
      statement.execute(
          "INSERT INTO character_inventory(id,character_id,slot_index,item_serial,item_id,tab)"
              + " VALUES(20,1,0,8001,'Pet_A',6),(21,1,1,8002,'Pet_B',6)");
      // Pet_A: level=0, evolve=0 -> 派生魅力 0；Pet_B: level=60, evolve=2 -> 派生魅力 60（>=50）。
      statement.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES"
              + "(8001,1,'Pet_A',0,0,100,100,0,0,'',1),"
              + "(8002,1,'Pet_B',60,0,100,100,2,0,'',1)");
    }

    // 无需手工写入 pet_charm:*，区域 2 自动跳过字典序在前的 Pet_A，选中高魅力 Pet_B。
    ExploreReply highArea = decodeExploreReply(send(stockGame, 0xCCEF, 2, 0, 0));
    check(
        highArea.status == 0
            && highArea.petHash == ItemHash.of("Pet_B")
            && highArea.serial == 8002L,
        "area 2 skips low-charm Pet_A and selects derived-charm Pet_B");
    check(
        "Pet_B".equals(textScalar(db, "SELECT pet_id FROM p9_explore_pet_binding WHERE owner=1 AND slot=0")),
        "slot 0 bound to Pet_B");

    // 区域 1（NeedCharm=0）选中剩余的 Pet_A。
    ExploreReply lowArea = decodeExploreReply(send(stockGame, 0xCCEF, 1, 1, 0));
    check(
        lowArea.status == 0
            && lowArea.petHash == ItemHash.of("Pet_A")
            && lowArea.serial == 8001L,
        "area 1 selects Pet_A");

    clock.sec += 14401L;
    ExploreReply claimB = decodeExploreReply(send(stockGame, 0x54C1, 1, Map.of(0, 1)));
    ExploreReply claimA = decodeExploreReply(send(stockGame, 0x54C1, 1, Map.of(1, 1)));
    check(claimB.status == 0 && claimA.status == 0, "both best-fit slots claimed cleanly");

    // 两只均空闲时派区域 1（NeedCharm=0），优先派出低魅力刚达标的 Pet_A 避免占用 Pet_B。
    ExploreReply preferLow = decodeExploreReply(send(stockGame, 0xCCEF, 1, 0, 0));
    check(
        preferLow.status == 0 && preferLow.petHash == ItemHash.of("Pet_A"),
        "area 1 prefers lowest qualifying charm pet Pet_A over Pet_B");
    clock.sec += 7201L;
    send(stockGame, 0x54C1, 1, Map.of(0, 1));
  }

  private static void seedFullSchema(Database db, int roleSlotCap) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'hero','')");
      statement.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'Hero1',1,60,1000)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER,category TEXT,collection_id TEXT,"
              + "PRIMARY KEY(account_id,category,collection_id))");
      statement.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_Full')");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,"
              + "name_cn TEXT NOT NULL,evidence TEXT)");
      statement.execute(
          "INSERT OR REPLACE INTO inventory_tab_map VALUES"
              + "(1,'ROLE','CONSUME_TAB','消耗','test'),"
              + "(3,'ROLE','MATERIAL_TAB','材料','test'),"
              + "(6,'PET','PET_TAB','宠物背包','test')");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
              + "expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER)");
      statement.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,"
              + roleSlotCap
              + ",0)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,MaxStackCount INTEGER,"
              + "MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL,"
              + "UsableInfo_Params_key TEXT,UsableInfo_Params_value TEXT)");
      statement.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Reward_A1','MATERIAL_TAB',10,0,'HIGH',100.0,NULL,NULL),"
              + "(102,'Reward_A2','MATERIAL_TAB',10,0,'HIGH',100.0,NULL,NULL),"
              + "(103,'CrestMaker_Test_Bind','CONSUME_TAB',10,0,'HIGH',100.0,'CrestId','Crest_Test'),"
              + "(104,'Material_Crest_NormalGrowth','MATERIAL_TAB',99,0,'HIGH',100.0,NULL,NULL),"
              + "(105,'Material_Crest_AdvancedGrowth','MATERIAL_TAB',99,0,'HIGH',100.0,NULL,NULL),"
              + "(106,'Filler_Mat','MATERIAL_TAB',1,0,'LOW',100.0,NULL,NULL)");
    }
  }

  private static void testFullSchemaSingleSourceAndOnlineGrants(MutableClock clock)
      throws Exception {
    Path dir = Files.createTempDirectory("p9-full-single-source-");
    String digestPair = writeStockFixture(dir);
    var solo = SoloBalance.from(new Properties());
    try (var db = new Database(dir.resolve("full.sqlite").toString(), solo)) {
      seedFullSchema(db, 16);
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);

      // 1) 0x54C1 stock catalog reward -> single-source character_inventory, zero p9_goods, no 2x on reconnect
      System.setProperty(StockPetExpeditions.CLOCK, digestPair);
      try {
        ExploreReply d = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
        check(d.status == 0, "full-schema dispatch succeeds");
        clock.sec += 7201L;
        ExploreReply c = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
        check(c.status == 0, "full-schema 0x54C1 claim succeeds");
      } finally {
        System.clearProperty(StockPetExpeditions.CLOCK);
      }
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Reward_A1'")
              == 2L,
          "full-schema 0x54C1 grants Reward_A1 x2 directly to character_inventory");
      check(game.count("Reward_A1") == 0L, "full-schema 0x54C1 writes 0 to p9_goods");

      var reconnect1 = Phase9Offline.touchAndSettleOnSessionActive(game);
      check(reconnect1.redeemedGoodsCount() == 0, "reconnect after 0x54C1 redeems 0 legacy goods");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Reward_A1'")
              == 2L,
          "reconnect after 0x54C1 does not double Reward_A1");

      // 2) 0xDF8A (claim=1) and 0xB7E4 grant immediately into character_inventory with 0 p9_goods
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute("INSERT INTO p9_pet_storage(owner,oid,kind,n) VALUES(1,55,'Reward_A2',3)");
        statement.execute(
            "INSERT INTO character_inventory"
                + "(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
                + "grade,durability,stack_count,equipped,tab) VALUES"
                + "(1,100,4,9001,0,'Material_Crest_NormalGrowth',104,'HIGH',100.0,1,0,3),"
                + "(1,101,5,9002,0,'Material_Crest_AdvancedGrowth',105,'HIGH',100.0,1,0,3)");
      }
      send(game, 0xDF8A, 55L, 1);
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Reward_A2'")
              == 3L,
          "0xDF8A claim=1 immediately visible in character_inventory");
      check(game.count("Reward_A2") == 0L, "0xDF8A claim=1 does not write p9_goods");

      send(game, 0xB7E4, "MATERIAL_TAB", 4, "MATERIAL_TAB", 5);
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='CrestMaker_Test_Bind'")
              == 1L,
          "0xB7E4 crest make immediately visible in character_inventory");
      check(
          game.count("CrestMaker_Test_Bind") == 0L,
          "0xB7E4 crest make does not write p9_goods");

      var reconnect2 = Phase9Offline.touchAndSettleOnSessionActive(game);
      check(reconnect2.redeemedGoodsCount() == 0, "reconnect after 0xDF8A/0xB7E4 redeems 0");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Reward_A2'")
              == 3L,
          "Reward_A2 unchanged after reconnect");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='CrestMaker_Test_Bind'")
              == 1L,
          "CrestMaker_Test_Bind unchanged after reconnect");
    }
  }

  private static void testFullBagMailFallbackAndIdempotency(MutableClock clock) throws Exception {
    Path dir = Files.createTempDirectory("p9-full-bag-mail-");
    String digestPair = writeStockFixture(dir);
    var solo = SoloBalance.from(new Properties());
    try (var db = new Database(dir.resolve("mail.sqlite").toString(), solo)) {
      seedFullSchema(db, 2);
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        // Fill both slots of MATERIAL_TAB (tab=3) so Reward_A1 cannot enter bag.
        statement.execute(
            "INSERT INTO character_inventory"
                + "(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
                + "grade,durability,stack_count,equipped,tab) VALUES"
                + "(1,1,0,8001,0,'Filler_Mat',106,'LOW',100.0,1,0,3),"
                + "(1,2,1,8002,0,'Filler_Mat',106,'LOW',100.0,1,0,3)");
        statement.execute("INSERT INTO p9_pet_storage(owner,oid,kind,n) VALUES(1,77,'Reward_A1',3)");
      }
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);

      // 1) 0x54C1 under full bag -> falls back to system mail
      System.setProperty(StockPetExpeditions.CLOCK, digestPair);
      try {
        ExploreReply d = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
        check(d.status == 0, "full-bag dispatch succeeds");
        clock.sec += 7201L;
        ExploreReply c = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
        check(c.status == 0, "full-bag 0x54C1 succeeds via mail fallback");
      } finally {
        System.clearProperty(StockPetExpeditions.CLOCK);
      }
      check(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=3") == 2L,
          "full-bag 0x54C1 does not overflow inventory");
      check(game.count("Reward_A1") == 0L, "full-bag 0x54C1 does not write p9_goods");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_mail_delivery"
                      + " WHERE owner=1 AND source_key LIKE 'pet_explore:1:0:1:%:Reward_A1'")
              == 1L,
          "full-bag 0x54C1 records p4_mail_delivery");

      // 2) 0xDF8A under full bag -> falls back to system mail with pet_storage:1:77
      send(game, 0xDF8A, 77L, 1);
      check(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=3") == 2L,
          "full-bag 0xDF8A does not overflow inventory");
      check(game.count("Reward_A1") == 0L, "full-bag 0xDF8A does not write p9_goods");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_mail_delivery"
                      + " WHERE owner=1 AND source_key='pet_storage:1:77'")
              == 1L,
          "full-bag 0xDF8A records idempotent p4_mail_delivery");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM mail_attachments"
                      + " WHERE item_id='Reward_A1' AND state='HELD'")
              == 5L,
          "both full-bag rewards held as mail attachments (2 + 3 = 5)");

      // 3) Duplicate sourceKey is idempotent (no second mail created)
      game.write(
          conn -> {
            HomesteadInventoryBridge.grantSingleSourceItem(
                conn,
                game,
                1L,
                "Reward_A1",
                3,
                "MATERIAL_TAB",
                "HIGH",
                "pet_storage:1:77",
                "宠物仓库领取",
                "重复投递测试");
            return null;
          });
      check(
          scalar(db, "SELECT count(*) FROM p4_mail_delivery WHERE owner=1") == 2L,
          "duplicate sourceKey does not create extra mail delivery");

      // 4) Free 1 slot and claim the 0xDF8A mail -> item enters character_inventory cleanly
      long storageMailId =
          scalar(
              db,
              "SELECT mail_id FROM p4_mail_delivery WHERE owner=1 AND source_key='pet_storage:1:77'");
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "DELETE FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=1");
      }
      new MailService(db).claim(1L, storageMailId);
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Reward_A1'")
              == 3L,
          "claiming fallback mail restores Reward_A1 x3 into character_inventory");
    }
  }

  private static void testCrossCharacterAccountMutexAndMigration(MutableClock clock)
      throws Exception {
    Path dir = Files.createTempDirectory("p9-account-mutex-");
    var solo = SoloBalance.from(new Properties());
    try (var db = new Database(dir.resolve("mutex.sqlite").toString(), solo)) {
      db.applySchema();
      Phase9Endgame.install(db);
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'shared','')");
        statement.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
                + "(1,10,0,'CharA',1,60,1000),(2,10,1,'CharB',1,60,1000)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS p4_account_collection("
                + "account_id INTEGER,category TEXT,collection_id TEXT,"
                + "PRIMARY KEY(account_id,category,collection_id))");
        statement.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_Shared')");
        // Test legacy table without account_id column migrates idempotently
        statement.execute(
            "CREATE TABLE p9_explore_pet_binding("
                + "owner INTEGER NOT NULL,slot INTEGER NOT NULL,pet_id TEXT NOT NULL,"
                + "pet_serial INTEGER NOT NULL,repeat_count INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY(owner,slot),UNIQUE(owner,pet_id))");
        statement.execute(
            "INSERT INTO p9_explore_pet_binding(owner,slot,pet_id,pet_serial,repeat_count)"
                + " VALUES(1,0,'Pet_Shared',0,0)");
        Phase9WirePetGarden.ensureBindingTable(connection);
      }
      check(
          scalar(db, "SELECT account_id FROM p9_explore_pet_binding WHERE owner=1 AND slot=0")
              == 10L,
          "legacy p9_explore_pet_binding backfilled account_id=10");
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute("DELETE FROM p9_explore_pet_binding");
      }

      var game1 = new Phase9Endgame(db, 1, dir.toString(), clock);
      var game2 = new Phase9Endgame(db, 2, dir.toString(), clock);

      ExploreReply d1 = decodeExploreReply(send(game1, 0xCCEF, 1, 0, 0));
      check(d1.status == 0 && d1.petHash == ItemHash.of("Pet_Shared"), "char 1 dispatches Pet_Shared");

      // Char 2 cannot dispatch the same shared pet online or offline
      ExploreReply d2 = decodeExploreReply(send(game2, 0xCCEF, 1, 0, 0));
      check(d2.status != 0, "char 2 0xCCEF rejected while char 1 holds Pet_Shared");
      rejects(() -> game2.explore(1, 0), "char 2 offline explore rejected while char 1 holds Pet_Shared");

      // Direct SQL insert hits uq_p9_explore_account_pet
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        boolean accountUniqueTriggered = false;
        try {
          statement.execute(
              "INSERT INTO p9_explore_pet_binding(owner,slot,pet_id,pet_serial,repeat_count,account_id)"
                  + " VALUES(2,0,'Pet_Shared',0,0,10)");
        } catch (SQLException expected) {
          accountUniqueTriggered = true;
        }
        check(accountUniqueTriggered, "uq_p9_explore_account_pet enforces account-level mutex");
      }

      // After char 1 claims, char 2 can dispatch Pet_Shared
      clock.sec += 601L;
      ExploreReply c1 = decodeExploreReply(send(game1, 0x54C1, 1, Map.of(0, 1)));
      check(c1.status == 0, "char 1 claims and releases Pet_Shared");

      ExploreReply d2After = decodeExploreReply(send(game2, 0xCCEF, 1, 0, 0));
      check(
          d2After.status == 0 && d2After.petHash == ItemHash.of("Pet_Shared"),
          "char 2 dispatches Pet_Shared after char 1 release");
    }
  }

  private static void testMinimalSchemaWithoutCharacterInventory(MutableClock clock)
      throws Exception {
    Path dir = Files.createTempDirectory("p9-minimal-no-inv-");
    String digestPair = writeStockFixture(dir);
    var solo = SoloBalance.from(new Properties());
    try (var db = new Database(dir.resolve("minimal.sqlite").toString(), solo)) {
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,level INTEGER,gold INTEGER)");
        statement.execute("INSERT INTO game_character VALUES(1,10,60,100)");
        statement.execute(
            "CREATE TABLE p4_account_collection(account_id INTEGER,category TEXT,collection_id TEXT)");
        statement.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_Min')");
        statement.execute(
            "CREATE TABLE p9_explore(owner INTEGER,slot INTEGER,tier INTEGER,ready INTEGER,PRIMARY KEY(owner,slot))");
        statement.execute(
            "CREATE TABLE p9_goods(owner INTEGER,item TEXT,n INTEGER,PRIMARY KEY(owner,item))");
      }
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);

      // 1) Fallback (no catalog) -> P9_Essence in p9_goods
      game.explore(1, 0);
      clock.sec += 601L;
      check(game.returnPet(0) == 1, "minimal schema fallback return succeeds");
      check(game.count("P9_Essence") == 1L, "minimal schema grants P9_Essence once");

      // 2) Stock catalog without character_inventory -> falls back to p9_goods only (no SQL error, no double write)
      System.setProperty(StockPetExpeditions.CLOCK, digestPair);
      try {
        game.explore(1, 0);
        clock.sec += 7201L;
        check(game.returnPet(0) == 1, "minimal schema stock catalog return succeeds");
      } finally {
        System.clearProperty(StockPetExpeditions.CLOCK);
      }
      check(game.count("Reward_A1") == 2L, "minimal schema writes Reward_A1 x2 once to p9_goods");
    }
  }

  private static String writeCustomStockFixture(Path dir, String petXml) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("Common/Database"));
    String regXml =
        """
        <allm><DatabaseList>
          <PetExplorationInfoPath type="resource" value="/Database/PetExplorationInfo.xml"/>
        </DatabaseList></allm>
        """;
    byte[] regBytes = regXml.getBytes(StandardCharsets.UTF_8);
    byte[] petBytes = petXml.getBytes(StandardCharsets.UTF_8);
    Files.write(dbDir.resolve("DBList.xml"), regBytes);
    Files.write(dbDir.resolve("PetExplorationInfo.xml"), petBytes);
    return sha256Hex(regBytes) + ":" + sha256Hex(petBytes);
  }

  private static void assertCatalogRejected(String label, String petXml) throws Exception {
    Path dir = Files.createTempDirectory("p9-invalid-catalog-");
    String digestPair = writeCustomStockFixture(dir, petXml);
    String[] parts = digestPair.split(":");
    rejects(
        () -> StockPetExpeditions.load(dir, parts[0], parts[1]),
        "load rejects " + label);
    rejects(() -> StockPetExpeditions.loadAuto(dir), "loadAuto rejects " + label);
    System.clearProperty(StockPetExpeditions.CLOCK);
    try {
      rejects(
          () -> StockPetExpeditions.selected(dir.toString()),
          "selected(auto) rejects " + label);
      System.setProperty(StockPetExpeditions.CLOCK, digestPair);
      rejects(
          () -> StockPetExpeditions.selected(dir.toString()),
          "selected(explicit) rejects " + label);
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
  }

  private static void testMultiSlotSpecialTicketAndGameClockExpiry() throws Exception {
    Path dir = Files.createTempDirectory("p9-multi-slot-ticket-");
    String digestPair = writeStockFixture(dir);
    var solo = SoloBalance.from(new Properties());
    var localClock = new MutableClock();
    try (var db = new Database(dir.resolve("tickets.sqlite").toString(), solo)) {
      seedFullSchema(db, 16);
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "INSERT OR REPLACE INTO p9_traits(owner,k,v) VALUES(1,'pet_charm:Pet_Full',60)");
        statement.execute(
            "INSERT INTO character_inventory"
                + "(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,equipped,expire_time,tab)"
                + " VALUES"
                + "(1,100,0,7001,'Item_Pet_Special_Ticket','HIGH',2,0,'2025-01-01 00:00:00',1),"
                + "(1,101,1,7002,'Item_Pet_Special_Ticket','HIGH',2,0,'2025-01-01 00:00:00',1)");
      }
      var game = new Phase9Endgame(db, 1, dir.toString(), localClock);
      System.setProperty(StockPetExpeditions.CLOCK, digestPair);
      try {
        // 1) Multi-slot stack deduction succeeds: slot 0 (2) deleted, slot 1 (2) -> 1
        localClock.sec = 1_730_000_000L; // 2024-10-27 < 2025-01-01
        ExploreReply d1 = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
        check(d1.status == 0, "multi-slot ticket dispatch area 2 succeeds");
        localClock.sec += 14401L;
        ExploreReply c1 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 2)));
        check(c1.status == 0 && c1.specialRewards.size() == 1, "multi-slot special claim succeeds");
        check(
            c1.specialRewards.getFirst().itemHash() == ItemHash.of("Reward_A2")
                && c1.specialRewards.getFirst().stackCount() == 1,
            "multi-slot special claim grants Reward_A2 x1");
        check(
            scalar(
                    db,
                    "SELECT count(*) FROM character_inventory"
                        + " WHERE character_id=1 AND item_id='Item_Pet_Special_Ticket' AND slot_index=0")
                == 0L,
            "slot_index=0 depleted stack deleted");
        check(
            scalar(
                    db,
                    "SELECT stack_count FROM character_inventory"
                        + " WHERE character_id=1 AND item_id='Item_Pet_Special_Ticket' AND slot_index=1")
                == 1L,
            "slot_index=1 remaining stack_count=1");
        check(
            scalar(
                    db,
                    "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                        + " WHERE character_id=1 AND item_id='Reward_A2'")
                == 1L,
            "Reward_A2 x1 persisted after multi-slot deduction");

        // 2) Insufficient cross-slot total (1 + 1 = 2 < 3) is atomic with zero side effects
        try (var connection = db.open();
            var statement = connection.createStatement()) {
          statement.execute(
              "DELETE FROM character_inventory WHERE character_id=1 AND item_id='Item_Pet_Special_Ticket'");
          statement.execute(
              "INSERT INTO character_inventory"
                  + "(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,equipped,expire_time,tab)"
                  + " VALUES"
                  + "(1,100,0,7011,'Item_Pet_Special_Ticket','HIGH',1,0,'2025-01-01 00:00:00',1),"
                  + "(1,101,1,7012,'Item_Pet_Special_Ticket','HIGH',1,0,'2025-01-01 00:00:00',1)");
        }
        ExploreReply d2 = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
        check(d2.status == 0, "insufficient-total dispatch succeeds");
        localClock.sec += 14401L;
        rejectsDispatch(db, game, 0x54C1, "insufficient cross-slot tickets rejected", 1, Map.of(0, 2));
        check(
            scalar(
                    db,
                    "SELECT stack_count FROM character_inventory"
                        + " WHERE character_id=1 AND item_id='Item_Pet_Special_Ticket' AND slot_index=0")
                == 1L,
            "insufficient cross-slot leaves slot_index=0 untouched");
        check(
            scalar(
                    db,
                    "SELECT stack_count FROM character_inventory"
                        + " WHERE character_id=1 AND item_id='Item_Pet_Special_Ticket' AND slot_index=1")
                == 1L,
            "insufficient cross-slot leaves slot_index=1 untouched");
        check(
            scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1 AND slot=0") == 1L,
            "insufficient cross-slot preserves p9_explore slot");

        // 3a) Game clock past future expire_time (2099-01-01 > host wall clock) -> rejected
        try (var connection = db.open();
            var statement = connection.createStatement()) {
          statement.execute("DELETE FROM p9_explore WHERE owner=1");
          statement.execute("DELETE FROM p9_explore_pet_binding WHERE owner=1");
          statement.execute(
              "DELETE FROM character_inventory WHERE character_id=1 AND item_id='Item_Pet_Special_Ticket'");
          statement.execute(
              "INSERT INTO character_inventory"
                  + "(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,equipped,expire_time,tab)"
                  + " VALUES"
                  + "(1,100,0,7021,'Item_Pet_Special_Ticket','HIGH',3,0,'2099-01-01 00:00:00',1)");
        }
        localClock.sec = 4_070_900_000L; // shortly before 2099-01-01 00:00:00 UTC (4070908800)
        ExploreReply d3 = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
        check(d3.status == 0, "future-expiry dispatch succeeds");
        localClock.sec += 14401L; // now 4070914401 > 2099-01-01 00:00:00 UTC
        rejectsDispatch(
            db, game, 0x54C1, "ticket expired by MutableClock rejected despite future wall clock", 1, Map.of(0, 2));
        check(
            scalar(
                    db,
                    "SELECT stack_count FROM character_inventory"
                        + " WHERE character_id=1 AND item_id='Item_Pet_Special_Ticket' AND slot_index=0")
                == 3L,
            "game-clock expired ticket is not consumed");

        // 3b) Past host wall clock expire_time (2020-01-02) but still valid under MutableClock (2019-12-31) -> accepted
        try (var connection = db.open();
            var statement = connection.createStatement()) {
          statement.execute("DELETE FROM p9_explore WHERE owner=1");
          statement.execute("DELETE FROM p9_explore_pet_binding WHERE owner=1");
          statement.execute(
              "DELETE FROM character_inventory WHERE character_id=1 AND item_id='Item_Pet_Special_Ticket'");
          statement.execute(
              "INSERT INTO character_inventory"
                  + "(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,equipped,expire_time,tab)"
                  + " VALUES"
                  + "(1,100,0,7031,'Item_Pet_Special_Ticket','HIGH',2,0,'2020-01-02 00:00:00',1),"
                  + "(1,101,1,7032,'Item_Pet_Special_Ticket','HIGH',2,0,'2020-01-02 00:00:00',1)");
        }
        localClock.sec = 1_577_800_000L; // 2019-12-31
        ExploreReply d4 = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
        check(d4.status == 0, "past-wall-clock valid-game-clock dispatch succeeds");
        localClock.sec += 14401L; // still < 2020-01-02 00:00:00 UTC (1577923200)
        ExploreReply c4 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 2)));
        check(
            c4.status == 0 && c4.specialRewards.size() == 1,
            "ticket valid under MutableClock succeeds despite past host wall clock");
        check(
            scalar(
                    db,
                    "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                        + " WHERE character_id=1 AND item_id='Item_Pet_Special_Ticket'")
                == 1L,
            "valid-game-clock claim consumed 3 of 4 tickets");
      } finally {
        System.clearProperty(StockPetExpeditions.CLOCK);
      }
    }
  }

  private static void testCatalogRuntimeValidationAlignment() throws Exception {
    assertCatalogRejected(
        "negative special claim cost",
        """
        <allm><PetExplorationInfo type="Apple::Sdb::PetExplorationInfo">
          <RepeatFactor value="1"/>
          <ReceiveSpecialRewardNeedItem value="Item_Pet_Special_Ticket"/>
          <ReceiveSpecialRewardNeedItemCount>
            <item><key value="HIGH"/><value value="-1"/></item>
          </ReceiveSpecialRewardNeedItemCount>
          <RewardTable>
            <item><key value="Table_A1"/><value>
              <item><ItemId value="Reward_A1"/><Count value="1"/><Probability value="1.0"/>
                <IsSpecial value="false"/><IsShowing value="true"/></item>
            </value></item>
          </RewardTable>
          <Areas>
            <item><key value="1"/><value>
              <Duration value="60"/><!-- 분 -->
              <NeedCharm value="0"/><RewardTableId value="Table_A1"/><Name value="AREA_1"/>
            </value></item>
          </Areas>
        </PetExplorationInfo></allm>
        """);

    assertCatalogRejected(
        "negative needCharm",
        """
        <allm><PetExplorationInfo type="Apple::Sdb::PetExplorationInfo">
          <RepeatFactor value="1"/>
          <ReceiveSpecialRewardNeedItem value="Item_Pet_Special_Ticket"/>
          <ReceiveSpecialRewardNeedItemCount>
            <item><key value="HIGH"/><value value="1"/></item>
          </ReceiveSpecialRewardNeedItemCount>
          <RewardTable>
            <item><key value="Table_A1"/><value>
              <item><ItemId value="Reward_A1"/><Count value="1"/><Probability value="1.0"/>
                <IsSpecial value="false"/><IsShowing value="true"/></item>
            </value></item>
          </RewardTable>
          <Areas>
            <item><key value="1"/><value>
              <Duration value="60"/><!-- 분 -->
              <NeedCharm value="-1"/><RewardTableId value="Table_A1"/><Name value="AREA_1"/>
            </value></item>
          </Areas>
        </PetExplorationInfo></allm>
        """);

    assertCatalogRejected(
        "empty reward table",
        """
        <allm><PetExplorationInfo type="Apple::Sdb::PetExplorationInfo">
          <RepeatFactor value="1"/>
          <ReceiveSpecialRewardNeedItem value="Item_Pet_Special_Ticket"/>
          <ReceiveSpecialRewardNeedItemCount>
            <item><key value="HIGH"/><value value="1"/></item>
          </ReceiveSpecialRewardNeedItemCount>
          <RewardTable>
            <item><key value="Table_A1"/><value/></item>
          </RewardTable>
          <Areas>
            <item><key value="1"/><value>
              <Duration value="60"/><!-- 분 -->
              <NeedCharm value="0"/><RewardTableId value="Table_A1"/><Name value="AREA_1"/>
            </value></item>
          </Areas>
        </PetExplorationInfo></allm>
        """);

    assertCatalogRejected(
        "empty areas",
        """
        <allm><PetExplorationInfo type="Apple::Sdb::PetExplorationInfo">
          <RepeatFactor value="1"/>
          <ReceiveSpecialRewardNeedItem value="Item_Pet_Special_Ticket"/>
          <ReceiveSpecialRewardNeedItemCount>
            <item><key value="HIGH"/><value value="1"/></item>
          </ReceiveSpecialRewardNeedItemCount>
          <RewardTable>
            <item><key value="Table_A1"/><value>
              <item><ItemId value="Reward_A1"/><Count value="1"/><Probability value="1.0"/>
                <IsSpecial value="false"/><IsShowing value="true"/></item>
            </value></item>
          </RewardTable>
          <Areas/>
        </PetExplorationInfo></allm>
        """);

    assertCatalogRejected(
        "blank specialClaimItem",
        """
        <allm><PetExplorationInfo type="Apple::Sdb::PetExplorationInfo">
          <RepeatFactor value="1"/>
          <ReceiveSpecialRewardNeedItem value="   "/>
          <ReceiveSpecialRewardNeedItemCount>
            <item><key value="HIGH"/><value value="1"/></item>
          </ReceiveSpecialRewardNeedItemCount>
          <RewardTable>
            <item><key value="Table_A1"/><value>
              <item><ItemId value="Reward_A1"/><Count value="1"/><Probability value="1.0"/>
                <IsSpecial value="false"/><IsShowing value="true"/></item>
            </value></item>
          </RewardTable>
          <Areas>
            <item><key value="1"/><value>
              <Duration value="60"/><!-- 분 -->
              <NeedCharm value="0"/><RewardTableId value="Table_A1"/><Name value="AREA_1"/>
            </value></item>
          </Areas>
        </PetExplorationInfo></allm>
        """);

    Map<String, Integer> nullCostMap = new HashMap<>();
    nullCostMap.put("HIGH", null);
    var nullCostCatalog =
        new StockPetExpeditions.Catalog(
            Map.of(1, new StockPetExpeditions.Area(1, 60, 0, "Table_A1", "AREA_1")),
            Map.of(
                "Table_A1",
                List.of(
                    new StockPetExpeditions.Reward(
                        "Reward_A1", 1, BigDecimal.ONE, false, true))),
            "Item_Pet_Special_Ticket",
            nullCostMap,
            1);
    rejects(
        () -> StockPetInspector.validate(nullCostCatalog),
        "StockPetInspector.validate rejects null claimCost value with IllegalArgumentException");
  }

  private static void testDirectNegativeCostCatalogRejected(MutableClock clock) throws Exception {
    Path dir = Files.createTempDirectory("p9-neg-cost-guard-");
    var solo = SoloBalance.from(new Properties());
    var negCostCatalog =
        new StockPetExpeditions.Catalog(
            Map.of(1, new StockPetExpeditions.Area(1, 60, 0, "Table_S", "AREA_1")),
            Map.of(
                "Table_S",
                List.of(
                    new StockPetExpeditions.Reward(
                        "Reward_Special_Neg", 1, BigDecimal.ONE, true, true))),
            "Item_Pet_Special_Ticket",
            Map.of("N", -2),
            1);
    try (var db = new Database(dir.resolve("neg.sqlite").toString(), solo)) {
      seedFullSchema(db, 16);
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);
      rejects(
          () ->
              game.write(
                  conn ->
                      Phase9PetExpeditionLedger.settleSlotRewards(
                          conn,
                          game,
                          negCostCatalog,
                          1L,
                          clock.sec,
                          0,
                          1,
                          "Pet_Full",
                          0L,
                          0,
                          Phase9PetExpeditionLedger.CLAIM_MODE_SPECIAL)),
          "settleSlotRewards rejects negative specialClaimCost");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Reward_Special_Neg'")
              == 0L,
          "negative specialClaimCost does not grant special reward to character_inventory");
      check(
          game.count("Reward_Special_Neg") == 0L,
          "negative specialClaimCost does not grant special reward to p9_goods");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-pet-expedition-regression-");
    Path stockDir = Files.createDirectories(dir.resolve("stock-fixture"));
    Path dbFile = dir.resolve("pet.sqlite");
    var clock = new MutableClock();
    var solo = SoloBalance.from(new Properties());
    try (var db = new Database(dbFile.toString(), solo)) {
      seedDatabase(db);
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);
      var stockGame = new Phase9Endgame(db, 1, stockDir.toString(), clock);
      testLifecycleAndDuplicatePrevention(db, game, clock);
      testCollectionReorderAndRollback(db, game, clock);
      testLegacyTabFallback(db, game, clock);
      testStockCatalogAndRepeatCap(stockDir, db, stockGame, clock);
      testCrossPathOfflineAndOnline(db, game, clock);
      testMultiSlotClaimAndRealPetLevel(db, game, clock);
      testStockCharmAndCatalogRewards(stockDir, db, stockGame, clock);
      testDerivedCharmAndBestFitSelection(db, stockGame, clock);
    }
    testFullSchemaSingleSourceAndOnlineGrants(clock);
    testFullBagMailFallbackAndIdempotency(clock);
    testCrossCharacterAccountMutexAndMigration(clock);
    testMinimalSchemaWithoutCharacterInventory(clock);
    testMultiSlotSpecialTicketAndGameClockExpiry();
    testCatalogRuntimeValidationAlignment();
    testDirectNegativeCostCatalogRejected(clock);
    System.out.println("Phase9PetExpeditionRegression PASS assertions=" + assertions);
  }
}

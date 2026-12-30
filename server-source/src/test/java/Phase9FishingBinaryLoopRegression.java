import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.util.InventoryTabIndex;

/**
 * End-to-end binary protocol regression for online fishing (0x5A69 / 0x3C1B / 0x1893 / 0x402B /
 * 0xCB98 -> 0x99D6 / 0x7899 / 0x92AD / 0x4F35 / 0x5D21).
 */
public final class Phase9FishingBinaryLoopRegression {
  private static int assertions;

  private static final class TestClock extends Clock {
    long sec = 1_720_000_000L;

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

  private record DecodedStartFishing(
      int result,
      float waitingSeconds,
      float feverSpeed,
      String feverDropTableId,
      float feverDuration,
      float remainFeverDuration,
      int feverCatchingCount,
      int feverRemainCatchingCount,
      int isJackPot) {}

  private record DecodedCatchFish(
      int result, int feverPoint, String rewardItemId, int isInventoryFull, float waitingSeconds) {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static String readWide(ByteBuffer buf) {
    int n = buf.getShort() & 0xFFFF;
    check(n > 0 && n < 512, "valid wide length=" + n);
    byte[] raw = new byte[(n - 1) * 2];
    buf.get(raw);
    check((buf.getShort() & 0xFFFF) == 0, "wide null terminator");
    return new String(raw, StandardCharsets.UTF_16LE);
  }

  private static DecodedStartFishing decode7899(Packet reply) {
    check(reply != null && reply.opcode() == 0x7899, "expected 0x7899 reply");
    ByteBuffer buf = ByteBuffer.wrap(reply.body()).order(ByteOrder.LITTLE_ENDIAN);
    int result = buf.getInt();
    float waitingSeconds = buf.getFloat();
    float feverSpeed = buf.getFloat();
    String feverDropTableId = readWide(buf);
    float feverDuration = buf.getFloat();
    float remainFeverDuration = buf.getFloat();
    int feverCatchingCount = buf.getInt();
    int feverRemainCatchingCount = buf.getInt();
    int isJackPot = buf.get() & 0xFF;
    check(!buf.hasRemaining(), "0x7899 has no trailing bytes");
    check(Float.isFinite(waitingSeconds), "0x7899 WaitingSeconds finite");
    check(Float.isFinite(feverSpeed), "0x7899 FeverSpeed finite");
    check(Float.isFinite(feverDuration), "0x7899 FeverDuration finite");
    check(Float.isFinite(remainFeverDuration), "0x7899 RemainFeverDuration finite");
    check(isJackPot <= 1, "0x7899 IsJackPot bool");
    return new DecodedStartFishing(
        result,
        waitingSeconds,
        feverSpeed,
        feverDropTableId,
        feverDuration,
        remainFeverDuration,
        feverCatchingCount,
        feverRemainCatchingCount,
        isJackPot);
  }

  private static DecodedCatchFish decode92AD(Packet reply) {
    check(reply != null && reply.opcode() == 0x92AD, "expected 0x92AD reply");
    ByteBuffer buf = ByteBuffer.wrap(reply.body()).order(ByteOrder.LITTLE_ENDIAN);
    int result = buf.getInt();
    int feverPoint = buf.getInt();
    String rewardItemId = readWide(buf);
    int isInventoryFull = buf.get() & 0xFF;
    float waitingSeconds = buf.getFloat();
    check(!buf.hasRemaining(), "0x92AD has no trailing bytes");
    check(isInventoryFull <= 1, "0x92AD IsInventoryFull bool");
    check(Float.isFinite(waitingSeconds), "0x92AD WaitingSeconds finite");
    return new DecodedCatchFish(result, feverPoint, rewardItemId, isInventoryFull, waitingSeconds);
  }

  private static Packet wireReq(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == opcode).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return Phase9EndgameAndWaterRegression.request(opcode, payload);
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "scalar returned row: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void insertInv(
      Database db, long charId, int tab, int slot, String itemId, int stack) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,tab,slot_index,item_id,stack_count,equipped)"
                    + " VALUES(?,?,?,?,?,0)")) {
      ps.setLong(1, charId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      ps.setString(4, itemId);
      ps.setInt(5, stack);
      ps.executeUpdate();
    }
  }

  private static Database setupDb(Path dir) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dir.resolve("fishing_binary_loop.db").toString(), SoloBalance.from(props));
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY,account_id INTEGER NOT NULL,name TEXT,"
              + "level INTEGER DEFAULT 60,gold INTEGER DEFAULT 1000)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "tab INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL,stack_count INTEGER NOT NULL,equipped INTEGER DEFAULT 0)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,"
              + "name_cn TEXT NOT NULL,evidence TEXT)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT,InventoryTab TEXT,BasicSlotCount INTEGER,ExtendSlotCount INTEGER)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER,tab INTEGER,extra_slots INTEGER,PRIMARY KEY(character_id,tab))");
      st.executeUpdate("INSERT INTO game_character(id,account_id,name,level,gold) VALUES(1,10,'Angler',60,1000)");
      int equipTab = InventoryTabIndex.of("EQUIPMENT_TAB");
      int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
      int matTab = InventoryTabIndex.of("MATERIAL_TAB");
      st.executeUpdate(
          "INSERT INTO inventory_tab_map VALUES"
              + "(" + equipTab + ",'CHAR','EQUIPMENT_TAB','装备','test'),"
              + "(" + consumeTab + ",'CHAR','CONSUME_TAB','消耗','test'),"
              + "(" + matTab + ",'CHAR','MATERIAL_TAB','材料','test')");
      st.executeUpdate(
          "INSERT INTO InventoryExtendLevelInfo VALUES"
              + "('GeneralInfo_CN.xml','CONSUME_TAB',4,0),"
              + "('GeneralInfo_CN.xml','MATERIAL_TAB',2,0)");
    }
    return db;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-fish-bin-loop");
    Database db = setupDb(dir);
    TestClock clock = new TestClock();
    Phase9Endgame game = new Phase9Endgame(db, 1, dir.toString(), clock);

    Path nav = dir.resolve("water_zones_nav.json");
    Files.writeString(
        nav,
        """
        {"version":1,"zones":[{"map":"town","polygon":[[0,0],[10,0],[10,10],[0,10]],
        "surfaceY":1,"limit":1.2,"drag":0.7,"depth":[0.4,0.5,0.6,0.5]}]}""");
    ServerPhysicsWorld world =
        new ServerPhysicsWorld(
            true, List.of(), WaterZoneInteractionService.load(nav), true, event -> {});
    long nanos = 100L;
    world.observe(7, "town", new Vec(3, 1, 3), nanos);

    int equipTab = InventoryTabIndex.of("EQUIPMENT_TAB");
    int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
    int matTab = InventoryTabIndex.of("MATERIAL_TAB");

    // 1. No-bait rejection cases: empty slot list, missing slot, non-bait item, wrong-tab bait name
    insertInv(db, 1, equipTab, 1, "Equip_Bait_Charm", 1);
    insertInv(db, 1, consumeTab, 2, "Consume_HP_Potion", 3);

    Packet prep1 = Phase9GameplayRouter.dispatch(game, wireReq(0x5A69), world, 7, ++nanos);
    check(prep1.opcode() == 0x99D6 && prep1.body()[0] == 1, "0x5A69 prepare rejects when no valid bait exists");

    DecodedStartFishing emptySlots =
        decode7899(
            Phase9GameplayRouter.dispatch(game, wireReq(0x3C1B, List.of(), 0, 0), world, 7, ++nanos));
    check(emptySlots.result() == 1 && emptySlots.waitingSeconds() == 0.0f, "empty bait slots rejected");

    DecodedStartFishing wrongTab =
        decode7899(
            Phase9GameplayRouter.dispatch(
                game, wireReq(0x3C1B, List.of(1), 0, 0), world, 7, ++nanos));
    check(wrongTab.result() == 1 && wrongTab.waitingSeconds() == 0.0f, "EQUIPMENT_TAB bait rejected");

    DecodedStartFishing nonBait =
        decode7899(
            Phase9GameplayRouter.dispatch(
                game, wireReq(0x3C1B, List.of(2), 0, 0), world, 7, ++nanos));
    check(nonBait.result() == 1 && nonBait.waitingSeconds() == 0.0f, "non-bait slot rejected");

    // CancelPrepareFishing (0xCB98) clears prepared-only session and is idempotent
    Packet cancelPrep1 = Phase9GameplayRouter.dispatch(game, wireReq(0xCB98), world, 7, ++nanos);
    check(cancelPrep1.opcode() == 0x5D21 && cancelPrep1.body()[0] == 0, "0xCB98 clears prepare");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0, "prepare row removed");
    Packet cancelPrep2 = Phase9GameplayRouter.dispatch(game, wireReq(0xCB98), world, 7, ++nanos);
    check(cancelPrep2.opcode() == 0x5D21 && cancelPrep2.body()[0] == 0, "0xCB98 idempotent");

    // 2. Normal bait-deducted StartFishing + replay rejection + CatchingFish
    insertInv(db, 1, consumeTab, 0, "Consume_Fishing_Bait_01", 3);
    Phase9GameplayRouter.dispatch(game, wireReq(0x5A69), world, 7, ++nanos);
    Packet startReply =
        Phase9GameplayRouter.dispatch(game, wireReq(0x3C1B, List.of(0), 0, 0), world, 7, ++nanos);
    check(Phase9BinaryVerifier.verify(0x3C1B, startReply.body()), "0x7899 passes independent verifier");
    DecodedStartFishing started = decode7899(startReply);
    check(started.result() == 0 && started.waitingSeconds() == 3.0f, "0x7899 f32 WaitingSeconds=3.0f");
    check(started.feverSpeed() == 0.0f && started.feverDropTableId().isEmpty(), "0x7899 fever fields");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0",
                consumeTab)
            == 2,
        "0x3C1B atomically deducted 1 bait (3 -> 2)");

    // Replay 0x3C1B during active cast must reject and NOT deduct bait
    DecodedStartFishing replay =
        decode7899(
            Phase9GameplayRouter.dispatch(
                game, wireReq(0x3C1B, List.of(0), 0, 0), world, 7, ++nanos));
    check(replay.result() == 1 && replay.waitingSeconds() == 0.0f, "0x3C1B replay rejected");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0",
                consumeTab)
            == 2,
        "0x3C1B replay did not deduct bait");

    // 0xCB98 during active bait session must NOT wipe active cast
    Packet cancelPrepDuringCast =
        Phase9GameplayRouter.dispatch(game, wireReq(0xCB98), world, 7, ++nanos);
    check(cancelPrepDuringCast.opcode() == 0x5D21 && cancelPrepDuringCast.body()[0] == 0, "0xCB98 safe");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 1, "active bait cast preserved");

    // Advance clock >= 3s and reel in
    clock.sec += 5;
    nanos += 5_000_000_000L;
    world.observe(7, "town", new Vec(3, 1, 3), nanos);
    Packet catchReply = Phase9GameplayRouter.dispatch(game, wireReq(0x1893), world, 7, ++nanos);
    check(Phase9BinaryVerifier.verify(0x1893, catchReply.body()), "0x92AD passes independent verifier");
    DecodedCatchFish caught = decode92AD(catchReply);
    check(caught.result() == 0 && caught.feverPoint() == 0, "0x92AD result=0 feverPoint=0");
    check(!caught.rewardItemId().isEmpty(), "0x92AD non-empty RewardItemId");
    check(caught.isInventoryFull() == 0 && caught.waitingSeconds() == 3.0f, "0x92AD not full & f32=3.0f");
    check(
        scalar(
                db,
                "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id=?",
                caught.rewardItemId())
            == 1,
        "caught fish granted in character_inventory");

    // 3. CancelFishing (0x402B) clears active bait cast and is idempotent
    Phase9GameplayRouter.dispatch(game, wireReq(0x3C1B, List.of(0), 0, 0), world, 7, ++nanos);
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0",
                consumeTab)
            == 1,
        "second cast deducted 1 bait (2 -> 1)");
    Packet cancel1 = Phase9GameplayRouter.dispatch(game, wireReq(0x402B), world, 7, ++nanos);
    check(cancel1.opcode() == 0x4F35 && cancel1.body()[0] == 0, "0x402B clears active cast");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0, "cast cleared after 0x402B");
    Packet cancel2 = Phase9GameplayRouter.dispatch(game, wireReq(0x402B), world, 7, ++nanos);
    check(cancel2.opcode() == 0x4F35 && cancel2.body()[0] == 0, "0x402B idempotent");

    // 4. Full-inventory rollback: IsInventoryFull=1, RewardItemId="", no residual inventory, cast preserved
    int cap = FeatureConfig.INVENTORY_CAP;
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=1");
    }
    insertInv(db, 1, consumeTab, 0, "Consume_Fishing_Bait_01", 2);
    for (int s = 1; s < cap; s++) {
      insertInv(db, 1, consumeTab, s, "Dummy_Consume_" + s, 1);
    }
    for (int s = 0; s < cap; s++) {
      insertInv(db, 1, matTab, s, "Dummy_Mat_" + s, 1);
    }

    DecodedStartFishing fullStart =
        decode7899(
            Phase9GameplayRouter.dispatch(
                game, wireReq(0x3C1B, List.of(0), 0, 0), world, 7, ++nanos));
    check(fullStart.result() == 0, "cast before full-bag reel-in succeeded");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0",
                consumeTab)
            == 1,
        "bait decremented to 1 before full-bag reel-in");

    clock.sec += 5;
    nanos += 5_000_000_000L;
    world.observe(7, "town", new Vec(3, 1, 3), nanos);
    long invRowsBefore = scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1");
    Packet fullReply = Phase9GameplayRouter.dispatch(game, wireReq(0x1893), world, 7, ++nanos);
    DecodedCatchFish fullDecoded = decode92AD(fullReply);
    check(fullDecoded.result() == 1, "full-bag 0x92AD result=1");
    check(fullDecoded.feverPoint() == 0, "full-bag 0x92AD feverPoint=0");
    check(fullDecoded.rewardItemId().isEmpty(), "full-bag 0x92AD RewardItemId is empty wstring");
    check(fullDecoded.isInventoryFull() == 1, "full-bag 0x92AD IsInventoryFull=1");
    check(fullDecoded.waitingSeconds() == 0.0f, "full-bag 0x92AD WaitingSeconds=0.0f");
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1") == invRowsBefore,
        "no residual inventory row written on full-bag rollback");
    check(
        scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 1,
        "active fishing cast preserved on full-bag rollback (bait not lost)");

    // Free 1 slot in CONSUME_TAB and MATERIAL_TAB -> retry 0x1893 succeeds without spending another bait
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate(
          "DELETE FROM character_inventory WHERE character_id=1 AND tab="
              + consumeTab
              + " AND slot_index=3");
      st.executeUpdate(
          "DELETE FROM character_inventory WHERE character_id=1 AND tab="
              + matTab
              + " AND slot_index=1");
    }
    Packet retryReply = Phase9GameplayRouter.dispatch(game, wireReq(0x1893), world, 7, ++nanos);
    check(Phase9BinaryVerifier.verify(0x1893, retryReply.body()), "retry 0x92AD valid");
    DecodedCatchFish retryDecoded = decode92AD(retryReply);
    check(
        retryDecoded.result() == 0
            && !retryDecoded.rewardItemId().isEmpty()
            && retryDecoded.isInventoryFull() == 0,
        "retry after freeing bag slot succeeds");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0",
                consumeTab)
            == 1,
        "no extra bait spent on retry after full-bag rollback");

    System.out.println("Phase9FishingBinaryLoopRegression PASS assertions=" + assertions);
  }
}

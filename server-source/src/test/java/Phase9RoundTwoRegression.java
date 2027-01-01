import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.*;
import org.jfzr.physics.*;
import org.jfzr.protocol.*;

/**
 * Typed binary requests with valid native checksums, real transactions and post-commit SQLite
 * reads.
 */
public final class Phase9RoundTwoRegression {
  private static final class Timer extends Clock {
    long sec = 1_720_000_000L;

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

  private final Timer timer = new Timer();
  private final Database db;
  private final Phase9Endgame game;
  private final Set<Integer> passed = new LinkedHashSet<>();
  private final SortedSet<Integer> confirmed = new TreeSet<>();
  private int count;
  private ServerPhysicsWorld world;
  private long nanos = 100L;

  private Phase9RoundTwoRegression(Path dir, Database db) throws Exception {
    this.db = db;
    Phase9EndgameAndWaterRegression.prepare(dir, db);
    game = new Phase9Endgame(db, 1, dir.toString(), timer);
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      for (String sql :
          List.of(
              "ALTER TABLE character_inventory ADD COLUMN id INTEGER",
              "CREATE UNIQUE INDEX inventory_key ON character_inventory(id)",
              "ALTER TABLE character_inventory ADD COLUMN slot_key INTEGER DEFAULT 0",
              "ALTER TABLE character_inventory ADD COLUMN slot_index INTEGER",
              "ALTER TABLE character_inventory ADD COLUMN equipped INTEGER DEFAULT 0",
              "ALTER TABLE character_inventory ADD COLUMN tab INTEGER DEFAULT 0",
              "ALTER TABLE character_inventory ADD COLUMN item_serial INTEGER DEFAULT 0",
              "ALTER TABLE character_inventory ADD COLUMN item_serial_hi INTEGER DEFAULT 0",
              "ALTER TABLE character_inventory ADD COLUMN item_row_id INTEGER DEFAULT 0",
              "ALTER TABLE character_inventory ADD COLUMN grade TEXT DEFAULT 'MIDDLE'",
              "ALTER TABLE character_inventory ADD COLUMN durability REAL DEFAULT 100",
              "ALTER TABLE character_inventory ADD COLUMN enhance_level INTEGER DEFAULT 0",
              "ALTER TABLE character_inventory ADD COLUMN expire_time TEXT",
              "ALTER TABLE character_inventory ADD COLUMN option_choice TEXT",
              "ALTER TABLE ItemInfo ADD COLUMN Grade TEXT DEFAULT 'MIDDLE'",
              "ALTER TABLE ItemInfo ADD COLUMN InventoryTab TEXT DEFAULT 'MATERIAL_TAB'",
              "ALTER TABLE ItemInfo ADD COLUMN MarketCategory TEXT DEFAULT '050200'",
              "ALTER TABLE ItemInfo ADD COLUMN ItemLevel INTEGER DEFAULT 3",
              "ALTER TABLE ItemInfo ADD COLUMN BindType TEXT DEFAULT 'NONE'",
              "ALTER TABLE ItemInfo ADD COLUMN MaxStackCount INTEGER DEFAULT 999",
              "ALTER TABLE ItemInfo ADD COLUMN MaxPossessionLimit INTEGER DEFAULT 0",
              "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_MaxDurability REAL DEFAULT 100",
              "ALTER TABLE ItemInfo ADD COLUMN UsableInfo_Params_key TEXT",
              "ALTER TABLE ItemInfo ADD COLUMN UsableInfo_Params_value TEXT",
              "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY,code TEXT,scope TEXT DEFAULT 'SHARED')",
              "INSERT OR IGNORE INTO inventory_tab_map(tab_value,code,scope) VALUES(0,'EQUIPMENT_TAB','SHARED'),(1,'CONSUME_TAB','SHARED'),(2,'QUEST_TAB','SHARED'),(3,'MATERIAL_TAB','SHARED'),(4,'AVATAR_TAB','SHARED')",
              "CREATE TABLE SoulInfo(Id TEXT,Grade TEXT)",
              "INSERT INTO SoulInfo VALUES('Soul_Blaze_MIDDLE','MIDDLE')",
              "INSERT INTO ItemInfo(Id,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
                  + "('Rg09_Soul_Blaze_MIDDLE_Bind','SoulId','Soul_Blaze_MIDDLE'),"
                  + "('CrestMaker_DarkElementSorcerer_Bind','CrestId','Crest_RgRd05Boss_DarkElementSorcerer')",
              "CREATE TABLE IF NOT EXISTS account_login_card(account_id,card_id,count,level DEFAULT 0,"
                  + "PRIMARY KEY(account_id,card_id))",
              "CREATE TABLE IF NOT EXISTS account_login_redraw_card(account_id,oid_card,card_hash,"
                  + "redraw_count DEFAULT 0,expiration_time,PRIMARY KEY(account_id,oid_card))",
              "CREATE TABLE RandomCardInfo(Id TEXT,Grade TEXT)",
              "INSERT INTO RandomCardInfo VALUES('Card_A','LOW')",
              "INSERT INTO p9_goods VALUES(1,'P9_Essence',50)",
              "INSERT INTO p9_traits VALUES(1,'points',100),(1,'harvests',4)",
              "INSERT INTO p4_account_collection VALUES(10,'NPC_SUMMON','Summon'),(10,'TRANSFORM','Suit')",
              "INSERT INTO p9_pet_storage VALUES(1,1,'Material_A',1)")) {
        statement.executeUpdate(sql);
      }

      for (int i = 1; i <= 2; i++) {
        statement.executeUpdate(
            "INSERT INTO account_login_redraw_card"
                + "(account_id,oid_card,card_hash) VALUES(10,"
                + i
                + ","
                + OpcodeHash.hash("Card_A")
                + ")");
      }

      int consumeTab = org.jfzr.util.InventoryTabIndex.of("CONSUME_TAB");
      statement.executeUpdate(
          "INSERT INTO character_inventory(character_id,item_id,stack_count,id,slot_index,tab) VALUES"
              + "(1,'Card_A',6,1,1,1),(1,'Rg09_Soul_Blaze_MIDDLE_Bind',8,2,2,1),"
              + "(1,'CrestMaker_DarkElementSorcerer_Bind',1,3,3,1),"
              + "(1,'Material_Crest_NormalGrowth',1,4,4,3),"
              + "(1,'Material_Crest_AdvancedGrowth',3,5,5,3),"
              + "(1,'Transform_A',2,6,6,1),(1,'Plant_Food',2,7,7,3),"
              + "(1,'Material_A',6,8,8,3),"
              + "(1,'Consume_Fishing_Bait_01',10,9,9,"
              + consumeTab
              + ")");
    }
  }

  private void check(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError("P9 R2 " + reason);
    }

    count++;
  }

  private long scalar(String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var currentRows = statement.executeQuery(sql)) {
      if (!currentRows.next()) {
        throw new AssertionError("no row " + sql);
      }

      return currentRows.getLong(1);
    }
  }

  private Packet send(int op, Object... fields) throws Exception {
    var desc =
        Phase9Wire.shapes().stream()
            .filter(shape -> shape.opcode() == op)
            .findFirst()
            .orElseThrow();
    var req = new Phase9Wire.Request(desc, List.of(fields));
    byte[] body = Phase9Wire.encode(req);
    var packet = Phase9EndgameAndWaterRegression.request(op, body);
    check(Phase9Wire.decode(packet).equals(req), "binary " + desc);
    check(Arrays.equals(body, Phase9Wire.encode(Phase9Wire.decode(packet))), "round-trip " + desc);
    byte[] extra = Arrays.copyOf(body, body.length + 1);
    try {
      Phase9Wire.parse(op, extra);
      throw new AssertionError("accepted extra byte");
    } catch (IllegalArgumentException expected) {
      count++;
    }
    long old =
        scalar(
            "SELECT coalesce(sum(accepted),0) FROM p9_wire_statistics WHERE owner=1 AND op=" + op);
    Packet reply = Phase9GameplayRouter.dispatch(game, packet, world, 1, nanos++);
    check(
        scalar("SELECT accepted FROM p9_wire_statistics WHERE owner=1 AND op=" + op) == old + 1,
        "post-commit " + desc);
    if (desc.response() == 0) {
      check((op == 0xE6AA || op == 0x0C24) && reply == null, "one-way " + desc.name());
    } else {
      check(
          reply != null && reply.opcode() == desc.response() && reply.bodyLength() > 0,
          "reply " + desc);
      check(Phase9BinaryVerifier.verify(op, reply.body()), "independent reply reader " + desc);
      confirmed.add(op);
    }
    passed.add(op);
    return reply;
  }

  private void collection() throws Exception {
    send(0x12A6, "Pet1", 1);
    send(0xE990, "Pet1", "Pup", "", "Pup", 0, 0);
    check(scalar("SELECT count(*) FROM p9_book") == 1, "bookmark");
    send(0x38E8, 0, "Summon");
    send(0xE9F1, "Suit", 1);
    send(0xE292, 1);
    check(scalar("SELECT active FROM p9_selection") == 1, "appearance");
    send(0x70F6);
    send(0x31E4, 6);
    send(0x9631, 6);
    send(0x4FBB, 1, 6);
    send(0x544F, "Card_A", 1);
    send(0x9510, "Card_A", 1);
    send(0xB5E2, 1L);
    send(0x9077, 1L);
    send(0x1CDC, 0);
    send(0x7151, "Card_A", 2);
    send(0x135B, "Card_A", 1);
    send(0xF3B8, 0);
    check(scalar("SELECT count FROM account_login_card WHERE card_id='Card_A'") == 1, "keep card");
    check(scalar("SELECT count(*) FROM account_login_redraw_card") == 0, "claim once");
    send(0x5B01, 3);
    send(0xB7E4, "MATERIAL_TAB", 4, "MATERIAL_TAB", 5);
    send(0x2267, List.of(new Phase9Wire.Trace(3, 5, 2)), "Crest_RgRd05Boss_DarkElementSorcerer");
    send(0xAA10, "Crest_RgRd05Boss_DarkElementSorcerer", 1, 2);
    send(0x70E6, "Crest_RgRd05Boss_DarkElementSorcerer");
    check(
        scalar("SELECT v FROM p9_traits WHERE k='enhance:Crest_RgRd05Boss_DarkElementSorcerer'")
            == 2,
        "enhance");
    send(0x4496, 2, 8);
    send(0x632F, List.of(1L, 2L), 0);
    send(0x4C4B, 1L);
    send(0x0BA8, 1L);
    send(0x9D6A, 1L);
    send(0x3913, List.of(2L));
    send(0x24FC, Map.of(1, List.of(3L, 4L, 5L)));
    check(scalar("SELECT count(*) FROM p9_souls WHERE owner=1") == 5, "soul escrow");
    check(scalar("SELECT count(*) FROM p9_souls WHERE owner=1 AND lvl=1") == 2, "soul level");
  }

  private void farm() throws Exception {
    int k = (int) OpcodeHash.hash("Force01");
    send(0x1259, k);
    send(0xD652, 0, 0, 1);
    send(0x1192, k, (int) OpcodeHash.hash("Force01_LOW"));
    send(0xE6AA, k);
    send(0x389B, 0);
    check(scalar("SELECT saved FROM p9_force") == OpcodeHash.hash("Force01_LOW"), "save force");
    String plant = "Plant_Drogon_Egg";
    game.sow(plant);
    send(0x848B, plant);
    send(0xB4D4, List.of(new Phase9Wire.Trace(3, 7, 1)), 0);
    timer.sec += 90000;
    send(0xF077, 0, 0, 0);
    timer.sec += 61;
    send(0x4C03, 0);
    send(0xFCA0, 1);
    game.sow(plant);
    send(0x848B, plant);
    send(0x0C24, 0);
    check(scalar("SELECT count(*) FROM p9_garden WHERE owner=1 AND slot=0") == 1,
        "dismissing a plant must not uproot it");
    send(0x848B, plant);
    send(0xC84E, 0);
    check(scalar("SELECT count(*) FROM p9_garden") == 0, "garden");
    send(0xCCEF, 1, 0, 0);
    timer.sec += 601;
    send(0x54C1, 1, Map.of(0, 1));
    send(0xDF8A, 1L, 1);
    send(0xC50F, "help", "location", 0);
    check(scalar("SELECT count(*) FROM p9_explore") == 0, "pet return");
    check(scalar("SELECT count(*) FROM p9_tickets") == 1, "ticket");
    send(0x4498, 12, 1, "", 0, 0, 0, 0, 0, "", 0, Map.of(), 0);
    send(0x5D37, 3, 8);
    var offer =
        game.market().stream()
            .filter(inputOffer -> inputOffer.item().equals("Material_A"))
            .findFirst()
            .orElseThrow();
    send(0xB1CA, offer.id());
    send(0x3356, offer.id(), 2);
    check(
        scalar("SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='Material_A'") == 9,
        "online bot buy and pet storage claim deliver directly to inventory");
    send(0x7373, "DisplayName", 3, 8, 25L, 0, 2);
    send(0x3894);
    check(scalar("SELECT qty FROM p9_trades WHERE owner=1") == 2, "offer");
    check(
        scalar("SELECT stack_count FROM character_inventory WHERE id=8") == 7,
        "quantity, not slot");
    send(0x9E6C, -1L);
    check(scalar("SELECT count(*) FROM p9_trades") == 0, "escrow return");
    check(
        scalar("SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='Material_A'")
            == 9,
        "real inventory count after buy and cancel");
    check(game.count("Material_A") == 0, "p9_goods empty after pet storage direct inventory grant");
  }

  private Packet submit(Phase9Endgame as, int op, Object... values) throws Exception {
    var desc =
        Phase9Wire.shapes().stream()
            .filter(shape -> shape.opcode() == op)
            .findFirst()
            .orElseThrow();
    var bytes = Phase9Wire.encode(new Phase9Wire.Request(desc, List.of(values)));
    var message = Phase9EndgameAndWaterRegression.request(op, bytes);
    return Phase9GameplayRouter.dispatch(as, message, world, 1, nanos++);
  }

  private void receipts(Path dir) throws Exception {
    var second = new Phase9Endgame(db, 2, dir.toString(), timer);
    long saved = scalar("SELECT saved FROM p9_force WHERE owner=1");
    check(submit(game, 0xE6AA, 0) == null, "invalid one-way is still silent");
    check(
        scalar("SELECT denied FROM p9_wire_statistics WHERE op=59050 AND owner=1") == 1,
        "reject counted");
    check(
        scalar("SELECT accepted FROM p9_wire_statistics WHERE op=59050 AND owner=1") == 1,
        "not double counted");
    check(
        scalar("SELECT saved FROM p9_force WHERE owner=1") == saved,
        "invalid save preserves selection");
    long gold = scalar("SELECT gold FROM game_character WHERE id=1");
    send(0x7373, "DisplayName", 3, 8, 25L, 0, 2);
    long lot = -scalar("SELECT oid FROM p9_trades WHERE owner=1");
    check(submit(second, 0x3356, lot, 2).body()[0] == 1, "no funds");
    check(scalar("SELECT qty FROM p9_trades WHERE owner=1") == 2, "rollback restores quantity");
    check(submit(second, 0x9E6C, lot).body()[0] == 1, "only seller may withdraw");
    check(submit(game, 0x3356, lot, 1).body()[0] == 1, "no self purchase");
    check(scalar("SELECT gold FROM game_character WHERE id=1") == gold, "seller unchanged");
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute("UPDATE game_character SET gold=100 WHERE id=2");
    }
    check(submit(second, 0x3356, lot, 1).body()[0] == 0, "buyer success");
    check(scalar("SELECT gold FROM game_character WHERE id=2") == 75, "buyer debit once");
    long expectedNet = 25L - Phase9Auction.calculateFee(25L, Phase9Auction.feeBps());
    check(scalar("SELECT gold FROM game_character WHERE id=1") == gold + expectedNet, "seller credit once");
    check(
        scalar("SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id='Material_A'")
            == 1,
        "exactly one buyer unit in real inventory");
    check(second.count("Material_A") == 0, "no buyer p9_goods sink");
    check(scalar("SELECT qty FROM p9_trades WHERE owner=1") == 1, "one unit left");
    timer.sec += 86400;
    check(submit(second, 0x3356, lot, 1).body()[0] == 1, "expired listing");
    check(submit(game, 0x9E6C, lot).body()[0] == 0, "seller can recover expired unit");
    check(submit(game, 0x9E6C, lot).body()[0] == 1, "no duplicate recovery");
    check(
        scalar("SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='Material_A'")
                == 8
            && scalar("SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id='Material_A'")
                == 1
            && game.count("Material_A") == 0
            && second.count("Material_A") == 0,
        "no lost or duplicated goods");
  }

  private void fishing() throws Exception {
    String file = System.getProperty("jfzr.p9.r2.nav", "");
    List<WaterZoneInteractionService.Zone> zones =
        file.isEmpty()
            ? List.of(
                new WaterZoneInteractionService.Zone(
                    "sample",
                    List.of(
                        new Vec(0, .5, 0), new Vec(4, .5, 0), new Vec(4, .5, 4), new Vec(0, .5, 4)),
                    0,
                    1.2,
                    .8))
            : WaterZoneInteractionService.load(Path.of(file));
    Set<String> maps = new TreeSet<>();
    for (var zone : zones) {
      if (maps.contains(zone.map())) {
        continue;
      }

      Vec a = zone.vertices().getFirst(), b = zone.vertices().get(2);
      Vec p = new Vec((a.x() + b.x()) / 2, zone.y(), (a.z() + b.z()) / 2);
      if (!zone.wade(p)) {
        continue;
      }

      world = new ServerPhysicsWorld(true, List.of(), zones, true, event -> {});
      world.observe(1, zone.map(), p, nanos++);
      maps.add(zone.map());
      send(0x5A69);
      send(0x3C1B, List.of(9), 0, 0);
      timer.sec += 4;
      nanos += 4_000_000_000L;
      var reply = send(0x1893);
      check(reply.body()[0] == 0, "fishing on " + zone.map());
      send(0x402B);
      send(0xCB98);
    }
    check(maps.size() == (file.isEmpty() ? 1 : 3), "navigation maps");
    System.out.println("Fishing: " + maps + " zones=" + zones.size());
  }

  private void realTables() throws Exception {
    String root = System.getProperty("jfzr.p9.r2.sdb", "");
    if (root.isEmpty()) {
      return;
    }

    var peer = new Phase9Endgame(db, 2, root, timer);
    int force = ItemHash.of("Force01"), option = ItemHash.of("Force01_HIGH");
    unlockNativeForces(peer, force);
    nativeCubes(peer);
    nativeOptions(peer, force, option);
    var raids = SoloRaidDirector.catalog(Path.of(root));
    var assists = EnumSet.noneOf(SoloRaidDirector.Assist.class);
    raids.values().forEach(rule -> assists.add(rule.assist()));
    check(
        assists.size() == 7 && !assists.contains(SoloRaidDirector.Assist.STANDARD),
        "7 real raid families");
    System.out.println(
        "Installed SDB: Force 7 / options 21 / cubes 5 / raid types "
            + assists
            + " / stages "
            + raids.size());
  }

  private void raids() {
    for (int i = 1; i <= 7; i++) {
      var rule = new SoloRaidDirector.Rule("RgRd0" + i, i, 4, 300);
      check(rule.assist() != SoloRaidDirector.Assist.STANDARD, "raid " + i);
      var off = rule.resolve(4, false, 500, 8);
      check(off.share() == 500 && off.allies() == 0 && off.window() == 8, "no passive completion");
      var on = rule.resolve(4, true, 500, 8);
      check(on.share() <= 500 && on.window() >= 8 && on.resistance() <= 1, "bounded assists");
    }
  }

  public static int run() throws Exception {
    String prevFallback = System.getProperty("jfzr.ledger.legacyFallback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      return runLegacy();
    } finally {
      if (prevFallback == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prevFallback);
      }
    }
  }

  private static int runLegacy() throws Exception {
    Path dir = Files.createTempDirectory("p9-wire");
    Properties properties = new Properties();
    properties.setProperty("singleplayer.rebalance.enabled", "true");
    try (var db = new Database(dir.resolve("wire.db").toString(), SoloBalance.from(properties))) {
      var phase9RoundTwoRegression = new Phase9RoundTwoRegression(dir, db);
      phase9RoundTwoRegression.collection();
      phase9RoundTwoRegression.farm();
      phase9RoundTwoRegression.receipts(dir);
      phase9RoundTwoRegression.fishing();
      phase9RoundTwoRegression.raids();
      phase9RoundTwoRegression.realTables();
      phase9RoundTwoRegression.check(
          phase9RoundTwoRegression.passed.size() == 57 && Phase9Wire.shapes().size() == 57,
          "packet coverage " + phase9RoundTwoRegression.passed.size());
      phase9RoundTwoRegression.check(
          phase9RoundTwoRegression.scalar(
                  "SELECT count(*) FROM p9_wire_statistics WHERE owner=1 AND accepted>0")
              == 57,
          "accepted rows");
      phase9RoundTwoRegression.check(
          phase9RoundTwoRegression.confirmed.size() == 55,
          "all defined responses have typed decoders");
      System.out.println(
          "PASS 57 typed C2S + SQLite; 55 binary replies independently decoded + 2 one-way ops");
      return phase9RoundTwoRegression.count;
    }
  }

  private void unlockNativeForces(Phase9Endgame peer, int force) throws Exception {
    check(submit(peer, 0x1259, force).body()[0] != 0, "SDB rejects insufficient gold");
    check(scalar("SELECT count(*) FROM p9_force WHERE owner=2") == 0, "rollback fee + unlock");
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.executeUpdate("UPDATE game_character SET gold=20000000 WHERE id=2");
    }
    for (int i = 1; i <= 7; i++) {
      String id = "Force0" + i;
      check(submit(peer, 0x1259, ItemHash.of(id)).body()[0] == 0, "native SDB ID");
      check(submit(peer, 0x1259, (int) OpcodeHash.hash(id)).body()[0] == 0, "R1 alias");
    }
    check(scalar("SELECT count(*) FROM p9_force WHERE owner=2") == 7, "one entitlement per SDB ID");
    check(
        scalar("SELECT gold FROM game_character WHERE id=2") == 7000000,
        "7 original SDB fees debited once");
  }

  private void nativeCubes(Phase9Endgame peer) throws Exception {
    for (int i = 0; i < 5; i++) {
      var packet = submit(peer, 0xD652, i, 0, 0);
      check(Phase9BinaryVerifier.verify(0xD652, packet.body()), "SDB MIDDLE range cube #" + i);
    }
    check(
        scalar("SELECT count(*) FROM p9_cube_roll WHERE owner=2 AND value>0 AND name<>''") == 5,
        "5 persisted bands");
    long sum =
        scalar("SELECT CAST(sum(value)*100000000 AS INTEGER) FROM p9_cube_roll WHERE owner=2");
    for (int i = 0; i < 5; i++) {
      submit(peer, 0xD652, i, 0, 1);
    }

    check(
        scalar("SELECT CAST(sum(value)*100000000 AS INTEGER) FROM p9_cube_roll WHERE owner=2")
            == sum,
        "locked");
  }

  private void nativeOptions(Phase9Endgame peer, int force, int option) throws Exception {
    peer.activate(force, 0);
    check(
        submit(peer, 0x1192, force, ItemHash.of("Force02_LOW")).body()[0] != 0,
        "cross-force option rejected");
    var packet = submit(peer, 0x1192, force, option);
    check(Phase9BinaryVerifier.verify(0x1192, packet.body()), "native option");
    check(
        scalar("SELECT count(*) FROM p9_force_stats WHERE owner=2 AND applied=0 AND pending>=0")
            == 3,
        "three selectable stats, not committed");
    check(submit(peer, 0xE6AA, force) == null, "SaveForce no body");
    check(
        scalar("SELECT count(*) FROM p9_force_stats WHERE owner=2 AND applied=pending") == 3,
        "saved selections");
    for (int i = 1; i <= 7; i++) {
      String id = "Force0" + i;
      peer.activate(ItemHash.of(id), 0);
      for (String tier : List.of("_LOW", "_MIDDLE", "_HIGH")) {
        var reply = submit(peer, 0x1192, ItemHash.of(id), ItemHash.of(id + tier));
        check(Phase9BinaryVerifier.verify(0x1192, reply.body()), "full force change " + id + tier);
        submit(peer, 0xE6AA, ItemHash.of(id));
      }
    }
    check(
        scalar("SELECT count(*) FROM p9_force_stats WHERE owner=2 AND applied<>pending") == 0,
        "saved all");
  }
}

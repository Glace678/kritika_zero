// 【模块职责】用本人角色确认尚不支持银行托管的强化保底不会因存入而丢失。
// 【上游入口与下游输出】核对正式路由注册，以真实 BankService 和迁移后的库验证拒绝。
// 【线程模型与不变量】每次使用新私有库；拒绝保持仓库、背包、金币和两种保底。
// 【安全修改指南】只用已核对的零玩家静态库。
// 组件路由不等于完整冷启动、TCP 或真机验收。

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.BankService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.protocol.ItemHash;

public final class BankDepositPityRegression {
  private static final int CATEGORY = 0;
  private static final int CAPACITY = BankService.SLOTS_PER_PAGE;
  private static final int SLOT = 5;
  private static final int FIRST_ROW = 7560;
  private static final int SECOND_ROW = 7577;
  private static final String FIRST = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SECOND = "EQ_BlueSpring_75_01_Sword_01";
  private static final String SEED_SHA =
      "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e";

  private record StoredBank(int player, long serial) {}

  private BankDepositPityRegression() {}

  public static void main(String[] args) throws Exception {
    require(args.length == 3, "Supply the reviewed static seed, new private work directory and original Resource");
    Path seed = Path.of(args[0]).toRealPath();
    Path work = Path.of(args[1]).toAbsolutePath().normalize();
    require(work.getParent().equals(work.getParent().toRealPath()) && !Files.exists(work), "Need private work");
    require(seed.getFileName().toString().equals("reviewed-catalog.db") && approvedSeed(seed), "Unsafe seed");
    Path resources = Path.of(args[2]).toRealPath();
    require(!resources.startsWith(work) && !work.startsWith(resources), "work overlaps original resources");
    Path score = resources.resolve("Common/Script/Formula/ScoreFomula.lua");
    require(fileSha(score).equals("ab1889740e430305f3e30b79137b4ebf343fcd9c4e1b6d47804da9786d4a6ecf"),
        "unrecognized original score formula");
    Files.createDirectory(work);
    Path path = Files.copy(seed, work.resolve("fixture.sqlite"));
    require(approvedSeed(path), "copied static seed changed");
    require(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "use genuine application-layer validation");
    require(!Boolean.getBoolean("jfzr.ledger.legacyFallback"), "test requires Zenith ledger switch");
    String migrationResources = seed.getParent().resolve("Resource").toString();
    System.setProperty("jfzr.db.path", path.toString());
    System.setProperty("jfzr.resource.root", resources.toString());
    System.setProperty("jfzr.resourceRoot", resources.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    var config = ServerConfig.load();
    StoredBank stored;
    List<String> saved;
    try (var game = openBankComponent(config, migrationResources)) {
      stored = exercise(game);
      saved = state(game.database());
    }
    try (var game = openBankComponent(config, null)) {
      reopen(game, stored, saved);
    }
    System.out.println("BANK_PITY_WIRE PASS replies=1,1,0 reorder=2 reconnect=1 serial=" + stored.serial()
        + " embedded=true full_startup=false");
  }

  private static GameContext openBankComponent(ServerConfig config, String migrationResources) throws Exception {
    require(config.soloBalance().enabled(), "fixture needs the ordinary singleplayer routing");
    var database = new Database(config.databasePath(), config.soloBalance());
    try {
      if (migrationResources != null) {
        database.applySchema();
        initialize(database, migrationResources);
      }
      // Like the quest component proof, build the real context/DAO/router after the necessary
      // real migrations. Do not fabricate the original settlement XML missing for full startup.
      var constructor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      constructor.setAccessible(true);
      return constructor.newInstance(config, database);
    } catch (Exception failure) {
      database.close();
      throw failure;
    }
  }

  private static void initialize(Database database, String resources) throws Exception {
    try (var input = Database.class.getResourceAsStream("/gameplay_defaults.sql");
        var connection = database.open();
        var schema = connection.createStatement()) {
      require(input != null, "missing standard schema prerequisites");
      schema.executeUpdate(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    }
    EquipmentMigration.apply(database, resources);
    org.jfzr.data.SessionValuesMigration.apply(database, resources);
    org.jfzr.data.QuestAuxiliaryMigration.apply(database, resources);
    org.jfzr.data.QuestRulesMigration.apply(database, resources);
    org.jfzr.data.GuildMigration.apply(database, resources);
    org.jfzr.feature.FeatureSchema.apply(database, resources);
  }

  private static boolean approvedSeed(Path seed) throws Exception {
    return Files.size(seed) == 151_207_936 && fileSha(seed).equals(SEED_SHA);
  }

  private static String fileSha(Path seed) throws Exception {
    var sha = MessageDigest.getInstance("SHA-256");
    try (var stream = new DigestInputStream(Files.newInputStream(seed), sha)) {
      stream.transferTo(OutputStream.nullOutputStream());
    }
    return HexFormat.of().formatHex(sha.digest());
  }

  private static StoredBank exercise(GameContext game) throws Exception {
    var database = game.database();
    require(GameHandler.buildRoutes().resolve(0x8D61, true, false).name().equals("character.bank"),
        "bank deposit registration changed");
    var accounts = new AccountDao(database);
    long account = accounts.findOrCreate("p14_bank_protection", "").id();
    var role = new CharacterDao(database).create(account, 0, "BankProtectionFixture", 1);
    require(role != null && role.id() > 0, "failed to create fixture owner");
    int player = Math.toIntExact(role.id());
    prepare(database, player);
    addPity(database, player);
    var bank = new BankService(database);
    bank.initialize(player, CATEGORY);
    bank.putGold(player, CATEGORY, 1234);
    var before = state(database);
    var channel = new EmbeddedChannel();
    long serial;
    try {
      var actor = bind(game, channel, player);
      var handler = new GameHandler(game);
      normalDeposit(handler, actor, channel, 1, SLOT, 1);
      normalDeposit(handler, actor, channel, 2, SLOT + 1, 1);
      require(state(database).equals(before), "refusal modified equipment, pity, gold or page");
      require(bank.pageItems(player, CATEGORY, 0).isEmpty(), "refused slot was populated");
      normalDeposit(handler, actor, channel, 3, SLOT + 2, 0);
      serial = verifyOnlyOrdinaryStored(database, bank, player, SLOT + 2);
      rearrange(handler, actor, channel, serial, 4);
      rearrange(handler, actor, channel, serial, 5);
    } finally {
      channel.finishAndReleaseAll();
    }
    require(verifyOnlyOrdinaryStored(database, bank, player, 0) == serial, "persisted bank ID changed");
    return new StoredBank(player, serial);
  }

  private static void normalDeposit(GameHandler handler, Session actor, EmbeddedChannel channel, int source,
      int target, int result) throws Exception {
    byte[] body = new PacketWriter().u32(3).u32(source).u32(1).u32(CATEGORY)
        .u32(0).u32(target).u8(0).toByteArray();
    handler.onPacket(actor, checked(0x8D61, body, source));
    List<Packet> packets = drain(channel);
    int expectedCount = result == 1 ? 1 : 3;
    require(packets.size() == expectedCount,
        "unexpected packet count: " + packets.stream().map(Packet::opcode).toList());
    if (result == 0) {
      require(packets.get(0).opcode() == 60812 && packets.get(1).opcode() == 0x7167,
          "successful deposit omitted bag or bank slot refresh");
    }
    var reply = packets.getLast();
    require(reply.opcode() == 0x7ACE, "wrong normal deposit reply");
    assertResult(reply.body(), result);
    System.out.printf("bank_deposit source=%d response=0x7ACE result=%d bytes=%d sha=%s%n",
        source, result, reply.bodyLength(),
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(reply.body())));
  }

  private static void assertResult(byte[] body, int result) {
    var read = new PacketReader(body);
    require(read.u32() == result && read.u16() == 38047 && read.u16() == 30425 && read.u64() == 0
        && read.position() == body.length, "normal reply Result/BlockExpiration changed");
  }

  private static Session bind(GameContext game, EmbeddedChannel channel, int player) {
    var role = game.characters().findByLoginAndName("p14_bank_protection", "BankProtectionFixture");
    require(role != null && role.id() == player, "unexpected selected character on game connection");
    var actor = new Session("bank-pity-owned", channel, Stage.GAME);
    actor.account("p14_bank_protection");
    actor.accountId(role.accountId());
    actor.selectCharacter(role);
    actor.playerSerial(player);
    actor.currentStage("Ep01Village");
    actor.villageEntry(true);
    actor.combatPlayerHp(100);
    return actor;
  }

  private static void rearrange(GameHandler handler, Session actor, EmbeddedChannel channel,
      long serial, int sequence) {
    byte[] body = new PacketWriter().u32(CATEGORY).u32(0).toByteArray();
    handler.onPacket(actor, checked(0xE2A8, body, sequence));
    var frames = drain(channel);
    require(frames.size() == 2 && frames.get(0).opcode() == 0xF7A5 && frames.get(1).opcode() == 0x2F14,
        "normal rearrangement did not send page and result");
    var reply = new PacketReader(frames.get(1).body());
    require(reply.u32() == 0 && reply.u32() == CATEGORY && reply.position() == 8,
        "normal rearrangement failed");
    assertReopenedPage(frames.get(0).body(), serial);
    System.out.println("bank_rearrange serial=" + serial + " slot=0 result=0 0xF7A5+0x2F14");
  }

  private static long verifyOnlyOrdinaryStored(Database db, BankService bank, int player, int expectedSlot)
      throws Exception {
    var items = bank.pageItems(player, CATEGORY, 0);
    require(items.size() == 1, "wrong number of stored items");
    var allowed = items.getFirst();
    require(allowed.slot() == expectedSlot && allowed.durability() == 49.75 && allowed.enhanceLevel() == 3,
        "ordinary inventory without protected state changed behavior");
    verifyDeposited(db, player, 1203, 0);
    verifyDeposited(db, player, 1201, 1);
    verifyDeposited(db, player, 1202, 1);
    require(bank.initialize(player, CATEGORY).gold() == 1234, "deposit changed bank gold");
    return allowed.id();
  }

  private static void reopen(GameContext game, StoredBank stored, List<String> saved) throws Exception {
    var database = game.database();
    require(state(database).equals(saved), "components reopen changed persisted outcomes");
    var channel = new EmbeddedChannel();
    try {
      var actor = bind(game, channel, stored.player());
      var handler = new GameHandler(game);
      byte[] body = new PacketWriter().u32(CATEGORY).u32(0).toByteArray();
      handler.onPacket(actor, checked(0xC9D5, body, 1));
      var frames = drain(channel);
      require(frames.size() == 2 && frames.get(0).opcode() == 0xF7A5 && frames.get(1).opcode() == 0xD9CB,
          "reopened personal bank page missing");
      var read = new PacketReader(frames.get(1).body());
      require(read.u32() == 0 && read.u32() == 0 && read.position() == 8, "reopened page 0 refresh failed");
      assertReopenedPage(frames.get(0).body(), stored.serial());
      require(verifyOnlyOrdinaryStored(database, new BankService(database), stored.player(), 0)
          == stored.serial(), "persisted bank ID changed after reopen");
      require(state(database).equals(saved), "reopened refresh mutated stored state");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertReopenedPage(byte[] raw, long serial) {
    var read = new PacketReader(raw);
    require(read.u32() == CATEGORY && read.u32() == 0 && read.u32() == CAPACITY, "reopened bank page header");
    require(read.u16() == 38690 && read.u16() == 14652 && read.u32() == CAPACITY, "reopened bank array");
    for (int slot = 0; slot < CAPACITY; slot++) {
      require(read.u16() == OpcodeHash.hash16("item_" + slot), "reopened slot tag");
      var found = NativeItemCodec.decodePrefix(raw, read.position());
      long hash = ((Number) found.values().get("ItemHash")).longValue();
      boolean shouldBeOccupied = slot == 0;
      require((hash != 0) == shouldBeOccupied, "bank displayed wrong occupied slots");
      if (shouldBeOccupied) {
        long displayed = ((Number) found.values().get("Serial")).longValue();
        require(displayed == serial, "bank display Serial changed: " + serial + " -> " + displayed);
      }
      read = new PacketReader(raw, found.end());
    }
    require(read.u8() == 1 && read.position() == raw.length, "reopened page end");
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "native frame signature");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "native frame length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static Packet checked(int opcode, byte[] payload, int sequence) {
    var body = ByteBuffer.allocate(payload.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    body.put(payload).put((byte) sequence);
    int length = FrameCodec.HEADER_LEN + body.capacity();
    var input = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    input.putShort((short) length).putShort((short) FrameCodec.HASH_NETSTREAM).putShort((short) opcode);
    input.put(body.array(), 0, body.position());
    int crc = 0;
    for (byte value : input.array()) {
      crc = crcStep(crc, value);
    }
    body.put((byte) (crc >>> 8)).put((byte) crc);
    return new Packet(opcode, body.array());
  }

  private static int crcStep(int crc, byte value) {
    int next = crc ^ ((value & 255) << 8);
    for (int index = 0; index < 8; index++) {
      int poly = (next & 32768) == 0 ? 0 : 0x8005;
      next = ((next << 1) ^ poly) & 65535;
    }
    return next;
  }

  private static void addPity(Database database, long player) throws Exception {
    try (var connection = database.open();
        var sql = connection.createStatement()) {
      sql.executeUpdate("UPDATE character_inventory SET item_serial_hi=9 WHERE item_serial BETWEEN 1201 AND 1203");
      sql.executeUpdate("""
          INSERT INTO solo_enhance_blessing(instance_id,character_id,misses)
          SELECT id,character_id,5 FROM character_inventory WHERE item_serial=1201
          """);
      new org.jfzr.economy.zenith.UnifiedGameLedgerRepository(connection, 0x8D61, null);
      sql.executeUpdate("""
          INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses)
          SELECT id,(item_serial_hi << 32)|item_serial,enhance_level,6 FROM character_inventory WHERE item_serial=1202
          """);
    }
    verifyDeposited(database, player, 1201, 1);
    verifyDeposited(database, player, 1202, 1);
  }

  private static void verifyDeposited(Database database, long player, int low, int expected) throws Exception {
    try (var connection = database.open();
        var query = connection.prepareStatement("""
            SELECT COUNT(*) FROM character_inventory WHERE character_id=? AND item_serial_hi=9 AND item_serial=?
            """)) {
      query.setLong(1, player);
      query.setInt(2, low);
      try (var rows = query.executeQuery()) {
        require(rows.next() && rows.getInt(1) == expected, "persisted serial64 or bag count changed");
      }
    }
  }

  private static void prepare(Database database, long player) throws Exception {
    try (var connection = database.open();
        var wallet = connection.prepareStatement("UPDATE game_character SET gold=50000 WHERE id=?");
        var progress = connection.prepareStatement(
            "INSERT OR REPLACE INTO character_progress(character_id,enter_count,tutorial_done) VALUES(?,3,1)");
        var bag = connection.prepareStatement("""
            INSERT INTO character_inventory(character_id,item_row_id,item_id,slot_key,slot_index,item_serial,
                tab,stack_count,grade,durability,enhance_level)
            VALUES(?,?,?,?,?,?,3,1,'RARE',?,?)
            """)) {
      wallet.setLong(1, player);
      progress.setLong(1, player);
      require(wallet.executeUpdate() == 1 && progress.executeUpdate() == 1, "bank owner setup");
      bagRow(bag, player, FIRST_ROW, FIRST, 1, 63.5, 7);
      bagRow(bag, player, SECOND_ROW, SECOND, 2, 12.25, 11);
      bagRow(bag, player, FIRST_ROW, FIRST, 3, 49.75, 3);
    }
  }

  private static void bagRow(java.sql.PreparedStatement bag, long player, int row, String item,
      int slot, double current, int enhance) throws Exception {
    bag.setLong(1, player);
    bag.setInt(2, row);
    bag.setString(3, item);
    bag.setInt(4, 300 + slot);
    bag.setInt(5, slot);
    bag.setLong(6, 1200 + slot);
    bag.setDouble(7, current);
    bag.setInt(8, enhance);
    require(bag.executeUpdate() == 1, "fixture bag item missing");
  }

  private static List<String> state(Database database) throws Exception {
    var out = new ArrayList<String>();
    try (var connection = database.open(); var sql = connection.createStatement()) {
      for (String table : List.of("game_character", "character_progress", "character_inventory",
          "p8_bank_account", "p8_bank_item", "solo_enhance_blessing", "economy_enhance_pity")) {
        appendRows(sql, table, out);
      }
    }
    return out;
  }

  private static void appendRows(java.sql.Statement sql, String table, List<String> out) throws Exception {
    try (var rows = sql.executeQuery("SELECT * FROM " + table + " ORDER BY rowid")) {
      while (rows.next()) {
        int columns = rows.getMetaData().getColumnCount();
        for (int column = 1; column <= columns; column++) {
          out.add(rows.getString(column));
        }
      }
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}

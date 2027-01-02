/* 【模块职责】用新建角色复验首条任务 0x0138 的选择、一次性归档、库存 UID 与 0xED8C 同步。
 * 【上游入口与下游输出】隔离库的 QuestSync.complete → 真实任务历史、发货事件、库存和内存通道。
 * 【线程模型与不变量】单 JVM 串行，合成前置条件走接取与目标 DAO；不写原库，不伪造历史、奖励或可交状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改奖励前运行 zenith_quest_verify.py，保留错误选择和重放反例。
 */

package org.jfzr.world.quest;

import static org.jfzr.testing.GameAssertions.require;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class QuestCompletionRegression {
  private static final String QUEST = "Ep01Stage01_001";
  private static final String ARMOR = "quest_reward_equip_Ep01Stage02_002_WA_UPPER";
  private static final String POTION = "ep_1_healthpotion_1";
  private static final int CLASS_ID = 27;
  private static final long HIGH_BASE = 1L << 32;

  private QuestCompletionRegression() {}

  public static void main(String[] args) throws Exception {
    boolean rollback = args.length == 4 && "--rollback".equals(args[3]);
    if (args.length != 3 && !rollback) {
      throw new IllegalArgumentException("Expected Resource, static-only.db, scratch and optional --rollback");
    }
    Path root = Path.of(args[0]).toRealPath();
    Path seed = Path.of(args[1]).toRealPath();
    Path scratch = Path.of(args[2]).toRealPath();
    require(seed.getFileName().toString().equals("static-only.db"), "Only the static seed is allowed");
    require(!scratch.startsWith(root), "Scratch must be outside the resource tree");
    verifyEmpty(seed);
    Path privateDir = Files.createTempDirectory(scratch, "quest-business-");
    Path file = privateDir.resolve("quest-business.db");
    try {
      try (var source = Files.newInputStream(seed)) {
        Files.copy(source, file);
      }
      verifyEmpty(file);
      run(root, file, rollback);
    } finally {
      Files.deleteIfExists(file);
      Files.deleteIfExists(privateDir.resolve("quest-business.db-wal"));
      Files.deleteIfExists(privateDir.resolve("quest-business.db-shm"));
      Files.deleteIfExists(privateDir.resolve("quest-business.db-journal"));
      Files.deleteIfExists(privateDir);
    }
  }

  private static void verifyEmpty(Path file) throws Exception {
    String url = "jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var db = DriverManager.getConnection(url); var sql = db.createStatement()) {
      for (var table : List.of("account", "game_character", "character_quest", "character_inventory",
          "character_quest_history", "character_quest_reward_event", "character_exp_event")) {
        try (var rows = sql.executeQuery("SELECT 1 FROM " + table + " LIMIT 1")) {
          require(!rows.next(), "Nonempty fixture " + table);
        }
      }
    }
  }

  private static void run(Path root, Path file, boolean rollback) throws Exception {
    System.setProperty("jfzr.db.path", file.toString());
    System.setProperty("jfzr.resource.root", root.toString());
    System.setProperty("jfzr.resourceRoot", root.toString());
    ServerConfig config = ServerConfig.load();
    require(Path.of(config.databasePath()).toRealPath().equals(file), "Incorrect test database");
    System.out.printf("test=QuestSync.complete opcode=0x0138 pid=%d synthetic=true tcp=false%n",
        ProcessHandle.current().pid());
    try (var game = GameContext.create(config)) {
      var rule = new QuestRulesDao(game.database()).find(QUEST);
      require(rule.level() == 3, "Starter level");
      verifySelection(game, rule);
      runCase(game, rule, 1, rollback);
      if (!rollback) {
        offsetIdentity(game);
        runCase(game, rule, 2, false);
      }
      try (var db = game.database().open(); var sql = db.createStatement()) {
        try (var rows = sql.executeQuery("PRAGMA foreign_key_check")) {
          require(!rows.next(), "Foreign key violations");
        }
      }
    }
    if (rollback) {
      System.out.println("questRollbackRegression=passed scope=afterHistoryAndBothItems");
    } else {
      System.out.println("questCompletionRegression=passed independentOwners=2 uidOffsetVerified=true");
    }
  }

  private static void verifySelection(GameContext game, QuestRulesDao.Rule rule) throws Exception {
    var reward = rule.reward("COMPLETE");
    var choices = reward.child("SelectableItems").pairs();
    require(choices.size() == 3 && "1".equals(choices.get(ARMOR)), "Expected armor choice");
    require(reward.child("ItemsToGive").pairs().equals(Map.of(POTION, "3")), "Fixed quest reward");
    String query = "SELECT DISTINCT i.EquipInfo_EquipCategory FROM ItemInfo i"
        + " JOIN class_equip_category c ON c.category=i.EquipInfo_EquipCategory"
        + " JOIN ClassInfo a ON CAST(a.ClassType AS INTEGER)=c.class_type"
        + " WHERE i.Id=? AND c.class_type=? AND a.DefaultQuest=?";
    try (var db = game.database().open(); var match = db.prepareStatement(query)) {
      match.setString(1, ARMOR);
      match.setInt(2, CLASS_ID);
      match.setString(3, QUEST);
      try (var rows = match.executeQuery()) {
        require(rows.next() && "HEAVYARMOR".equals(rows.getString(1)) && !rows.next(), "Invalid class reward");
      }
    }
    require(!choices.containsKey(POTION), "Negative control must not be selectable");
  }

  // Distinguish the 64-bit wire ID from the two columns named item_serial[_hi].
  private static void offsetIdentity(GameContext game) throws Exception {
    String query = "UPDATE sqlite_sequence SET seq=? WHERE name='character_inventory' AND seq < ?";
    try (var db = game.database().open(); var update = db.prepareStatement(query)) {
      update.setLong(1, HIGH_BASE);
      update.setLong(2, HIGH_BASE);
      require(update.executeUpdate() == 1, "Expected a fresh equipment sequence");
    }
  }

  private static void runCase(GameContext game, QuestRulesDao.Rule rule, int index, boolean rollback)
      throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("quest-proof-" + index, channel, Stage.GAME);
      prepare(game, rule, session, index);
      int owner = session.characterId();
      var service = new QuestSync(game);
      Snapshot before = snapshot(game, owner, "before");
      require(before.inventory().isEmpty() && before.archive().isEmpty() && before.events().isEmpty(), "New role");
      require("COMPLETABLE".equals(before.state()), "Starter must be ready before submission");
      var wrong = submit(service, session, channel, POTION, "wrong");
      require(wrong.failures().equals(List.of(5)) && wrong.items().isEmpty(), "Wrong selection reply");
      require(before.equals(snapshot(game, owner, "wrong")), "Rejected selection changed the database");
      if (rollback) {
        abortAfterArchive(game, service, session, channel, before);
      }
      var result = submit(service, session, channel, ARMOR, "valid");
      Snapshot after = snapshot(game, owner, "valid");
      verifyCommit(owner, index, result, after);
      System.out.printf("owner=%d history=%s event=%s roleBefore=%s roleAfter=%s"
              + " licensesBefore=%s licensesAfter=%s%n",
          owner, after.archive(), after.events(), before.role(), after.role(),
          before.licenses(), after.licenses());
      var repeat = submit(service, session, channel, ARMOR, "repeat");
      require(repeat.failures().equals(List.of(3)) && repeat.items().isEmpty(), "Duplicate submission reply");
      require(after.equals(snapshot(game, owner, "repeat")), "Already committed receipt changed on retry");
      System.out.printf("owner=%d inventoryDelta=2 historyDelta=1 eventDelta=1 wrongDelta=0 retryDelta=0%n",
          owner);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void abortAfterArchive(GameContext game, QuestSync service, Session session,
      EmbeddedChannel channel, Snapshot before) throws Exception {
    String fault = """
        CREATE TRIGGER quest_regression_abort AFTER INSERT ON character_quest_history
        WHEN NEW.source='quest-submit-0x0138'
         AND (SELECT COUNT(*) FROM character_inventory WHERE character_id=NEW.character_id)=2
         AND EXISTS(SELECT 1 FROM character_quest_reward_event
                    WHERE character_id=NEW.character_id AND quest_id=NEW.quest_id
                      AND event='COMPLETE' AND selected_item=NEW.reward)
        BEGIN
          SELECT RAISE(ABORT, 'quest-regression-after-two-items-and-history');
        END
        """;
    try (var db = game.database().open(); var sql = db.createStatement()) {
      sql.execute(fault);
      try {
        var failed = submit(service, session, channel, ARMOR, "rollback");
        require(failed.failures().equals(List.of(3)) && failed.items().isEmpty(), "Rollback reply");
        require(before.equals(snapshot(game, session.characterId(), "rollback")), "Partial reward after abort");
      } finally {
        sql.execute("DROP TRIGGER quest_regression_abort");
      }
    }
  }

  private static void prepare(GameContext game, QuestRulesDao.Rule rule, Session session, int index) {
    String login = "QuestProof" + index;
    var account = game.accounts().findOrCreate(login, UUID.randomUUID().toString());
    var role = game.characters().create(login, 0, "QProof" + index, CLASS_ID, rule.level(), null, null);
    require(role != null && role.accountId() == account.id() && role.classId() == CLASS_ID, "Owner");
    session.account(login);
    session.accountId(account.id());
    session.characterId(Math.toIntExact(role.id()));
    session.questNpc(1, game.quests().definition(QUEST).completeNpc());
    var runtime = new QuestRuntimeDao(game.database());
    require(runtime.registerAvailable(role.id(), List.of(QUEST)) == 1, "Starter registration");
    var accepted = runtime.accept(role.id(), QUEST);
    require(accepted.ok() && accepted.changed(), "Starter acceptance " + accepted.code());
    require("ACCEPTED".equals(game.quests().stateOf(role.id(), QUEST)), "Not ready yet");
    var objectives = rule.complete().child("NpcConditions").children();
    require(objectives.size() == 2, "Expected both tutorial goals");
    for (var objective : objectives) {
      var stages = objective.child("ApprovedStages").strings();
      require(stages.size() == 1 && objective.number("Value", -1) == 1, "Tutorial condition");
      require(game.quests().recordKill(role.id(), QUEST, stages.getFirst(), objective.value("Key")), "Goal");
    }
    System.out.printf("owner=%d level=%d class=%d quest=%s state=%s syntheticGoalInputs=%d%n",
        role.id(), role.level(), role.classId(), QUEST,
        game.quests().stateOf(role.id(), QUEST), objectives.size());
  }

  private static Delivery submit(QuestSync service, Session session, EmbeddedChannel channel,
      String selected, String phase) throws Exception {
    byte[] request = new PacketWriter().bytes(RoleListBuilder.wstr(QUEST))
        .bytes(RoleListBuilder.wstr(selected)).u8(0).toByteArray();
    var packet = new Packet(0x0138, request);
    String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(packet.body()));
    require(channel.outboundMessages().isEmpty(), "Leaked outbound frames between submissions");
    service.complete(session, packet.body());
    channel.runPendingTasks();
    Delivery delivered = new Delivery(new ArrayList<>(), new ArrayList<>());
    int frames = 0;
    ByteBuf buffer;
    while ((buffer = channel.readOutbound()) != null) {
      try {
        inspectFrame(buffer, delivered);
        frames++;
      } finally {
        buffer.release();
      }
    }
    System.out.printf("owner=%d phase=%s selected=%s bodySha256=%s frames=%d rejection=%s acquired=%d%n",
        session.characterId(), phase, selected, digest, frames, delivered.failures(), delivered.items().size());
    for (var line : delivered.items()) {
      System.out.printf("wire owner=%d phase=%s serial=%d hash=%d stack=%d delta=%d tab=%d slot=%d%n",
          session.characterId(), phase, line.serial(), line.hash(), line.stack(), line.delta(),
          line.tab(), line.slot());
    }
    return delivered;
  }

  private static void inspectFrame(ByteBuf buffer, Delivery delivered) {
    require(buffer.readUnsignedShortLE() == buffer.readableBytes() + 2, "Unexpected frame size");
    require(buffer.readUnsignedShortLE() == 21984, "Frame stream");
    int opcode = buffer.readUnsignedShortLE();
    byte[] body = new byte[buffer.readableBytes()];
    buffer.readBytes(body);
    if (opcode == 46427) {
      var response = new PacketReader(body);
      delivered.failures().add(Math.toIntExact(response.u32()));
      require(QUEST.equals(QuestCodec.readString(response)), "Failure for wrong quest");
    } else if (opcode == 0xED8C) {
      var fields = ActorInventoryNativeCodec.decode(opcode, body).values();
      var item = (Map<?, ?>) fields.get("ItemInfo");
      require(number(fields, "ChangeReason") == 1, "Expected acquired item");
      delivered.items().add(new WireItem(number(item, "Serial"), number(item, "ItemHash"),
          number(item, "StackCount"), number(fields, "DeltaStackCount"), number(fields, "TabIndex"),
          number(fields, "SlotIndex")));
    }
  }

  private static long number(Map<?, ?> fields, String name) {
    return ((Number) fields.get(name)).longValue();
  }

  private static void verifyCommit(int owner, int index, Delivery result, Snapshot after) {
    require(result.failures().isEmpty() && result.items().size() == 2, "Two item deliveries");
    require(after.archive().equals(List.of("COMPLETED:" + ARMOR + ":quest-submit-0x0138")), "Archive");
    require(after.events().equals(List.of(ARMOR)), "One COMPLETE event");
    require(!"COMPLETABLE".equals(after.state()), "Cannot remain ready after archive");
    require(after.inventory().size() == 2, "Two persisted items");
    var actual = new TreeMap<String, Integer>();
    var identities = new ArrayList<Long>();
    for (var item : after.inventory()) {
      require(item.id() > 0 && item.serial() > 0 && item.high() == 0, "Issued serial");
      require(!identities.contains(item.serial()), "Duplicate serial");
      identities.add(item.serial());
      if (index == 2) {
        require(item.id() > HIGH_BASE && item.id() != item.serial(), "Negative alias control");
      }
      var expected = new WireItem(item.id(), Integer.toUnsignedLong(ItemHash.of(item.name())),
          item.count(), item.count(), item.tab(), item.slot());
      require(result.items().contains(expected), "Frame identity differs from inventory " + item.name());
      actual.put(item.name(), item.count());
      System.out.printf("owner=%d item=%s id=%d item_serial=%d item_serial_hi=%d count=%d wireSerial=%d%n",
          owner, item.name(), item.id(), item.serial(), item.high(), item.count(), expected.serial());
    }
    require(actual.equals(Map.of(POTION, 3, ARMOR, 1)), "Reward mismatch");
  }

  private static Snapshot snapshot(GameContext game, int owner, String phase) throws Exception {
    try (var db = game.database().open()) {
      db.setAutoCommit(false);
      var inventory = inventory(db, owner);
      var history = entries(db, owner, "SELECT state||':'||reward||':'||source FROM character_quest_history");
      var events = entries(db, owner, "SELECT selected_item FROM character_quest_reward_event", "COMPLETE");
      var states = entries(db, owner, "SELECT state FROM character_quest");
      require(states.size() <= 1, "Duplicate active quest state");
      var snapshot = new Snapshot(inventory, history, events, states.isEmpty() ? null : states.getFirst(),
          role(db, owner), licenses(db, owner), credit(db, owner));
      emitState(owner, phase, snapshot);
      return snapshot;
    }
  }

  private static void emitState(int owner, String phase, Snapshot current) {
    Progress role = current.role();
    System.out.printf("snapshot owner=%d phase=%s state=%s rows=%d history=%d events=%d"
            + " level=%d exp=%d gold=%d dia=%d%n",
        owner, phase, current.state(), current.inventory().size(), current.archive().size(),
        current.events().size(), role.level(), role.exp(), role.gold(), role.dia());
    Credit credit = current.credit();
    System.out.printf("credit owner=%d phase=%s count=%d base=%d multiplier=%d amount=%d%n",
        owner, phase, credit.events(), credit.base(), credit.multiplier(), credit.amount());
    for (var item : current.inventory()) {
      System.out.printf("inventory owner=%d phase=%s id=%d item_serial=%d item_serial_hi=%d"
              + " item_id=%s quantity=%d tab=%d slot=%d%n",
          owner, phase, item.id(), item.serial(), item.high(), item.name(), item.count(), item.tab(), item.slot());
    }
    for (String row : current.archive()) {
      System.out.printf("archive owner=%d phase=%s entry=%s%n", owner, phase, row);
    }
    for (String selected : current.events()) {
      System.out.printf("event owner=%d phase=%s selected=%s%n", owner, phase, selected);
    }
    current.licenses().forEach((source, count) ->
        System.out.printf("license owner=%d phase=%s source=%s count=%d%n", owner, phase, source, count));
  }

  private static Credit credit(Connection db, int owner) throws Exception {
    String sql = """
        SELECT COUNT(*),COALESCE(SUM(base_amount),0),COALESCE(MAX(multiplier),0),COALESCE(SUM(amount),0)
        FROM character_exp_event WHERE character_id=? AND source='quest' AND event_key LIKE 'quest:%'
        """;
    try (var read = db.prepareStatement(sql)) {
      read.setInt(1, owner);
      try (var rows = read.executeQuery()) {
        require(rows.next(), "Missing experience summary");
        return new Credit(rows.getInt(1), rows.getLong(2), rows.getInt(3), rows.getLong(4));
      }
    }
  }

  private static Progress role(Connection db, int owner) throws Exception {
    String sql = "SELECT level,exp,gold,dia FROM game_character WHERE id=?";
    try (var read = db.prepareStatement(sql)) {
      read.setInt(1, owner);
      try (var rows = read.executeQuery()) {
        require(rows.next(), "Missing role");
        return new Progress(rows.getInt(1), rows.getLong(2), rows.getLong(3), rows.getLong(4));
      }
    }
  }

  private static Map<String, Integer> licenses(Connection db, int owner) throws Exception {
    String sql = "SELECT source FROM character_stage_license WHERE character_id=?";
    var counts = new TreeMap<String, Integer>();
    try (var read = db.prepareStatement(sql)) {
      read.setInt(1, owner);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          counts.merge(rows.getString(1).split(":", 2)[0], 1, Integer::sum);
        }
      }
    }
    return counts;
  }

  private static List<Item> inventory(Connection db, int owner) throws Exception {
    String query = "SELECT id,item_serial,item_serial_hi,item_id,stack_count,tab,slot_index"
        + " FROM character_inventory WHERE character_id=? ORDER BY id";
    var items = new ArrayList<Item>();
    try (var read = db.prepareStatement(query)) {
      read.setInt(1, owner);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          items.add(new Item(rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getString(4),
              rows.getInt(5), rows.getInt(6), rows.getInt(7)));
        }
      }
    }
    return List.copyOf(items);
  }

  private static List<String> entries(Connection db, int owner, String sql, String... event) throws Exception {
    String clause = event.length == 1 ? " AND event=?" : "";
    var values = new ArrayList<String>();
    try (var read = db.prepareStatement(sql + " WHERE character_id=? AND quest_id=?" + clause)) {
      read.setInt(1, owner);
      read.setString(2, QUEST);
      if (event.length == 1) {
        read.setString(3, event[0]);
      }
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          values.add(rows.getString(1));
        }
      }
    }
    return List.copyOf(values);
  }

  private record Item(long id, long serial, long high, String name, int count, int tab, int slot) {}
  private record WireItem(long serial, long hash, long stack, long delta, long tab, long slot) {}
  private record Delivery(List<Integer> failures, List<WireItem> items) {}
  private record Progress(int level, long exp, long gold, long dia) {}
  private record Credit(int events, long base, int multiplier, long amount) {}
  private record Snapshot(List<Item> inventory, List<String> archive, List<String> events, String state,
      Progress role, Map<String, Integer> licenses, Credit credit) {}
}

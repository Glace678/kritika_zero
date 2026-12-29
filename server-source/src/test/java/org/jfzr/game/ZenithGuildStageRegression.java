// 【模块职责】回归已选角但尚未入场的公会成员地图快照。
// 【上游入口与下游输出】用真实 Session 切换场景，将 memberStage 的结果交由原生字符串编解码器往返。
// 【线程模型与不变量】独立线程同步选择、入场与离场，每次只取一份快照，不允许改变会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】配合两角色并发选角 TCP 验证，不能因本单测通过而省略原生公会整帧。
package org.jfzr.game;

import java.util.Objects;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ZenithGuildStageRegression {
  private ZenithGuildStageRegression() {}

  private static void check(Session connection, String expected) {
    String before = connection == null ? null : connection.currentStage();
    String value = GuildSync.memberStage(connection);
    if (!expected.equals(value)) {
      throw new AssertionError("invalid guild stage snapshot");
    }
    PacketReader reader = new PacketReader(RoleListBuilder.wstr(value));
    if (!expected.equals(QuestCodec.readString(reader)) || reader.remaining() != 0) {
      throw new AssertionError("native stage string did not round trip");
    }
    if (connection != null && !Objects.equals(before, connection.currentStage())) {
      throw new AssertionError("projection modified the live session");
    }
  }

  private static void paired(Session connection) throws Exception {
    CyclicBarrier gate = new CyclicBarrier(2);
    try (var loop = java.util.concurrent.Executors.newSingleThreadExecutor()) {
      var writer = loop.submit(() -> {
        for (int i = 0; i < 200; i++) {
          connection.currentStage(i % 2 == 0 ? "Ep01Stage01" : null);
          gate.await(5, TimeUnit.SECONDS);
          gate.await(5, TimeUnit.SECONDS);
        }
        return null;
      });
      try {
        for (int i = 0; i < 200; i++) {
          gate.await(5, TimeUnit.SECONDS);
          check(connection, i % 2 == 0 ? "Ep01Stage01" : "");
          gate.await(5, TimeUnit.SECONDS);
        }
        writer.get(5, TimeUnit.SECONDS);
      } finally {
        writer.cancel(true);
      }
    }
  }

  public static void applicationRoute(GameContext context, org.jfzr.handler.GameHandler handler,
      Session selected, org.jfzr.data.Database db, java.util.function.Supplier<java.util.List<Integer>> replies)
      throws Exception {
    // Two ordinary high-level characters and one declared guild in the isolated database.
    try (var connection = db.open(); var setup = connection.createStatement()) {
      setup.execute("UPDATE game_character SET level=99 WHERE id=1");
      setup.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
          + " VALUES(2,1,1,'GuildRosterOwner',1,99,0,100)");
      setup.execute("INSERT INTO game_guild(id,guild_id,master_character_id,capacity)"
          + " VALUES(723,'RosterDemo',2,20)");
      setup.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at)"
          + " VALUES(2,723,'MASTER',0)");
    }
    checkVisibleGuildLabels(context, selected, db, replies);
    var request = GuildSync.m("TargetGuildID", "RosterDemo", "Memo", "First", "OidGuild", 723L);
    request(handler, selected, 38596, request, 59755, replies);
    request.put("Memo", "Second");
    request(handler, selected, 38596, request, 59755, replies);
    var guilds = new org.jfzr.data.dao.GuildDao(db);
    var applicants = guilds.applicants(723);
    if (applicants.size() != 1 || !applicants.getFirst().memo().equals("Second")) {
      throw new AssertionError("normal duplicate application must update only its own memo");
    }
    var list = GuildSync.m("GuildId", "RosterDemo");
    request(handler, selected, 41007, list, 48053, replies);
    selected.selectCharacter(context.characters().findById(2));
    request(handler, selected, 41007, list, 48053, replies);
    selected.selectCharacter(context.characters().findById(1));
    request(handler, selected, 54617, GuildSync.m("GuildId", "RosterDemo", "OidGuild", 723L),
        30280, replies);
    if (!guilds.applicants(723).isEmpty() || guilds.current(2).oid() != 723L) {
      throw new AssertionError("ordinary cancellation must leave the guild owner and no application");
    }
    System.out.println("PASS registered guild application, replay, two selected roster views and cancellation");
  }

  private static void checkVisibleGuildLabels(GameContext context, Session session, org.jfzr.data.Database database,
      java.util.function.Supplier<java.util.List<Integer>> pending) throws Exception {
    String solo = context.characters().findById(1).name();
    try (var connection = database.open(); var setup = connection.createStatement()) {
      setup.execute("DELETE FROM guild_member WHERE character_id=1");
      setup.execute("UPDATE guild_member SET title='guide' WHERE character_id=2");
      setup.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
          + " VALUES(3,1,2,'GuildNewLabel',1,1,0,100)");
      setup.execute("INSERT INTO game_guild(id,guild_id,master_character_id,capacity,novice)"
          + " VALUES(724,'InternalNoviceLabel',3,20,1)");
      setup.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at,title)"
          + " VALUES(3,724,'MASTER',0,'rookie')");
      setup.execute("INSERT OR REPLACE INTO guild_rule(key,value,source) VALUES('novice_name','Novice Label','owned')");
    }
    var names = new java.util.ArrayList<String>();
    var expected = new java.util.ArrayList<java.util.Map<String, Object>>();
    String[] players = {"GuildRosterOwner", solo, "UnknownGuildLabel", "GuildNewLabel"};
    String[] guilds = {"RosterDemo", "", "", "Novice Label"};
    String[] titles = {"guide", "", "", "rookie"};
    for (int index = 0; index < 205; index++) {
      int kind = index % players.length;
      names.add(players[kind]);
      if (kind != 2) {
        expected.add(GuildSync.m("Value", GuildSync.m("PlayerId", players[kind], "GuildName", guilds[kind],
            "MemberNickName", titles[kind])));
      }
    }
    pending.get();
    GuildSync.floating(context, session, names);
    byte[] actual = takeGuildFrame(session);
    context.sendRaw(session, GuildSync.packet(32185, GuildSync.m("PlayerList", expected)));
    byte[] reference = takeGuildFrame(session);
    if (!java.util.Arrays.equals(actual, reference) || expected.size() != 154) {
      throw new AssertionError("normal, novice, missing or duplicate guild labels changed order");
    }
    System.out.println("PASS 205 requested guild labels / 154 emitted, ordered native frame bytes=" + actual.length);
  }

  private static byte[] takeGuildFrame(Session session) {
    var channel = (io.netty.channel.embedded.EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    var buffer = (io.netty.buffer.ByteBuf) channel.readOutbound();
    if (buffer == null) {
      throw new AssertionError("missing native guild display frame");
    }
    try {
      byte[] bytes = new byte[buffer.readableBytes()];
      buffer.readBytes(bytes);
      return bytes;
    } finally {
      buffer.release();
    }
  }

  private static void request(org.jfzr.handler.GameHandler handler, Session selected, int opcode,
      java.util.Map<String, Object> fields, int response,
      java.util.function.Supplier<java.util.List<Integer>> replies) {
    var encoded = org.jfzr.protocol.GuildCodec.encode(opcode, fields);
    var body = java.util.Arrays.copyOf(encoded, encoded.length + 3);
    handler.onPacket(selected, new org.jfzr.protocol.Packet(opcode, body));
    if (!replies.get().contains(response)) {
      throw new AssertionError("missing normal guild reply " + response);
    }
  }

  private static void largeFieldMap() {
    var fields = new Object[160];
    var expected = new java.util.LinkedHashMap<String, Object>();
    for (int n = 0; n < 80; n++) {
      fields[2 * n] = "field-" + n;
      fields[2 * n + 1] = n;
      expected.put("field-" + n, n);
    }
    var result = GuildSync.m(fields);
    if (!new java.util.ArrayList<>(expected.entrySet()).equals(
        new java.util.ArrayList<>(result.entrySet()))) {
      throw new AssertionError("guild fields must keep their values and original order");
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void seedGovernance(org.jfzr.data.Database db) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String sql : java.util.List.of(
          "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,master_character_id,"
              + "level,capacity,novice,hidden,notice_title,notice_content,notice_writer,notice_time)",
          "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,grade,title,"
              + "memo,joined_at,contribution,coin)",
          "CREATE TABLE guild_application(guild_id INTEGER,character_id INTEGER)",
          "CREATE TABLE guild_invitation(guild_id INTEGER,character_id INTEGER)",
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY,name,level,class_id)",
          "CREATE TABLE ClassInfo(ClassType INTEGER,Id TEXT)",
          "CREATE TABLE character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
          "CREATE TABLE character_novice_guild(character_id INTEGER PRIMARY KEY,state,updated_at)",
          "CREATE TABLE guild_rule(key,value)",
          "INSERT INTO game_guild VALUES(1,'Practice','',10,1,8,0,0,'','','',0),"
              + "(2,'Other','',20,1,8,0,0,'','','',0)",
          "INSERT INTO guild_member VALUES(10,1,'MASTER','','',0,0,0),(11,1,'NORMAL','','',0,0,0),"
              + "(20,2,'MASTER','','',0,0,0),(40,1,'NORMAL','','',0,0,0)",
          "INSERT INTO guild_application VALUES(1,12),(2,22)",
          "INSERT INTO guild_invitation VALUES(1,13),(2,23)",
          "INSERT INTO game_character VALUES(10,'Owner',99,1),(11,'Member',99,1),(20,'Other',99,1)",
          "INSERT INTO guild_rule VALUES('novice_leave_level','20'),('novice_join_level','1')")) {
        statement.execute(sql);
      }
    }
  }

  private static void commandSql(org.jfzr.data.Database db, String sql) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static int guildCount(org.jfzr.data.Database db, String table, int guild) throws Exception {
    String column = table.equals("game_guild") ? "id" : "guild_id";
    try (var connection = db.open(); var query = connection.prepareStatement(
        "SELECT count(*) FROM " + table + " WHERE " + column + "=?")) {
      query.setInt(1, guild);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "missing count");
        return rows.getInt(1);
      }
    }
  }

  private static void verifyGuildDynamic(org.jfzr.data.dao.GuildDao store) {
    require(store.dynamic(10).equals(java.util.Map.of(
        "OidGuild", 1L, "GradeInGuild", "MASTER", "NoviceGuildJoin", "LEAVED")), "master view");
    require(store.dynamic(11).equals(java.util.Map.of(
        "OidGuild", 1L, "GradeInGuild", "NORMAL", "NoviceGuildJoin", "LEAVED")), "member view");
    require(store.dynamic(40).equals(java.util.Map.of(
        "OidGuild", 1L, "GradeInGuild", "UNKNOWN", "NoviceGuildJoin", "NONE")), "orphan view");
    require(store.dynamic(99).equals(java.util.Map.of(
        "OidGuild", 0L, "GradeInGuild", "UNKNOWN", "NoviceGuildJoin", "NONE")), "empty view");
    System.out.println("PASS ordinary guild dynamic master, member, orphan and empty");
  }

  private static void assertMemberCount(org.jfzr.data.Database db, int expected) throws Exception {
    require(guildCount(db, "guild_member", 1) == expected, "ordinary membership count changed");
    require(guildCount(db, "guild_member", 2) == 1, "another guild changed");
  }

  private static void memberWrite(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store,
      String mode) throws Exception {
    String trigger = mode.equals("leave-ignore")
        ? "CREATE TRIGGER fixture_write BEFORE DELETE ON guild_member WHEN old.character_id=11"
            + " BEGIN SELECT RAISE(IGNORE); END"
        : "CREATE TRIGGER fixture_write AFTER DELETE ON guild_member WHEN old.character_id=11"
            + " BEGIN INSERT INTO guild_member VALUES(old.character_id,old.guild_id,old.grade,"
            + "old.title,old.memo,old.joined_at,old.contribution,old.coin); END";
    commandSql(db, trigger);
    requireFailure(() -> store.leave(11, "Practice"));
    assertMemberCount(db, 3);
    commandSql(db, "DROP TRIGGER fixture_write");
    require(store.leave(11, "Practice").changed(), "normal leave retry");
    assertMemberCount(db, 2);
    System.out.println("PASS guild membership actual receipt " + mode);
  }

  private static void requireFailure(Runnable operation) {
    try {
      operation.run();
      throw new AssertionError("unwritten ordinary guild change reported success");
    } catch (IllegalStateException failure) {
      require(failure.getCause() instanceof java.sql.SQLException, "missing SQLite failure");
    }
  }

  private static void verifyDissolvedCounts(org.jfzr.data.Database db, boolean dissolved)
      throws Exception {
    for (String table : java.util.List.of("game_guild", "guild_member", "guild_application", "guild_invitation")) {
      int original = table.equals("guild_member") ? 3 : 1;
      require(guildCount(db, table, 1) == (dissolved ? 0 : original), "partial dissolution: " + table);
      require(guildCount(db, table, 2) == 1, "other guild changed: " + table);
    }
  }

  private static void dissolutionWrite(org.jfzr.data.Database db,
      org.jfzr.data.dao.GuildDao store, String table) throws Exception {
    String column = table.equals("game_guild") ? "id" : "guild_id";
    commandSql(db, "CREATE TRIGGER fixture_write BEFORE DELETE ON " + table + " WHEN old."
        + column + "=1 BEGIN SELECT RAISE(IGNORE); END");
    requireFailure(() -> store.breakup(10, "Practice"));
    verifyDissolvedCounts(db, false);
    commandSql(db, "DROP TRIGGER fixture_write");
    require(store.breakup(10, "Practice").changed(), "normal dissolution retry");
    verifyDissolvedCounts(db, true);
    System.out.println("PASS ordinary guild dissolution actual receipt " + table);
  }

  private static void approvalWrite(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store,
      String mode) throws Exception {
    commandSql(db, "INSERT INTO guild_invitation VALUES(1,12)");
    String trigger = approvalTrigger(mode);
    commandSql(db, trigger);
    boolean accepted = !mode.startsWith("reject-");
    requireFailure(() -> store.approve(10, "Practice", 12, accepted));
    require(store.current(12) == null, "failed approval left membership");
    require(guildCount(db, "guild_application", 1) == 1
        && guildCount(db, "guild_invitation", 1) == 2, "failed approval consumed pending records");
    commandSql(db, "DROP TRIGGER fixture_write");
    require(store.approve(10, "Practice", 12, accepted).changed(), "normal decision retry");
    require((store.current(12) != null) == accepted, "normal approval decision changed");
    require(guildCount(db, "guild_application", 1) == 0, "normal request remained pending");
    require(guildCount(db, "guild_invitation", 1) == (accepted ? 1 : 2), "normal invitation state");
    require(guildCount(db, "guild_application", 2) == 1
        && guildCount(db, "guild_invitation", 2) == 1, "unrelated requests changed");
    System.out.println("PASS ordinary guild approval actual receipt " + mode);
  }

  private static String approvalTrigger(String mode) {
    if (mode.equals("join-ignore")) {
      return "CREATE TRIGGER fixture_write BEFORE INSERT ON guild_member WHEN new.character_id=12"
          + " BEGIN SELECT RAISE(IGNORE); END";
    }
    if (mode.equals("join-delete")) {
      return "CREATE TRIGGER fixture_write AFTER INSERT ON guild_member WHEN new.character_id=12"
          + " BEGIN DELETE FROM guild_member WHERE character_id=12; END";
    }
    if (mode.equals("join-invitation-ignore")) {
      return "CREATE TRIGGER fixture_write BEFORE DELETE ON guild_invitation WHEN old.character_id=12"
          + " BEGIN SELECT RAISE(IGNORE); END";
    }
    if (mode.equals("reject-reinsert")) {
      return "CREATE TRIGGER fixture_write AFTER DELETE ON guild_application WHEN old.character_id=12"
          + " BEGIN INSERT INTO guild_application VALUES(old.guild_id,old.character_id); END";
    }
    return "CREATE TRIGGER fixture_write BEFORE DELETE ON guild_application WHEN old.character_id=12"
        + " BEGIN SELECT RAISE(IGNORE); END";
  }

  private static void verifyNoviceTransitions(org.jfzr.data.Database db,
      org.jfzr.data.dao.GuildDao store) throws Exception {
    seedNovice(db);
    require(store.current(50) == null && store.reconcile(50).changed(), "ordinary novice joins");
    require(store.current(50).oid() == 3 && !store.reconcile(50).changed(), "repeat novice join");
    commandSql(db, "UPDATE game_character SET level=20 WHERE id=50");
    require(store.reconcile(50).changed() && store.current(50) == null, "normal novice exits");
    commandSql(db, "UPDATE game_character SET level=10 WHERE id=50");
    require(!store.reconcile(50).changed() && store.current(50) == null, "left novice stays left");
    System.out.println("PASS ordinary novice join, repeat, exit and no reenrollment");
  }

  private static void seedNovice(org.jfzr.data.Database db) throws Exception {
    commandSql(db, "INSERT INTO game_guild VALUES(3,'Novice','',50,1,8,1,0,'','','',0)");
    commandSql(db, "INSERT INTO guild_rule VALUES('novice_id','Novice')");
    commandSql(db, "INSERT INTO game_character VALUES(50,'Newbie',10,1)");
  }

  private static void noviceMarkerFault(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store,
      String mode) throws Exception {
    seedNovice(db);
    boolean joining = mode.startsWith("novice-join"), manual = mode.startsWith("novice-manual");
    if (!joining) {
      require(store.reconcile(50).changed(), "seed ordinary novice member");
      if (!manual) {
        commandSql(db, "UPDATE game_character SET level=20 WHERE id=50");
      }
    }
    String event = joining ? "INSERT" : "UPDATE";
    String action = mode.endsWith("ignore") ? "SELECT RAISE(IGNORE)"
        : "UPDATE character_novice_guild SET state='WRONG' WHERE character_id=50";
    String when = (mode.endsWith("ignore") ? "BEFORE " : "AFTER ") + event;
    commandSql(db, "CREATE TRIGGER fixture_write " + when
        + " ON character_novice_guild WHEN NEW.character_id=50 BEGIN " + action + "; END");
    Runnable attempt = manual ? () -> store.leave(50, "Novice") : () -> store.reconcile(50);
    requireFailure(attempt);
    require(guildCount(db, "guild_member", 3) == (joining ? 0 : 1), "membership fault partly committed");
    commandSql(db, "DROP TRIGGER fixture_write");
    require(manual ? store.leave(50, "Novice").changed() : store.reconcile(50).changed(), "normal retry");
    require(guildCount(db, "guild_member", 3) == (joining ? 1 : 0), "retry membership");
    require(store.dynamic(50).get("NoviceGuildJoin").equals(joining ? "JOINED" : "LEAVED"), "retry marker");
    require(!store.reconcile(50).changed(), "ordinary novice replay");
    System.out.println("PASS actual novice marker " + mode + " rollback, retry and replay");
  }

  private static void verifyMasterTransfer(org.jfzr.data.dao.GuildDao store, int master) {
    require(store.current(10).master() == master && store.current(11).master() == master, "master row");
    require(store.dynamic(10).get("GradeInGuild").equals(master == 10 ? "MASTER" : "NORMAL")
        && store.dynamic(11).get("GradeInGuild").equals(master == 11 ? "MASTER" : "NORMAL"), "member grades");
  }

  private static void delegateFault(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store,
      String mode) throws Exception {
    String trigger = switch (mode) {
      case "delegate-grade-ignore" -> "BEFORE UPDATE ON guild_member WHEN NEW.character_id=11 "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "delegate-grade-rewrite" -> "AFTER UPDATE ON guild_member WHEN NEW.character_id=11 "
          + "BEGIN UPDATE guild_member SET grade='NORMAL' WHERE character_id=11; END";
      case "delegate-master-ignore" -> "BEFORE UPDATE ON game_guild WHEN NEW.id=1 BEGIN SELECT RAISE(IGNORE); END";
      case "delegate-master-rewrite" -> "AFTER UPDATE ON game_guild WHEN NEW.id=1 "
          + "BEGIN UPDATE game_guild SET master_character_id=10 WHERE id=1; END";
      default -> throw new IllegalArgumentException(mode);
    };
    commandSql(db, "CREATE TRIGGER fixture_write " + trigger);
    requireFailure(() -> store.delegate(10, "Practice", "Owner", "Member"));
    verifyMasterTransfer(store, 10);
    commandSql(db, "DROP TRIGGER fixture_write");
    require(store.delegate(10, "Practice", "Owner", "Member").changed(), "ordinary transfer retry");
    verifyMasterTransfer(store, 11);
    require(!store.delegate(10, "Practice", "Owner", "Member").changed(), "former master not repeated");
    System.out.println("PASS ordinary master transfer " + mode + " rollback and retry");
  }

  private static void governanceFixture(String mode) throws Exception {
    var directory = java.nio.file.Files.createTempDirectory("owned-guild-governance-");
    String file = directory.resolve("practice.db").toString();
    try (var db = mode.startsWith("novice-manual")
        ? new org.jfzr.data.Database(file, new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0))
        : new org.jfzr.data.Database(file)) {
      seedGovernance(db);
      var store = new org.jfzr.data.dao.GuildDao(db);
      if (mode.equals("dynamic")) {
        verifyGuildDynamic(store);
      } else if (mode.equals("novice")) {
        verifyNoviceTransitions(db, store);
      } else if (mode.startsWith("novice-")) {
        noviceMarkerFault(db, store, mode);
      } else if (mode.startsWith("delegate-")) {
        delegateFault(db, store, mode);
      } else if (mode.startsWith("join-") || mode.startsWith("reject-")) {
        approvalWrite(db, store, mode);
      } else if (mode.startsWith("leave-")) {
        memberWrite(db, store, mode);
      } else {
        dissolutionWrite(db, store, mode);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && "--ordinary-governance".equals(args[0])) {
      governanceFixture(args[1]);
      return;
    }
    largeFieldMap();
    check(null, "");
    Session client = new Session("synthetic-scene", null, Stage.GAME);
    client.characterId(1);
    check(client, "");
    paired(client);
    System.out.println("PASS ZenithGuildStageRegression: absent, selecting, 200 ordered transitions");
  }
}

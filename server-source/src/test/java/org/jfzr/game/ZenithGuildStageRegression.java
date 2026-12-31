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
          "CREATE TABLE guild_invitation(guild_id INTEGER,character_id INTEGER,inviter_id INTEGER,"
              + "created_at INTEGER,PRIMARY KEY(guild_id,character_id))",
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY,name,level,class_id,delete_at TEXT)",
          "CREATE TABLE ClassInfo(ClassType INTEGER,Id TEXT)",
          "CREATE TABLE character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
          "CREATE TABLE character_novice_guild(character_id INTEGER PRIMARY KEY,state,updated_at)",
          "CREATE TABLE guild_rule(key,value)",
          "INSERT INTO game_guild VALUES(1,'Practice','',10,1,8,0,0,'','','',0),"
              + "(2,'Other','',20,1,8,0,0,'','','',0)",
          "INSERT INTO guild_member VALUES(10,1,'MASTER','','',0,0,0),(11,1,'NORMAL','','',0,0,0),"
              + "(20,2,'MASTER','','',0,0,0),(40,1,'NORMAL','','',0,0,0)",
          "INSERT INTO guild_application VALUES(1,12),(2,22)",
          "INSERT INTO guild_invitation VALUES(1,13,10,0),(2,23,20,0)",
          "INSERT INTO game_character(id,name,level,class_id) VALUES(10,'Owner',99,1),(11,'Member',99,1),(20,'Other',99,1)",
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
    var wrongGuild = store.breakup(10, "WrongGuild");
    require(wrongGuild.result() == 1 && !wrongGuild.changed() && wrongGuild.members().isEmpty(),
        "mismatched guild dissolution must return result=1 and empty members");
    var outsider = store.breakup(99, "Practice");
    require(outsider.result() == 1 && !outsider.changed() && outsider.members().isEmpty(),
        "outsider dissolution must return result=1 and empty members");
    verifyDissolvedCounts(db, false);
    String column = table.equals("game_guild") ? "id" : "guild_id";
    commandSql(db, "CREATE TRIGGER fixture_write BEFORE DELETE ON " + table + " WHEN old."
        + column + "=1 BEGIN SELECT RAISE(IGNORE); END");
    requireFailure(() -> store.breakup(10, "Practice"));
    verifyDissolvedCounts(db, false);
    commandSql(db, "DROP TRIGGER fixture_write");
    var nonMaster = store.breakup(11, "Practice");
    require(nonMaster.result() == 2 && !nonMaster.changed() && nonMaster.members().isEmpty(),
        "non-master dissolution must return result=2 and empty members");
    var dissolution = store.breakup(10, "Practice");
    require(dissolution.result() == 0 && dissolution.changed(), "normal dissolution retry");
    require(dissolution.guild() != null && dissolution.guild().oid() == 1L
        && "Practice".equals(dissolution.guild().id()), "dissolution guild snapshot");
    require(dissolution.members().equals(java.util.List.of(
        new org.jfzr.data.dao.GuildDao.DissolvedMember(10L, "Owner"),
        new org.jfzr.data.dao.GuildDao.DissolvedMember(11L, "Member"))),
        "dissolution members must include [10/Owner, 11/Member] and exclude orphan 40 / other 20");
    verifyDissolvedCounts(db, true);
    System.out.println("PASS ordinary guild dissolution actual receipt " + table);
  }

  private static void approvalWrite(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store,
      String mode) throws Exception {
    commandSql(db, "INSERT INTO guild_invitation VALUES(1,12,10,0)");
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
    commandSql(db, "INSERT INTO game_guild VALUES(3,'Novice','',50,1,8,1,0,'','','',0)");
    commandSql(db, "INSERT INTO guild_rule VALUES('novice_id','Novice')");
    commandSql(db, "INSERT INTO game_character(id,name,level,class_id) VALUES(50,'Newbie',10,1)");
    require(store.current(50) == null && store.reconcile(50).changed(), "ordinary novice joins");
    require(store.current(50).oid() == 3 && !store.reconcile(50).changed(), "repeat novice join");
    commandSql(db, "UPDATE game_character SET level=20 WHERE id=50");
    require(store.reconcile(50).changed() && store.current(50) == null, "normal novice exits");
    commandSql(db, "UPDATE game_character SET level=10 WHERE id=50");
    require(!store.reconcile(50).changed() && store.current(50) == null, "left novice stays left");
    System.out.println("PASS ordinary novice join, repeat, exit and no reenrollment");
  }

  private static int invitationCount(org.jfzr.data.Database db, long guildId, long characterId)
      throws Exception {
    try (var connection = db.open();
        var query = connection.prepareStatement(
            "SELECT count(*) FROM guild_invitation WHERE guild_id=? AND character_id=?")) {
      query.setLong(1, guildId);
      query.setLong(2, characterId);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "missing invitation count");
        return rows.getInt(1);
      }
    }
  }

  private static void verifyDemotionRevocation(org.jfzr.data.Database db,
      org.jfzr.data.dao.GuildDao store) throws Exception {
    require(store.edit(10, "Practice", "Member", "grade", "MANAGER", "Officer").changed(),
        "promote manager");
    require(store.invite(11, "Practice", "Member", "InviteeA").changed(), "manager invite");
    require(invitationCount(db, 1, 31) == 1, "pending manager invitation missing");

    require(store.edit(10, "Practice", "Member", "grade", "NORMAL", "").changed(),
        "demote manager");
    require(invitationCount(db, 1, 31) == 0, "demotion must clear manager invitation");
    var rejected = store.acceptInvite(31, "Practice", 1, "Member", 11, "InviteeA", true);
    require(rejected.result() == 5 && !rejected.changed() && store.current(31) == null,
        "demoted manager invite must be rejected");

    require(store.edit(10, "Practice", "Member", "grade", "MANAGER", "Officer").changed(),
        "re-promote manager");
    var stillRejected = store.acceptInvite(31, "Practice", 1, "Member", 11, "InviteeA", true);
    require(stillRejected.result() == 5 && !stillRejected.changed() && store.current(31) == null,
        "re-promoted manager old invite must not resurrect");
  }

  private static void verifyKickAndLeaveRevocation(org.jfzr.data.Database db,
      org.jfzr.data.dao.GuildDao store) throws Exception {
    require(store.edit(10, "Practice", "ManagerB", "grade", "MANAGER", "OfficerB").changed(),
        "promote manager B");
    require(store.invite(11, "Practice", "Member", "InviteeB").changed(), "manager A invite");
    require(store.invite(14, "Practice", "ManagerB", "InviteeC").changed(), "manager B invite");
    require(store.invite(10, "Practice", "Owner", "InviteeD").changed(), "master invite");
    require(store.invite(20, "Other", "Other", "InviteeE").changed(), "other guild invite");

    require(store.kick(10, "Practice", "Member").changed(), "kick manager A");
    require(invitationCount(db, 1, 32) == 0, "kick must clear kicked manager invitation");
    require(invitationCount(db, 1, 33) == 1 && invitationCount(db, 1, 34) == 1
        && invitationCount(db, 2, 35) == 1, "kick must preserve other invitations");
    var kickedAccept = store.acceptInvite(32, "Practice", 1, "Member", 11, "InviteeB", true);
    require(kickedAccept.result() == 5 && !kickedAccept.changed() && store.current(32) == null,
        "kicked manager invite must be rejected");

    require(store.leave(14, "Practice").changed(), "leave manager B");
    require(invitationCount(db, 1, 33) == 0, "leave must clear leaving manager invitation");
    require(invitationCount(db, 1, 34) == 1 && invitationCount(db, 2, 35) == 1,
        "leave must preserve other invitations");
    var leftAccept = store.acceptInvite(33, "Practice", 1, "ManagerB", 14, "InviteeC", true);
    require(leftAccept.result() == 5 && !leftAccept.changed() && store.current(33) == null,
        "left manager invite must be rejected");
  }

  private static void verifyDelegateRevocation(org.jfzr.data.Database db,
      org.jfzr.data.dao.GuildDao store) throws Exception {
    require(store.edit(10, "Practice", "Successor", "grade", "MANAGER", "Deputy").changed(),
        "promote successor");
    require(store.invite(15, "Practice", "Successor", "InviteeF").changed(), "successor invite");
    require(invitationCount(db, 1, 34) == 1 && invitationCount(db, 1, 36) == 1,
        "master and successor invitations present");

    require(store.delegate(10, "Practice", "Owner", "Successor").changed(), "delegate master");
    require(invitationCount(db, 1, 34) == 0, "delegate must clear former master invitation");
    var oldMasterAccept = store.acceptInvite(34, "Practice", 1, "Owner", 10, "InviteeD", true);
    require(oldMasterAccept.result() == 5 && !oldMasterAccept.changed() && store.current(34) == null,
        "former master invite must be rejected");

    require(invitationCount(db, 1, 36) == 1, "new master invitation must survive delegation");
    var newMasterAccept = store.acceptInvite(36, "Practice", 1, "Successor", 15, "InviteeF", true);
    require(newMasterAccept.result() == 0 && newMasterAccept.changed()
        && store.current(36) != null && store.current(36).oid() == 1,
        "new master invitation must remain acceptable");
  }

  private static void verifyLegacyAndNormalInvites(org.jfzr.data.Database db,
      org.jfzr.data.dao.GuildDao store) throws Exception {
    commandSql(db, "INSERT INTO guild_invitation VALUES(1,37,10,0),(1,38,14,0),(1,39,999,0)");
    var staleAccept = store.acceptInvite(37, "Practice", 1, "Owner", 10, "InviteeG", true);
    require(staleAccept.result() == 5 && !staleAccept.changed() && store.current(37) == null
        && invitationCount(db, 1, 37) == 0, "stale NORMAL inviter accept must reject and delete");

    var staleReject = store.acceptInvite(38, "Practice", 1, "ManagerB", 14, "InviteeH", false);
    require(staleReject.result() == 5 && !staleReject.changed() && store.current(38) == null
        && invitationCount(db, 1, 38) == 0, "stale non-member inviter reject must reject and delete");

    var deletedInviter = store.acceptInvite(39, "Practice", 1, "Ghost", 999, "InviteeI", true);
    require(deletedInviter.result() == 5 && !deletedInviter.changed() && store.current(39) == null,
        "deleted inviter must reject without error");

    require(store.invite(15, "Practice", "Successor", "InviteeG").changed(), "active master invite");
    var normalAccept = store.acceptInvite(37, "Practice", 1, "Successor", 15, "InviteeG", true);
    require(normalAccept.result() == 0 && normalAccept.changed()
        && store.current(37) != null && store.current(37).oid() == 1
        && "NORMAL".equals(store.dynamic(37).get("GradeInGuild"))
        && invitationCount(db, 1, 37) == 0, "normal active invite accept");

    require(store.invite(15, "Practice", "Successor", "InviteeH").changed(), "active invite reject");
    var normalReject = store.acceptInvite(38, "Practice", 1, "Successor", 15, "InviteeH", false);
    require(normalReject.result() == 8 && normalReject.changed() && store.current(38) == null
        && invitationCount(db, 1, 38) == 0, "normal active invite reject");
  }

  private static void verifyInviteRevocation(org.jfzr.data.Database db,
      org.jfzr.data.dao.GuildDao store) throws Exception {
    commandSql(db, "INSERT INTO game_character(id,name,level,class_id) VALUES(14,'ManagerB',99,1),(15,'Successor',99,1),"
        + "(31,'InviteeA',99,1),(32,'InviteeB',99,1),(33,'InviteeC',99,1),(34,'InviteeD',99,1),"
        + "(35,'InviteeE',99,1),(36,'InviteeF',99,1),(37,'InviteeG',99,1),(38,'InviteeH',99,1),"
        + "(39,'InviteeI',99,1)");
    commandSql(db, "INSERT INTO guild_member VALUES(14,1,'NORMAL','','',0,0,0),"
        + "(15,1,'NORMAL','','',0,0,0)");
    verifyDemotionRevocation(db, store);
    verifyKickAndLeaveRevocation(db, store);
    verifyDelegateRevocation(db, store);
    verifyLegacyAndNormalInvites(db, store);
    System.out.println("PASS ordinary guild invite revocation, no-resurrection, legacy recheck and normal flow");
  }

  private static void governanceFixture(String mode) throws Exception {
    var directory = java.nio.file.Files.createTempDirectory("owned-guild-governance-");
    try (var db = new org.jfzr.data.Database(directory.resolve("practice.db").toString())) {
      seedGovernance(db);
      var store = new org.jfzr.data.dao.GuildDao(db);
      if (mode.equals("dynamic")) {
        verifyGuildDynamic(store);
      } else if (mode.equals("novice")) {
        verifyNoviceTransitions(db, store);
      } else if (mode.equals("invite-revocation")) {
        verifyInviteRevocation(db, store);
      } else if (mode.startsWith("join-") || mode.startsWith("reject-")) {
        approvalWrite(db, store, mode);
      } else if (mode.startsWith("leave-")) {
        memberWrite(db, store, mode);
      } else {
        dissolutionWrite(db, store, mode);
      }
    }
  }

  private static Session onlineSession(GameContext ctx, String id, int characterId) {
    Session session = new Session(id, new io.netty.channel.embedded.EmbeddedChannel(), Stage.GAME);
    session.characterId(characterId);
    ctx.sessions().add(session);
    return session;
  }

  private static java.util.List<org.jfzr.protocol.Packet> drainFrames(Session session) {
    var channel = (io.netty.channel.embedded.EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    var packets = new java.util.ArrayList<org.jfzr.protocol.Packet>();
    for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
      var buf = (io.netty.buffer.ByteBuf) out;
      try {
        byte[] frame = new byte[buf.readableBytes()];
        buf.readBytes(frame);
        int opcode = (frame[4] & 255) | ((frame[5] & 255) << 8);
        packets.add(new org.jfzr.protocol.Packet(opcode, java.util.Arrays.copyOfRange(frame, 6, frame.length)));
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static long replyResult(java.util.List<org.jfzr.protocol.Packet> packets) {
    var reply = packets.stream().filter(p -> p.opcode() == 2091).findFirst().orElseThrow();
    return ((Number) org.jfzr.protocol.GuildCodec.decode(2091, reply.body()).values().get("Result")).longValue();
  }

  private static void answerInvite(GuildHandler handler, Session session, String guild, long oid,
      String inviter, String invitee, long result) {
    answerInvite(handler, session, guild, oid, inviter, 10L, invitee, result);
  }

  private static void answerInvite(GuildHandler handler, Session session, String guild, long oid,
      String inviter, long oidInviter, String invitee, long result) {
    byte[] encoded = org.jfzr.protocol.GuildCodec.encode(30322, GuildSync.m("GuildId", guild,
        "OidGuild", oid, "InviterId", inviter, "OidInviter", oidInviter, "InviteeId", invitee, "Result", result));
    require(handler.handle(session, 30322, java.util.Arrays.copyOf(encoded, encoded.length + 3)), "handled 30322");
  }

  private static void seedInvitationFixture(java.nio.file.Path dir, org.jfzr.data.Database db) throws Exception {
    var formula = dir.resolve("Common/Script/Formula");
    java.nio.file.Files.createDirectories(formula);
    java.nio.file.Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\nPlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    java.nio.file.Files.writeString(formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\nfunction CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\nfunction CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\n");
    db.applySchema();
    for (String sql : java.util.List.of(
        "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,master_character_id,"
            + "level,capacity,novice,hidden,notice_title,notice_content,notice_writer,notice_time)",
        "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,grade TEXT,"
            + "title TEXT NOT NULL DEFAULT '',memo TEXT NOT NULL DEFAULT '',joined_at INTEGER NOT NULL DEFAULT 0,"
            + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER,character_id INTEGER,memo,created_at)",
        "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER,character_id INTEGER,inviter_id INTEGER,created_at)",
        "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,state,updated_at)",
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER,"
            + "item_row_id INTEGER,item_serial INTEGER,item_serial_hi INTEGER,grade INTEGER,durability INTEGER,stack_count INTEGER,enhance_level INTEGER)",
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER,item_def_id TEXT,item_level INTEGER,grade INTEGER,attack_power INTEGER,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER,panel_attack_power INTEGER)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,EquipInfo_Status_key TEXT,"
            + "EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability TEXT)",
        "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT,value TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER,required_rating REAL)",
        "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT,status_value REAL,vip_step TEXT,step_level INTEGER)",
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,sub INTEGER)",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER,membership_expire INTEGER,vip_point INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value INTEGER)",
        "CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY,fatigue INTEGER,sp INTEGER,skill TEXT)",
        "CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER)",
        "CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY,xp INTEGER)",
        "INSERT INTO ClassInfo VALUES(1,1,'WARRIOR','')",
        "INSERT INTO stage_combat_power_critical_requirement VALUES(99,100.0)",
        "INSERT INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),('primary_step','1'),"
            + "('primary_step_bonus','0'),('primary_linear','0'),('critical_BaseProbability','0'),"
            + "('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')",
        "INSERT INTO account(id,login,password_hash) VALUES(1,'invite-test','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES"
            + "(10,1,0,'Inviter',1,99,0,100),(11,1,1,'Stranger',1,99,0,100),"
            + "(12,1,2,'Accepter',1,99,0,100),(13,1,3,'Rejecter',1,99,0,100)",
        "INSERT INTO guild_rule VALUES('novice_leave_level','20','test'),('novice_join_level','1','test')",
        "INSERT INTO game_guild VALUES(701,'InviteDemo','',10,1,20,0,0,'','','',0)",
        "INSERT INTO guild_member VALUES(10,701,'MASTER','','',0,0,0)",
        "INSERT INTO guild_invitation VALUES(701,12,10,0),(701,13,10,0)")) {
      commandSql(db, sql);
    }
  }

  private static void verifyInvitationReplyBroadcast() throws Exception {
    var dir = java.nio.file.Files.createTempDirectory("guild-invite-reply-");
    var cfg = new org.jfzr.config.ServerConfig("127.0.0.1", 39138, 39136, 39135, dir.resolve("t.db").toString(),
        dir.toString(), org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    try (var db = new org.jfzr.data.Database(cfg.databasePath())) {
      seedInvitationFixture(dir, db);
      try (var ctx = new GameContext(cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()))) {
        var handler = new GuildHandler(ctx);
        var dao = new org.jfzr.data.dao.GuildDao(db);
        Session inviter = onlineSession(ctx, "inviter", 10), stranger = onlineSession(ctx, "stranger", 11);
        Session accepter = onlineSession(ctx, "accepter", 12), rejecter = onlineSession(ctx, "rejecter", 13);
        var inviterCh = (io.netty.channel.embedded.EmbeddedChannel) inviter.channel();
        answerInvite(handler, stranger, "NoSuchGuild", 999L, "Inviter", "Stranger", 7L);
        require(replyResult(drainFrames(stranger)) == 1L && inviterCh.readOutbound() == null, "forged unknown guild leaked");
        answerInvite(handler, stranger, "InviteDemo", 701L, "Inviter", "Stranger", 7L);
        require(replyResult(drainFrames(stranger)) == 5L && inviterCh.readOutbound() == null, "forged missing invite leaked");
        answerInvite(handler, accepter, "InviteDemo", 701L, "Inviter", "Accepter", 7L);
        var accFrames = drainFrames(accepter);
        var invAccFrames = drainFrames(inviter);
        require(replyResult(accFrames) == 0L && replyResult(invAccFrames) == 0L, "accept must notify both");
        require(accFrames.stream().anyMatch(p -> p.opcode() == 21060) && dao.current(12).oid() == 701L, "accept snapshot");
        answerInvite(handler, rejecter, "InviteDemo", 701L, "Inviter", "Rejecter", 8L);
        var rejFrames = drainFrames(rejecter);
        var invRejFrames = drainFrames(inviter);
        require(replyResult(rejFrames) == 8L && replyResult(invRejFrames) == 8L, "reject must notify both");
        require(rejFrames.size() == 1 && invRejFrames.size() == 1 && dao.current(13) == null
            && guildCount(db, "guild_invitation", 701) == 0, "reject must delete invite without snapshot");
        System.out.println("PASS guild invitation 2091 forwarding guard: forged blocked, accept/reject intact");
      }
    }
  }

  private static void cancelApplication(GuildHandler handler, Session session, String guild, long oid) {
    byte[] encoded = org.jfzr.protocol.GuildCodec.encode(54617, GuildSync.m("GuildId", guild, "OidGuild", oid));
    require(handler.handle(session, 54617, java.util.Arrays.copyOf(encoded, encoded.length + 3)), "handled 54617");
  }

  private static long cancelResult(java.util.List<org.jfzr.protocol.Packet> packets) {
    var reply = packets.stream().filter(p -> p.opcode() == 30280).findFirst().orElseThrow();
    return ((Number) org.jfzr.protocol.GuildCodec.decode(30280, reply.body()).values().get("Result")).longValue();
  }

  private static void verifyCancelApplicationValidationAndNotify() throws Exception {
    var dir = java.nio.file.Files.createTempDirectory("guild-cancel-notify-");
    var cfg = new org.jfzr.config.ServerConfig("127.0.0.1", 39138, 39136, 39135, dir.resolve("t.db").toString(),
        dir.toString(), org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    try (var db = new org.jfzr.data.Database(cfg.databasePath())) {
      seedInvitationFixture(dir, db);
      commandSql(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
          + " VALUES(14,1,4,'NormalMember',1,99,0,100)");
      commandSql(db, "INSERT INTO guild_member VALUES(14,701,'NORMAL','','',0,0,0)");
      commandSql(db, "INSERT INTO guild_application VALUES(701,12,'Please accept',0)");
      try (var ctx = new GameContext(cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()))) {
        var handler = new GuildHandler(ctx);
        Session master = onlineSession(ctx, "master", 10);
        Session outsider = onlineSession(ctx, "outsider", 11);
        Session applicant = onlineSession(ctx, "applicant", 12);
        Session normal = onlineSession(ctx, "normal", 14);
        cancelApplication(handler, outsider, "WrongGuild", 701L);
        require(cancelResult(drainFrames(outsider)) == 1L && drainFrames(master).isEmpty()
            && drainFrames(normal).isEmpty() && guildCount(db, "guild_application", 701) == 1,
            "outsider mismatched guild cancel must fail without broadcast");
        cancelApplication(handler, outsider, "InviteDemo", 701L);
        require(cancelResult(drainFrames(outsider)) == 1L && drainFrames(master).isEmpty()
            && drainFrames(normal).isEmpty() && guildCount(db, "guild_application", 701) == 1,
            "outsider matching guild cancel must fail without broadcast");
        cancelApplication(handler, applicant, "WrongGuild", 701L);
        require(cancelResult(drainFrames(applicant)) == 1L && drainFrames(master).isEmpty()
            && drainFrames(normal).isEmpty() && guildCount(db, "guild_application", 701) == 1,
            "applicant mismatched guild cancel must fail without broadcast");
        cancelApplication(handler, applicant, "InviteDemo", 701L);
        require(cancelResult(drainFrames(applicant)) == 0L && guildCount(db, "guild_application", 701) == 0,
            "legal applicant cancel must succeed and delete row");
        var masterFrames = drainFrames(master);
        require(masterFrames.size() == 1 && masterFrames.getFirst().opcode() == 48053,
            "master must receive single 48053 update");
        var masterPayload = org.jfzr.protocol.GuildCodec.decode(48053, masterFrames.getFirst().body()).values();
        require(((Number) masterPayload.get("Result")).longValue() == 0L
            && ((java.util.List<?>) masterPayload.get("ApplicantList")).isEmpty(),
            "master 48053 must carry Result=0 and empty ApplicantList");
        require(drainFrames(normal).isEmpty(), "normal member must not receive 48053 error frame");
        cancelApplication(handler, applicant, "InviteDemo", 701L);
        require(cancelResult(drainFrames(applicant)) == 1L && drainFrames(master).isEmpty()
            && drainFrames(normal).isEmpty(),
            "replayed cancel must return Result=1 without broadcast");
        System.out.println("PASS guild cancel 54617 validation & manager-only 48053 notify");
      }
    }
  }

  private static void seedAttendanceCatalog(java.nio.file.Path dir) throws Exception {
    var itemDir = dir.resolve("Common/Database/Item");
    java.nio.file.Files.createDirectories(itemDir);
    java.nio.file.Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"), """
        <Root><AvatarDyeColorInfo>
          <ColorInfoList>
            <item><key value="0"/><value value="(1.0, 1.0, 1.0, 1.0)"/></item>
          </ColorInfoList>
        </AvatarDyeColorInfo></Root>
        """);
    java.nio.file.Files.writeString(dir.resolve("Common/Database/GuildInfo.xml"), """
        <Root><GuildInfo>
          <MaxLevel value="2"/>
          <XpTable><item value="0"/><item value="100"/></XpTable>
          <ConnectionGainGuildXp value="10"/>
          <SpentFatigueGainGuildXp value="2"/>
          <SpGainPerLevelUp value="1"/>
          <Skills><item><Id value="GUILD_PASSIVE_01"/></item></Skills>
        </GuildInfo></Root>
        """);
  }

  private static java.util.List<String> attendanceDays(org.jfzr.data.Database db, long cid)
      throws Exception {
    var days = new java.util.ArrayList<String>();
    try (var connection = db.open();
        var query = connection.prepareStatement(
            "SELECT day FROM p3_guild_attendance WHERE cid=? ORDER BY day")) {
      query.setLong(1, cid);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          days.add(rows.getString(1));
        }
      }
    }
    return days;
  }

  private static long guildXp(org.jfzr.data.Database db, long gid) throws Exception {
    try (var connection = db.open();
        var query = connection.prepareStatement(
            "SELECT coalesce(sum(xp),0) FROM p3_guild_xp WHERE gid=?")) {
      query.setLong(1, gid);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "missing guild xp");
        return rows.getLong(1);
      }
    }
  }

  private static void verifyAttendanceBusinessDay() throws Exception {
    var dir = java.nio.file.Files.createTempDirectory("guild-attendance-day-");
    var solo = new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 1, 0);
    var cfg = new org.jfzr.config.ServerConfig("127.0.0.1", 39138, 39136, 39135,
        dir.resolve("attendance.db").toString(), dir.toString(),
        org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "", solo);
    try (var db = new org.jfzr.data.Database(cfg.databasePath(), solo)) {
      seedInvitationFixture(dir, db);
      seedAttendanceCatalog(dir);
      commandSql(db, "CREATE TABLE IF NOT EXISTS p3_guild_attendance("
          + "cid INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
          + " day TEXT NOT NULL,PRIMARY KEY(cid,day))");
      commandSql(db, "INSERT INTO game_guild VALUES(702,'SecondGuild','',11,1,20,0,0,'','','',0)");
      commandSql(db, "INSERT INTO guild_member VALUES(11,702,'MASTER','','',0,0,0)");
      try (var ctx = new GameContext(cfg, db,
          org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()))) {
        var rules = org.jfzr.feature.SoloGuildProgress.catalog(db);
        require(rules != null && rules.loginXp > 0, "guild attendance rules loaded");
        var beforeUtc = org.jfzr.feature.DailyGrants.businessDay(
            java.time.ZonedDateTime.parse("2026-12-29T07:55:00+08:00").toInstant());
        var afterUtc = org.jfzr.feature.DailyGrants.businessDay(
            java.time.ZonedDateTime.parse("2026-12-29T08:05:00+08:00").toInstant());
        require("2026-12-29".equals(beforeUtc.toString()) && beforeUtc.equals(afterUtc),
            "07:55 CST and 08:05 CST share one business day");
        org.jfzr.feature.SoloGuildProgress.attend(db, 10, beforeUtc);
        org.jfzr.feature.SoloGuildProgress.attend(db, 10, afterUtc);
        require(attendanceDays(db, 10).equals(java.util.List.of("2026-12-29"))
            && guildXp(db, 701) == rules.loginXp && guildXp(db, 702) == 0,
            "same business day across UTC midnight must grant once and isolate other guild");

        var beforeCutoff = org.jfzr.feature.DailyGrants.businessDay(
            java.time.ZonedDateTime.parse("2026-12-29T05:55:00+08:00").toInstant());
        var afterCutoff = org.jfzr.feature.DailyGrants.businessDay(
            java.time.ZonedDateTime.parse("2026-12-29T06:05:00+08:00").toInstant());
        require("2026-12-28".equals(beforeCutoff.toString())
            && "2026-12-29".equals(afterCutoff.toString()),
            "06:00 CST cutoff must advance business day");
        org.jfzr.feature.SoloGuildProgress.attend(db, 11, beforeCutoff);
        org.jfzr.feature.SoloGuildProgress.attend(db, 11, afterCutoff);
        org.jfzr.feature.SoloGuildProgress.attend(db, 11, afterCutoff);
        require(attendanceDays(db, 11).equals(java.util.List.of("2026-12-28", "2026-12-29"))
            && guildXp(db, 702) == 2L * rules.loginXp && guildXp(db, 701) == rules.loginXp,
            "06:00 CST rollover must allow next business day once and isolate other guild");
        System.out.println("PASS guild attendance 06:00 CST business day idempotency, rollover and isolation");
      }
    }
  }

  private static void disbandGuild(GuildHandler handler, Session session, String guild) {
    byte[] encoded = org.jfzr.protocol.GuildCodec.encode(40135, GuildSync.m("GuildId", guild));
    require(handler.handle(session, 40135, java.util.Arrays.copyOf(encoded, encoded.length + 3)),
        "handled 40135");
  }

  private static long disbandResult(java.util.List<org.jfzr.protocol.Packet> packets) {
    var reply = packets.stream().filter(p -> p.opcode() == 12395).findFirst().orElseThrow();
    return ((Number) org.jfzr.protocol.GuildCodec.decode(12395, reply.body()).values().get("Result"))
        .longValue();
  }

  private static void requireDissolvedMemberFrames(
      java.util.List<org.jfzr.protocol.Packet> frames, String guildId, String playerId) {
    var removed = frames.stream().filter(p -> p.opcode() == 17472).toList();
    require(removed.size() == 1, "expected single 17472 removal frame for " + playerId);
    var removedValues = org.jfzr.protocol.GuildCodec.decode(17472, removed.getFirst().body()).values();
    require(guildId.equals(removedValues.get("GuildId"))
        && playerId.equals(removedValues.get("PlayerId")),
        "17472 must match dissolved guild and member " + playerId);
    var snapshot = frames.stream().filter(p -> p.opcode() == 21060).findFirst().orElseThrow();
    var snapshotValues = org.jfzr.protocol.GuildCodec.decode(21060, snapshot.body()).values();
    require(((Number) snapshotValues.get("Result")).longValue() == 1L,
        "21060 snapshot after dissolution must carry Result=1");
    require(frames.stream().anyMatch(p -> p.opcode() == 34327),
        "dissolved member must receive 34327 snapshot frame");
  }

  private static void verifyConcurrentDisbandSnapshot() throws Exception {
    var dir = java.nio.file.Files.createTempDirectory("guild-disband-concurrent-");
    var cfg = new org.jfzr.config.ServerConfig("127.0.0.1", 39138, 39136, 39135,
        dir.resolve("disband.db").toString(), dir.toString(),
        org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    try (var db = new org.jfzr.data.Database(cfg.databasePath())) {
      seedInvitationFixture(dir, db);
      commandSql(db, "INSERT INTO game_guild VALUES(702,'OtherGuild','',13,1,20,0,0,'','','',0)");
      commandSql(db, "INSERT INTO guild_member VALUES(11,701,'NORMAL','','',0,0,0)");
      commandSql(db, "INSERT INTO guild_member VALUES(13,702,'MASTER','','',0,0,0)");
      try (var ctx = new GameContext(cfg, db,
          org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()))) {
        var handler = new GuildHandler(ctx);
        var dao = new org.jfzr.data.dao.GuildDao(db);
        Session master = onlineSession(ctx, "master", 10);
        Session memberA = onlineSession(ctx, "memberA", 11);
        Session memberB = onlineSession(ctx, "memberB", 12);
        Session otherMaster = onlineSession(ctx, "otherMaster", 13);

        // Rejection paths: result=1 (outsider / wrong guild) and result=2 (non-master)
        disbandGuild(handler, memberB, "InviteDemo");
        require(disbandResult(drainFrames(memberB)) == 1L && drainFrames(master).isEmpty()
            && drainFrames(memberA).isEmpty(), "outsider disband must return 1 without broadcast");
        disbandGuild(handler, memberA, "InviteDemo");
        require(disbandResult(drainFrames(memberA)) == 2L && drainFrames(master).isEmpty()
            && drainFrames(memberB).isEmpty(), "non-master disband must return 2 without broadcast");
        disbandGuild(handler, master, "WrongGuild");
        require(disbandResult(drainFrames(master)) == 1L && drainFrames(memberA).isEmpty()
            && drainFrames(memberB).isEmpty(), "wrong guild disband must return 1 without broadcast");

        // Hold SQLite WriteTxn while disbandGuild runs on another thread, then mutate membership
        var disbandStarted = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
          java.util.concurrent.Future<?> disbandTask;
          try (var lockConn = db.open(); var txn = new org.jfzr.feature.WriteTxn(lockConn)) {
            disbandTask = pool.submit(() -> {
              disbandStarted.countDown();
              disbandGuild(handler, master, "InviteDemo");
            });
            require(disbandStarted.await(5, TimeUnit.SECONDS), "disband worker started");
            Thread.sleep(150);
            try (var stmt = lockConn.createStatement()) {
              stmt.execute("UPDATE guild_member SET guild_id=702, grade='NORMAL' WHERE character_id=11");
              stmt.execute("INSERT INTO guild_member VALUES(12,701,'NORMAL','','',0,0,0)");
            }
            txn.commit();
          }
          disbandTask.get(5, TimeUnit.SECONDS);
        }

        var masterFrames = drainFrames(master);
        var memberAFrames = drainFrames(memberA);
        var memberBFrames = drainFrames(memberB);
        var otherFrames = drainFrames(otherMaster);
        require(disbandResult(masterFrames) == 0L, "master must receive 12395 Result=0");
        requireDissolvedMemberFrames(masterFrames, "InviteDemo", "Inviter");
        requireDissolvedMemberFrames(memberBFrames, "InviteDemo", "Accepter");
        require(memberAFrames.isEmpty(),
            "departed/transferred member A must receive 0 frames from dissolved guild");
        require(otherFrames.isEmpty(), "unrelated guild master must receive 0 frames");
        require(dao.current(10) == null && dao.current(12) == null,
            "dissolved guild members must have no guild");
        require(dao.current(11) != null && dao.current(11).oid() == 702L,
            "transferred member A must remain in OtherGuild");
        System.out.println("PASS guild disband 40135 concurrent WriteTxn authoritative member snapshot");
      }
    }
  }

  private static org.jfzr.data.dao.GuildDao.Member findMember(
      org.jfzr.data.dao.GuildDao store, long guildOid, long characterId) {
    return store.members(guildOid).stream()
        .filter(member -> member.character() == characterId)
        .findFirst()
        .orElse(null);
  }

  private static String memberField(
      org.jfzr.data.Database db, long characterId, String column) throws Exception {
    try (var connection = db.open();
        var query = connection.prepareStatement(
            "SELECT " + column + " FROM guild_member WHERE character_id=?")) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static void verifySoftDeletedNameShadowingDao() throws Exception {
    var directory = java.nio.file.Files.createTempDirectory("guild-soft-delete-dao-");
    try (var db = new org.jfzr.data.Database(directory.resolve("shadow.db").toString())) {
      seedGovernance(db);
      commandSql(db, "UPDATE game_guild SET capacity=20 WHERE id=1");
      commandSql(db, "INSERT INTO game_character(id,name,level,class_id,delete_at) VALUES"
          + "(5,'Hero',99,1,'2026-12-31T00:00:00'),(50,'Hero',99,1,NULL),"
          + "(6,'SharedMember',99,1,'2026-12-31T00:00:00'),(60,'SharedMember',99,1,NULL),"
          + "(7,'Heir',99,1,'2026-12-31T00:00:00'),(70,'Heir',99,1,NULL),"
          + "(8,'OnlyDeleted',99,1,'2026-12-31T00:00:00')");
      commandSql(db, "INSERT INTO guild_member VALUES"
          + "(5,2,'NORMAL','OldTitle','',0,0,0),"
          + "(6,1,'NORMAL','','',0,0,0),(60,1,'NORMAL','','',0,0,0),"
          + "(7,1,'NORMAL','','',0,0,0),(70,1,'NORMAL','','',0,0,0),"
          + "(8,1,'NORMAL','','',0,0,0)");
      var store = new org.jfzr.data.dao.GuildDao(db);

      var invited = store.invite(10, "Practice", "Owner", "Hero");
      require(invited.result() == 0 && invited.changed() && invited.target() == 50L
          && invitationCount(db, 1, 50) == 1 && invitationCount(db, 1, 5) == 0,
          "invite must target active character rather than soft-deleted namesake");

      require(store.character("Hero") == 50L, "character(name) must resolve active character");
      var guildlessLabels = store.floatingLabels(java.util.List.of("Hero"));
      require(guildlessLabels.size() == 1 && "".equals(guildlessLabels.getFirst().guild())
          && "".equals(guildlessLabels.getFirst().nickname()),
          "floatingLabels must return empty guild/title for guildless active character");
      commandSql(db, "INSERT INTO guild_member VALUES(50,1,'NORMAL','ActiveTitle','',0,0,0)");
      var activeLabels = store.floatingLabels(java.util.List.of("Hero"));
      require(activeLabels.size() == 1 && "Practice".equals(activeLabels.getFirst().guild())
          && "ActiveTitle".equals(activeLabels.getFirst().nickname()),
          "floatingLabels must return active character guild and title");

      var memoEdit = store.edit(10, "Practice", "SharedMember", "memo", "ActiveMemo", "");
      require(memoEdit.result() == 0 && memoEdit.changed() && memoEdit.target() == 60L
          && "ActiveMemo".equals(findMember(store, 1, 60).memo())
          && findMember(store, 1, 6) == null
          && "".equals(memberField(db, 6, "memo")),
          "memo edit must update only active member");
      var gradeEdit = store.edit(10, "Practice", "SharedMember", "grade", "MANAGER", "ActiveOfficer");
      require(gradeEdit.result() == 0 && gradeEdit.changed() && gradeEdit.target() == 60L
          && "MANAGER".equals(findMember(store, 1, 60).grade())
          && findMember(store, 1, 6) == null
          && "NORMAL".equals(memberField(db, 6, "grade")),
          "grade edit must update only active member");

      var kicked = store.kick(10, "Practice", "SharedMember");
      require(kicked.result() == 0 && kicked.changed() && kicked.target() == 60L
          && store.current(60) == null && store.current(6) != null,
          "kick must remove only active member");

      var delegated = store.delegate(10, "Practice", "Owner", "Heir");
      require(delegated.result() == 0 && delegated.changed() && delegated.target() == 70L
          && store.current(70).master() == 70L,
          "delegate must promote active member");
      var deletedOnlyDelegate = store.delegate(70, "Practice", "Heir", "OnlyDeleted");
      require(deletedOnlyDelegate.result() == 1 && !deletedOnlyDelegate.changed()
          && store.current(70).master() == 70L,
          "delegate to soft-deleted-only member must be rejected");
      System.out.println("PASS guild soft-deleted name shadowing DAO: invite, labels, edit, kick and delegate");
    }
  }

  private static void verifySoftDeletedNameShadowingReplyForwarding() throws Exception {
    var dir = java.nio.file.Files.createTempDirectory("guild-soft-delete-reply-");
    var cfg = new org.jfzr.config.ServerConfig("127.0.0.1", 39138, 39136, 39135, dir.resolve("t.db").toString(),
        dir.toString(), org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    try (var db = new org.jfzr.data.Database(cfg.databasePath())) {
      seedInvitationFixture(dir, db);
      commandSql(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,delete_at) VALUES"
          + "(4,1,4,'ShadowInviter',1,99,0,100,'2026-12-31T00:00:00'),"
          + "(5,1,5,'GhostInviter',1,99,0,100,'2026-12-31T00:00:00'),"
          + "(20,1,6,'ShadowInviter',1,99,0,100,NULL),"
          + "(21,1,7,'ShadowAccepter',1,99,0,100,NULL),"
          + "(22,1,8,'ShadowRejecter',1,99,0,100,NULL),"
          + "(23,1,9,'DirectAccepter',1,99,0,100,NULL),"
          + "(25,1,10,'GhostInvitee',1,99,0,100,NULL),"
          + "(26,1,11,'GhostInviter',1,99,0,100,NULL)");
      commandSql(db, "INSERT INTO game_guild VALUES(702,'ShadowGuild','',20,1,20,0,0,'','','',0)");
      commandSql(db, "INSERT INTO guild_member VALUES(20,702,'MASTER','','',0,0,0),(5,701,'MANAGER','','',0,0,0)");
      commandSql(db, "INSERT INTO guild_invitation VALUES(701,25,5,0),(702,21,20,0),(702,22,20,0),(702,23,20,0)");
      try (var ctx = new GameContext(cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()))) {
        var handler = new GuildHandler(ctx);
        var dao = new org.jfzr.data.dao.GuildDao(db);

        var directAccept = dao.acceptInvite(23, "ShadowGuild", 702L, "ShadowInviter", 20L, "DirectAccepter", true);
        require(directAccept.result() == 0 && directAccept.changed() && directAccept.target() == 20L,
            "acceptInvite must return validated active inviterId");

        Session activeInviter = onlineSession(ctx, "active-inviter", 20);
        Session accepter = onlineSession(ctx, "shadow-accepter", 21);
        Session rejecter = onlineSession(ctx, "shadow-rejecter", 22);
        Session ghostInvitee = onlineSession(ctx, "ghost-invitee", 25);
        Session activeNamesake = onlineSession(ctx, "ghost-namesake", 26);

        answerInvite(handler, accepter, "ShadowGuild", 702L, "ShadowInviter", 20L, "ShadowAccepter", 7L);
        require(replyResult(drainFrames(accepter)) == 0L && replyResult(drainFrames(activeInviter)) == 0L,
            "accept 2091 must forward to active inviter despite soft-deleted namesake");
        answerInvite(handler, rejecter, "ShadowGuild", 702L, "ShadowInviter", 20L, "ShadowRejecter", 8L);
        require(replyResult(drainFrames(rejecter)) == 8L && replyResult(drainFrames(activeInviter)) == 8L,
            "reject 2091 must forward to active inviter despite soft-deleted namesake");

        answerInvite(handler, ghostInvitee, "InviteDemo", 701L, "GhostInviter", 5L, "GhostInvitee", 8L);
        require(replyResult(drainFrames(ghostInvitee)) == 5L && drainFrames(activeNamesake).isEmpty(),
            "soft-deleted inviter reply must reject stale invite and not leak 2091 to newer active namesake");
        System.out.println("PASS guild soft-deleted name shadowing 2091 forwarding: active routed, ghost isolated");
      }
    }
  }

  private static void inviteMember(
      GuildHandler handler, Session session, String guild, String inviter, String invitee) {
    byte[] encoded = org.jfzr.protocol.GuildCodec.encode(
        5767, GuildSync.m("GuildId", guild, "InviterId", inviter, "InviteeId", invitee));
    require(handler.handle(session, 5767, java.util.Arrays.copyOf(encoded, encoded.length + 3)),
        "handled 5767");
  }

  private static void requestApplicants(GuildHandler handler, Session session, String guild) {
    byte[] encoded = org.jfzr.protocol.GuildCodec.encode(41007, GuildSync.m("GuildId", guild));
    require(handler.handle(session, 41007, java.util.Arrays.copyOf(encoded, encoded.length + 3)),
        "handled 41007");
  }

  private static void submitApplication(
      GuildHandler handler, Session session, long oidGuild, String guild, String memo) {
    byte[] encoded = org.jfzr.protocol.GuildCodec.encode(
        38596, GuildSync.m("OidGuild", oidGuild, "TargetGuildID", guild, "Memo", memo));
    require(handler.handle(session, 38596, java.util.Arrays.copyOf(encoded, encoded.length + 3)),
        "handled 38596");
  }

  private static long packetResult(java.util.List<org.jfzr.protocol.Packet> packets, int opcode) {
    var reply = packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElseThrow();
    return ((Number) org.jfzr.protocol.GuildCodec.decode(opcode, reply.body()).values().get("Result"))
        .longValue();
  }

  private static java.util.List<?> applicantList(
      java.util.List<org.jfzr.protocol.Packet> packets) {
    var reply = packets.stream().filter(p -> p.opcode() == 48053).findFirst().orElseThrow();
    return (java.util.List<?>)
        org.jfzr.protocol.GuildCodec.decode(48053, reply.body()).values().get("ApplicantList");
  }

  private static void updateRecruitMask(
      org.jfzr.data.dao.P12WaveStateDao waveDao, int masterId, int mask) {
    var ov = new java.util.LinkedHashMap<String, Object>();
    byte[] body = org.jfzr.pvp.GuildExpeditionService.encodeUpdateAuthorityRequest(
        java.util.Map.of(org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_RECRUIT, mask));
    org.jfzr.pvp.GuildExpeditionService.handlePacket(
        waveDao,
        masterId,
        null,
        new org.jfzr.protocol.Packet(
            org.jfzr.pvp.GuildExpeditionService.OP_GUILD_UPDATE_AUTH, body),
        ov);
    require(Integer.valueOf(0).equals(ov.get("Result")), "0xCA1A RECRUIT update must succeed");
  }

  private static void verifyRecruitAuthorityMatrix() throws Exception {
    var dir = java.nio.file.Files.createTempDirectory("guild-recruit-auth-");
    var cfg = new org.jfzr.config.ServerConfig("127.0.0.1", 39138, 39136, 39135,
        dir.resolve("t.db").toString(), dir.toString(),
        org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    try (var db = new org.jfzr.data.Database(cfg.databasePath())) {
      seedInvitationFixture(dir, db);
      commandSql(db, "DROP TABLE guild_application");
      commandSql(db, "CREATE TABLE guild_application("
          + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
          + "memo TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, "
          + "PRIMARY KEY(guild_id, character_id))");
      commandSql(db, "DROP TABLE guild_invitation");
      commandSql(db, "CREATE TABLE guild_invitation("
          + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
          + "inviter_id INTEGER NOT NULL, created_at INTEGER NOT NULL, "
          + "PRIMARY KEY(guild_id, character_id))");
      commandSql(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES"
          + "(20,1,4,'RecruitMgr',1,99,0,100),(21,1,5,'RecruitNorm',1,99,0,100),"
          + "(22,1,6,'DeadMgr',1,99,0,100),(31,1,7,'InviteeOne',1,99,0,100),"
          + "(32,1,8,'InviteeTwo',1,99,0,100),(33,1,9,'ApplicantOne',1,99,0,100),"
          + "(34,1,10,'ApplicantTwo',1,99,0,100)");
      commandSql(db, "UPDATE game_character SET delete_at=1000 WHERE id=22");
      commandSql(db, "INSERT INTO guild_member VALUES"
          + "(20,701,'MANAGER','','',0,0,0),(21,701,'NORMAL','','',0,0,0),"
          + "(22,701,'MANAGER','','',0,0,0)");
      commandSql(db, "INSERT OR REPLACE INTO guild_rule VALUES('MaxApplicantCount','30','test')");
      commandSql(db, "INSERT INTO guild_application VALUES(701,33,'Join me',0)");
      try (var ctx = new GameContext(cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()))) {
        var handler = new GuildHandler(ctx);
        var dao = new org.jfzr.data.dao.GuildDao(db);
        var waveDao = new org.jfzr.data.dao.P12WaveStateDao(db);

        Session master = onlineSession(ctx, "auth-master", 10);
        Session manager = onlineSession(ctx, "auth-manager", 20);
        Session normal = onlineSession(ctx, "auth-normal", 21);
        Session invitee1 = onlineSession(ctx, "auth-invitee1", 31);
        Session invitee2 = onlineSession(ctx, "auth-invitee2", 32);
        Session applicant1 = onlineSession(ctx, "auth-app1", 33);
        Session applicant2 = onlineSession(ctx, "auth-app2", 34);

        // 1. Default fallback without guild_management_authority table/row: MASTER & MANAGER allowed, NORMAL denied
        require(dao.hasAuthority(701L, 10L, org.jfzr.data.dao.GuildDao.AUTH_KEY_RECRUIT, true),
            "default MASTER has RECRUIT");
        require(dao.hasAuthority(701L, 20L, org.jfzr.data.dao.GuildDao.AUTH_KEY_RECRUIT, true),
            "default MANAGER has RECRUIT");
        require(!dao.hasAuthority(701L, 21L, org.jfzr.data.dao.GuildDao.AUTH_KEY_RECRUIT, true),
            "default NORMAL lacks RECRUIT");
        require(!dao.hasAuthority(701L, 999L, org.jfzr.data.dao.GuildDao.AUTH_KEY_RECRUIT, true),
            "non-member lacks RECRUIT");
        require(dao.authorizedMemberIds(701L, org.jfzr.data.dao.GuildDao.AUTH_KEY_RECRUIT, true)
            .equals(java.util.Set.of(10L, 20L)),
            "default authorizedMemberIds includes alive MASTER & MANAGER only");

        inviteMember(handler, manager, "InviteDemo", "RecruitMgr", "InviteeOne");
        require(packetResult(drainFrames(manager), 14307) == 0L
            && packetResult(drainFrames(invitee1), 14307) == 0L,
            "default MANAGER invite succeeds and forwards 14307");
        inviteMember(handler, normal, "InviteDemo", "RecruitNorm", "InviteeTwo");
        require(packetResult(drainFrames(normal), 14307) == 5L && drainFrames(invitee2).isEmpty(),
            "default NORMAL invite denied without forwarding");
        requestApplicants(handler, manager, "InviteDemo");
        var defMgrApps = drainFrames(manager);
        require(packetResult(defMgrApps, 48053) == 0L && applicantList(defMgrApps).size() == 1,
            "default MANAGER fetches applicants");
        requestApplicants(handler, normal, "InviteDemo");
        var defNormApps = drainFrames(normal);
        require(packetResult(defNormApps, 48053) == 1L && applicantList(defNormApps).isEmpty(),
            "default NORMAL denied applicants");

        // 2. 0xCA1A revokes MANAGER RECRUIT (MASTER-only mask = 1)
        updateRecruitMask(waveDao, 10, org.jfzr.data.dao.GuildDao.AUTH_MASK_MASTER);
        require(!dao.hasAuthority(701L, 20L, org.jfzr.data.dao.GuildDao.AUTH_KEY_RECRUIT, true)
            && dao.authorizedMemberIds(701L, org.jfzr.data.dao.GuildDao.AUTH_KEY_RECRUIT, true)
                .equals(java.util.Set.of(10L)),
            "revoked MANAGER removed from RECRUIT authority");

        inviteMember(handler, manager, "InviteDemo", "RecruitMgr", "InviteeTwo");
        require(packetResult(drainFrames(manager), 14307) == 5L && drainFrames(invitee2).isEmpty(),
            "revoked MANAGER 5767 invite denied");
        var mgrDaoInvite = dao.invite(20L, "InviteDemo", "RecruitMgr", "InviteeTwo");
        require(mgrDaoInvite.result() == 5 && !mgrDaoInvite.changed(),
            "revoked MANAGER DAO invite returns result=5 changed=false");

        // Pending invite from revoked MANAGER fails 30322 re-check and is deleted
        answerInvite(handler, invitee1, "InviteDemo", 701L, "RecruitMgr", 20L, "InviteeOne", 7L);
        require(packetResult(drainFrames(invitee1), 2091) == 5L && drainFrames(manager).isEmpty()
            && dao.current(31L) == null && guildCount(db, "guild_invitation", 701) == 0,
            "revoked MANAGER pending invite rejected with Result=5 and cleaned up");

        requestApplicants(handler, manager, "InviteDemo");
        var revMgrApps = drainFrames(manager);
        require(packetResult(revMgrApps, 48053) == 1L && applicantList(revMgrApps).isEmpty(),
            "revoked MANAGER 41007 returns Result=1 and empty ApplicantList");
        requestApplicants(handler, master, "InviteDemo");
        var masterApps = drainFrames(master);
        require(packetResult(masterApps, 48053) == 0L && applicantList(masterApps).size() == 1,
            "MASTER still allowed 41007 under MASTER-only mask");

        drainFrames(master);
        drainFrames(manager);
        drainFrames(normal);
        cancelApplication(handler, applicant1, "InviteDemo", 701L);
        var cancelApp1 = drainFrames(applicant1);
        var cancelMaster = drainFrames(master);
        var cancelManager = drainFrames(manager);
        var cancelNormal = drainFrames(normal);
        require(cancelResult(cancelApp1) == 0L, "applicant1 cancel must return 0");
        require(packetResult(cancelMaster, 48053) == 0L, "MASTER must receive 48053 on cancel");
        require(cancelManager.isEmpty(), "revoked MANAGER must not receive 48053 on cancel");
        require(cancelNormal.isEmpty(),
            "NORMAL must not receive 48053 on cancel, got opcodes="
                + cancelNormal.stream().map(org.jfzr.protocol.Packet::opcode).toList());

        // 3. 0xCA1A grants NORMAL RECRUIT (MASTER | NORMAL = 5)
        updateRecruitMask(waveDao, 10,
            org.jfzr.data.dao.GuildDao.AUTH_MASK_MASTER | org.jfzr.data.dao.GuildDao.AUTH_MASK_NORMAL);
        require(dao.hasAuthority(701L, 21L, org.jfzr.data.dao.GuildDao.AUTH_KEY_RECRUIT, true)
            && !dao.hasAuthority(701L, 20L, org.jfzr.data.dao.GuildDao.AUTH_KEY_RECRUIT, true)
            && dao.authorizedMemberIds(701L, org.jfzr.data.dao.GuildDao.AUTH_KEY_RECRUIT, true)
                .equals(java.util.Set.of(10L, 21L)),
            "NORMAL granted RECRUIT while revoked MANAGER stays excluded");

        inviteMember(handler, normal, "InviteDemo", "RecruitNorm", "InviteeTwo");
        require(packetResult(drainFrames(normal), 14307) == 0L
            && packetResult(drainFrames(invitee2), 14307) == 0L,
            "granted NORMAL 5767 invite succeeds and forwards 14307");
        answerInvite(handler, invitee2, "InviteDemo", 701L, "RecruitNorm", 21L, "InviteeTwo", 7L);
        require(packetResult(drainFrames(invitee2), 2091) == 0L
            && packetResult(drainFrames(normal), 2091) == 0L
            && dao.current(32L) != null && dao.current(32L).oid() == 701L,
            "invitee accepts granted NORMAL invite and joins guild");
        drainFrames(master);
        drainFrames(manager);
        drainFrames(normal);

        submitApplication(handler, applicant2, 701L, "InviteDemo", "Hello");
        require(packetResult(drainFrames(applicant2), 59755) == 0L, "applicant2 submit succeeds");
        var normPush = drainFrames(normal);
        var masterPush = drainFrames(master);
        require(packetResult(normPush, 48053) == 0L && applicantList(normPush).size() == 1
            && packetResult(masterPush, 48053) == 0L && applicantList(masterPush).size() == 1
            && drainFrames(manager).isEmpty(),
            "apply notify pushes 48053 to MASTER and granted NORMAL, not revoked MANAGER");

        requestApplicants(handler, normal, "InviteDemo");
        var grantedNormApps = drainFrames(normal);
        require(packetResult(grantedNormApps, 48053) == 0L && applicantList(grantedNormApps).size() == 1,
            "granted NORMAL 41007 returns Result=0 and non-empty ApplicantList");

        cancelApplication(handler, applicant2, "InviteDemo", 701L);
        require(cancelResult(drainFrames(applicant2)) == 0L
            && packetResult(drainFrames(master), 48053) == 0L
            && packetResult(drainFrames(normal), 48053) == 0L
            && drainFrames(manager).isEmpty(),
            "cancel notify pushes 48053 to MASTER and granted NORMAL, not revoked MANAGER");

        // MASTER remains allowed on invite under MASTER | NORMAL mask
        inviteMember(handler, master, "InviteDemo", "Inviter", "InviteeOne");
        require(packetResult(drainFrames(master), 14307) == 0L
            && packetResult(drainFrames(invitee1), 14307) == 0L,
            "MASTER remains allowed to invite under any RECRUIT mask");

        System.out.println("PASS guild RECRUIT authority matrix: fallback, MANAGER revoke, NORMAL grant & stale invite cleanup");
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
    governanceFixture("invite-revocation");
    verifyInvitationReplyBroadcast();
    verifyCancelApplicationValidationAndNotify();
    verifyAttendanceBusinessDay();
    verifyConcurrentDisbandSnapshot();
    verifySoftDeletedNameShadowingDao();
    verifySoftDeletedNameShadowingReplyForwarding();
    verifyRecruitAuthorityMatrix();
    System.out.println("PASS ZenithGuildStageRegression: absent, selecting, 200 ordered transitions");
  }
}

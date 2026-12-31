// 【模块职责】沿已有PhaseB普通入口回归角色栏、衣柜可见性、公会解散及任务恢复。
// 【上下游】全新隔离SQLite、真实GameContext和EmbeddedChannel；原生消息独立回读。
// 【不变量】仅合成角色与数据；不改变归属条件、事务、原始顺序及业务回执。
// 【复核】旧新执行本入口和已有PhaseB模式；不称原游戏或完整TCP。
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestStateNativeCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

final class PhaseBOrdinaryBusinessViews {
  private PhaseBOrdinaryBusinessViews() {}

  static void rosterAndWardrobe(GameContext context, Database database) throws Exception {
    seedRoles(database);
    var characters = context.characters();
    var expected = List.of(1L, 3L, 2L);
    require(ids(characters.listByAccount(1)).equals(expected), "account roster slot order");
    require(ids(characters.listByLogin("b2user")).equals(expected), "login roster same owner and order");
    require(ids(characters.listByAccount(2)).equals(List.of(4L)), "other account isolated");
    require(ids(characters.listByLogin("owned-other-roster")).equals(List.of(4L)), "other login isolated");
    require(characters.listByAccount(99).isEmpty() && characters.listByLogin("absent").isEmpty(),
        "absent owner roster");
    var chosen = characters.findByLoginAndName("b2user", "OwnedMiddleRole");
    require(chosen != null && chosen.id() == 3 && chosen.slot() == 1
        && chosen.partHash()[0] == 1234 && chosen.partColor()[0] == 25, "same appearance projection");
    seedWorn(database);
    verifyVisibility(database);
    System.out.println("PASS ordinary roster ordering, isolated owner, appearance and atomic wardrobe visibility");
  }

  private static List<Long> ids(List<CharacterDao.Character> records) {
    return records.stream().map(CharacterDao.Character::id).toList();
  }

  private static void seedRoles(Database database) throws Exception {
    sql(database, "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
        + " VALUES(2,'owned-other-roster','synthetic-unused',0,0)",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
            + " VALUES(2,1,3,'OwnedLaterRole',1,60,0,10),"
            + "(3,1,1,'OwnedMiddleRole',1,60,0,10),(4,2,0,'OwnedOtherRole',1,60,0,10)",
        "UPDATE game_character SET part_head=1234,color_head=25 WHERE id=3",
        "UPDATE game_character SET level=60 WHERE id=1");
  }

  private static void seedWorn(Database database) throws Exception {
    sql(database,
        "INSERT INTO ItemInfo(row_id,Id,Grade,InventoryTab,EquipInfo_EquipPart,EquipInfo_EquipCategory,"
            + "EquipInfo_LimitLevel) VALUES(5842,'OwnedHead','OWNED_GRADE','AVATAR_TAB','HEAD',"
            + "'OWNED_WARDROBE','(1,99)')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_row_id,"
            + "item_id,tab,equipped,stack_count) VALUES(5843,1,0,-1,5843,5842,'OwnedHead',4,1,1)",
        "INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(1,1,1,5843)");
  }

  private static Map<Integer, Map<Integer, Boolean>> wardrobe(boolean visible) {
    var groups = new LinkedHashMap<Integer, Map<Integer, Boolean>>();
    groups.put(1, Map.of(1, visible));
    groups.put(2, Map.of(0, !visible));
    return groups;
  }

  private static void verifyVisibility(Database database) throws Exception {
    Phase3Gear.visibility(database, 1, wardrobe(false));
    require(visibility(database).equals(List.of("1:1:0", "2:0:1", "worn:0")), "initial wardrobe");
    sql(database, "CREATE TRIGGER fixture_visibility_fault BEFORE UPDATE ON p4_avatar_visibility"
        + " WHEN NEW.tab=2 BEGIN SELECT RAISE(IGNORE); END");
    try {
      Phase3Gear.visibility(database, 1, wardrobe(true));
      throw new AssertionError("late owned visibility write was accepted");
    } catch (IllegalArgumentException failure) {
      require("No owned character".equals(failure.getMessage()), "late visibility failure reason");
    } finally {
      sql(database, "DROP TRIGGER fixture_visibility_fault");
    }
    require(visibility(database).equals(List.of("1:1:0", "2:0:1", "worn:0")), "late fault rolled back both tabs");
    Phase3Gear.visibility(database, 1, wardrobe(true));
    require(visibility(database).equals(List.of("1:1:1", "2:0:0", "worn:1")), "normal retry both projections");
    require(count(database, "SELECT count(*) FROM p4_avatar_visibility WHERE character_id<>1") == 0,
        "another role unchanged");
  }

  private static List<String> visibility(Database database) throws Exception {
    var values = new ArrayList<String>();
    try (var connection = database.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery("""
            SELECT tab,slot,visible FROM p4_avatar_visibility
            WHERE character_id=1 ORDER BY tab,slot
            """)) {
      while (rows.next()) {
        values.add(rows.getInt(1) + ":" + rows.getInt(2) + ":" + rows.getInt(3));
      }
    }
    values.add("worn:" + count(database, "SELECT visible FROM p3_worn WHERE character_id=1 AND slot=1"));
    return values;
  }

  static void guild(GameContext context, GameHandler handler, Session master,
      EmbeddedChannel channel, Database database) throws Exception {
    seedRoles(database);
    PhaseBStageReplayRegression.copyStaticTables(database,
        List.of("guild_application", "guild_invitation"), false);
    seedGuilds(database);
    context.sessions().add(master);
    Session member = peer(context, 3, "owned-guild-member", 3L);
    Session unrelated = peer(context, 4, "owned-other-roster", 2L);
    try {
      drain(channel);
      disband(handler, master);
      checkGuildExit(drain(channel), true);
      checkGuildExit(drain((EmbeddedChannel) member.channel()), false);
      require(drain((EmbeddedChannel) unrelated.channel()).isEmpty(), "unrelated guild received no disband");
      require(count(database, "SELECT count(*) FROM game_guild WHERE id=723") == 0, "disband persisted");
      require(count(database, "SELECT count(*) FROM guild_member WHERE guild_id=723") == 0, "members deleted");
      require(count(database, "SELECT count(*) FROM guild_member WHERE guild_id=724") == 1, "other guild retained");
      disband(handler, master);
      var repeat = drain(channel);
      require(result(repeat) == 1 && repeat.stream().noneMatch(packet -> packet.opcode() == 17472),
          "repeated request no member notification");
      System.out.println("PASS ordinary guild disband and indexed member snapshots, " +
          "unrelated and repeated controls");
    } finally {
      closePeer(context, member);
      closePeer(context, unrelated);
      context.sessions().remove(master);
    }
  }

  private static void seedGuilds(Database database) throws Exception {
    sql(database, "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
        + " VALUES(3,'owned-guild-member','synthetic-unused',0,0)",
        "INSERT INTO account_login_profile(account_id) VALUES(3)",
        "UPDATE game_character SET account_id=3,slot_index=0 WHERE id=3",
        "INSERT INTO game_guild(id,guild_id,master_character_id,capacity)"
        + " VALUES(723,'OwnedDisband',1,20),(724,'OwnedOtherGuild',4,20)",
        "INSERT INTO guild_member(character_id,guild_id,grade,joined_at)"
            + " VALUES(1,723,'MASTER',0),(3,723,'NORMAL',0),(4,724,'MASTER',0)");
  }

  private static Session peer(GameContext context, int id, String login, long account) {
    var session = new Session("owned-business-peer-" + id, new EmbeddedChannel(), Stage.GAME);
    session.account(login);
    session.accountId(account);
    session.playerSerial(1100 + id);
    session.selectCharacter(context.characters().findById(id));
    context.sessions().add(session);
    return session;
  }

  private static void closePeer(GameContext context, Session peer) {
    context.sessions().remove(peer);
    ((EmbeddedChannel) peer.channel()).finishAndReleaseAll();
  }

  private static void disband(GameHandler handler, Session owner) {
    byte[] body = GuildCodec.encode(40135, Map.of("GuildId", "OwnedDisband"));
    handler.onPacket(owner, new Packet(40135, Arrays.copyOf(body, body.length + 3)));
  }

  private static long result(List<Packet> packets) {
    var result = packets.stream().filter(packet -> packet.opcode() == 12395).toList();
    require(result.size() == 1, "one disband reply");
    var values = GuildCodec.decode(12395, result.getFirst().body()).values();
    return ((Number) values.get("Result")).longValue();
  }

  private static void checkGuildExit(List<Packet> packets, boolean owner) {
    if (owner) {
      require(result(packets) == 0, "successful owner result");
    }
    var ops = packets.stream().map(Packet::opcode).toList();
    require(ops.stream().filter(op -> op == 17472).count() == 1
        && ops.stream().filter(op -> op == 21060).count() == 1
        && ops.indexOf(17472) < ops.indexOf(21060), "removed before refreshed guild snapshot");
  }

  static void quests(GameContext context, Session selected, EmbeddedChannel channel,
      Database database) throws Exception {
    PhaseBStageReplayRegression.copyStaticTables(database,
        List.of("NpcCondition", "quest_category_zh", "character_quest_counter",
            "AdditionalNpcPopInfosType", "AdditionalNpcPopInfo", "PopGroupInfo"), false);
    seedQuests(database);
    selected.currentStage("Ep01Village01");
    selected.villageEntry(true);
    var sync = new QuestSync(context);
    drain(channel);
    sync.publishCommittedQuestChanges(selected, 1, Set.of("OwnedReady", "OwnedPending"));
    var frames = drain(channel);
    verifyRestoredFrames(frames);
    verifyNotice(sync, context, selected, channel, database);
    System.out.println("PASS ordinary restored quest branches and persisted notice edit/rejection");
  }

  private static void seedQuests(Database database) throws Exception {
    try (var connection = database.open()) {
      insertQuest(connection, 8401, "OwnedPromotion", "COMPLETABLE",
          "<item><CompleteReward><ChangeClass type=\"wstring\" value=\"OwnedClass\"/></CompleteReward></item>");
      insertQuest(connection, 8402, "Ep01Stage02_002", "COMPLETABLE", "<item/>");
      insertQuest(connection, 8403, "OwnedReady", "COMPLETABLE", "<item/>");
      insertQuest(connection, 8404, "OwnedNotMember", "COMPLETABLE", "<item/>");
      insertQuest(connection, 8405, "OwnedMissingRule", "COMPLETABLE", null);
      insertQuest(connection, 8406, "OwnedPending", "ACCEPTED", pendingRule());
      try (var statement = connection.createStatement()) {
        statement.execute("INSERT INTO NpcCondition(row_id,Type,Key,Value,ApprovedStages,_parent_table,"
            + "_parent_row_id,_ordinal) VALUES(8406,'ID','OwnedPendingNpc','3','Ep01Stage01','Quest','8406','0')");
        statement.execute("INSERT INTO character_quest_objective VALUES"
            + "(1,'OwnedPending','ID','OwnedPendingNpc',3,3,'Ep01Stage01')");
        statement.execute("INSERT INTO Quest(row_id,Id,Category,src_file)"
            + " VALUES(8407,'OwnedNoticeMain','MAIN','owned.xml'),(8408,'OwnedNoticeSide','SIDE','owned.xml')");
      }
    }
  }

  private static String pendingRule() {
    return """
        <item><StageIds type="array"><item type="wstring" value="Ep01Stage01"/></StageIds>
          <CompleteCondition><NpcConditions type="array">
            <item type="Apple::StaticDatabase::Quest::Condition::NpcCondition">
              <Type type="NpcConditionType" value="ID"/><Key type="wstring" value="OwnedPendingNpc"/>
              <Value type="uint32" value="3"/>
              <ApprovedStages type="array"><item type="wstring" value="Ep01Stage01"/></ApprovedStages>
            </item>
          </NpcConditions></CompleteCondition></item>
        """;
  }

  private static void insertQuest(Connection connection, int row, String name, String state,
      String definition) throws Exception {
    try (var quest = connection.prepareStatement(
        "INSERT INTO Quest(row_id,Id,Category,StageIds,src_file) VALUES(?,?,'SIDE','Ep01Stage01','owned.xml')");
        var active = connection.prepareStatement(
            "INSERT INTO character_quest(character_id,quest_id,state,state_num,source) VALUES(1,?,?,?,'fixture')");
        var rule = connection.prepareStatement(
            "INSERT INTO quest_rule_definition VALUES(?,'SIDE',1,?,'owned.xml')")) {
      quest.setInt(1, row);
      quest.setString(2, name);
      quest.executeUpdate();
      active.setString(1, name);
      active.setString(2, state);
      active.setInt(3, "ACCEPTED".equals(state) ? 3 : 1);
      active.executeUpdate();
      if (definition != null) {
        rule.setString(1, name);
        rule.setString(2, definition);
        rule.executeUpdate();
      }
    }
  }

  private static void verifyRestoredFrames(List<Packet> packets) {
    var received = packets.stream().filter(packet -> packet.opcode() == 59898)
        .map(PhaseBOrdinaryBusinessViews::questState).sorted().toList();
    require(received.equals(List.of("Ep01Stage02_002:1", "OwnedPromotion:1", "OwnedPromotion:3", "OwnedReady:1")),
        "exact four restored notifications: " + received);
    require(packets.stream().filter(packet -> packet.opcode() == 2862).count() == 1,
        "one accepted member roster; no nonmember or missing-rule frame");
  }

  private static String questState(Packet packet) {
    var values = QuestStateNativeCodec.decode(packet.opcode(), packet.body()).values();
    var list = (List<?>) values.get("ChangedQuests");
    require(list.size() == 1, "one changed quest per notification");
    var fields = (Map<?, ?>) ((Map<?, ?>) list.getFirst()).get("Value");
    return fields.get("QuestId") + ":" + fields.get("State");
  }

  private static void verifyNotice(QuestSync sync, GameContext context, Session session,
      EmbeddedChannel channel, Database database) throws Exception {
    sync.updateNotice(session, notice(List.of("OwnedNoticeSide"), List.of()));
    require(context.quests().snapshot(1).notices().isEmpty() && drain(channel).isEmpty(),
        "inactive notice quest is rejected");
    sql(database, "INSERT INTO character_quest(character_id,quest_id,state,state_num,source)"
        + " VALUES(1,'OwnedNoticeSide','ACCEPTED',3,'fixture'),"
        + "(1,'OwnedNoticeMain','ACCEPTED',3,'fixture')");
    sync.updateNotice(session, notice(List.of("OwnedNoticeSide", "OwnedNoticeMain"), List.of()));
    require(context.quests().snapshot(1).notices().equals(List.of("OwnedNoticeSide")), "main notice excluded");
    require(drain(channel).stream().filter(packet -> packet.opcode() == 15742).count() == 1, "one notice reply");
    sync.updateNotice(session, notice(List.of("OwnedNoticeSide"), List.of()));
    require(drain(channel).isEmpty(), "unchanged notices no reply");
    sync.updateNotice(session, new byte[0]);
    require(context.quests().snapshot(1).notices().equals(List.of("OwnedNoticeSide"))
        && drain(channel).isEmpty(), "malformed edit unchanged");
    sync.updateNotice(session, notice(List.of(), List.of("OwnedNoticeSide")));
    require(context.quests().snapshot(1).notices().isEmpty(), "normal remove persisted");
  }

  private static byte[] notice(List<String> added, List<String> removed) {
    var writer = new PacketWriter();
    noticeEntries(writer, 23000, added);
    noticeEntries(writer, 58321, removed);
    return writer.toByteArray();
  }

  private static void noticeEntries(PacketWriter writer, int tag, List<String> ids) {
    writer.u16(tag).u16(14652).u32(ids.size());
    ids.forEach(id -> writer.bytes(RoleListBuilder.wstr(id)));
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    channel.runPendingTasks();
    var packets = new ArrayList<Packet>();
    for (Object output = channel.readOutbound(); output != null; output = channel.readOutbound()) {
      if (!(output instanceof ByteBuf buffer)) {
        continue;
      }
      try {
        appendFrames(buffer, packets);
      } finally {
        buffer.release();
      }
    }
    return packets;
  }

  private static void appendFrames(ByteBuf buffer, List<Packet> packets) {
    byte[] bytes = new byte[buffer.readableBytes()];
    buffer.readBytes(bytes);
    for (int offset = 0; offset < bytes.length; ) {
      require(bytes.length - offset >= 6, "complete normal frame header");
      int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
      require(length >= 6 && length <= bytes.length - offset, "complete normal frame");
      int opcode = (bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8);
      packets.add(new Packet(opcode, Arrays.copyOfRange(bytes, offset + 6, offset + length)));
      offset += length;
    }
  }

  private static void sql(Database database, String... commands) throws Exception {
    try (var connection = database.open();
        var statement = connection.createStatement()) {
      for (String command : commands) {
        statement.execute(command);
      }
    }
  }

  private static int count(Database database, String query) throws Exception {
    try (var connection = database.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      require(rows.next(), "expected fixture row");
      return rows.getInt(1);
    }
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}

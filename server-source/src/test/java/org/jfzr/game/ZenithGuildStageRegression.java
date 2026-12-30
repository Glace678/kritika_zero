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

  private static void codecFields() throws Exception {
    var fixtures = new java.util.LinkedHashMap<Integer, java.util.Map<String, Object>>();
    fixtures.put(38596, GuildSync.m("TargetGuildID", "Ordinary", "Memo", "owned memo", "OidGuild", 723L));
    fixtures.put(49769, GuildSync.m("TargetGuildID", "Ordinary"));
    fixtures.put(59755, GuildSync.m("Result", 1L, "OidGuild", 723L,
        "GuildId", "Ordinary", "BlockExpiration", 42L));
    fixtures.put(63803, GuildSync.m("GuildId", "Ordinary", "Result", 1L,
        "IsForTargetUser", 1, "IsNoviceGuild", 0));
    fixtures.put(10952, GuildSync.m("PlayerId", "Member", "IsNeedOtherPlayerInfo", 1));
    fixtures.put(14256, GuildSync.m("GuildId", "Ordinary", "OidTargetPlayer", 913L));
    fixtures.put(20878, GuildSync.m("Step", 2L, "MemoList", java.util.List.of()));
    fixtures.put(20947, GuildSync.m());
    fixtures.put(34327, GuildSync.m("Step", 3L, "MemberList", java.util.List.of()));
    fixtures.put(59635, GuildSync.m("GuildId", "Ordinary", "PlayerId", "Member"));
    fixtures.put(65315, GuildSync.m("SearchWord", "Practice", "SearchType", 1L, "AlignType", 2L,
        "MinimumLevel", 11, "MaximumLevel", 71));
    fixtures.put(4224, GuildSync.m("GuildId", "Ordinary", "Promotion", "owned texts"));
    fixtures.put(28561, GuildSync.m("GuildId", "Ordinary", "Title", "Notice", "Content", "Today"));
    fixtures.put(33600, GuildSync.m("GuildId", "Ordinary", "Result", 3L));
    fixtures.put(37745, GuildSync.m("Result", 4L, "BlockReason", "ordinary", "BlockExpiration", 42L));
    fixtures.put(41093, GuildSync.m("RequesterId", "Owner", "Result", 5L,
        "BlockReason", "", "BlockExpiration", 78L));
    fixtures.put(54617, GuildSync.m("GuildId", "Ordinary", "OidGuild", 723L));
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    for (var fixture : fixtures.entrySet()) {
      appendCodecReceipt(digest, fixture.getKey(), fixture.getValue());
    }
    System.out.printf("GUILD_FIELDS ordinary_cases=%d sha256=%s%n",
        fixtures.size(), java.util.HexFormat.of().formatHex(digest.digest()));
  }

  private static void appendCodecReceipt(java.security.MessageDigest digest, int index,
      java.util.Map<String, Object> fields) {
    var encoded = org.jfzr.protocol.GuildCodec.encode(index, fields);
    var decoded = org.jfzr.protocol.GuildCodec.decode(index, encoded).values();
    if (!java.util.Arrays.equals(encoded, org.jfzr.protocol.GuildCodec.encode(index, decoded))) {
      throw new AssertionError("ordinary guild fields changed during round trip " + index);
    }
    if (org.jfzr.protocol.GuildCodec.REQUESTS.contains(index)) {
      var body = java.util.Arrays.copyOf(encoded, encoded.length + 3);
      var request = org.jfzr.protocol.GuildCodec.request(index, body);
      if (!java.util.Arrays.equals(encoded, org.jfzr.protocol.GuildCodec.encode(index, request))) {
        throw new AssertionError("ordinary requested guild fields changed during round trip " + index);
      }
    }
    digest.update(java.nio.ByteBuffer.allocate(8).putInt(index).putInt(encoded.length).array());
    digest.update(encoded);
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && "--ordinary-governance".equals(args[0])) {
      GuildGovernanceRegression.run(args[1]);
      return;
    }
    codecFields();
    largeFieldMap();
    check(null, "");
    Session client = new Session("synthetic-scene", null, Stage.GAME);
    client.characterId(1);
    check(client, "");
    paired(client);
    System.out.println("PASS ZenithGuildStageRegression: absent, selecting, 200 ordered transitions");
  }
}

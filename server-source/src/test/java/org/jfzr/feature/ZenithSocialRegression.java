/* 【模块职责】回归真实好友、活动、养成和房间入口的正例、业务拒绝与跨表回滚。
 * 【上游入口与下游输出】仅创建临时合成 SQLite，调用 P12WaveRouter 并解码 S2C，输出断言汇总。
 * 【线程模型与不变量】并发用例复用单个 WAL；测试绝不打开已有角色库或向外部服务发送数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】将 jfzr.resourceRoot 指向只读 Resource 后执行本类 main。
 */

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterTutorialDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.TutorialProgressSync;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.social.community.FriendQueries;
import org.jfzr.social.community.SocialBody;

public final class ZenithSocialRegression {
  private static final long FIRST = 4294967353L;
  private static final long SECOND = 4294967371L;
  private static final String EFFECT = "DoubleSlash_Increase_Skill_Damage";
  private static final byte[] EMPTY = new byte[0];
  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;
  private final Session alice = actor(101, FIRST, "Alice");
  private final Session bob = actor(102, SECOND, "Bob");
  private final Session casey = actor(103, 1030L, "Casey");

  private ZenithSocialRegression(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection connection = db.open(); Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      statement.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      statement.execute("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      statement.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      statement.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      statement.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      statement.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(9001,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'RARE',0)");
      statement.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
          + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
          + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
          + " grade TEXT DEFAULT 'LOW', durability REAL NOT NULL DEFAULT 0,"
          + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
          + " tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT NOT NULL DEFAULT '')");
      statement.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,stack_count,tab) "
          + "VALUES(8,101,0,0,8,'sentinel',7,0)");
      statement.execute("INSERT INTO account(id,login) VALUES(4294967353,'Alice'),"
          + "(4294967371,'Bob'),(1030,'Casey')");
      statement.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(101,4294967353,0,'Wind',47),(102,4294967371,0,'Snow',33),"
          + "(103,1030,0,'Rain',59),(104,4294967353,1,'Breeze',36)");
    }
    ack(alice, 0x72DA, new byte[] {0});
    dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  private static Session actor(int id, long owner, String login) {
    Session session = new Session("synthetic-" + id, null, null);
    session.characterId(id);
    session.accountId(owner);
    session.account(login);
    session.playerSerial(id + 800);
    return session;
  }

  private void check(boolean condition, String context) {
    if (!condition) {
      throw new AssertionError(context);
    }
    checks.incrementAndGet();
  }

  private boolean hasBestFriend(int characterId, String targetLogin) throws Exception {
    return "1".equals(scalar("SELECT count(*) FROM p12_best_friend_relation WHERE character_id="
        + characterId + " AND target_login='" + targetLogin + "'"));
  }

  private int bestFriendCount(int characterId) throws Exception {
    return Integer.parseInt(scalar(
        "SELECT count(*) FROM p12_best_friend_relation WHERE character_id=" + characterId));
  }

  private String scalar(String sql) throws Exception {
    try (Connection connection = db.open();
        Statement statement = connection.createStatement();
        ResultSet row = statement.executeQuery(sql)) {
      check(row.next(), "query returned no result: " + sql);
      return row.getString(1);
    }
  }

  private List<Packet> dispatch(Session session, int opcode, byte[] request) {
    List<Packet> frames = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, request), frames::add);
    check(handled, "route not reached " + opcode);
    return frames;
  }

  private void ack(Session session, int opcode, byte[] request) {
    check(dispatch(session, opcode, request).isEmpty(), "unexpected reply " + opcode);
  }

  private byte[] raw(Session session, int opcode, byte[] request) {
    List<Packet> frames = dispatch(session, opcode, request);
    check(frames.size() == 1, "reply count " + opcode);
    Packet packet = frames.getFirst();
    check(packet.opcode() == P12BinaryWireCodec.route(opcode).s2cOpcode(), "reply opcode " + opcode);
    return packet.body();
  }

  private Map<String, Object> reply(Session session, int opcode, byte[] request) {
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), raw(session, opcode, request));
  }

  private Map<String, Object> expect(Session session, int opcode, byte[] request, boolean success) {
    Map<String, Object> result = reply(session, opcode, request);
    Object value = result.get("Result");
    boolean accepted = value instanceof Boolean flag ? flag : ((Number) value).intValue() == 0;
    check(accepted == success, "wrong business status for 0x" + Integer.toHexString(opcode) + ": " + result);
    return result;
  }

  private static long number(Map<String, Object> values, String key) {
    return ((Number) values.get(key)).longValue();
  }

  private static byte[] wide(String text) {
    return RoleListBuilder.wstr(text);
  }

  private static byte[] pair(String first, String second) {
    return new PacketWriter().bytes(wide(first)).bytes(wide(second)).toByteArray();
  }

  private static byte[] target(String account, long oid) {
    return new PacketWriter().bytes(wide(account)).u64(oid).toByteArray();
  }

  private void selectedIdentity() {
    Session selected = new Session("selected-game-synthetic", null, null);
    selected.characterId(101);
    selected.account("Alice");
    var found = expect(selected, 0xD41F, wide("Bob"), true);
    check(number(found, "TargetOidAccount") == SECOND, "public identity lookup without a gateway hash");
    expect(actor(101, FIRST, "Bob"), 0xD41F, wide("Casey"), false);
    expect(actor(101, FIRST, ""), 0xD41F, wide("Casey"), false);
    expect(actor(102, FIRST, "Alice"), 0xD41F, wide("Casey"), false);
    expect(actor(999, FIRST, "Alice"), 0xD41F, wide("Casey"), false);
  }

  private void missingFriends() {
    for (int opcode : new int[] {0xD2A3, 0xA682, 0x65EF, 0xD41F, 0xC172, 0x5CC9, 0x4FB4, 0x0E4C}) {
      expect(alice, opcode, EMPTY, false);
    }
    byte[] valid = target("Bob", SECOND);
    for (int length = 1; length < valid.length; length++) {
      expect(alice, 0xD2A3, Arrays.copyOf(valid, length), false);
    }
    expect(alice, 0xD2A3, Arrays.copyOf(valid, valid.length + 1), false);
    expect(alice, 0xD2A3, target("Bob", FIRST), false);
    expect(alice, 0xD2A3, target("Alice", FIRST), false);
    expect(alice, 0xD2A3, target("", SECOND), false);
    expect(alice, 0xD2A3, target("  ", SECOND), false);
    expect(alice, 0xD2A3, target("Bo\0b", SECOND), false);
    expect(alice, 0xD41F, new PacketWriter().u16(2).u16(0xd800).u16(0).toByteArray(), false);
    expect(alice, 0xD41F, new PacketWriter().u16(2).u16(66).u16(1).toByteArray(), false);
    expect(alice, 0xD41F, wide("nobody"), false);
    expect(alice, 0xC172, pair("Bob", "memo"), false);
    expect(alice, 0x0E4C, wide("Snow"), false);
    expect(alice, 0x0E4C, pair("Snow", "Rain"), false);
    check(dao.loadFriendRelations(101).isEmpty(), "malformed requests must not invent relationships");
    check(dao.loadEventProgress(101, "best_friend_gifts") == 0, "empty recipient credited");
  }

  private void friends() throws Exception {
    var found = expect(alice, 0xD41F, wide("Bob"), true);
    check(number(found, "TargetOidAccount") == SECOND, "search returned wrong account");
    ack(bob, 0x72DA, new byte[] {1});
    ack(bob, 0x72DA, new byte[] {2});
    ack(bob, 0x72DA, new byte[] {0, 0});
    expect(alice, 0x0E4C, pair("Snow", "Wind"), false);
    expect(alice, 0xD2A3, target("Bob", SECOND), false);
    check(dao.loadFriendRelations(101).isEmpty(), "refusal option had no effect");
    ack(bob, 0x72DA, new byte[] {0});
    var friend = expect(alice, 0x0E4C, pair("Snow", "Wind"), true);
    check(number(friend, "OidPlayer") == 102 && number(friend, "Level") == 33, "character lookup");
    check(number(friend, "OidAccount") == SECOND, "target OID was truncated");
    var add = expect(alice, 0xD2A3, target("Bob", SECOND), true);
    check(number(add, "RequesterOidAccount") == FIRST, "actor is not a character serial");
    expect(alice, 0x5CC9, EMPTY, false);
    byte[] accept = new PacketWriter().u32(2).u64(FIRST).bytes(wide("Alice")).toByteArray();
    expect(bob, 0xA682, accept, true);
    expect(alice, 0xC172, pair("Bob", "你好🌙"), true);
    check("你好🌙".equals(scalar("SELECT memo FROM p12_best_friend_relation WHERE character_id=101 AND target_login='Bob'")), "memo");
    expect(alice, 0xC172, wide("Bob"), false);
    check("你好🌙".equals(scalar("SELECT memo FROM p12_best_friend_relation WHERE character_id=101 AND target_login='Bob'")), "memo loss");
    memoSanitization();
    check(number(expect(alice, 0x5CC9, EMPTY, true), "GiftCount") == 1, "outgoing count");
    expect(bob, 0x4FB4, wide("Alice"), true);
    expect(bob, 0x4FB4, wide("Alice"), false);
    check(dao.loadEventProgress(102, "best_friend_gifts") == 1, "duplicate receipt");
    expect(alice, 0xD2A3, target("Casey", 1030), false);
    check(dao.loadFriendRelations(101).size() == 1 && bestFriendCount(101) == 1, "second best friend must be rejected");
    check(number(expect(alice, 0x5CC9, EMPTY, true), "GiftCount") == 2, "existing best friend gift stays usable");
    expect(bob, 0x4FB4, wide("Alice"), true);
    try (Connection connection = db.open(); Statement statement = connection.createStatement()) {
      statement.execute("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
          + "VALUES(101,'Casey','BEST_FRIEND','',1)");
    }
    expect(alice, 0x5CC9, EMPTY, false);
    expect(alice, 0x65EF, EMPTY, false);
    check(dao.loadFriendRelations(101).size() == 2 && bestFriendCount(101) == 1, "legacy dirty best friend ambiguity protection");
    try (Connection connection = db.open(); Statement statement = connection.createStatement()) {
      statement.execute("DELETE FROM p12_friend_relation WHERE character_id=101 AND target_name='Casey'");
    }
    var aliceRemoved = expect(alice, 0x65EF, EMPTY, true);
    check("Bob".equals(aliceRemoved.get("TargetAccountId")), "alice best friend cancellation restored");
    check(dao.loadFriendRelations(102).isEmpty() && bestFriendCount(102) == 0 && bestFriendCount(101) == 0,
        "bob best friend row not cleared on alice cancel");
    expect(bob, 0x65EF, EMPTY, false);
    expect(alice, 0x5CC9, wide("Bob"), false);
  }

  private void bestFriendAccountQuota() throws Exception {
    Session alt = actor(104, FIRST, "Alice");
    expect(alice, 0xD2A3, target("Bob", SECOND), true);
    expect(bob, 0xA682, bestResp(2, FIRST, "Alice"), true);
    expect(alice, 0xD2A3, target("Bob", SECOND), true);
    expect(alt, 0xD2A3, target("Bob", SECOND), false);
    expect(alt, 0xD2A3, target("Casey", 1030L), false);
    String bestCountSql = "SELECT count(*) FROM p12_best_friend_relation rel "
        + "JOIN game_character ch ON ch.id=rel.character_id "
        + "WHERE ch.account_id=" + FIRST;
    check("1".equals(scalar(bestCountSql)), "account best friend quota exceeded");
    check(dao.loadFriendRelations(104).isEmpty() && bestFriendCount(104) == 0, "alt character created best friend row");
    expect(bob, 0x5CC9, EMPTY, true);
    expect(alice, 0x4FB4, wide("Bob"), true);
    try (Connection connection = db.open(); Statement statement = connection.createStatement()) {
      statement.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=101");
    }
    try {
      expect(alt, 0xD2A3, target("Casey", 1030L), false);
      expect(casey, 0xD2A3, target("Alice", FIRST), true);
      expect(alt, 0xA682, bestResp(2, 1030L, "Casey"), false);
      expect(casey, 0x65EF, EMPTY, true);
      check("1".equals(scalar(bestCountSql)), "soft-deleted best friend must still hold account quota");
      check(dao.loadFriendRelations(104).isEmpty() && bestFriendCount(104) == 0,
          "alt character bypassed quota during soft delete");
    } finally {
      try (Connection connection = db.open(); Statement statement = connection.createStatement()) {
        statement.execute("UPDATE game_character SET delete_at=NULL WHERE id=101");
      }
      check("1".equals(scalar(bestCountSql)), "restored character must hold single best friend");
      expect(alice, 0x65EF, EMPTY, true);
      expect(bob, 0x65EF, EMPTY, false);
    }
    expect(alt, 0xD2A3, target("Casey", 1030L), true);
    expect(alt, 0x65EF, EMPTY, true);
    check(dao.loadFriendRelations(102).isEmpty() && dao.loadFriendRelations(104).isEmpty()
            && bestFriendCount(102) == 0 && bestFriendCount(104) == 0,
        "account quota test left residual rows");
  }

  private static byte[] friendResp(int response, String peerName, String actorName) {
    return new PacketWriter().u32(response).bytes(wide(peerName)).bytes(wide(actorName)).toByteArray();
  }

  private static byte[] bestResp(int accept, long peerAccountId, String peerLogin) {
    return new PacketWriter().u32(accept).u64(peerAccountId).bytes(wide(peerLogin)).toByteArray();
  }

  private void memoSanitization() throws Exception {
    expect(alice, P12FriendMentorService.OP_ADD_BLOCKING, wide("Rain"), true);
    try {
      verifyMemoKind(P12FriendMentorService.OP_CHANGE_MEMO, "Snow", "FRIEND");
      verifyMemoKind(P12FriendMentorService.OP_UPDATE_BEST_MEMO, "Bob", "BEST_FRIEND");
      verifyMemoKind(P12FriendMentorService.OP_CHANGE_BLOCKING, "Rain", "BLOCKED");
      expect(alice, P12FriendMentorService.OP_UPDATE_BEST_MEMO, pair("Bob", "你好🌙"), true);
    } finally {
      expect(alice, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Rain"), true);
    }
    check(
        "&lt;b&gt;a &amp; b&lt;/b&gt;".equals(SocialBody.sanitizeMemo("<b>a & b</b>")),
        "sanitizeMemo escapes GFx markup");
    for (String bad : Arrays.asList(null, "a".repeat(121), "hi\u202E", "hi\uD800", "hi\u2028")) {
      boolean threw = false;
      try {
        SocialBody.sanitizeMemo(bad);
      } catch (P12WaveStateDao.BusinessRejectionException expected) {
        threw = true;
      }
      check(threw, "sanitizeMemo rejected invalid direct input");
    }
  }

  private void verifyMemoKind(int opcode, String target, String kind) throws Exception {
    String sql =
        "BEST_FRIEND".equals(kind)
            ? "SELECT memo FROM p12_best_friend_relation WHERE character_id=101 AND target_login='"
                + target
                + "'"
            : "SELECT memo FROM p12_friend_relation WHERE character_id=101 AND target_name='"
                + target
                + "' AND relation_type='"
                + kind
                + "'";
    String rawMarkup = "<font color='#ff0000'>hi & ok</font>";
    String escaped = "&lt;font color='#ff0000'&gt;hi &amp; ok&lt;/font&gt;";
    var ok = expect(alice, opcode, memoBody(opcode, target, rawMarkup), true);
    check(escaped.equals(ok.get("Memo")) && escaped.equals(scalar(sql)), kind + " escaped memo");
    for (String bad :
        List.of(
            "X".repeat(10_000),
            "x".repeat(121),
            "🌙".repeat(121),
            "bidi\u202Etest",
            "ctrl\ntest",
            "sep\u2029test")) {
      expect(alice, opcode, memoBody(opcode, target, bad), false);
      check(escaped.equals(scalar(sql)), kind + " rejected bad memo preserved DB");
    }
    var cleared = expect(alice, opcode, memoBody(opcode, target, ""), true);
    check("".equals(cleared.get("Memo")) && "".equals(scalar(sql)), kind + " empty memo clear");
  }

  private static byte[] memoBody(int opcode, String target, String memo) {
    PacketWriter writer = new PacketWriter().bytes(wide(target));
    if (opcode == P12FriendMentorService.OP_CHANGE_BLOCKING) {
      writer.bytes(wide("Memo"));
    }
    return writer.bytes(wide(memo)).toByteArray();
  }

  private void friendResponseGuards() throws Exception {
    ack(casey, 0x72DA, new byte[] {1});
    for (int mode : new int[] {1, 2}) {
      expect(bob, 0xED55, friendResp(mode, "Rain", "Snow"), false);
      expect(bob, 0xA682, bestResp(mode, 1030L, "Casey"), false);
    }
    check(dao.loadFriendRelations(102).isEmpty(), "forged response bypassed friend_apply_deny");
    ack(casey, 0x72DA, new byte[] {0});

    expect(bob, 0x0E4C, pair("Rain", "Snow"), true);
    check("FRIEND".equals(dao.loadFriendRelations(102).get("Rain")), "pending friend row missing");
    expect(casey, 0xED55, friendResp(0, "Snow", "Rain"), true);
    check(dao.loadFriendRelations(102).get("Rain") == null, "declined friend row not deleted");
    expect(casey, 0xED55, friendResp(0, "Snow", "Rain"), false);

    expect(bob, 0xD2A3, target("Casey", 1030L), true);
    check(hasBestFriend(102, "Casey"), "pending best row missing");
    expect(casey, 0xA682, bestResp(0, SECOND, "Bob"), true);
    check(!hasBestFriend(102, "Casey"), "declined best row not deleted");
    expect(casey, 0xA682, bestResp(0, SECOND, "Bob"), false);

    expect(bob, 0x0E4C, pair("Rain", "Snow"), true);
    expect(casey, 0xED55, friendResp(1, "Snow", "Rain"), true);
    expect(casey, 0xED55, friendResp(0, "Snow", "Rain"), false);
    check("FRIEND".equals(dao.loadFriendRelations(102).get("Rain")), "established friend row deleted");

    expect(bob, 0xD2A3, target("Casey", 1030L), true);
    expect(casey, 0xA682, bestResp(1, SECOND, "Bob"), true);
    expect(casey, 0xA682, bestResp(0, SECOND, "Bob"), false);
    check(hasBestFriend(102, "Casey"), "established best row deleted");

    expect(bob, P12FriendMentorService.OP_DELETE_FRIEND, pair("Rain", "Snow"), true);
    check(dao.loadFriendRelations(103).get("Snow") == null, "casey friend row not cleared on bob delete");
    expect(casey, P12FriendMentorService.OP_DELETE_FRIEND, pair("Snow", "Rain"), false);
    expect(bob, 0x65EF, EMPTY, true);
    check(!hasBestFriend(103, "Bob") && !hasBestFriend(102, "Casey"), "casey best friend row not cleared on bob cancel");
    expect(casey, 0x65EF, EMPTY, false);

    expect(bob, 0x0E4C, pair("Rain", "Snow"), true);
    expect(bob, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, pair("Rain", "Snow"), true);
    expect(casey, 0xED55, friendResp(1, "Snow", "Rain"), false);
    expect(casey, 0xED55, friendResp(0, "Snow", "Rain"), false);
    check(dao.loadFriendRelations(102).isEmpty() && dao.loadFriendRelations(103).isEmpty()
            && bestFriendCount(102) == 0 && bestFriendCount(103) == 0,
        "withdrawn invite left residual rows");
    softDeletedSenderGuard();
  }

  private void bidirectionalCleanupAndBlockAcceptGuards() throws Exception {
    // Clear Alice's pending unilateral friend invite left from friends()
    expect(alice, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, pair("Snow", "Wind"), true);
    check(dao.loadFriendRelations(101).isEmpty() && dao.loadFriendRelations(102).isEmpty(),
        "alice and bob start clean");

    // Establish mutual FRIEND and BEST_FRIEND between Alice(101/Wind) and Bob(102/Snow)
    expect(alice, 0x0E4C, pair("Snow", "Wind"), true);
    expect(bob, 0xED55, friendResp(1, "Wind", "Snow"), true);
    expect(alice, 0xD2A3, target("Bob", SECOND), true);
    expect(bob, 0xA682, bestResp(2, FIRST, "Alice"), true);
    expect(alice, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, pair("Snow", "Wind"), false);

    // Alice unilaterally deletes friend and cancels best friend; Bob's side must have zero orphan rows
    expect(alice, P12FriendMentorService.OP_DELETE_FRIEND, pair("Snow", "Wind"), true);
    expect(alice, 0x65EF, EMPTY, true);
    check("0".equals(scalar("SELECT count(*) FROM p12_friend_relation WHERE character_id=102"
        + " AND target_name IN ('Wind','Alice')")) && bestFriendCount(102) == 0,
        "bob orphan rows remain after alice unilateral removal");
    expect(bob, P12FriendMentorService.OP_DELETE_FRIEND, pair("Wind", "Snow"), false);
    expect(bob, 0x65EF, EMPTY, false);

    // Bob enables friend_apply_deny and blocks Alice; forged accepts must be rejected
    ack(bob, 0x72DA, new byte[] {1});
    expect(bob, 0xF391, wide("Wind"), true);
    for (int mode : new int[] {1, 2}) {
      expect(alice, 0xED55, friendResp(mode, "Snow", "Wind"), false);
      expect(alice, 0xA682, bestResp(mode, SECOND, "Bob"), false);
    }
    check("0".equals(scalar("SELECT count(*) FROM p12_friend_relation WHERE character_id IN (101,102)"
        + " AND relation_type IN ('FRIEND','BEST_FRIEND')"))
        && "0".equals(scalar("SELECT count(*) FROM p12_best_friend_relation WHERE character_id IN (101,102)")),
        "forged accept under deny+block persisted row");

    // Legacy orphan BEST_FRIEND row on Bob's side must still be rejected by accept-branch block check
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at)"
          + " VALUES(102,'Alice','BEST_FRIEND','',1)");
    }
    try {
      for (int mode : new int[] {1, 2}) {
        expect(alice, 0xA682, bestResp(mode, SECOND, "Bob"), false);
      }
      check(dao.loadFriendRelations(101).isEmpty() && bestFriendCount(101) == 0,
          "blocked alice accepted legacy orphan best-friend row");
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DELETE FROM p12_friend_relation WHERE character_id=102 AND target_name='Alice'");
      }
    }

    // Unblock and disable deny; re-establish mutual FRIEND + BEST_FRIEND, then Bob blocks directly
    expect(bob, 0x2A79, wide("Wind"), true);
    ack(bob, 0x72DA, new byte[] {0});
    expect(alice, 0x0E4C, pair("Snow", "Wind"), true);
    expect(bob, 0xED55, friendResp(1, "Wind", "Snow"), true);
    expect(alice, 0xD2A3, target("Bob", SECOND), true);
    expect(bob, 0xA682, bestResp(2, FIRST, "Alice"), true);
    expect(alice, 0x5CC9, EMPTY, true);
    expect(bob, 0x4FB4, wide("Alice"), true);

    expect(bob, 0xF391, wide("Wind"), true);
    check(dao.loadFriendRelations(101).isEmpty() && bestFriendCount(101) == 0 && bestFriendCount(102) == 0,
        "alice friendly rows not cleared when bob blocked");
    var bobAfterBlock = dao.loadFriendRelations(102);
    check(bobAfterBlock.size() == 1 && "BLOCKED".equals(bobAfterBlock.get("Wind")),
        "bob should keep only BLOCKED row after blocking");
    for (int mode : new int[] {1, 2}) {
      expect(alice, 0xED55, friendResp(mode, "Snow", "Wind"), false);
      expect(alice, 0xA682, bestResp(mode, SECOND, "Bob"), false);
    }

    // Acceptor-side block check: Alice blocks Bob, legacy orphan FRIEND row on Bob cannot be accepted by Alice
    expect(bob, 0x2A79, wide("Wind"), true);
    expect(alice, 0xF391, wide("Snow"), true);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at)"
          + " VALUES(102,'Wind','FRIEND','',1)");
    }
    try {
      for (int mode : new int[] {1, 2}) {
        expect(alice, 0xED55, friendResp(mode, "Snow", "Wind"), false);
      }
      check("BLOCKED".equals(dao.loadFriendRelations(101).get("Snow")),
          "alice block row overwritten by friend accept");
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DELETE FROM p12_friend_relation WHERE character_id=102 AND target_name='Wind'");
      }
      expect(alice, 0x2A79, wide("Snow"), true);
    }

    // Positive unilateral withdraw regression
    expect(alice, 0x0E4C, pair("Snow", "Wind"), true);
    expect(alice, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, pair("Snow", "Wind"), true);
    expect(bob, 0xED55, friendResp(1, "Wind", "Snow"), false);
    check(dao.loadFriendRelations(101).isEmpty() && dao.loadFriendRelations(102).isEmpty(),
        "bidirectional cleanup guard left residual rows");
  }

  private void cleanupBannedAndSoftDeletedTargets() throws Exception {
    // 1. Banned best friend + soft-deleted peer character: cancel succeeds and clears both sides
    expect(alice, 0xD2A3, target("Bob", SECOND), true);
    expect(bob, 0xA682, bestResp(2, FIRST, "Alice"), true);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE account SET banned=1 WHERE id=" + SECOND);
      st.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=102");
    }
    try {
      var cancel = expect(alice, 0x65EF, EMPTY, true);
      check("Bob".equals(cancel.get("TargetAccountId")) && number(cancel, "TargetOidAccount") == SECOND,
          "banned best friend cancel target fields");
      check("Alice".equals(cancel.get("RequesterAccountId")) && number(cancel, "RequesterOidAccount") == FIRST,
          "banned best friend cancel requester fields");
      check(bestFriendCount(101) == 0 && bestFriendCount(102) == 0,
          "banned best friend rows not cleared on both sides");
      expect(alice, 0xD2A3, target("Casey", 1030L), true);
      expect(alice, 0x65EF, EMPTY, true);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE account SET banned=0 WHERE id=" + SECOND);
        st.execute("UPDATE game_character SET delete_at=NULL WHERE id=102");
      }
    }

    // 1b. Physically missing target account: cancel succeeds with TargetOidAccount=0L
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p12_best_friend_relation(character_id,target_login,memo,updated_at)"
          + " VALUES(101,'GhostAccount','',1)");
    }
    var missingCancel = expect(alice, 0x65EF, EMPTY, true);
    check("GhostAccount".equals(missingCancel.get("TargetAccountId"))
        && number(missingCancel, "TargetOidAccount") == 0L, "missing account cancel fallback oid");
    expect(alice, 0x65EF, EMPTY, false);

    // 2. Soft-deleted friend: OP_DELETE_FRIEND clears both sides and rejects repeat delete
    expect(alice, 0x0E4C, pair("Snow", "Wind"), true);
    expect(bob, 0xED55, friendResp(1, "Wind", "Snow"), true);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=102");
    }
    try {
      var del = expect(alice, P12FriendMentorService.OP_DELETE_FRIEND, pair("Snow", "Wind"), true);
      check("Snow".equals(del.get("TargetPlayerId")) && "Wind".equals(del.get("RequesterPlayerId")),
          "soft-deleted friend delete reply fields");
      check("0".equals(scalar("SELECT count(*) FROM p12_friend_relation WHERE character_id IN (101,102)"
          + " AND relation_type='FRIEND'")), "soft-deleted friend rows not cleared on both sides");
      expect(alice, P12FriendMentorService.OP_DELETE_FRIEND, pair("Snow", "Wind"), false);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET delete_at=NULL WHERE id=102");
      }
    }

    // 3. Soft-deleted target cancel add friend: pending succeeds, established mutual friend rejected
    expect(alice, 0x0E4C, pair("Snow", "Wind"), true);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=102");
    }
    try {
      var cancelled = expect(alice, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, pair("Snow", "Wind"), true);
      check("Snow".equals(cancelled.get("TargetPlayerId")) && "Wind".equals(cancelled.get("RequesterPlayerId")),
          "soft-deleted pending cancel reply fields");
      check(dao.loadFriendRelations(101).isEmpty(), "soft-deleted pending friend row not cleared");
      expect(alice, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, pair("Snow", "Wind"), false);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET delete_at=NULL WHERE id=102");
      }
    }

    expect(alice, 0x0E4C, pair("Snow", "Wind"), true);
    expect(bob, 0xED55, friendResp(1, "Wind", "Snow"), true);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=102");
    }
    try {
      expect(alice, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, pair("Snow", "Wind"), false);
      expect(alice, P12FriendMentorService.OP_DELETE_FRIEND, pair("Snow", "Wind"), true);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET delete_at=NULL WHERE id=102");
      }
    }

    // 4. Soft-deleted target delete blocking: succeeds and rejects repeat delete
    expect(alice, P12FriendMentorService.OP_ADD_BLOCKING, wide("Snow"), true);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=102");
    }
    try {
      var unblocked = expect(alice, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Snow"), true);
      check("Snow".equals(unblocked.get("CharacterName")), "soft-deleted delete blocking reply field");
      check(dao.loadFriendRelations(101).isEmpty(), "soft-deleted blocking row not cleared");
      expect(alice, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Snow"), false);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET delete_at=NULL WHERE id=102");
      }
    }
    check(dao.loadFriendRelations(101).isEmpty() && dao.loadFriendRelations(102).isEmpty()
            && bestFriendCount(101) == 0 && bestFriendCount(102) == 0,
        "banned/soft-deleted cleanup left residual rows");
  }

  private void softDeletedSenderGuard() throws Exception {
    expect(bob, 0xD2A3, target("Casey", 1030L), true);
    try (Connection connection = db.open(); Statement statement = connection.createStatement()) {
      statement.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=102");
    }
    try {
      expect(casey, 0xA682, bestResp(1, SECOND, "Bob"), false);
      expect(casey, 0xA682, bestResp(0, SECOND, "Bob"), false);
      check(dao.loadFriendRelations(103).isEmpty(), "soft-deleted sender invite was accepted");
    } finally {
      try (Connection connection = db.open(); Statement statement = connection.createStatement()) {
        statement.execute("UPDATE game_character SET delete_at=NULL WHERE id=102");
        statement.execute("DELETE FROM p12_best_friend_relation WHERE character_id=102 AND target_login='Casey'");
      }
    }
  }

  private static byte[] mentorRegist(int timeType, String title, String message) {
    return new PacketWriter().u16(timeType).bytes(wide(title)).bytes(wide(message)).toByteArray();
  }

  private void mentors() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET level=65 WHERE id IN (102,104)");
    }
    try {
      mentorsBody();
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE game_character SET level=33 WHERE id=102");
        st.executeUpdate("UPDATE game_character SET level=36 WHERE id=104");
        st.executeUpdate("DELETE FROM p12_mentor_cooldown");
      }
    }
  }

  private void mentorsBody() throws Exception {
    Session alt = actor(104, FIRST, "Alice");
    Session unselected = actor(0, FIRST, "Alice");
    byte[] bobRegBody = mentorRegist(1, "Snow Mentor", "Welcome");
    var bobReg = expect(bob, P12FriendMentorService.OP_REGIST_MENTOR, bobRegBody, true);
    long bobRegistId = number(bobReg, "OidRegist");
    check(bobRegistId > 0 && "Snow".equals(bobReg.get("CharacterName")), "mentor regist name");
    check("Snow Mentor".equals(bobReg.get("Title")) && !((String) bobReg.get("ClassType")).isBlank(),
        "mentor regist fields and ClassType");
    var altReg = expect(alt, P12FriendMentorService.OP_REGIST_MENTOR, mentorRegist(0, "Alt", "Hi"), true);
    long altRegistId = number(altReg, "OidRegist");

    // Unselected session rejected across mentor read/write opcodes
    for (int op : new int[] {
      P12FriendMentorService.OP_REGIST_MENTOR, P12FriendMentorService.OP_DELETE_MENTOR,
      P12FriendMentorService.OP_APPLY_MENTOR, P12FriendMentorService.OP_REPLY_MENTOR,
      P12FriendMentorService.OP_BREAK_MENTOR, P12FriendMentorService.OP_MENTOR_APPLY_LIST
    }) {
      expect(unselected, op, EMPTY, false);
    }

    // Real EmbeddedChannel rejects bare mentor payload
    var live = new EmbeddedChannel();
    try {
      Session online = new Session("mentor-net", live, null);
      online.characterId(101);
      online.accountId(FIRST);
      online.account("Alice");
      List<Packet> frames = new ArrayList<>();
      check(P12WaveRouter.dispatch(db, P12WaveRouter.batchEngineFor(db), online,
          new Packet(P12FriendMentorService.OP_REGIST_MENTOR, bobRegBody), frames::add), "mentor net routed");
      check(frames.size() == 1, "mentor net reply count");
      Map<String, Object> denied = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12FriendMentorService.OP_REGIST_MENTOR), frames.getFirst().body());
      check(number(denied, "Result") != 0, "bare mentor packet rejected on real channel");
    } finally {
      live.finishAndReleaseAll();
    }

    // Invalid OP_APPLY_MENTOR targets rejected
    expect(alice, P12FriendMentorService.OP_APPLY_MENTOR, EMPTY, false);
    expect(alice, P12FriendMentorService.OP_APPLY_MENTOR, new PacketWriter().u64(0L).u64(-1L).toByteArray(), false);
    expect(alice, P12FriendMentorService.OP_APPLY_MENTOR, new PacketWriter().u64(0L).u64(101L).toByteArray(), false);
    expect(alice, P12FriendMentorService.OP_APPLY_MENTOR, new PacketWriter().u64(altRegistId).u64(104L).toByteArray(), false);
    expect(alice, P12FriendMentorService.OP_APPLY_MENTOR, new PacketWriter().u64(0L).u64(103L).toByteArray(), false);

    // Valid apply, check PENDING apply list (OidApply == applyId), then reply accepted and duplicate rejected
    byte[] applyBob = new PacketWriter().u64(bobRegistId).u64(102L).toByteArray();
    long applyId = number(expect(alice, P12FriendMentorService.OP_APPLY_MENTOR, applyBob, true), "OidApply");
    SocialBody applyList =
        new SocialBody(new Packet(24248, raw(alice, P12FriendMentorService.OP_MENTOR_APPLY_LIST, EMPTY)));
    check(applyList.number() == 0 && applyList.u16() == 16407 && applyList.u16() == 14652,
        "mentor apply list header");
    check(applyList.number() == 1 && applyList.u16() == P12BinaryWireCodec.itemTag16(0)
        && applyList.u16() == 9249, "mentor apply list item header");
    check(applyList.oid() == applyId && applyList.oid() == 101L, "mentor apply ids");
    check(applyList.text().isEmpty() && "Wind".equals(applyList.id()), "mentor apply class and name");
    check("Snow Mentor".equals(applyList.text()) && "Welcome".equals(applyList.text()), "mentor apply title/msg");
    check(applyList.number() == 47 && applyList.u16() == 1, "mentor apply level/timeType");
    applyList.u16();
    applyList.u16();
    applyList.u16();
    applyList.u16();
    check(!applyList.bit() && applyList.u16() == 60949 && applyList.u16() == 30425, "mentor apply tail");
    check(applyList.oid() > 10_000_000_000_000_000L, "mentor apply expired time apple micros");
    check(applyList.u16() == 1 && applyList.u16() == 10 && applyList.number() == 1, "mentor apply page");
    applyList.done();
    expect(bob, P12FriendMentorService.OP_REPLY_MENTOR, new PacketWriter().u64(applyId).toByteArray(), false);
    byte[] replyBob = new PacketWriter().u64(applyId).u8(1).toByteArray();
    expect(casey, P12FriendMentorService.OP_REPLY_MENTOR, replyBob, false);
    expect(bob, P12FriendMentorService.OP_REPLY_MENTOR, replyBob, true);
    expect(bob, P12FriendMentorService.OP_REPLY_MENTOR, replyBob, false);
    // Negotiated break + agree (no penalty) & delete own registration
    expect(alice, P12FriendMentorService.OP_BREAK_MENTOR,
        new PacketWriter().u32(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE).u64(applyId).toByteArray(), true);
    expect(bob, P12FriendMentorService.OP_BREAK_MENTOR_AGREE,
        new PacketWriter().u64(applyId).u8(1).toByteArray(), true);
    expect(bob, P12FriendMentorService.OP_DELETE_MENTOR,
        new PacketWriter().u64(bobRegistId).u64(0L).toByteArray(), true);
    check("BROKEN".equals(scalar("SELECT status FROM p12_mentor_binding WHERE id=" + applyId)), "mentor broken");
  }


  private void blockedSocialAndBestCleanup() throws Exception {
    expect(bob, 0xD2A3, target("Casey", 1030), true);
    byte[] caseyAccept = new PacketWriter().u32(2).u64(SECOND).bytes(wide("Bob")).toByteArray();
    expect(casey, 0xA682, caseyAccept, true);
    check(hasBestFriend(102, "Casey"), "bob best friend Casey");
    check(hasBestFriend(103, "Bob"), "casey best friend Bob");
    expect(casey, 0x5CC9, EMPTY, true);

    expect(bob, 0xF391, wide("Rain"), true);
    var bobRelations = dao.loadFriendRelations(102);
    check("BLOCKED".equals(bobRelations.get("Rain")), "bob blocked Rain");
    check(!hasBestFriend(102, "Casey") && !hasBestFriend(103, "Bob"),
        "blocking cleared bob's BEST_FRIEND to Casey");
    expect(casey, 0x0E4C, pair("Snow", "Rain"), false);
    expect(casey, 0xD2A3, target("Bob", SECOND), false);
    expect(casey, 0x5CC9, EMPTY, false);

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(
          "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
              + "VALUES(102,'Casey','BEST_FRIEND','',1)");
    }
    expect(casey, 0x5CC9, EMPTY, false);
    expect(bob, 0x4FB4, wide("Casey"), false);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(
          "DELETE FROM p12_friend_relation WHERE character_id=102 AND target_name='Casey' AND relation_type='BEST_FRIEND'");
    }

    expect(bob, 0x2A79, wide("Rain"), true);
    expect(casey, 0x0E4C, pair("Snow", "Rain"), true);
    expect(casey, 0xD2A3, target("Bob", SECOND), true);
  }

  private void mentorAccountBlocklistFlow() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(105,4294967371,1,'Frost',31)");
      st.executeUpdate("UPDATE game_character SET level=65 WHERE id IN (101,104)");
    }
    try {
      mentorAccountBlocklistFlowBody();
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE game_character SET level=47 WHERE id=101");
        st.executeUpdate("UPDATE game_character SET level=36 WHERE id=104");
        st.executeUpdate("DELETE FROM p12_mentor_cooldown");
      }
    }
  }

  private void mentorAccountBlocklistFlowBody() throws Exception {
    Session aliceAlt = actor(104, FIRST, "Alice");
    Session bobAlt = actor(105, SECOND, "Bob");
    long aliceReg = number(expect(alice, P12FriendMentorService.OP_REGIST_MENTOR, mentorRegist(1, "AliceM", "Hi"), true), "OidRegist");
    long aliceAltReg = number(expect(aliceAlt, P12FriendMentorService.OP_REGIST_MENTOR, mentorRegist(1, "AltM", "Hi"), true), "OidRegist");

    // 1. Alice(101) blocks Bob(102) -> Bob(102) and BobAlt(105) blocked from applying to AliceAlt(104)
    expect(alice, P12FriendMentorService.OP_ADD_BLOCKING, wide("Snow"), true);
    long beforeCount = Long.parseLong(scalar("SELECT count(*) FROM p12_mentor_binding"));
    byte[] applyAliceAlt = new PacketWriter().u64(aliceAltReg).u64(104L).toByteArray();
    expect(bob, P12FriendMentorService.OP_APPLY_MENTOR, applyAliceAlt, false);
    expect(bobAlt, P12FriendMentorService.OP_APPLY_MENTOR, applyAliceAlt, false);
    for (long apprenticeId : new long[] {102L, 105L}) {
      try {
        P12FriendMentorService.applyMentor(dao, aliceAltReg, 104L, apprenticeId);
        throw new AssertionError("Expected blocked_by_mentor for apprentice=" + apprenticeId);
      } catch (P12WaveStateDao.BusinessRejectionException ex) {
        check("blocked_by_mentor".equals(ex.getMessage()), "blocked_by_mentor reason for " + apprenticeId);
      }
    }
    check(Long.parseLong(scalar("SELECT count(*) FROM p12_mentor_binding")) == beforeCount,
        "blocked mentor apply wrote no row");
    expect(alice, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Snow"), true);

    // 2. Bob(102) applies to Alice(101), then blocks Alice(101) -> PENDING becomes BROKEN & reply rejected
    byte[] applyAlice = new PacketWriter().u64(aliceReg).u64(101L).toByteArray();
    long pendingId = number(expect(bob, P12FriendMentorService.OP_APPLY_MENTOR, applyAlice, true), "OidApply");
    expect(bob, P12FriendMentorService.OP_ADD_BLOCKING, wide("Wind"), true);
    check("BROKEN".equals(scalar("SELECT status FROM p12_mentor_binding WHERE id=" + pendingId)),
        "blocking updated pending mentor application to BROKEN");
    check(!P12FriendMentorService.replyMentor(dao, 101L, pendingId, true),
        "replyMentor denied after pending broken by block");
    expect(alice, P12FriendMentorService.OP_REPLY_MENTOR, new PacketWriter().u64(pendingId).u8(1).toByteArray(), false);

    // 3. Legacy pre-existing PENDING row while blocked -> replyMentor returns false
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(
          "INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
              + "VALUES(" + aliceReg + ",101,102,'PENDING',0,0,1)");
    }
    long legacyId = Long.parseLong(scalar(
        "SELECT id FROM p12_mentor_binding WHERE mentor_id=101 AND apprentice_id=102 AND status='PENDING'"));
    check(!P12FriendMentorService.replyMentor(dao, 101L, legacyId, true),
        "legacy pending mentor binding rejected while blocked");
    check("PENDING".equals(scalar("SELECT status FROM p12_mentor_binding WHERE id=" + legacyId)),
        "legacy pending mentor binding stayed PENDING");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE p12_mentor_binding SET status='BROKEN' WHERE id=" + legacyId);
    }

    // 4. Positive control: unblock restores mentor apply + reply
    expect(bob, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Wind"), true);
    long restoredId = number(expect(bob, P12FriendMentorService.OP_APPLY_MENTOR, applyAlice, true), "OidApply");
    expect(alice, P12FriendMentorService.OP_REPLY_MENTOR, new PacketWriter().u64(restoredId).u8(1).toByteArray(), true);
    check("ACTIVE".equals(scalar("SELECT status FROM p12_mentor_binding WHERE id=" + restoredId)),
        "unblocking restored mentor apply and reply");
    expect(alice, P12FriendMentorService.OP_DELETE_MENTOR,
        new PacketWriter().u64(aliceReg).u64(0L).toByteArray(), true);
    expect(aliceAlt, P12FriendMentorService.OP_DELETE_MENTOR,
        new PacketWriter().u64(aliceAltReg).u64(0L).toByteArray(), true);
  }

  private void accountMutualBlockAndActiveMentorBreak() throws Exception {
    Session aliceAlt = actor(104, FIRST, "Alice");
    Session bobAlt = actor(105, SECOND, "Bob");

    // 1. A1(alice/Wind) blocks B1(bob/Snow): A1->B1 friend, A1->B2 friend, A1->AccB best all rejected with 0 new rows
    expect(alice, P12FriendMentorService.OP_ADD_BLOCKING, wide("Snow"), true);
    String relBefore = scalar("SELECT count(*) FROM p12_friend_relation");
    expect(alice, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Wind"), false);
    expect(alice, P12FriendMentorService.OP_ADD_FRIEND, pair("Frost", "Wind"), false);
    expect(alice, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", SECOND), false);
    check(relBefore.equals(scalar("SELECT count(*) FROM p12_friend_relation")),
        "blocker unilateral friend/best requests must write zero rows");
    expect(alice, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Snow"), true);

    // 2. B2(bobAlt/Frost) blocks C1(casey/Rain): C1->B1(Snow) friend rejected (blockerAltBypass fixed)
    expect(bobAlt, P12FriendMentorService.OP_ADD_BLOCKING, wide("Rain"), true);
    relBefore = scalar("SELECT count(*) FROM p12_friend_relation");
    expect(casey, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Rain"), false);
    check(relBefore.equals(scalar("SELECT count(*) FROM p12_friend_relation")),
        "blockerAltBypass friend request must write zero rows");
    expect(bobAlt, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Rain"), true);

    // 3. B2(bobAlt/Frost) blocks A1(alice/Wind): A2(Breeze)->B2(Frost) friend remains rejected
    expect(bobAlt, P12FriendMentorService.OP_ADD_BLOCKING, wide("Wind"), true);
    relBefore = scalar("SELECT count(*) FROM p12_friend_relation");
    expect(aliceAlt, P12FriendMentorService.OP_ADD_FRIEND, pair("Frost", "Breeze"), false);
    check(relBefore.equals(scalar("SELECT count(*) FROM p12_friend_relation")),
        "blocked account alt friend request must write zero rows");
    expect(bobAlt, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Wind"), true);

    // 4. ACTIVE mentor binding breaks on OP_ADD_BLOCKING while historical GRADUATED stays GRADUATED
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET level=65 WHERE id=101");
      st.executeUpdate("UPDATE p12_mentor_binding SET status='BROKEN' WHERE mentor_id=101 AND apprentice_id=102 AND status='ACTIVE'");
      st.executeUpdate("DELETE FROM p12_mentor_cooldown");
    }
    try {
      long aliceReg = number(expect(alice, P12FriendMentorService.OP_REGIST_MENTOR, mentorRegist(1, "AliceM", "Hi"), true), "OidRegist");
      byte[] applyAlice = new PacketWriter().u64(aliceReg).u64(101L).toByteArray();
      long activeId1 = number(expect(bob, P12FriendMentorService.OP_APPLY_MENTOR, applyAlice, true), "OidApply");
      expect(alice, P12FriendMentorService.OP_REPLY_MENTOR, new PacketWriter().u64(activeId1).u8(1).toByteArray(), true);
      check("ACTIVE".equals(scalar("SELECT status FROM p12_mentor_binding WHERE id=" + activeId1)),
          "mentor binding active before apprentice block");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate(
            "INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(" + aliceReg + ",104,105,'GRADUATED',100,1,1)");
      }
      long graduatedId = Long.parseLong(scalar(
          "SELECT id FROM p12_mentor_binding WHERE mentor_id=104 AND apprentice_id=105 AND status='GRADUATED' ORDER BY id DESC LIMIT 1"));
      expect(bob, P12FriendMentorService.OP_ADD_BLOCKING, wide("Wind"), true);
      check("BROKEN".equals(scalar("SELECT status FROM p12_mentor_binding WHERE id=" + activeId1)),
          "apprentice OP_ADD_BLOCKING must break ACTIVE mentor binding");
      check("GRADUATED".equals(scalar("SELECT status FROM p12_mentor_binding WHERE id=" + graduatedId)),
          "historical GRADUATED mentor binding must remain untouched");
      expect(bob, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Wind"), true);

      long activeId2 = number(expect(bob, P12FriendMentorService.OP_APPLY_MENTOR, applyAlice, true), "OidApply");
      expect(alice, P12FriendMentorService.OP_REPLY_MENTOR, new PacketWriter().u64(activeId2).u8(1).toByteArray(), true);
      expect(alice, P12FriendMentorService.OP_ADD_BLOCKING, wide("Snow"), true);
      check("BROKEN".equals(scalar("SELECT status FROM p12_mentor_binding WHERE id=" + activeId2)),
          "mentor OP_ADD_BLOCKING must break ACTIVE mentor binding");
      check("GRADUATED".equals(scalar("SELECT status FROM p12_mentor_binding WHERE id=" + graduatedId)),
          "historical GRADUATED mentor binding must remain untouched after mentor block");

      // 5. Mutual block requires both sides to unblock before friend/best-friend applications resume
      expect(bob, P12FriendMentorService.OP_ADD_BLOCKING, wide("Wind"), true);
      expect(alice, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Snow"), true);
      expect(alice, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Wind"), false);
      expect(alice, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", SECOND), false);
      expect(bob, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Wind"), true);

      expect(alice, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Wind"), true);
      expect(alice, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", SECOND), true);
      expect(alice, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, pair("Snow", "Wind"), true);
      expect(alice, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true);
      expect(alice, P12FriendMentorService.OP_DELETE_MENTOR,
          new PacketWriter().u64(aliceReg).u64(0L).toByteArray(), true);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE game_character SET level=47 WHERE id=101");
      }
    }
  }

  private void accountBlocklistAltAndSoftDeleteGuards() throws Exception {
    Session aliceAlt = actor(104, FIRST, "Alice");
    Session bobAlt = actor(105, SECOND, "Bob");

    // 1. Establish mutual FRIEND between alts (104/Breeze <-> 105/Frost) and cross-char (101/Wind <-> 105/Frost)
    expect(aliceAlt, 0x0E4C, pair("Frost", "Breeze"), true);
    expect(bobAlt, 0xED55, friendResp(1, "Breeze", "Frost"), true);
    expect(alice, 0x0E4C, pair("Frost", "Wind"), true);
    expect(bobAlt, 0xED55, friendResp(1, "Wind", "Frost"), true);
    expect(aliceAlt, P12FriendMentorService.OP_SEND_PRESENT, pair("Frost", "Breeze"), true);

    // Alice(101/Wind) blocks Bob(102/Snow) -> clears ALL FRIEND rows across both accounts, keeps BLOCKED
    expect(alice, 0xF391, wide("Snow"), true);
    check("0".equals(scalar("SELECT count(*) FROM p12_friend_relation "
        + "WHERE character_id IN (101,104) AND target_name IN ('Snow','Frost') AND relation_type='FRIEND'")),
        "alice account FRIEND rows not cleared on block");
    check("0".equals(scalar("SELECT count(*) FROM p12_friend_relation "
        + "WHERE character_id IN (102,105) AND target_name IN ('Wind','Breeze') AND relation_type='FRIEND'")),
        "bob account FRIEND rows not cleared on block");
    check("BLOCKED".equals(dao.loadFriendRelations(101).get("Snow")), "alice BLOCKED row preserved");

    // 2. Blocked account alt (bobAlt) cannot add friend, accept residual invite, or send/receive gifts
    expect(bobAlt, 0x0E4C, pair("Wind", "Frost"), false);
    expect(bobAlt, 0x0E4C, pair("Breeze", "Frost"), false);
    expect(bobAlt, P12FriendMentorService.OP_SEND_PRESENT, pair("Breeze", "Frost"), false);
    expect(bobAlt, P12FriendMentorService.OP_RECEIVE_PRESENT, pair("Breeze", "Frost"), false);

    // Even if residual FRIEND rows exist, accept and gift operations must be rejected at account level
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
          + "VALUES(104,'Frost','FRIEND','',1)");
    }
    try {
      expect(bobAlt, 0xED55, friendResp(1, "Breeze", "Frost"), false);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
            + "VALUES(105,'Breeze','FRIEND','',1)");
      }
      expect(bobAlt, P12FriendMentorService.OP_SEND_PRESENT, pair("Breeze", "Frost"), false);
      expect(bobAlt, P12FriendMentorService.OP_RECEIVE_PRESENT, pair("Breeze", "Frost"), false);
      expect(aliceAlt, P12FriendMentorService.OP_SEND_PRESENT, pair("Frost", "Breeze"), false);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("DELETE FROM p12_friend_relation WHERE character_id IN (104,105) "
            + "AND target_name IN ('Frost','Breeze') AND relation_type='FRIEND'");
      }
    }

    // 3. Blocker account (alice & aliceAlt) cannot send friend or best-friend requests to blocked account
    expect(alice, 0x0E4C, pair("Frost", "Wind"), false);
    expect(aliceAlt, 0x0E4C, pair("Frost", "Breeze"), false);
    expect(alice, 0xD2A3, target("Bob", SECOND), false);
    expect(aliceAlt, 0xD2A3, target("Bob", SECOND), false);

    // 4. Bidirectional soft-delete of blocked(102) and blocker(101) keeps friend & best-friend blocked
    for (int deletedId : new int[] {102, 101}) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=" + deletedId);
        st.executeUpdate("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
            + "VALUES(104,'Frost','FRIEND','',1)");
        st.executeUpdate("INSERT INTO p12_best_friend_relation(character_id,target_login,memo,updated_at) "
            + "VALUES(104,'Bob','',1)");
      }
      try {
        expect(bobAlt, 0x0E4C, pair("Breeze", "Frost"), false);
        expect(bobAlt, 0xED55, friendResp(1, "Breeze", "Frost"), false);
        expect(bobAlt, 0xD2A3, target("Alice", FIRST), false);
        expect(bobAlt, 0xA682, bestResp(1, FIRST, "Alice"), false);
        expect(aliceAlt, 0x0E4C, pair("Frost", "Breeze"), false);
        expect(aliceAlt, 0xD2A3, target("Bob", SECOND), false);
      } finally {
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.executeUpdate("UPDATE game_character SET delete_at=NULL WHERE id=" + deletedId);
          st.executeUpdate("DELETE FROM p12_friend_relation WHERE character_id=104 "
              + "AND target_name='Frost' AND relation_type='FRIEND'");
          st.executeUpdate("DELETE FROM p12_best_friend_relation WHERE character_id=104 AND target_login='Bob'");
        }
      }
    }

    // 5. Positive control: unblocking restores friend and best-friend requests cleanly
    expect(alice, 0x2A79, wide("Snow"), true);
    expect(aliceAlt, 0x0E4C, pair("Frost", "Breeze"), true);
    expect(aliceAlt, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, pair("Frost", "Breeze"), true);
    expect(aliceAlt, 0xD2A3, target("Bob", SECOND), true);
    expect(aliceAlt, 0x65EF, EMPTY, true);
  }

  private void accountBlocklistVisibilityMemoAndUnblock() throws Exception {
    Session aliceAlt = actor(104, FIRST, "Alice");

    // 1. A1 拉黑 Snow 后软删 A1：A2 可见黑名单、拦截持续、可修改备注并解除拉黑恢复加好友
    expect(alice, P12FriendMentorService.OP_ADD_BLOCKING, wide("Snow"), true);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=101");
    }
    try {
      try (Connection conn = db.open()) {
        check(FriendLedger.isAccountBlockedBy(conn, FIRST, SECOND),
            "soft-deleted blocker must remain account-blocked");
        List<FriendQueries.BlockingRecord> visible = FriendLedger.listBlocking(conn, 104);
        check(visible.size() == 1 && "Snow".equals(visible.getFirst().characterName()),
            "alt must see soft-deleted blocker's target in listBlocking: " + visible);
      }
      expect(aliceAlt, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Breeze"), false);
      expect(aliceAlt, P12FriendMentorService.OP_CHANGE_BLOCKING,
          memoBody(P12FriendMentorService.OP_CHANGE_BLOCKING, "Snow", "小号更新备注"), true);
      try (Connection conn = db.open()) {
        List<FriendQueries.BlockingRecord> updated = FriendLedger.listBlocking(conn, 104);
        check(updated.size() == 1 && "小号更新备注".equals(updated.getFirst().memo()),
            "alt memo update must be reflected in listBlocking: " + updated);
      }
      expect(aliceAlt, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Snow"), true);
      try (Connection conn = db.open()) {
        check(FriendLedger.listBlocking(conn, 104).isEmpty(),
            "listBlocking must be empty after alt unblock");
        check(!FriendLedger.isAccountBlockedBy(conn, FIRST, SECOND),
            "account block must clear after alt unblock");
      }
      expect(aliceAlt, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Breeze"), true);
      expect(aliceAlt, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, pair("Snow", "Breeze"), true);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE game_character SET delete_at=NULL WHERE id=101");
      }
    }

    // 2. 多角色重复拉黑同一目标：listBlocking 去重为 1 条，一次 OP_DELETE_BLOCKING 同时清空全部底层行
    expect(alice, P12FriendMentorService.OP_ADD_BLOCKING, wide("Snow"), true);
    expect(aliceAlt, P12FriendMentorService.OP_ADD_BLOCKING, wide("Snow"), true);
    expect(aliceAlt, P12FriendMentorService.OP_CHANGE_BLOCKING,
        memoBody(P12FriendMentorService.OP_CHANGE_BLOCKING, "Snow", "多角色最新备注"), true);
    check("2".equals(scalar("SELECT count(*) FROM p12_friend_relation "
        + "WHERE character_id IN (101,104) AND target_name='Snow' AND relation_type='BLOCKED'")),
        "expected 2 underlying BLOCKED rows across account");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=101");
    }
    try {
      try (Connection conn = db.open()) {
        List<FriendQueries.BlockingRecord> deduped = FriendLedger.listBlocking(conn, 104);
        check(deduped.size() == 1
            && "Snow".equals(deduped.getFirst().characterName())
            && "多角色最新备注".equals(deduped.getFirst().memo()),
            "duplicate account BLOCKED rows must deduplicate to 1: " + deduped);
      }
      expect(aliceAlt, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Snow"), true);
      check("0".equals(scalar("SELECT count(*) FROM p12_friend_relation "
          + "WHERE character_id IN (101,104) AND target_name='Snow' AND relation_type='BLOCKED'")),
          "single OP_DELETE_BLOCKING must clear all account BLOCKED rows");
      try (Connection conn = db.open()) {
        check(FriendLedger.listBlocking(conn, 104).isEmpty(),
            "listBlocking must be empty after clearing duplicate rows");
        check(!FriendLedger.isAccountBlockedBy(conn, FIRST, SECOND),
            "account block must be false after clearing duplicate rows");
      }
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE game_character SET delete_at=NULL WHERE id=101");
      }
    }

    // 3. 被拉黑方软删目标角色后，发起方账号在 listBlocking 中仍可见并可解除
    expect(alice, P12FriendMentorService.OP_ADD_BLOCKING, wide("Snow"), true);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=102");
    }
    try {
      try (Connection conn = db.open()) {
        check(FriendLedger.isAccountBlockedBy(conn, FIRST, SECOND),
            "soft-deleted target must remain account-blocked");
        List<FriendQueries.BlockingRecord> visible = FriendLedger.listBlocking(conn, 104);
        check(visible.size() == 1 && "Snow".equals(visible.getFirst().characterName()),
            "soft-deleted target must remain visible in listBlocking: " + visible);
      }
      expect(aliceAlt, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Snow"), true);
      try (Connection conn = db.open()) {
        check(FriendLedger.listBlocking(conn, 104).isEmpty(),
            "soft-deleted target must disappear after unblock");
        check(!FriendLedger.isAccountBlockedBy(conn, FIRST, SECOND),
            "account block must clear after unblocking soft-deleted target");
      }
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE game_character SET delete_at=NULL WHERE id=102");
      }
    }

    // 4. 负例契约保持 + 跨角色黑名单上限按账号去重计数
    expect(aliceAlt, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Snow"), false);
    expect(aliceAlt, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Rain"), false);
    expect(aliceAlt, P12FriendMentorService.OP_CHANGE_BLOCKING,
        memoBody(P12FriendMentorService.OP_CHANGE_BLOCKING, "Snow", "不存在的备注"), false);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (int i = 1; i <= 99; i++) {
        st.executeUpdate(
            "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
                + "VALUES(101,'QuotaTarget_" + i + "','BLOCKED','',1)");
      }
    }
    try {
      expect(alice, P12FriendMentorService.OP_ADD_BLOCKING, wide("Snow"), true);
      expect(aliceAlt, P12FriendMentorService.OP_ADD_BLOCKING, wide("Rain"), false);
      expect(aliceAlt, P12FriendMentorService.OP_ADD_BLOCKING, wide("Snow"), true);
      expect(aliceAlt, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Snow"), true);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate(
            "DELETE FROM p12_friend_relation WHERE character_id IN (101,104) "
                + "AND target_name LIKE 'QuotaTarget_%'");
      }
    }
  }

  private List<Packet> embeddedTutorial(Session online, byte[] body) {
    List<Packet> frames = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, P12WaveRouter.batchEngineFor(db), online,
        new Packet(0x136A, ZenithSocialLoopback.businessWire(0x136A, body, 0)), frames::add),
        "tutorial not handled");
    return frames;
  }

  private void tutorial() throws Exception {
    try (Connection connection = db.open(); Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL,"
          + "tutorial_id TEXT NOT NULL,PRIMARY KEY(character_id,tutorial_id))");
      statement.execute("INSERT INTO character_tutorial_state(character_id,tutorial_id) VALUES"
          + "(101,'TutorialDone'),(102,'Foreign')");
    }
    var live = new EmbeddedChannel();
    try {
      Session online = new Session("local-tutorial", live, null);
      online.characterId(101);
      online.accountId(FIRST);
      online.account("Alice");
      for (byte[] invalid : List.of(EMPTY, pair("Snow", "TutorialDone"), pair("Wind", "Foreign"),
          pair("Wind", "Absent"), pair("Wind", ""), wide("Wind"), pair("Wind", "x".repeat(1024)))) {
        check(embeddedTutorial(online, invalid).isEmpty(), "invalid tutorial acknowledged");
      }
      List<Packet> raw = new ArrayList<>();
      check(P12WaveRouter.dispatch(db, P12WaveRouter.batchEngineFor(db), online,
          new Packet(0x136A, pair("Wind", "TutorialDone")), raw::add), "bare request was not routed");
      check(raw.isEmpty(), "bare payload should be internal only");
      var frames = embeddedTutorial(online, pair("Wind", "TutorialDone"));
      check(frames.size() == 1, "known tutorial did not produce one acknowledgement");
      var known = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0x136A), frames.getFirst().body());
      check("Wind".equals(known.get("PlayerId")), "tutorial owner");
      check("TutorialDone".equals(known.get("TutorialId")), "tutorial marker");
    } finally {
      live.finishAndReleaseAll();
    }
    check("2".equals(scalar("SELECT count(*) FROM character_tutorial_state")), "marker count changed");
    check("1".equals(scalar("SELECT count(*) FROM character_tutorial_state WHERE character_id=101"
        + " AND tutorial_id='TutorialDone'")), "marker lost");
    check("0".equals(scalar("SELECT count(*) FROM p12_progression_state WHERE state_key='tutorial_done'")),
        "unverified tutorial progress written");
  }

  private void pairedTutorialEvidence() throws Exception {
    // 与本地 QA fixture_name(6301) 和原 TutorialInfo.xml 首关移动标记逐字对应。
    String owner = "本地试验庚丁甲乙";
    String marker = "Ep01Stage01_001";
    byte[] body = TutorialProgressSync.reportBody(owner, marker);
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
    try (Connection connection = db.open(); Statement statement = connection.createStatement()) {
      statement.execute("INSERT INTO account(id,login) VALUES(1,'p14qa_north'),(2,'p14qa_south')");
      statement.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(1,1,0,'本地试验庚丁甲乙',1),(2,2,0,'本地试验庚丁甲丙',1)");
    }
    var live = new EmbeddedChannel();
    try {
      Session session = new Session("selected-tutorial-fixture", live, null);
      session.characterId(1);
      session.account("p14qa_north");
      String sql = "SELECT count(*) FROM character_tutorial_state "
          + "WHERE character_id=1 AND tutorial_id='Ep01Stage01_001'";
      String before = scalar(sql);
      check(embeddedTutorial(session, body).isEmpty(), "unreported guide was acknowledged");
      String rejected = scalar(sql);
      check("0".equals(before) && before.equals(rejected), "unreported guide was persisted");
      var report = TutorialProgressSync.parseReport(body);
      check(report != null && report.playerId().equals(owner) && report.tutorialId().equals(marker),
          "original tutorial report decode");
      new CharacterTutorialDao(db).report(session.characterId(), report.tutorialId());
      String after = scalar(sql);
      check("1".equals(after), "reported marker was not persisted");
      var replies = embeddedTutorial(session, body);
      check(replies.size() == 1 && replies.getFirst().opcode() == 0x23BB, "expected one tutorial reply");
      check(Arrays.equals(replies.getFirst().body(), body), "tutorial body differs from native report");
      String confirmed = scalar(sql);
      check(confirmed.equals(after), "reader changed authoritative state");
      System.out.printf("{\"tutorial_business_sha256\":\"%s\",\"counts\":[%s,%s,%s,%s]}%n",
          hash, before, rejected, after, confirmed);
    } finally {
      live.finishAndReleaseAll();
    }
  }

  private void pairedApplicationEvidence() throws Exception {
    Session north = actor(1, 1L, "p14qa_north");
    Session south = actor(2, 2L, "p14qa_south");
    byte[] request = target("p14qa_south", 2L);
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(request));
    String sql = "SELECT count(*) FROM p12_best_friend_relation WHERE character_id=1 "
        + "AND target_login='p14qa_south'";
    String before = scalar(sql);
    ack(south, 0x72DA, new byte[] {1});
    expect(north, 0xD2A3, request, false);
    String denied = scalar(sql);
    check(before.equals("0") && denied.equals(before), "declined request created a row");
    ack(south, 0x72DA, new byte[] {0});
    var application = expect(north, 0xD2A3, request, true);
    String after = scalar(sql);
    check(after.equals("1") && number(application, "TargetOidAccount") == 2L, "wrong target directory");
    check(number(application, "RequesterOidAccount") == 1L, "wrong sender directory");
    byte[] response = new PacketWriter().u32(2).u64(1L).bytes(wide("p14qa_north")).toByteArray();
    expect(south, 0xA682, response, true);
    check(hasBestFriend(2, "p14qa_north"), "reciprocal row");
    System.out.printf("{\"friend_business_sha256\":\"%s\",\"counts\":[%s,%s,%s]}%n", hash, before, denied, after);
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(
        dao, P12ConfiguredEventService.SCHOOL_DEFAULT_KEY, true, now - 60_000L, now + 60_000L);
    var firstVisit = expect(north, 0xD634, EMPTY, true);
    expect(north, 0xD634, EMPTY, false);
    check(number(firstVisit, "AccountAttendCount") == 1,
        "same-day account double counted");
    check("1".equals(scalar("SELECT count(*) FROM p14_school_attendance WHERE account_id=1"
        + " AND event_id=''")), "basic attendance must belong to the account");
    check("2".equals(scalar("SELECT count(*) FROM p14_school_attendance")), "attendance crossed accounts");
  }

  private void events() throws Exception {
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(dao, "lucky_draw:record", true, now - 60_000L, now + 60_000L);
    P12EventConfigStore.configureWindow(
        dao, P12ConfiguredEventService.PRESENT_READY_EVENT_KEY, true, now - 60_000L, now + 60_000L);
    P12EventConfigStore.configureWindow(dao, "school:Campus", true, now - 60_000L, now + 60_000L);
    expect(alice, 0x6008, EMPTY, false);
    expect(alice, 0x6008, wide("record"), false);
    for (int bad : new int[] {0, -1, Integer.MIN_VALUE, 100}) {
      byte[] invalid = new PacketWriter().bytes(wide("record")).u32(bad).toByteArray();
      expect(alice, 0x6008, invalid, false);
    }
    expect(alice, 0x6008, new PacketWriter().bytes(wide("unknown_event")).u32(1).toByteArray(), false);
    check(dao.loadEventProgress(101, "lucky_draw:record") == 0, "invalid event incremented");
    byte[] complete = new PacketWriter().bytes(wide("record")).u32(3).toByteArray();
    SocialBody eventBody = new SocialBody(new Packet(0x6008, raw(alice, 0x6008, complete)));
    check(eventBody.number() == 0, "lucky draw 0x6008 Result=0");
    check("record".equals(eventBody.id()), "event identity");
    check(eventBody.u16() == P12BinaryWireCodec.route(0x6008).fields().get(2).tag16()
        && eventBody.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "RewardIndexes array header");
    int rewardCount = eventBody.number();
    check(rewardCount == 3, "lucky draw granted 3 rewards");
    for (int i = 0; i < rewardCount; i++) {
      eventBody.number();
    }
    eventBody.done();
    check(dao.loadEventProgress(101, "lucky_draw:record") == 3, "event server progress updated");
    byte[] overflow = new PacketWriter().bytes(wide("record")).u32(Integer.MAX_VALUE).toByteArray();
    expect(alice, 0x6008, overflow, false);
    check(dao.loadEventProgress(101, "lucky_draw:record") == 3, "event overflow changed progress");
    expect(alice, 0x1E9B, new PacketWriter().u64(102).toByteArray(), false);
    expect(alice, 0x1E9B, new PacketWriter().u64(102).u32(2).toByteArray(), true);
    check(dao.loadEventProgress(101, "event_present_ready") == 2, "present progress updated");
    expect(alice, 0x8E56, EMPTY, false);
    expect(alice, 0x8E56, wide("UnregisteredCampus"), false);
    expect(alice, 0x8E56, wide("Campus"), true);
    expect(actor(104, FIRST, "Alice"), 0x8E56, wide("Campus"), false);
    check("1".equals(scalar("SELECT count(*) FROM p14_school_attendance")), "account scope");
    expect(alice, 0x15A9, EMPTY, false);
    dao.upsertProgressionState(101, "special_time_attack_state", "READY", 1);
    ack(alice, 0xE2DB, EMPTY);
    expect(alice, 0x15A9, EMPTY, false);
    check("EXPIRED".equals(dao.loadProgressionValue(101, "special_time_attack_state", "")), "expiry");
    ack(alice, 0xE5F2, new PacketWriter().u16(1).toByteArray());
    check(dao.loadProgressionLevel(101, "skill_tab_index", -1) == -1, "locked tab persisted");
    dao.upsertProgressionState(101, "extend_skill_tab", "UNLOCKED", 1);
    ack(alice, 0xE5F2, new PacketWriter().u16(1).toByteArray());
    ack(alice, 0xE5F2, new PacketWriter().u16(65535).toByteArray());
    check(dao.loadProgressionLevel(101, "skill_tab_index", -1) == 1, "invalid tab persisted");
    check(dao.getPreference(101, "skill_tab_index", "").isEmpty(), "duplicate preference path");
  }

  private void ability() {
    expect(alice, 0x3BAC, wide(EFFECT), false);
    dao.upsertProgressionState(101, "ability_points", EFFECT, 2);
    expect(alice, 0x3BAC, EMPTY, false);
    expect(alice, 0x3BAC, wide(""), false);
    expect(alice, 0x3BAC, wide("other"), false);
    expect(actor(101, SECOND, "Bob"), 0x3BAC, wide(EFFECT), false);
    check(dao.loadProgressionLevel(101, "ability_points", -1) == 2, "unbound spend");
    var level = expect(alice, 0x3BAC, wide(EFFECT), true);
    check(number(level, "AbilityPoint") == 1 && number(level, "Level") == 1, "wrong ability receipt");
    dao.upsertProgressionState(101, "ability_level", EFFECT, Integer.MAX_VALUE);
    expect(alice, 0x3BAC, wide(EFFECT), false);
    check(dao.loadProgressionLevel(101, "ability_points", -1) == 1, "late failure charged");
    check(dao.loadProgressionLevel(101, "ability:" + EFFECT, -1) == 1, "late failure upgraded");
    dao.upsertProgressionState(101, "ability_level", EFFECT, 1);
    expect(alice, 0x3BAC, wide(EFFECT), true);
    expect(alice, 0x3BAC, wide(EFFECT), false);
    check(dao.loadProgressionLevel(101, "ability_level", -1) == 2, "overspend");
  }

  private static byte[] create(String stage, int cost) {
    return new PacketWriter().bytes(wide("Duel")).u32(cost).bytes(wide("")).bytes(wide(stage)).toByteArray();
  }

  private static byte[] join(int room) {
    return new PacketWriter().u32(room).bytes(wide("")).toByteArray();
  }

  private static byte[] card(String id, boolean select) {
    return new PacketWriter().bytes(wide(id)).u8(select ? 1 : 0).toByteArray();
  }

  private void roomList(int room) {
    byte[] request = new PacketWriter().u32(1).u32(10).u32(0).u8(1).toByteArray();
    byte[] answer = raw(bob, 0x4921, request);
    SocialBody body = new SocialBody(new Packet(0x94EB, answer));
    check(body.number() == 0 && body.u16() == 14635 && body.u16() == 14652, "room list header");
    check(body.number() == 1 && body.u16() == P12BinaryWireCodec.itemTag16(0), "single room");
    check(body.u16() == 34721 && !body.bit() && !body.bit(), "room flags");
    check(body.number() == room && body.number() == 0, "room id and cost");
    check(body.id().equals("Duel") && body.id().equals("RgCd01_St01"), "room metadata");
    check(body.u16() == 6481 && body.u16() == 694, "host tag");
    check("Wind".equals(body.id()) && body.number() == 47, "actual host identity");
    check(body.u16() == 13817 && body.u16() == 694, "empty seat tag");
    check(body.text().isEmpty() && body.number() == 0, "invented guest");
    check(body.number() == 1 && body.number() == 1, "page counts");
    body.done();
  }

  private void selections() throws Exception {
    String seven = "Card_Growth_Ep03_DeadWalker";
    String five = "Card_Rg08Ed_Dragon_A";
    String three = "Card_Growth_Ep01_GoblinKuyan";
    expect(alice, 0x034B, card(three, true), false);
    expect(alice, 0xA3D6, new byte[] {1}, true);
    expect(bob, 0xA3D6, new byte[] {1}, true);
    ack(alice, 0xEB5B, EMPTY);
    expect(alice, 0x034B, card("unknown", true), false);
    expect(alice, 0x034B, card("Card_Cordis_Rg07_2_KoredisOgre", true), false);
    var debit = expect(alice, 0x034B, card(seven, true), true);
    check(number(debit, "BattleCost") == 8, "expected 15 - 7");
    expect(alice, 0x034B, card(seven, true), false);
    var debit2 = expect(alice, 0x034B, card(five, true), true);
    check(number(debit2, "BattleCost") == 3, "expected 8 - 5");
    expect(alice, 0x034B, card("Card_Rg08Ed_Dragon_B", true), false);
    var debit3 = expect(alice, 0x034B, card(three, true), true);
    check(number(debit3, "BattleCost") == 0, "full budget");
    var refund = expect(alice, 0x034B, card(five, false), true);
    check(number(refund, "BattleCost") == 5, "exact refund");
    expect(alice, 0x034B, card(five, false), false);
    expect(bob, 0x034B, card(five, true), true);
    verifyBoard(alice, 2, 0, true);
    verifyBoard(bob, 1, 2, false);
    expect(alice, 0x034B, card(five, true), false);
    ack(alice, 0x92C8, new PacketWriter().u32(8).u32(2).bytes(wide(seven)).toByteArray());
    ack(alice, 0x92C8, new PacketWriter().u32(2).u32(0).bytes(wide(seven)).toByteArray());
    check("0".equals(scalar("SELECT pos_x FROM p14_auto_card WHERE card_id='" + seven + "'")), "bad move");
    ack(alice, 0x92C8, new PacketWriter().u32(7).u32(2).bytes(wide(seven)).toByteArray());
    check("7".equals(scalar("SELECT pos_x FROM p14_auto_card WHERE card_id='" + seven + "'")), "move lost");
    ack(alice, 0x2EC2, EMPTY);
    check(rejectEnd(alice), "premature 0xDDCD before both POSITIONED accepted");
    ack(bob, 0x2EC2, EMPTY);
    check(rejectEnd(alice), "premature 0xDDCD before 0xD72B accepted");
    ack(alice, 0xD72B, EMPTY);
  }

  private void verifyBoard(Session player, int own, int rival, boolean owner) {
    SocialBody body = new SocialBody(new Packet(0x7358, raw(player, 0x3208, EMPTY)));
    check(body.u16() == 57788 && body.u16() == 52878, "own positions header");
    positions(body, own);
    check(body.u16() == 24159 && body.u16() == 52878, "other positions header");
    positions(body, rival);
    check(body.bit() == owner, "incorrect room ownership");
    check(body.bit() == (rival > 0), "wrong selection readiness");
    body.done();
  }

  private void positions(SocialBody body, int expected) {
    check(body.number() == expected, "position count");
    for (int index = 0; index < expected; index++) {
      check(body.u16() == P12BinaryWireCodec.mapKeyTag16(index) && body.u16() == 45978, "position key");
      int x = body.number();
      int y = body.number();
      check(x >= 0 && x < 8 && y >= 0 && y < 3 && body.id().startsWith("Card_"), "position record");
    }
  }

  private void unresolvedEnd() throws Exception {
    var route = P12BinaryWireCodec.route(0xDDCD);
    var liveA = new EmbeddedChannel();
    var liveB = new EmbeddedChannel();
    try {
      Session onlineA = new Session("local-channel-a", liveA, null);
      onlineA.characterId(101);
      onlineA.accountId(FIRST);
      onlineA.account("Alice");
      Session onlineB = new Session("local-channel-b", liveB, null);
      onlineB.characterId(102);
      onlineB.accountId(SECOND);
      onlineB.account("Bob");
      List<Packet> emittedA = new ArrayList<>();
      boolean handledA = P12WaveRouter.dispatch(db, P12WaveRouter.batchEngineFor(db), onlineA,
          new Packet(0xDDCD, ZenithSocialLoopback.businessWire(0xDDCD, EMPTY, 0)), emittedA::add);
      check(handledA && emittedA.size() == 1, "expected owner end reply, got " + emittedA.size());
      check(emittedA.getFirst().opcode() == route.s2cOpcode(), "unexpected owner reply opcode");
      var endA = P12BinaryWireCodec.decodeReply(route, emittedA.getFirst().body());
      long goldAfterFirst = Long.parseLong(scalar("SELECT gold FROM game_character WHERE id=101"));
      List<Packet> emittedB = new ArrayList<>();
      boolean handledB = P12WaveRouter.dispatch(db, P12WaveRouter.batchEngineFor(db), onlineB,
          new Packet(0xDDCD, ZenithSocialLoopback.businessWire(0xDDCD, EMPTY, 0)), emittedB::add);
      check(handledB && emittedB.size() == 1, "expected guest end reply, got " + emittedB.size());
      check(emittedB.getFirst().opcode() == route.s2cOpcode(), "unexpected guest reply opcode");
      var endB = P12BinaryWireCodec.decodeReply(route, emittedB.getFirst().body());
      int roundA = ((Number) endA.get("CurrentRound")).intValue();
      int roundB = ((Number) endB.get("CurrentRound")).intValue();
      check(roundA > 0 && roundA == roundB, "0x29F0 CurrentRound mismatch");
      check(endA.get("WonTeamType").equals(endB.get("WonTeamType")), "0x29F0 WonTeamType mismatch");
      String winnerName = String.valueOf(endA.get("WonTeamPlayerId"));
      check(("Wind".equals(winnerName) || "Snow".equals(winnerName))
          && winnerName.equals(endB.get("WonTeamPlayerId")), "0x29F0 WonTeamPlayerId mismatch");
      check(Boolean.TRUE.equals(endA.get("IsRoomOwner"))
          && Boolean.FALSE.equals(endB.get("IsRoomOwner")), "0x29F0 IsRoomOwner mismatch");
      check(Long.parseLong(scalar("SELECT gold FROM game_character WHERE id=101")) == goldAfterFirst,
          "second 0xDDCD double-credited gold");
      P12WaveRouter.flushBatchEngine(db);
      check("1".equals(scalar("SELECT hit_count FROM p12_wave_audit_log WHERE c2s_opcode=56781"
          + " AND character_id=101")), "settlement not audited");
    } finally {
      liveA.finishAndReleaseAll();
      liveB.finishAndReleaseAll();
    }
    check("1".equals(scalar("SELECT count(*) FROM p14_auto_battle_log")), "authoritative battle log missing");
    check("2".equals(scalar("SELECT count(*) FROM p14_auto_rating")), "rating rows missing");
    check("1".equals(scalar("SELECT sum(clear_count) FROM p12_autobattle_session")), "winner clear missing");
    int winnerId = Integer.parseInt(scalar("SELECT winner_id FROM p14_auto_battle_log LIMIT 1"));
    check(dao.loadProgressionLevel(winnerId, "autobattle_clears", 0) == 1, "winner progress missing");
    check(rejectEnd(alice), "3rd 0xDDCD by owner accepted");
    check(rejectEnd(bob), "3rd 0xDDCD by guest accepted");
    check("1".equals(scalar("SELECT count(*) FROM p14_auto_battle_log")), "duplicate 0xDDCD re-settled");
    check("0".equals(scalar("SELECT count(*) FROM character_inventory WHERE item_id NOT IN ('sentinel','Event_Bind_EnhanceStone')")),
        "unearned item");
    check("7".equals(scalar("SELECT stack_count FROM character_inventory WHERE id=8")), "lost material");
  }

  private boolean rejectEnd(Session player) {
    Map<String, Object> out = new java.util.HashMap<>();
    org.jfzr.pvp.arena.autobattle.AutoBattleRooms.apply(
        dao, player.characterId(), player, new Packet(0xDDCD, EMPTY), out);
    Object res = out.get("Result");
    return res instanceof Number n && n.intValue() != 0;
  }

  private void race(int number) throws Exception {
    List<Future<Map<String, Object>>> futures = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(2)) {
      for (Session player : List.of(bob, casey)) {
        futures.add(pool.submit(() -> reply(player, 0xEB2A, join(number))));
      }
      int accepted = 0;
      for (var future : futures) {
        if (number(future.get(), "Result") == 0) {
          accepted++;
        }
      }
      check(accepted == 1, "two guests won one seat");
    }
    check("2".equals(scalar("SELECT count(*) FROM p14_auto_seat")), "room overbooked");
  }

  private void rooms() throws Exception {
    expect(alice, 0xCE20, EMPTY, false);
    expect(alice, 0xCE20, create("missing", 0), false);
    expect(alice, 0xCE20, create("RgCd01_St01", 1), false);
    byte[] tooLong = new PacketWriter().bytes(wide("A".repeat(33))).u32(0)
        .bytes(wide("")).bytes(wide("RgCd01_St01")).toByteArray();
    expect(alice, 0xCE20, tooLong, false);
    var open = expect(alice, 0xCE20, create("RgCd01_St01", 0), true);
    int room = (int) number(open, "RoomNumber");
    check(room > 0, "bad room id");
    expect(alice, 0xCE20, create("RgCd01_St02", 0), false);
    expect(actor(104, FIRST, "Alice"), 0xEB2A, join(room), false);
    roomList(room);
    var guest = expect(bob, 0xEB2A, join(room), true);
    check(number(guest, "OwnerLevel") == 47 && "Wind".equals(guest.get("OwnerPlayerId")), "joined self");
    expect(casey, 0xEB2A, join(room), false);
    selections();
    unresolvedEnd();
    hardeningNegatives(room);
    expect(bob, 0x6162, wide("Wind"), false);
    expect(alice, 0x6162, wide("Snow"), true);
    check("0".equals(scalar("SELECT count(*) FROM p14_auto_card")), "cards retained after kick");
    race(room);
    expect(alice, 0x8EFD, EMPTY, true);
    check("0".equals(scalar("SELECT count(*) FROM p14_auto_room")), "owner left ghost room");
    check("0".equals(scalar("SELECT count(*) FROM p14_auto_seat")), "owner left ghost seats");
    autoBattleDisconnect();
  }

  private void autoBattleDisconnect() throws Exception {
    var open = expect(alice, 0xCE20, create("RgCd01_St01", 0), true);
    int room = (int) number(open, "RoomNumber");
    expect(bob, 0xEB2A, join(room), true);
    expect(alice, 0xA3D6, new byte[] {1}, true);
    expect(bob, 0xA3D6, new byte[] {1}, true);
    expect(alice, 0x034B, card("Card_Growth_Ep01_GoblinKuyan", true), true);
    expect(bob, 0x034B, card("Card_Rg08Ed_Dragon_A", true), true);
    verifyBoard(alice, 1, 0, true);
    verifyBoard(bob, 1, 1, false);
    check("LOCKED".equals(P12ProgressionMiscService.currentAutoBattleState(102)), "bob locked state");
    org.jfzr.pvp.arena.autobattle.AutoBattleRooms.onDisconnect(dao, 102);
    P12ProgressionMiscService.clearAutoBattleState(102);
    check("IDLE".equals(P12ProgressionMiscService.currentAutoBattleState(102)), "bob state cleared");
    check("1".equals(scalar("SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='FORFEIT_DISCONNECT'"
        + " AND winner_id=101 AND loser_id=102")), "forfeit battle log recorded");
    check("0".equals(scalar("SELECT count(*) FROM p14_auto_seat WHERE character_id=102")), "bob seat freed");
    check("WAITING".equals(scalar("SELECT state FROM p14_auto_seat WHERE character_id=101")), "owner reset to WAITING");
    check("0".equals(scalar("SELECT count(*) FROM p14_auto_card")), "all cards cleared on guest disconnect");
    expect(bob, 0xEB2A, join(room), true);
    org.jfzr.pvp.arena.autobattle.AutoBattleRooms.onDisconnect(dao, 101);
    P12ProgressionMiscService.clearAutoBattleState(101);
    check("IDLE".equals(P12ProgressionMiscService.currentAutoBattleState(101)), "owner state cleared");
    check("IDLE".equals(P12ProgressionMiscService.currentAutoBattleState(102)), "disbanded guest state cleared");
    check("0".equals(scalar("SELECT count(*) FROM p14_auto_room")), "owner disconnect disbanded room");
    check("0".equals(scalar("SELECT count(*) FROM p14_auto_seat")), "owner disconnect cleared all seats");
    expect(alice, 0xCE20, create("RgCd01_St01", 0), true);
    expect(alice, 0x8EFD, EMPTY, true);
  }

  private void hardeningNegatives(int room) throws Exception {
    // Locked phase: ready(false) and KickPlayer rejected; LeaveRoom forfeits ELO with 0 gold.
    expect(alice, 0xA3D6, new byte[] {1}, true);
    expect(bob, 0xA3D6, new byte[] {1}, true);
    expect(alice, 0x034B, card("Card_Growth_Ep03_DeadWalker", true), true);
    verifyBoard(alice, 1, 0, true);
    expect(bob, 0xA3D6, new byte[] {0}, false);
    expect(alice, 0x6162, wide("Snow"), false);
    int bobRatingBefore = Integer.parseInt(scalar("SELECT rating FROM p14_auto_rating WHERE character_id=102"));
    long aliceGoldBefore = Long.parseLong(scalar("SELECT gold FROM game_character WHERE id=101"));
    expect(bob, 0x8EFD, EMPTY, true);
    int bobRatingAfter = Integer.parseInt(scalar("SELECT rating FROM p14_auto_rating WHERE character_id=102"));
    check(bobRatingAfter < bobRatingBefore, "locked leave did not penalize ELO");
    check(Long.parseLong(scalar("SELECT gold FROM game_character WHERE id=101")) == aliceGoldBefore,
        "forfeit granted gold");
    // Oversized legacy title in DB does not break GetRoomList.
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p14_auto_room(title,stage_id,owner_id,cost) VALUES('"
          + "Z".repeat(40000) + "','RgCd01_St01',103,0)");
      st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state)"
          + " SELECT 103,1030,id,0,'WAITING' FROM p14_auto_room WHERE owner_id=103");
    }
    byte[] listReq = new PacketWriter().u32(1).u32(10).u32(0).u8(1).toByteArray();
    SocialBody listBody = new SocialBody(new Packet(0x94EB, raw(bob, 0x4921, listReq)));
    check(listBody.number() == 0 && listBody.u16() == 14635 && listBody.u16() == 14652,
        "room list failed with legacy oversized title");
    check(listBody.number() == 1, "oversized legacy room was not skipped cleanly");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p14_auto_room WHERE owner_id=103");
    }
    // Re-join bob so remaining rooms() kick/race checks continue cleanly.
    expect(bob, 0xEB2A, join(room), true);
  }

  private void bestFriendBlockNamespaceIsolation() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(2001,'AliceAcc'),(2002,'BobLogin'),"
          + "(2003,'ThirdAcc'),(2004,'CarolAcc')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(201,2001,0,'A1',50),(202,2002,0,'B1',50),"
          + "(203,2003,0,'BobLogin',50),(204,2004,0,'C1',50)");
    }
    Session a1 = actor(201, 2001L, "AliceAcc");
    Session b1 = actor(202, 2002L, "BobLogin");
    Session c1 = actor(204, 2004L, "CarolAcc");

    // 1. INV-08: A1 & B1(login=BobLogin) become best friends; A1 blocks third-party char named 'BobLogin'
    expect(a1, 0xD2A3, target("BobLogin", 2002L), true);
    expect(b1, 0xA682, bestResp(2, 2001L, "AliceAcc"), true);
    expect(a1, 0xC172, pair("BobLogin", "keep-memo"), true);
    expect(a1, 0xF391, wide("BobLogin"), true);
    check("BLOCKED".equals(dao.loadFriendRelations(201).get("BobLogin")),
        "third-party char BobLogin should be BLOCKED in p12_friend_relation");
    check(hasBestFriend(201, "BobLogin") && hasBestFriend(202, "AliceAcc"),
        "mutual best friend rows must stay intact after blocking same-name third-party char");
    check("keep-memo".equals(scalar(
        "SELECT memo FROM p12_best_friend_relation WHERE character_id=201 AND target_login='BobLogin'")),
        "best friend memo must remain intact");
    expect(a1, 0xC172, pair("BobLogin", "still-editable"), true);
    expect(a1, 0x5CC9, EMPTY, true);
    expect(b1, 0x4FB4, wide("AliceAcc"), true);

    // 2. Reverse scenario: A1 blocks actual best friend's character B1 -> both sides cleared & B1 quota freed
    expect(a1, 0xF391, wide("B1"), true);
    check("BLOCKED".equals(dao.loadFriendRelations(201).get("B1")), "B1 recorded as BLOCKED");
    check(bestFriendCount(201) == 0 && bestFriendCount(202) == 0,
        "blocking actual best friend char must clear both sides");
    expect(b1, 0xD2A3, target("CarolAcc", 2004L), true);
    expect(c1, 0xA682, bestResp(2, 2002L, "BobLogin"), true);
    check(hasBestFriend(202, "CarolAcc") && hasBestFriend(204, "BobLogin"),
        "B1 quota must be freed to establish new best friend with CarolAcc");
    expect(b1, 0x65EF, EMPTY, true);
    expect(a1, 0x2A79, wide("BobLogin"), true);
    expect(a1, 0x2A79, wide("B1"), true);

    // 3. Legacy migration: manually insert BEST_FRIEND in p12_friend_relation, then block same-name third-party char
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
          + "VALUES(201,'BobLogin','BEST_FRIEND','legacy-note',1),"
          + "(202,'AliceAcc','BEST_FRIEND','',1)");
    }
    expect(a1, 0xF391, wide("BobLogin"), true);
    check("BLOCKED".equals(dao.loadFriendRelations(201).get("BobLogin")),
        "BLOCKED written cleanly after legacy migration");
    check("0".equals(scalar("SELECT count(*) FROM p12_friend_relation WHERE relation_type='BEST_FRIEND'")),
        "legacy BEST_FRIEND rows must be removed from p12_friend_relation after migration");
    check(hasBestFriend(201, "BobLogin") && hasBestFriend(202, "AliceAcc"),
        "legacy BEST_FRIEND rows must be migrated into p12_best_friend_relation");
    check("legacy-note".equals(scalar(
        "SELECT memo FROM p12_best_friend_relation WHERE character_id=201 AND target_login='BobLogin'")),
        "migrated legacy memo must be preserved");
    expect(a1, 0x5CC9, EMPTY, true);
    expect(b1, 0x4FB4, wide("AliceAcc"), true);

    // 4. Defense in depth: BLOCKED must not overwrite non-FRIEND rows in p12_friend_relation
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
          + "VALUES(201,'C1','CUSTOM_LEGACY','',1)");
    }
    expect(a1, 0xF391, wide("C1"), false);
    check("CUSTOM_LEGACY".equals(dao.loadFriendRelations(201).get("C1")),
        "BLOCKED must not overwrite non-FRIEND relation_type");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_friend_relation WHERE character_id=201 AND target_name='C1'");
    }
    expect(a1, 0x65EF, EMPTY, true);
    expect(a1, 0x2A79, wide("BobLogin"), true);
  }

  private void run() throws Exception {
    selectedIdentity();
    missingFriends();
    friends();
    bestFriendAccountQuota();
    friendResponseGuards();
    bidirectionalCleanupAndBlockAcceptGuards();
    cleanupBannedAndSoftDeletedTargets();
    bestFriendBlockNamespaceIsolation();
    mentors();

    blockedSocialAndBestCleanup();
    mentorAccountBlocklistFlow();
    accountBlocklistAltAndSoftDeleteGuards();
    accountBlocklistVisibilityMemoAndUnblock();
    accountMutualBlockAndActiveMentorBreak();
    tutorial();
    events();
    pairedTutorialEvidence();
    pairedApplicationEvidence();
    ability();
    rooms();
    P12WaveRouter.flushBatchEngine(db);
    check(P12WaveRouter.batchEngineFor(db).errors() == 0, "unexpected SQL error");
    check("ok".equals(scalar("PRAGMA quick_check")), "DB consistency");
    check("0".equals(scalar("SELECT count(*) FROM pragma_foreign_key_check")), "dangling references");
    System.out.println("{\"assertions\":" + checks.get() + ",\"result\":\"PASS\"}");
  }

  public static void main(String[] args) throws Exception {
    boolean setRoot = false;
    if (System.getProperty("jfzr.resourceRoot") == null
        && System.getProperty("jfzr.resource.root") == null
        && !Files.isRegularFile(Path.of("../Resource/Common/Database/AutoBattleInfo.xml"))) {
      for (Path cand : List.of(Path.of("../../Resource"), Path.of("Resource"))) {
        if (Files.isRegularFile(cand.resolve("Common/Database/AutoBattleInfo.xml"))) {
          System.setProperty("jfzr.resourceRoot", cand.toAbsolutePath().normalize().toString());
          setRoot = true;
          break;
        }
      }
    }
    Path temporary = Files.createTempDirectory("zenith-social-");
    Path path = temporary.resolve("synthetic.db");
    try (Database db = new Database(path.toString())) {
      try {
        new ZenithSocialRegression(db).run();
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      if (setRoot) {
        System.clearProperty("jfzr.resourceRoot");
      }
      Files.deleteIfExists(path);
      Files.deleteIfExists(Path.of(path + "-wal"));
      Files.deleteIfExists(Path.of(path + "-shm"));
      Files.deleteIfExists(temporary);
    }
  }
}

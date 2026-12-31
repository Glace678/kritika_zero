/* 【模块职责】确定性红队测试：验证 L020 零信任黑名单/单向删好友/隐身 0 泄露、重登风暴消抖与 0xEBEA 字节对齐。
 * 【上游入口与下游输出】构造临时 SQLite 与可变 Clock，挂载 L020FriendMentorPushModule 并校验全部 S2C 帧。
 * 【线程模型与不变量】单测独立临时库并在 finally 中卸载静态回调与关闭数据库，不修改仓库任何状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 expansion/l020 任意类后运行本类 main。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l020.L020FriendMentorPushModule;
import org.jfzr.expansion.l020.L020MentoringInfoChangeCodec;
import org.jfzr.expansion.l020.L020ZeroTrustSocialPolicy;
import org.jfzr.expansion.l020.L020ZeroTrustSocialPolicy.AuditSnapshot;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.social.community.FriendPushBridge;

public final class L020FriendPrivacyAndStormTest {
  private static final long ACCT_VICTIM = 7001L;
  private static final long ACCT_FRIEND = 7002L;
  private static final long ACCT_ATTACKER = 7003L;

  private record SentFrame(int targetCharId, long targetAccountId, int opcode, byte[] payload) {}

  private static final class MutableClock extends Clock {
    private final AtomicLong epochMillis;

    MutableClock(long initialMillis) {
      this.epochMillis = new AtomicLong(initialMillis);
    }

    void advance(Duration delta) {
      epochMillis.addAndGet(delta.toMillis());
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(epochMillis.get());
    }
  }

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;
  private final SessionManager sessions = new SessionManager();
  private final List<SentFrame> sent = new CopyOnWriteArrayList<>();
  private final MutableClock clock = new MutableClock(1_700_000_000_000L);
  private final L020FriendMentorPushModule module;

  private final Session victimMain;
  private final Session victimAlt;
  private final Session friendMain;
  private final Session attackerMain;
  private final Session attackerAlt;

  private L020FriendPrivacyAndStormTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    this.dao = new P12WaveStateDao(db);
    seedDatabase();
    this.victimMain = registerSession("s-victim-1", 301, ACCT_VICTIM, "VictimAcct", "Village_Secret");
    this.victimAlt = registerSession("s-victim-2", 302, ACCT_VICTIM, "VictimAcct", "Town_02");
    this.friendMain = registerSession("s-friend-1", 303, ACCT_FRIEND, "FriendAcct", "Village_01");
    this.attackerMain = registerSession("s-atk-1", 304, ACCT_ATTACKER, "AttackerAcct", "Village_01");
    this.attackerAlt = registerSession("s-atk-2", 305, ACCT_ATTACKER, "AttackerAcct", "Village_01");
    this.module = L020FriendMentorPushModule.install(
        db,
        sessions,
        (session, packet) -> sent.add(
            new SentFrame(session.characterId(), session.accountId(), packet.opcode(), packet.body())),
        clock,
        Duration.ofSeconds(10));
  }

  private void seedDatabase() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      dao.ensureSchema(conn);
      L020ZeroTrustSocialPolicy.ensureSocialBlockTable(conn);
      st.execute(
          "INSERT INTO account(id,login) VALUES"
              + "(7001,'VictimAcct'),(7002,'FriendAcct'),(7003,'AttackerAcct')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES"
              + "(301,7001,0,'VictimMain',10,60),"
              + "(302,7001,1,'VictimAlt',20,55),"
              + "(303,7002,0,'FriendMain',10,60),"
              + "(304,7003,0,'AttackerMain',30,60),"
              + "(305,7003,1,'AttackerAlt',30,50)");
      st.execute(
          "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) VALUES"
              + "(301,'FriendMain','FRIEND','',1000),"
              + "(303,'VictimMain','FRIEND','',1000),"
              + "(301,'FriendAcct','BEST_FRIEND','',1000),"
              + "(303,'VictimAcct','BEST_FRIEND','',1000),"
              + "(301,'AttackerMain','FRIEND','',1000),"
              + "(304,'VictimMain','FRIEND','',1000),"
              + "(301,'AttackerAlt','FRIEND','',1000),"
              + "(305,'VictimMain','FRIEND','',1000)");
    }
  }

  private Session registerSession(
      String id, int charId, long accountId, String login, String stage) {
    Session s = new Session(id, new io.netty.channel.embedded.EmbeddedChannel(), Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.account(login);
    s.currentStage(stage);
    sessions.add(s);
    return s;
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks.incrementAndGet();
  }

  private void testNormalPushLoopAndFourS2cOpcodes() {
    sent.clear();
    check(P12SocialService.hasSocialPacketPusher(), "social pusher should be mounted");

    // 1. 正常好友上线触发 0x11B4 + 0xFE6F + 0x9E66
    P12SocialService.onCharacterOnline(dao, victimMain);
    check(hasFrame(303, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO),
        "mutual friend must receive 0x11B4");
    check(hasAccountFrame(ACCT_FRIEND, L020MentoringInfoChangeCodec.OP_S2C_UPDATE_BEST_FRIEND_ONLINE),
        "mutual best friend must receive 0xFE6F");
    check(hasFrame(301, L020MentoringInfoChangeCodec.OP_S2C_INIT_FRIEND),
        "actor must receive 0x9E66 InitFriend");

    // 2. 好友申请通知 0x6F0E
    sent.clear();
    FriendPushBridge.pushChangeFriendApplyInfo(303, 99L, 1, "VictimMain");
    check(hasFrame(303, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_APPLY_INFO),
        "0x6F0E ChangeFriendApplyInfo must be delivered");

    // 3. 0xEBEA MentoringInfoChange 推送与解码闭环
    sent.clear();
    boolean pushed = module.pushMentoringInfoChange(303, 7, "师徒点数+50");
    check(pushed, "0xEBEA push should return true for online target");
    SentFrame ebea = findFrame(303, L020MentoringInfoChangeCodec.OP_S2C_MENTORING_INFO_CHANGE);
    check(ebea != null, "target must receive 0xEBEA frame");
    var decoded = L020MentoringInfoChangeCodec.decodePayload(ebea.payload());
    check(decoded.type() == 7 && "师徒点数+50".equals(decoded.value()),
        "0xEBEA decoded payload mismatch: " + decoded);
  }

  private void testEbeaByteAlignment() {
    verifyEbeaCase(0, "");
    verifyEbeaCase(1, "MentorAccepted");
    verifyEbeaCase(-42, "师徒毕业奖励_2026");
    verifyEbeaCase(Integer.MAX_VALUE, "A");
  }

  private void verifyEbeaCase(int type, String value) {
    byte[] encoded = L020MentoringInfoChangeCodec.encodePayload(type, value);
    byte[] utf16 = (value + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    byte[] expected = new PacketWriter()
        .u32(type)
        .u16(value.length() + 1)
        .bytes(utf16)
        .toByteArray();
    check(Arrays.equals(encoded, expected),
        "0xEBEA manual byte alignment failed for type=" + type + " value=" + value);

    byte[] catalogBytes = P12BinaryWireCodec.encodeS2c(
        L020MentoringInfoChangeCodec.OP_S2C_MENTORING_INFO_CHANGE,
        Map.of("Type", type, "Value", value)).body();
    check(Arrays.equals(encoded, catalogBytes),
        "0xEBEA mismatch against P12BinaryWireCodec catalog for type=" + type);

    Map<String, Object> catalogDecoded = P12BinaryWireCodec.decodeS2c(
        L020MentoringInfoChangeCodec.OP_S2C_MENTORING_INFO_CHANGE, encoded);
    check(((Number) catalogDecoded.get("Type")).intValue() == type
        && value.equals(catalogDecoded.get("Value")),
        "P12BinaryWireCodec decodeS2c mismatch: " + catalogDecoded);

    var roundTrip = L020MentoringInfoChangeCodec.decodePayload(encoded);
    check(roundTrip.type() == type && value.equals(roundTrip.value()),
        "L020MentoringInfoChangeCodec round-trip mismatch: " + roundTrip);
  }

  private void testBlacklistZeroLeakSameAndCrossCharacter() throws Exception {
    clock.advance(Duration.ofSeconds(15));
    // 场景 A：VictimAlt 通过 p12_friend_relation 拉黑 AttackerMain（跨角色小号拉黑）
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
              + "VALUES(302,'AttackerMain','BLOCKED','spam',2000)");
    }
    long beforeBlacklist = module.auditSnapshot().blockedByBlacklist();
    sent.clear();
    FriendPushBridge.pushChangeFriendInfo(304, "VictimMain", "OnLine", "", true, 0L);
    FriendPushBridge.pushChangeFriendInfo(305, "VictimMain", "OnLine", "", true, 0L);
    FriendPushBridge.pushBestFriendOnline(ACCT_ATTACKER, "VictimAcct", true);
    P12SocialService.socialPacketPusher().pushToCharacter(
        305,
        L020MentoringInfoChangeCodec.OP_S2C_INIT_FRIEND,
        encodeInitFriend("VictimMain", "CH-99", "秘密频道", 99999));

    check(countFramesForAccount(ACCT_ATTACKER) == 0,
        "cross-character block must leak 0 frames to attacker main & alt");
    check(module.auditSnapshot().blockedByBlacklist() >= beforeBlacklist + 4,
        "blacklist audit counter must increment");

    // 场景 B：移除 p12_friend_relation BLOCKED，改由账号级表 p12_social_block 拉黑
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_friend_relation WHERE relation_type='BLOCKED'");
      st.execute(
          "INSERT INTO p12_social_block(blocker_account_id,blocked_account_id,created_at) "
              + "VALUES(7001,7003,3000)");
    }
    long beforeTableBlock = module.auditSnapshot().blockedByBlacklist();
    sent.clear();
    FriendPushBridge.pushChangeFriendInfo(304, "VictimMain", "OnLine", "", true, 0L);
    FriendPushBridge.pushChangeFriendInfo(305, "VictimMain", "OnLine", "", true, 0L);
    FriendPushBridge.pushBestFriendOnline(ACCT_ATTACKER, "VictimAcct", true);
    P12SocialService.socialPacketPusher().pushToCharacter(
        304,
        L020MentoringInfoChangeCodec.OP_S2C_INIT_FRIEND,
        encodeInitFriend("VictimMain", "CH-99", "秘密频道", 99999));

    check(countFramesForAccount(ACCT_ATTACKER) == 0,
        "p12_social_block account block must leak 0 frames (including InitFriend location)");
    check(module.auditSnapshot().blockedByBlacklist() >= beforeTableBlock + 4,
        "p12_social_block audit counter must increment");

    // 清理黑名单表以便后续测试
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_social_block");
    }
  }

  private void testUnilateralDeleteZeroLeak() throws Exception {
    clock.advance(Duration.ofSeconds(15));
    // VictimMain 单向删除 AttackerMain，仅保留 AttackerMain -> VictimMain 单向记录
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "DELETE FROM p12_friend_relation WHERE character_id=301 AND target_name='AttackerMain' "
              + "AND relation_type='FRIEND'");
      st.execute(
          "INSERT OR REPLACE INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
              + "VALUES(304,'VictimAcct','BEST_FRIEND','',4000)");
    }
    long beforeNonMutual = module.auditSnapshot().blockedByNonMutualFriend();
    sent.clear();
    FriendPushBridge.pushChangeFriendInfo(304, "VictimMain", "OnLine", "", true, 0L);
    FriendPushBridge.pushBestFriendOnline(ACCT_ATTACKER, "VictimAcct", true);
    P12SocialService.socialPacketPusher().pushToCharacter(
        304,
        L020MentoringInfoChangeCodec.OP_S2C_INIT_FRIEND,
        encodeInitFriend("VictimMain", "CH-01", "艾尔特里亚1线", 12345));

    check(countFramesForChar(304) == 0 && countFramesForAccount(ACCT_ATTACKER) == 0,
        "unilateral friend deletion must leak 0 frames");
    check(module.auditSnapshot().blockedByNonMutualFriend() >= beforeNonMutual + 3,
        "non-mutual friend audit counter must increment");
  }

  private void testStealthModeZeroLeak() throws Exception {
    clock.advance(Duration.ofSeconds(15));
    // 方式 1：通过 p12_player_preferences 开启隐身
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO p12_player_preferences(character_id,pref_key,pref_value,updated_at) "
              + "VALUES(301,'friend_invisible','true',5000)");
    }
    check(P12SocialService.socialPresenceLookup().findOnlineCharacter(301).isEmpty(),
        "stealth character must be hidden from presence lookup");
    check(!P12SocialService.socialPresenceLookup().isAccountOnline(ACCT_VICTIM),
        "stealth account must be hidden from account online lookup");

    long beforeInvisible = module.auditSnapshot().blockedByInvisible();
    sent.clear();
    FriendPushBridge.pushChangeFriendInfo(303, "VictimMain", "OnLine", "", true, 0L);
    FriendPushBridge.pushBestFriendOnline(ACCT_FRIEND, "VictimAcct", true);
    P12SocialService.socialPacketPusher().pushToCharacter(
        303,
        L020MentoringInfoChangeCodec.OP_S2C_INIT_FRIEND,
        encodeInitFriend("VictimMain", "CH-01", "艾尔特里亚1线", 8888));

    check(countFramesForChar(303) == 0, "DB stealth mode must leak 0 frames");
    check(module.auditSnapshot().blockedByInvisible() >= beforeInvisible + 3,
        "invisible audit counter must increment");

    // 方式 2：清除 DB 偏好，使用运行时开关测试隐身
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_player_preferences WHERE character_id=301");
    }
    module.setCharacterInvisible(301, true);
    sent.clear();
    FriendPushBridge.pushChangeFriendInfo(303, "VictimMain", "OnLine", "", true, 0L);
    check(countFramesForChar(303) == 0, "runtime stealth mode must leak 0 frames");
    module.setCharacterInvisible(301, false);
    check(P12SocialService.socialPresenceLookup().findOnlineCharacter(301).isPresent(),
        "clearing stealth must restore presence lookup");
  }

  private void testRelogStormDebouncingAndCooldownBlockRecheck() throws Exception {
    clock.advance(Duration.ofSeconds(15));
    long beforeSuppressed = module.auditSnapshot().suppressedByDebounce();
    sent.clear();

    // 1 秒内恶意脚本连续上下线 10 次（每 100ms 一次：t=0.0s true, 0.1s false, ..., 0.9s false）
    for (int i = 0; i < 10; i++) {
      boolean online = (i % 2 == 0);
      FriendPushBridge.pushChangeFriendInfo(303, "VictimMain", "OnLine", "", online, 0L);
      FriendPushBridge.pushBestFriendOnline(ACCT_FRIEND, "VictimAcct", online);
      clock.advance(Duration.ofMillis(100));
    }

    // 单 10 秒冷却窗口内，好友侧收帧至多 1 次（0x11B4 1 帧 + 0xFE6F 1 帧）
    int friendChangeInWindow = countFramesByOpcode(303, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO);
    int bestOnlineInWindow = countAccountFramesByOpcode(
        ACCT_FRIEND, L020MentoringInfoChangeCodec.OP_S2C_UPDATE_BEST_FRIEND_ONLINE);
    check(friendChangeInWindow == 1,
        "10 relogs in 1s must emit at most 1 0x11B4 in cooldown window, got " + friendChangeInWindow);
    check(bestOnlineInWindow == 1,
        "10 relogs in 1s must emit at most 1 0xFE6F in cooldown window, got " + bestOnlineInWindow);
    check(module.auditSnapshot().suppressedByDebounce() >= beforeSuppressed + 18,
        "9 suppressed flaps x 2 opcodes must be audited");

    // 窗口未到期前 flushDue 不得下发
    check(module.flushDue() == 0, "flushDue before cooldown expiry must emit 0");

    // 推进时钟至 10 秒窗口末，尾部合并状态（最终 offline=false）应仅同步 1 次
    clock.advance(Duration.ofSeconds(10));
    int flushed = module.flushDue();
    check(flushed == 2, "expected 1 trailing 0x11B4 + 1 trailing 0xFE6F, got " + flushed);
    SentFrame lastChange = findLastFrame(303, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> changeDecoded = P12BinaryWireCodec.decodeS2c(
        L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO, lastChange.payload());
    check(Boolean.FALSE.equals(changeDecoded.get("Value2")),
        "trailing coalesced state must reflect final offline=false");

    // 验证冷却窗口期间拉黑，窗口到期 flushDue 重新校验零信任并丢弃
    clock.advance(Duration.ofSeconds(15));
    sent.clear();
    FriendPushBridge.pushChangeFriendInfo(303, "VictimMain", "Memo", "备注1", false, 0L);
    FriendPushBridge.pushChangeFriendInfo(303, "VictimMain", "Memo", "备注2", false, 0L);
    check(countFramesByOpcode(303, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO) == 1,
        "memo storm must be debounced within cooldown window");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO p12_social_block(blocker_account_id,blocked_account_id,created_at) "
              + "VALUES(7001,7002,9000)");
    }
    clock.advance(Duration.ofSeconds(11));
    sent.clear();
    int leakedAfterBlock = module.flushDue();
    check(leakedAfterBlock == 0 && countFramesForChar(303) == 0,
        "blocking during cooldown must suppress trailing flush with 0 leak");
  }

  private static byte[] encodeInitFriend(
      String characterName, String channelId, String channelName, int stageHash) {
    return P12BinaryWireCodec.encodeS2c(
        L020MentoringInfoChangeCodec.OP_S2C_INIT_FRIEND,
        Map.of(
            "CharacterName", characterName,
            "ChannelId", channelId,
            "ChannelName", channelName,
            "CurrentStageHash", stageHash,
            "OnLine", true,
            "IsParty", false,
            "PvpGradeNumber", 5))
        .body();
  }

  private boolean hasFrame(int charId, int opcode) {
    return findFrame(charId, opcode) != null;
  }

  private SentFrame findFrame(int charId, int opcode) {
    for (SentFrame frame : sent) {
      if (frame.targetCharId() == charId && frame.opcode() == opcode) {
        return frame;
      }
    }
    return null;
  }

  private SentFrame findLastFrame(int charId, int opcode) {
    for (int i = sent.size() - 1; i >= 0; i--) {
      SentFrame frame = sent.get(i);
      if (frame.targetCharId() == charId && frame.opcode() == opcode) {
        return frame;
      }
    }
    return null;
  }

  private boolean hasAccountFrame(long accountId, int opcode) {
    return countAccountFramesByOpcode(accountId, opcode) > 0;
  }

  private int countFramesForChar(int charId) {
    int count = 0;
    for (SentFrame frame : sent) {
      if (frame.targetCharId() == charId) {
        count++;
      }
    }
    return count;
  }

  private int countFramesForAccount(long accountId) {
    int count = 0;
    for (SentFrame frame : sent) {
      if (frame.targetAccountId() == accountId) {
        count++;
      }
    }
    return count;
  }

  private int countFramesByOpcode(int charId, int opcode) {
    int count = 0;
    for (SentFrame frame : sent) {
      if (frame.targetCharId() == charId && frame.opcode() == opcode) {
        count++;
      }
    }
    return count;
  }

  private int countAccountFramesByOpcode(long accountId, int opcode) {
    int count = 0;
    for (SentFrame frame : sent) {
      if (frame.targetAccountId() == accountId && frame.opcode() == opcode) {
        count++;
      }
    }
    return count;
  }

  private void close() {
    module.uninstall();
    P12FriendMentorService.setPushHook(null);
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l020-privacy-storm-");
    Path dbPath = tempDir.resolve("l020.db");
    Database db = new Database(dbPath.toString());
    L020FriendPrivacyAndStormTest test = new L020FriendPrivacyAndStormTest(db);
    try {
      test.testNormalPushLoopAndFourS2cOpcodes();
      test.testEbeaByteAlignment();
      test.testBlacklistZeroLeakSameAndCrossCharacter();
      test.testUnilateralDeleteZeroLeak();
      test.testStealthModeZeroLeak();
      test.testRelogStormDebouncingAndCooldownBlockRecheck();
      AuditSnapshot audit = test.module.auditSnapshot();
      System.out.println(
          "PASS L020FriendPrivacyAndStormTest checks=" + test.checks.get() + " audit=" + audit);
    } finally {
      test.close();
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }
}

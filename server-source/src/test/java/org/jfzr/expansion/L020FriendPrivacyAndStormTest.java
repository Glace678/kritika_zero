/* 【模块职责】确定性红队测试：验证 L020 零信任黑名单/单向删好友/隐身 0 泄露、重登风暴消抖与 0xEBEA 字节对齐。
 * 【上游入口与下游输出】构造临时 SQLite 与可变 Clock，挂载 L020FriendMentorPushModule 并校验全部 S2C 帧。
 * 【线程模型与不变量】单测独立临时库并在 finally 中卸载静态回调与关闭数据库，不修改仓库任何状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 expansion/l020 任意类后运行本类 main。
 */

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l020.L020BroadcastDebouncer;
import org.jfzr.expansion.l020.L020BroadcastDebouncer.DebounceKey;
import org.jfzr.expansion.l020.L020FramePrivacyGuard_PR872;
import org.jfzr.expansion.l020.L020FriendMentorPushModule;
import org.jfzr.expansion.l020.L020MentoringInfoChangeCodec;
import org.jfzr.expansion.l020.L020ZeroTrustSocialPolicy;
import org.jfzr.expansion.l020.L020ZeroTrustSocialPolicy.AuditSnapshot;
import org.jfzr.expansion.l020.L020ZeroTrustSocialPolicy.Decision;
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

    // 3. 0xEBEA MentoringInfoChange 推送与解码闭环（带发起方身份）
    sent.clear();
    boolean pushed = module.pushMentoringInfoChange(301, 303, 7, "师徒点数+50");
    check(pushed, "0xEBEA push should return true for online non-blocked target");
    SentFrame ebea = findFrame(303, L020MentoringInfoChangeCodec.OP_S2C_MENTORING_INFO_CHANGE);
    check(ebea != null, "target must receive 0xEBEA frame");
    var decoded = L020MentoringInfoChangeCodec.decodePayload(ebea.payload());
    check(decoded.type() == 7 && "师徒点数+50".equals(decoded.value()),
        "0xEBEA decoded payload mismatch: " + decoded);

    // 4. 正常挚友礼物同步 0x18E8 放行
    sent.clear();
    FriendPushBridge.pushBestFriendGiftCount(ACCT_FRIEND, "FriendAcct", "VictimAcct", 3);
    check(hasAccountFrame(ACCT_FRIEND, L020MentoringInfoChangeCodec.OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT),
        "mutual best friend must receive 0x18E8 UpdateBestFriendGiftCount");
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

    // 清理黑名单表以便后续测试
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_social_block");
    }
  }

  private void testFailClosedAndAllOpcodeRedTeam() throws Exception {
    clock.advance(Duration.ofSeconds(15));
    // 准备软删角色与封禁账号角色
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_social_block");
      st.execute("INSERT OR REPLACE INTO account(id,login,banned) VALUES(7099,'BannedAcct',1)");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at) VALUES"
              + "(398,7001,2,'DeletedChar',10,10,12345),"
              + "(399,7099,0,'BannedChar',10,10,NULL)");
    }

    L020ZeroTrustSocialPolicy directPolicy = new L020ZeroTrustSocialPolicy(db);
    check(directPolicy.authorizeNotBlockedByCharId(0L, 303L) == Decision.BLOCKED_INVALID_IDENTITY,
        "actorId=0 must fail closed");
    check(directPolicy.authorizeNotBlockedByCharId(-1L, 303L) == Decision.BLOCKED_INVALID_IDENTITY,
        "actorId=-1 must fail closed");
    check(directPolicy.authorizeNotBlockedByCharId((long) Integer.MAX_VALUE + 1L, 303L)
            == Decision.BLOCKED_INVALID_IDENTITY,
        "actorId>Integer.MAX_VALUE must fail closed");
    check(directPolicy.authorizeNotBlockedByCharId(398L, 303L) == Decision.BLOCKED_INVALID_IDENTITY,
        "soft-deleted character must fail closed");
    check(directPolicy.authorizeNotBlockedByCharId(399L, 303L) == Decision.BLOCKED_INVALID_IDENTITY,
        "banned account character must fail closed");
    check(directPolicy.auditSnapshot().blockedByInvalidIdentity() == 5L,
        "direct policy blockedByInvalidIdentity must equal 5");
    check(directPolicy.isCharacterInvisible(0) && directPolicy.isCharacterInvisible(-1)
            && directPolicy.isCharacterInvisible(398) && directPolicy.isCharacterInvisible(399),
        "invalid/deleted/banned characters must be treated as invisible (fail-closed)");

    // 拉黑 7001 <-> 7003
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO p12_social_block(blocker_account_id,blocked_account_id,created_at) "
              + "VALUES(7001,7003,10000)");
    }
    long beforeInvalid = module.auditSnapshot().blockedByInvalidIdentity();
    long beforeBlacklist = module.auditSnapshot().blockedByBlacklist();
    sent.clear();

    // 1. 未登记 Opcode（角色级与账号级）一律 Fail-Closed
    P12SocialService.socialPacketPusher().pushToCharacter(303, 0x1234, new byte[] {1, 2, 3});
    P12SocialService.socialPacketPusher().pushToAccount(ACCT_FRIEND, 0x5678, new byte[] {4, 5, 6});

    // 2. 0x5538 BestFriendList 含黑名单目标被拦截
    Map<String, Object> blockedBestList = new LinkedHashMap<>();
    blockedBestList.put("Result", 0);
    blockedBestList.put("OidAccount", ACCT_ATTACKER);
    blockedBestList.put("AccountId", "AttackerAcct");
    blockedBestList.put("AcceptType", 1);
    blockedBestList.put("GiftCount", 0);
    blockedBestList.put("Memo", "");
    blockedBestList.put("IsOnLine", true);
    byte[] blockedBestListPayload = P12BinaryWireCodec.encodeS2c(
        L020MentoringInfoChangeCodec.OP_S2C_BEST_FRIEND_LIST, blockedBestList).body();
    P12SocialService.socialPacketPusher().pushToCharacter(
        301, L020MentoringInfoChangeCodec.OP_S2C_BEST_FRIEND_LIST, blockedBestListPayload);

    // 3. 0x18E8 UpdateBestFriendGiftCount 黑名单双方被拦截
    FriendPushBridge.pushBestFriendGiftCount(ACCT_ATTACKER, "AttackerAcct", "VictimAcct", 1);

    // 4. 0x6F0E 空 Value1 强制拒绝
    FriendPushBridge.pushChangeFriendApplyInfo(303, 101L, 1, "");
    FriendPushBridge.pushChangeFriendApplyInfo(303, 102L, 1, "   ");

    // 5. handleMentorPush 传入空 Map.of()（模拟 P12FriendMentorService.java:617）Fail-Closed 拒绝
    module.handleMentorPush(303L, 57063, Map.of());

    // 6. 旧 3 参 pushMentoringInfoChange 无发起方 Fail-Closed 拒绝
    @SuppressWarnings("deprecation")
    boolean deprecatedPushed = module.pushMentoringInfoChange(303L, 1, "no-actor");
    check(!deprecatedPushed, "deprecated 3-arg pushMentoringInfoChange must fail closed");

    // 7. 带发起方的 0xEBEA 对黑名单双方拒绝
    boolean blockedEbea = module.pushMentoringInfoChange(301L, 304L, 2, "secret");
    check(!blockedEbea, "0xEBEA between blacklisted characters must be blocked");

    check(sent.isEmpty(), "red-team fail-closed cases must emit 0 frames, got " + sent.size());
    check(module.auditSnapshot().blockedByInvalidIdentity() >= beforeInvalid + 6L,
        "blockedByInvalidIdentity must increment for all invalid/unregistered/empty-actor pushes");
    check(module.auditSnapshot().blockedByBlacklist() >= beforeBlacklist + 3L,
        "blockedByBlacklist must increment for 0x5538, 0x18E8, and 0xEBEA blacklist blocks");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_social_block");
    }
  }

  private void testFriendDeletePushRecoveryAndBlacklistIsolation() throws Exception {
    clock.advance(Duration.ofSeconds(15));
    // 场景 A：模拟 FriendRequests.cleanupPlayerRelation 先删除双方 p12_friend_relation 行，再发 0x11B4 Delete
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_social_block");
      st.execute(
          "DELETE FROM p12_friend_relation WHERE "
              + "(character_id=301 AND target_name='FriendMain' AND relation_type='FRIEND') OR "
              + "(character_id=303 AND target_name='VictimMain' AND relation_type='FRIEND')");
    }
    sent.clear();
    FriendPushBridge.pushChangeFriendInfo(303, "VictimMain", "Delete", "", false, 0L);
    check(countFramesByOpcode(303, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO) == 1,
        "post-commit 0x11B4 Delete must be delivered to non-blocked former friend");
    SentFrame deleteFrame = findFrame(303, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> decodedDelete = P12BinaryWireCodec.decodeS2c(
        L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO, deleteFrame.payload());
    check("Delete".equals(decodedDelete.get("ChangeType")),
        "delivered 0x11B4 must carry ChangeType=Delete");

    // 场景 B：已互拉黑双方发送 0x11B4 Delete 仍必须严格拦截
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO p12_social_block(blocker_account_id,blocked_account_id,created_at) "
              + "VALUES(7001,7002,11000)");
    }
    long beforeBlacklist = module.auditSnapshot().blockedByBlacklist();
    sent.clear();
    FriendPushBridge.pushChangeFriendInfo(303, "VictimMain", "Delete", "", false, 0L);
    check(countFramesForChar(303) == 0, "0x11B4 Delete between blacklisted accounts must emit 0 frames");
    check(module.auditSnapshot().blockedByBlacklist() == beforeBlacklist + 1L,
        "blockedByBlacklist must increment for blacklisted 0x11B4 Delete");

    // 恢复测试基线状态
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_social_block");
      st.execute(
          "INSERT OR REPLACE INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) VALUES"
              + "(301,'FriendMain','FRIEND','',1000),"
              + "(303,'VictimMain','FRIEND','',1000)");
    }
  }

  private void testBoundedDebouncerSignatureOrderAndApplyStorm() {
    // 1. 有界容量测试：maxSlots=16 下提交 64 个不同 DebounceKey
    MutableClock localClock = new MutableClock(2_000_000_000_000L);
    L020BroadcastDebouncer bounded =
        new L020BroadcastDebouncer(localClock, Duration.ofSeconds(10), 16, () -> {});
    for (int i = 0; i < 64; i++) {
      DebounceKey key = new DebounceKey("actor:" + i, "char", 1000L + i, "OnLine");
      bounded.submit(key, "online=true", () -> true, () -> {});
      check(bounded.slotCount() <= 16, "debouncer slotCount must never exceed maxSlots=16");
      localClock.advance(Duration.ofMillis(10));
    }
    check(bounded.evictedCount() >= 48L, "at least 48 slots should have been evicted");

    // 2. recheckAllowed 失败不污染 lastEmittedSignature
    AtomicBoolean allowed = new AtomicBoolean(true);
    AtomicInteger emitted = new AtomicInteger();
    DebounceKey stealthKey = new DebounceKey("actor:stealth", "char", 303L, "OnLine");
    check(bounded.submit(stealthKey, "state-A", allowed::get, emitted::incrementAndGet),
        "initial state-A should emit immediately");
    localClock.advance(Duration.ofSeconds(1));
    check(!bounded.submit(stealthKey, "state-B", allowed::get, emitted::incrementAndGet),
        "state-B inside cooldown should be suppressed");
    allowed.set(false);
    localClock.advance(Duration.ofSeconds(10));
    check(bounded.flushDue() == 0, "flushDue while invisible must emit 0");
    check(emitted.get() == 1, "emitted count must remain 1 after rejected flush");

    allowed.set(true);
    localClock.advance(Duration.ofSeconds(1));
    check(bounded.submit(stealthKey, "state-B", allowed::get, emitted::incrementAndGet),
        "re-submitting state-B after stealth cleared must emit immediately");
    check(emitted.get() == 2, "emitted count must become 2 after stealth cleared");

    // 3. 0x6F0E 申请/取消风暴短窗口限流
    clock.advance(Duration.ofSeconds(15));
    long beforeSuppressed = module.auditSnapshot().suppressedByDebounce();
    sent.clear();
    for (int i = 0; i < 10; i++) {
      int applyType = (i % 2 == 0) ? 1 : 2;
      FriendPushBridge.pushChangeFriendApplyInfo(303, 500L + i, applyType, "VictimMain");
      clock.advance(Duration.ofMillis(100));
    }
    int applyImmediate = countFramesByOpcode(
        303, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_APPLY_INFO);
    check(applyImmediate == 1,
        "10 rapid 0x6F0E apply/cancel pushes must emit only 1 immediately, got " + applyImmediate);
    check(module.auditSnapshot().suppressedByDebounce() >= beforeSuppressed + 9L,
        "9 suppressed 0x6F0E storm pushes must be audited");
    clock.advance(Duration.ofSeconds(4));
    int applyFlushed = module.flushDue();
    check(applyFlushed == 1, "trailing coalesced 0x6F0E should flush once after 3s cooldown, got " + applyFlushed);
  }

  private void testEbeaEmbeddedNulMalformedTypeAndSessionPrivacyGate() {
    // 1. 0xEBEA 内嵌 NUL 编解码拦截
    boolean encodeThrew = false;
    try {
      L020MentoringInfoChangeCodec.encodePayload(1, "hello\0world");
    } catch (IllegalArgumentException expected) {
      encodeThrew = true;
    }
    check(encodeThrew, "encodePayload must reject embedded NUL");

    boolean decodeThrew = false;
    try {
      byte[] badPayload = new PacketWriter()
          .u32(1)
          .u16(4)
          .bytes("a\0b\0".getBytes(StandardCharsets.UTF_16LE))
          .toByteArray();
      L020MentoringInfoChangeCodec.decodePayload(badPayload);
    } catch (IllegalArgumentException expected) {
      decodeThrew = true;
    }
    check(decodeThrew, "decodePayload must reject embedded NUL");

    // 2. extractType 非数字字符串 "abc" 不导致未捕获异常崩溃
    boolean malformedTypeThrew = false;
    try {
      L020MentoringInfoChangeCodec.encodePayload(Map.of("Type", "abc", "Value", "x"));
    } catch (IllegalArgumentException expected) {
      malformedTypeThrew = true;
    }
    check(malformedTypeThrew, "encodePayload(Map) must throw IllegalArgumentException for Type='abc'");

    sent.clear();
    module.handleMentorPush(
        303L,
        L020MentoringInfoChangeCodec.OP_S2C_MENTORING_INFO_CHANGE,
        Map.of("OidPlayer", 301L, "Type", "abc", "Value", "x"));
    check(sent.isEmpty(), "malformed Type='abc' in handleMentorPush must drop safely without crash");

    // 3. L020FramePrivacyGuard_PR872 覆盖 0xEBEA
    check(L020FramePrivacyGuard_PR872.isSensitive(
            L020MentoringInfoChangeCodec.OP_S2C_MENTORING_INFO_CHANGE),
        "L020FramePrivacyGuard_PR872 must mark 0xEBEA as sensitive");

    // 4. 会话资格与隐私门禁校验：stage==null、channel 失活、revoked、accountId/characterId 失配均 0 帧
    clock.advance(Duration.ofSeconds(15));
    Session originalFriend = friendMain;
    sessions.remove(originalFriend);

    EmbeddedChannel nullStageCh = new EmbeddedChannel();
    EmbeddedChannel closedCh = new EmbeddedChannel();
    EmbeddedChannel revokedCh = new EmbeddedChannel();
    EmbeddedChannel mismatchAcctCh = new EmbeddedChannel();
    EmbeddedChannel switchedCharCh = new EmbeddedChannel();
    try {
      Session nullStageSession = new Session("s-null-stage", nullStageCh, null);
      nullStageSession.characterId(303);
      nullStageSession.accountId(ACCT_FRIEND);
      sessions.add(nullStageSession);
      sent.clear();
      check(!module.pushMentoringInfoChange(301L, 303L, 1, "test"),
          "stage==null session must be rejected");
      sessions.remove(nullStageSession);

      Session closedSession = new Session("s-closed-ch", closedCh, Stage.GAME);
      closedSession.characterId(303);
      closedSession.accountId(ACCT_FRIEND);
      closedCh.close().syncUninterruptibly();
      sessions.add(closedSession);
      check(!module.pushMentoringInfoChange(301L, 303L, 1, "test"),
          "inactive channel session must be rejected");
      sessions.remove(closedSession);

      Session revokedSession = new Session("s-revoked", revokedCh, Stage.GAME);
      revokedSession.characterId(303);
      revokedSession.accountId(ACCT_FRIEND);
      revokedSession.revoke();
      sessions.add(revokedSession);
      check(!module.pushMentoringInfoChange(301L, 303L, 1, "test"),
          "revoked session must be rejected");
      sessions.remove(revokedSession);

      Session mismatchAcctSession = new Session("s-mismatch-acct", mismatchAcctCh, Stage.GAME);
      mismatchAcctSession.characterId(303);
      mismatchAcctSession.accountId(ACCT_ATTACKER);
      sessions.add(mismatchAcctSession);
      check(!module.pushMentoringInfoChange(301L, 303L, 1, "test"),
          "account-mismatched session must be rejected");
      sessions.remove(mismatchAcctSession);

      // 绑定为 VictimMain(301)，随后原地切角为 VictimAlt(302) 但未重新绑定 -> 隐私门禁拦截
      Session switchedSession = new Session("s-char-switch", switchedCharCh, Stage.GAME);
      switchedSession.characterId(301);
      switchedSession.accountId(ACCT_VICTIM);
      check(module.bindSession(switchedSession).isPresent(), "initial bind should succeed");
      switchedSession.characterId(302);
      sessions.remove(victimAlt);
      sessions.add(switchedSession);
      check(!module.pushMentoringInfoChange(303L, 302L, 1, "stale-char"),
          "unrebound character-switched session must be rejected by privacy guard");
      sessions.remove(switchedSession);
      sessions.add(victimAlt);

      check(sent.isEmpty(), "ineligible/mismatched sessions must receive 0 frames");
    } finally {
      sessions.add(originalFriend);
      nullStageCh.finishAndReleaseAll();
      closedCh.finishAndReleaseAll();
      revokedCh.finishAndReleaseAll();
      mismatchAcctCh.finishAndReleaseAll();
      switchedCharCh.finishAndReleaseAll();
    }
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
      test.testFailClosedAndAllOpcodeRedTeam();
      test.testFriendDeletePushRecoveryAndBlacklistIsolation();
      test.testBoundedDebouncerSignatureOrderAndApplyStorm();
      test.testEbeaEmbeddedNulMalformedTypeAndSessionPrivacyGate();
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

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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l020.L020FramePrivacyGuard;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.AudienceDecision;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.AudienceSubject;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.AuditMetrics;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.RejectReason;
import org.jfzr.expansion.l020.L020SocialPushFacade;
import org.jfzr.expansion.l020.L020ZeroTrustSocialPolicy;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.protocol.FramePrivacy;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.social.community.FriendPushBridge;

public final class L020FramePrivacyGuardTest {
  private static final int[] EXPECTED_18_TARGET_OPCODES = {
    // 好友/师徒目标（4 条）
    L020FramePrivacyGuard.OP_CHANGE_FRIEND_INFO, // 0x11B4
    L020FramePrivacyGuard.OP_CHANGE_FRIEND_APPLY_INFO, // 0x6F0E
    L020FramePrivacyGuard.OP_UPDATE_BEST_FRIEND_ONLINE, // 0xFE6F
    L020FramePrivacyGuard.OP_MENTORING_INFO_CHANGE, // 0xEBEA
    // 公会目标（4 条）
    L020FramePrivacyGuard.OP_MEMBER_INFO_CHANGED, // 0x2926
    L020FramePrivacyGuard.OP_MY_GUILD_INFO_CHANGED, // 0x3C05
    L020FramePrivacyGuard.OP_NOTICE_GUILD_CONTRIBUTION, // 0xBE91
    L020FramePrivacyGuard.OP_GUILD_NOTICE_CHANGED, // 0xE33B
    // 每日待办与战令目标（4 条）
    L020FramePrivacyGuard.OP_ACTIVE_DAILY_TODO_CHANGED, // 0x0E58
    L020FramePrivacyGuard.OP_DAILY_TODO_COMPLETE, // 0x5584
    L020FramePrivacyGuard.OP_ACCEPTED_DAILY_TODO, // 0x8F32
    L020FramePrivacyGuard.OP_SYNC_BATTLE_PASS, // 0xF95E
    // 称号与图鉴目标（6 条）
    L020FramePrivacyGuard.OP_COMPLETE_TITLE_SUB_GROUP, // 0x297C
    L020FramePrivacyGuard.OP_CHANGE_TITLE_SUBGROUP_STEP_REWARD, // 0xE4FA
    L020FramePrivacyGuard.OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES, // 0xEC12
    L020FramePrivacyGuard.OP_SYNC_ITEM_COLLECTION_INFO, // 0x9FB5
    L020FramePrivacyGuard.OP_SYNC_APPEARANCE_CHANGE_COLLECTION_INFO, // 0xE093
    L020FramePrivacyGuard.OP_SUMMON_NPC_COLLECT_COUNTS_CHANGED // 0xA9EC
  };

  private static final int[] EXPECTED_5_PREVIOUSLY_MISSING_OPCODES = {
    0x297C, 0xEC12, 0xE093, 0xF95E, 0xEBEA
  };

  private static final int[] EXPECTED_5_RELATED_OPCODES = {
    L020FramePrivacyGuard.OP_UPDATE_BEST_FRIEND_GIFT_COUNT, // 0x18E8
    L020FramePrivacyGuard.OP_BEST_FRIEND_LIST, // 0x5538
    L020FramePrivacyGuard.OP_INIT_FRIEND, // 0x9E66
    L020FramePrivacyGuard.OP_GUILD_MASTER_CHANGED, // 0x3D42
    L020FramePrivacyGuard.OP_PARTIAL_DAILY_TODO_ACHIEVEMENT // 0x4233
  };

  private static final AtomicInteger ASSERTIONS = new AtomicInteger();

  public static void main(String[] args) throws Exception {
    testAll23SensitiveOpcodesRedacted();
    testNormalSameSubjectAllowed();
    testCrossCharacterBlocked();
    testCrossAccountBlocked();
    testDisconnectRevokeAndStaleEpochBlocked();
    testMissingOrZeroAudienceFailClosed();
    testSocialPushFacadeUnifiedLifecycleAndFourModules();
    System.out.println(
        "L020FramePrivacyGuardTest: ALL PASSED (" + ASSERTIONS.get() + " assertions)");
  }

  private static void testAll23SensitiveOpcodesRedacted() {
    Set<Integer> sensitive = L020FramePrivacyGuard.sensitiveOpcodes();
    require(
        sensitive.size() == 23,
        "Expected exactly 23 L020 sensitive opcodes (18 target + 5 related), got "
            + sensitive.size());
    require(EXPECTED_18_TARGET_OPCODES.length == 18, "Expected 18 target opcodes");
    require(EXPECTED_5_RELATED_OPCODES.length == 5, "Expected 5 related opcodes");

    String previousDiag = System.getProperty("jfzr.diagnostics.frames");
    try {
      System.setProperty("jfzr.diagnostics.frames", "true");
      L020FramePrivacyGuard guard = new L020FramePrivacyGuard();
      byte[] secretPayload = "account=alice;guild_notice=TOP_SECRET".getBytes(StandardCharsets.UTF_8);
      long beforeGlobal = L020FramePrivacyGuard.globalRedactionHits();

      // Explicitly verify the 5 previously missing L020 target opcodes
      for (int missingOp : EXPECTED_5_PREVIOUSLY_MISSING_OPCODES) {
        require(
            L020FramePrivacyGuard.isSensitive(missingOp),
            "Previously missing L020 op must now be sensitive: 0x" + Integer.toHexString(missingOp));
        require(
            "[redacted]".equals(L020FramePrivacyGuard.preview(missingOp, secretPayload)),
            "Previously missing L020 op must redact: 0x" + Integer.toHexString(missingOp));
      }
      long afterMissingGlobal = L020FramePrivacyGuard.globalRedactionHits();
      require(
          afterMissingGlobal == beforeGlobal + 5L,
          "Expected +5 global redaction hits for 5 previously missing opcodes");

      int[] all23 = new int[23];
      System.arraycopy(EXPECTED_18_TARGET_OPCODES, 0, all23, 0, 18);
      System.arraycopy(EXPECTED_5_RELATED_OPCODES, 0, all23, 18, 5);

      for (int op : all23) {
        require(
            !FramePrivacy.sensitive(op),
            "Baseline FramePrivacy should not contain L020 op 0x" + Integer.toHexString(op));
        require(
            L020FramePrivacyGuard.isSensitive(op),
            "L020 guard must mark op sensitive: 0x" + Integer.toHexString(op));
        String staticPreview = L020FramePrivacyGuard.preview(op, secretPayload);
        require(
            "[redacted]".equals(staticPreview),
            "Static preview must redact op 0x" + Integer.toHexString(op));
        String instancePreview = guard.inspectPreview(op, secretPayload);
        require(
            "[redacted]".equals(instancePreview),
            "Instance preview must redact op 0x" + Integer.toHexString(op));
      }

      require(
          L020FramePrivacyGuard.globalRedactionHits() == afterMissingGlobal + 46L,
          "Global redaction counter mismatch");
      require(guard.metrics().redactionHits() == 23L, "Instance redaction counter mismatch");

      // Non-sensitive opcode delegates to FramePrivacy.preview
      int nonSensitiveOp = 0x1234;
      require(!L020FramePrivacyGuard.isSensitive(nonSensitiveOp), "0x1234 must not be L020 sensitive");
      String hexPreview = L020FramePrivacyGuard.preview(nonSensitiveOp, new byte[] {0x0A, (byte) 0xBC});
      require("0abc".equals(hexPreview), "Non-sensitive preview should delegate to hex, got " + hexPreview);

      System.setProperty("jfzr.diagnostics.frames", "false");
      String disabledPreview = L020FramePrivacyGuard.preview(nonSensitiveOp, new byte[] {0x0A, (byte) 0xBC});
      require("[disabled]".equals(disabledPreview), "Diagnostics disabled should return [disabled]");
    } finally {
      restoreProperty("jfzr.diagnostics.frames", previousDiag);
    }
  }

  private static void testNormalSameSubjectAllowed() {
    L020FramePrivacyGuard guard = new L020FramePrivacyGuard();
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = activeSession("sess-normal", channel, 1001L, 5001);
      AudienceSubject subject = guard.bindSession(session);
      List<Packet> delivered = new ArrayList<>();

      AudienceDecision decision = guard.assertAudience(session, subject);
      require(decision.allowed(), "Same subject assertion must pass");
      require(decision.reason() == RejectReason.NONE, "Expected NONE reason");

      boolean sent =
          guard.guardedSend(
              session,
              subject,
              L020FramePrivacyGuard.OP_PARTIAL_DAILY_TODO_ACHIEVEMENT,
              new byte[] {1, 2, 3},
              (s, p) -> delivered.add(p));
      require(sent, "Normal same-subject frame must be delivered");
      require(delivered.size() == 1, "Expected 1 delivered frame");
      require(
          delivered.get(0).opcode() == L020FramePrivacyGuard.OP_PARTIAL_DAILY_TODO_ACHIEVEMENT,
          "Delivered opcode mismatch");

      AuditMetrics m = guard.metrics();
      require(m.allowedFrames() == 1L, "Expected allowedFrames=1");
      require(m.totalBlocked() == 0L, "Expected totalBlocked=0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCrossCharacterBlocked() {
    L020FramePrivacyGuard guard = new L020FramePrivacyGuard();
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = activeSession("sess-char-switch", channel, 2001L, 6001);
      AudienceSubject charASubject = guard.bindSession(session);

      // Switch character from A (6001) to B (6002)
      session.characterId(6002);
      List<Packet> delivered = new ArrayList<>();

      boolean sent =
          guard.guardedSend(
              session,
              charASubject,
              new Packet(L020FramePrivacyGuard.OP_DAILY_TODO_COMPLETE, new byte[] {9}),
              (s, p) -> delivered.add(p));
      require(!sent, "Cross-character delayed frame must be dropped");
      require(delivered.isEmpty(), "Zero frames may be delivered to character B");

      AuditMetrics m = guard.metrics();
      require(m.allowedFrames() == 0L, "Expected allowedFrames=0");
      require(m.crossCharacterBlocked() == 1L, "Expected crossCharacterBlocked=1");
      require(m.crossAccountBlocked() == 0L, "Expected crossAccountBlocked=0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCrossAccountBlocked() {
    L020FramePrivacyGuard guard = new L020FramePrivacyGuard();
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = activeSession("sess-acct-reuse", channel, 3001L, 7001);
      AudienceSubject accountASubject = guard.bindSession(session);

      // Session reused by account B (3002)
      session.accountId(3002L);
      List<Packet> delivered = new ArrayList<>();

      boolean sent =
          guard.guardedSend(
              session,
              accountASubject,
              new Packet(L020FramePrivacyGuard.OP_GUILD_NOTICE_CHANGED, new byte[] {7, 8}),
              (s, p) -> delivered.add(p));
      require(!sent, "Cross-account frame must be dropped");
      require(delivered.isEmpty(), "Zero frames may be delivered across accounts");

      AuditMetrics m = guard.metrics();
      require(m.crossAccountBlocked() == 1L, "Expected crossAccountBlocked=1");
      require(m.crossCharacterBlocked() == 0L, "Expected crossCharacterBlocked=0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testDisconnectRevokeAndStaleEpochBlocked() {
    L020FramePrivacyGuard guard = new L020FramePrivacyGuard();
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    try {
      // Case 1: Rebind advances epoch (character switched out and back)
      Session s1 = activeSession("sess-epoch", ch1, 4001L, 8001);
      AudienceSubject oldEpochSubject = guard.bindSession(s1);
      AudienceSubject newEpochSubject = guard.bindSession(s1);
      require(newEpochSubject.sessionEpoch() > oldEpochSubject.sessionEpoch(), "Epoch must advance");

      List<Packet> delivered = new ArrayList<>();
      boolean staleSent =
          guard.guardedSend(
              s1,
              oldEpochSubject,
              new Packet(L020FramePrivacyGuard.OP_INIT_FRIEND, new byte[] {1}),
              (s, p) -> delivered.add(p));
      require(!staleSent, "Stale epoch frame must be blocked");

      // Case 2: Explicit unbind invalidates epoch
      guard.unbindSession(s1);
      require(guard.currentEpoch(s1) == 0L, "Unbound session epoch must be 0");
      boolean unboundSent =
          guard.guardedSend(
              s1,
              newEpochSubject,
              new Packet(L020FramePrivacyGuard.OP_INIT_FRIEND, new byte[] {2}),
              (s, p) -> delivered.add(p));
      require(!unboundSent, "Unbound session frame must be blocked");

      // Case 3: Channel closed (disconnect)
      Session s2 = activeSession("sess-close", ch2, 4002L, 8002);
      AudienceSubject s2Subject = guard.bindSession(s2);
      ch2.close().syncUninterruptibly();
      boolean closedSent =
          guard.guardedSend(
              s2,
              s2Subject,
              new Packet(L020FramePrivacyGuard.OP_BEST_FRIEND_LIST, new byte[] {3}),
              (s, p) -> delivered.add(p));
      require(!closedSent, "Disconnected channel must be blocked");

      // Case 4: Session revoked while channel still active
      EmbeddedChannel ch3 = new EmbeddedChannel();
      try {
        Session s3 = activeSession("sess-revoked", ch3, 4003L, 8003);
        AudienceSubject s3Subject = guard.bindSession(s3);
        s3.revoke();
        boolean revokedSent =
            guard.guardedSend(
                s3,
                s3Subject,
                new Packet(L020FramePrivacyGuard.OP_SYNC_ITEM_COLLECTION_INFO, new byte[] {4}),
                (s, p) -> delivered.add(p));
        require(!revokedSent, "Revoked session must be blocked");
      } finally {
        ch3.finishAndReleaseAll();
      }

      require(delivered.isEmpty(), "Zero frames may be delivered for stale/inactive sessions");
      AuditMetrics m = guard.metrics();
      require(m.staleOrInactiveBlocked() == 4L, "Expected staleOrInactiveBlocked=4, got " + m.staleOrInactiveBlocked());
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testMissingOrZeroAudienceFailClosed() {
    L020FramePrivacyGuard guard = new L020FramePrivacyGuard();
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = activeSession("sess-invalid", channel, 5001L, 9001);
      AudienceSubject validSubject = guard.bindSession(session);
      List<Packet> delivered = new ArrayList<>();

      // Null expected subject
      require(
          !guard.guardedSend(
              session, null, new Packet(L020FramePrivacyGuard.OP_CHANGE_FRIEND_INFO, new byte[] {1}),
              (s, p) -> delivered.add(p)),
          "Null subject must fail closed");

      // Zero characterId in expected subject
      require(
          !guard.guardedSend(
              session,
              new AudienceSubject(5001L, 0, validSubject.sessionEpoch()),
              new Packet(L020FramePrivacyGuard.OP_CHANGE_FRIEND_INFO, new byte[] {1}),
              (s, p) -> delivered.add(p)),
          "Zero characterId must fail closed");

      // Zero accountId in expected subject
      require(
          !guard.guardedSend(
              session,
              new AudienceSubject(0L, 9001, validSubject.sessionEpoch()),
              new Packet(L020FramePrivacyGuard.OP_CHANGE_FRIEND_INFO, new byte[] {1}),
              (s, p) -> delivered.add(p)),
          "Zero accountId must fail closed");

      // Target session with unbound characterId (0)
      Session unboundRoleSession = new Session("sess-zero-char", channel, Stage.GAME);
      unboundRoleSession.accountId(5001L);
      unboundRoleSession.characterId(0);
      require(guard.tryBindSession(unboundRoleSession).isEmpty(), "Cannot bind zero-character session");
      require(
          !guard.guardedSend(
              unboundRoleSession,
              validSubject,
              new Packet(L020FramePrivacyGuard.OP_CHANGE_FRIEND_INFO, new byte[] {1}),
              (s, p) -> delivered.add(p)),
          "Target with zero characterId must fail closed");

      // Null packet or null sender
      require(!guard.guardedSend(session, validSubject, null, (s, p) -> delivered.add(p)), "Null packet must fail closed");
      require(
          !guard.guardedSend(
              session,
              validSubject,
              new Packet(L020FramePrivacyGuard.OP_CHANGE_FRIEND_INFO, new byte[] {1}),
              null),
          "Null sender must fail closed");

      require(delivered.isEmpty(), "Zero frames may be delivered for invalid inputs");
      AuditMetrics m = guard.metrics();
      require(m.invalidSubjectBlocked() == 6L, "Expected invalidSubjectBlocked=6, got " + m.invalidSubjectBlocked());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testSocialPushFacadeUnifiedLifecycleAndFourModules() throws Exception {
    Path dbFile = Files.createTempFile("l020-facade-test-", ".db");
    EmbeddedChannel chPlayer = new EmbeddedChannel();
    EmbeddedChannel chFriend = new EmbeddedChannel();
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        dao.ensureSchema(conn);
        L020ZeroTrustSocialPolicy.ensureSocialBlockTable(conn);
        st.execute(
            "CREATE TABLE IF NOT EXISTS p4_daily_mission("
                + "owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, "
                + "accepted_at INTEGER NOT NULL, claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0, "
                + "PRIMARY KEY(owner, mission, period))");
        st.execute("INSERT INTO account(id,login,cash_point) VALUES(9001,'FacadeAcct',0),(9002,'FriendAcct',0)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
                + "(9101,9001,0,'HeroA',10,60,1000),"
                + "(9102,9001,1,'HeroB',10,60,1000),"
                + "(9201,9002,0,'FriendHero',10,60,1000)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL"
                + " UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level"
                + " INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL DEFAULT 30,novice INTEGER"
                + " NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL"
                + " DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL"
                + " DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
                + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
                + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,"
                + "joined_at INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "INSERT INTO game_guild(id,guild_id,master_character_id,level) VALUES(50,'FacadeGuild',9101,1)");
        st.execute(
            "INSERT INTO guild_member(character_id,guild_id,grade) VALUES(9101,50,'MASTER'),(9102,50,'MEMBER')");
        st.execute(
            "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) VALUES"
                + "(9101,'FriendHero','FRIEND','',1000),"
                + "(9201,'HeroA','FRIEND','',1000)");
      }
      BattlePassRewardService.configureSeason(dao, BattlePassRewardService.DEFAULT_SEASON, true, 50, 2);

      SessionManager sessions = new SessionManager();
      Session playerSession = activeSession("sess-facade-player", chPlayer, 9001L, 9101);
      Session friendSession = activeSession("sess-facade-friend", chFriend, 9002L, 9201);
      sessions.add(playerSession);
      sessions.add(friendSession);

      List<SentRecord> sent = new ArrayList<>();
      MutableClock clock = new MutableClock(Instant.parse("2026-12-31T00:00:00Z"));

      try (L020SocialPushFacade facade =
          L020SocialPushFacade.install(
              db,
              sessions,
              (s, p) -> sent.add(new SentRecord(s.id(), s.characterId(), p.opcode())),
              clock,
              150L,
              50L,
              50L,
              Duration.ofSeconds(10))) {
        // Verify all 4 sub-modules share the exact same L020FramePrivacyGuard instance
        L020FramePrivacyGuard sharedGuard = facade.privacyGuard();
        require(facade.badges().privacyGuard() == sharedGuard, "badges must share facade guard");
        require(
            facade.dailyBattlePass().privacyGuard() == sharedGuard,
            "dailyBattlePass must share facade guard");
        require(facade.guild().privacyGuard() == sharedGuard, "guild must share facade guard");
        require(
            facade.friendMentor().privacyGuard() == sharedGuard,
            "friendMentor must share facade guard");

        // Unbound session must fail-closed across friend/mentor direct push
        require(
            !facade.friendMentor().pushMentoringInfoChange(9101L, 1, "should-block-unbound"),
            "Unbound session must be blocked by shared privacy guard");
        require(sent.isEmpty(), "Zero frames delivered to unbound session");

        // Bind both sessions via unified facade
        AudienceSubject charASubject = facade.onCharacterBind(playerSession);
        facade.onCharacterBind(friendSession);
        require(charASubject.sessionEpoch() > 0L, "Bound epoch must be > 0");

        // 1. Verify normal delivery across all 4 modules increments shared guard allowedFrames
        long allowedBefore = sharedGuard.metrics().allowedFrames();
        facade.badges().publishCompleteTitleSubGroup("sess-facade-player", 9001L, 9101, "SUB_FACADE");
        facade.dailyBattlePass().onDailyProgressChanged(
            playerSession,
            "HeroA",
            List.of(new DailyMissionService.State("Todo_1", true, Map.of("S1", 0))),
            List.of("Todo_1"),
            clock.instant(),
            dao,
            true);
        facade.guild().publishGuildNoticeChanged(50L, "FacadeGuild", "HeroA", "公告", "内容");
        require(
            facade.friendMentor().pushMentoringInfoChange(9101L, 2, "师徒通知"),
            "Bound session mentor push must succeed");

        clock.advanceMillis(200L);
        int flushed = facade.flushDue();
        require(flushed >= 5, "Expected at least 5 flushed frames across badges/daily/guild, got " + flushed);
        require(
            sharedGuard.metrics().allowedFrames() >= allowedBefore + 6L,
            "All 4 modules must record allowedFrames on the shared privacy guard");
        sent.clear();

        // 2. Single onCharacterSwitch(session) clears pending frames across all 4 modules & blocks old epoch
        facade.badges().publishCompleteTitleSubGroup("sess-facade-player", 9001L, 9101, "STALE_TITLE");
        facade.dailyBattlePass().onDailyAccepted(
            playerSession,
            List.of(new DailyMissionService.State("Todo_Stale", false, Map.of("S2", 1))));
        facade.guild().publishGuildNoticeChanged(50L, "FacadeGuild", "HeroA", "旧角色机密", "不应送达");
        // Trigger debounced friend push (1st immediate, 2nd buffered in cooldown)
        FriendPushBridge.pushChangeFriendInfo(9101, "FriendHero", "OnLine", "", true, 0L);
        FriendPushBridge.pushChangeFriendInfo(9101, "FriendHero", "OnLine", "", false, 0L);
        sent.clear();

        // Switch playerSession from HeroA (9101) to HeroB (9102)
        playerSession.characterId(9102);
        AudienceSubject charBSubject = facade.onCharacterSwitch(playerSession);
        require(
            charBSubject.sessionEpoch() > charASubject.sessionEpoch(),
            "onCharacterSwitch must advance session epoch");
        require(charBSubject.characterId() == 9102, "New subject must target char 9102");

        // Advance past all coalescing + debounce windows and flush: 0 stale frames from HeroA may leak!
        clock.advanceMillis(15_000L);
        int leakedAfterSwitch = facade.flushDue();
        require(leakedAfterSwitch == 0 && sent.isEmpty(), "Zero stale frames may leak after onCharacterSwitch");

        // Direct stale-epoch guardedSend with charASubject must also be blocked
        require(
            !sharedGuard.guardedSend(
                playerSession,
                charASubject,
                new Packet(L020FramePrivacyGuard.OP_SYNC_BATTLE_PASS, new byte[] {1}),
                (s, p) -> sent.add(new SentRecord(s.id(), s.characterId(), p.opcode()))),
            "Old-epoch subject must be rejected after onCharacterSwitch");

        // New character HeroB (9102) receives its own frames normally
        facade.badges().publishCompleteTitleSubGroup("sess-facade-player", 9001L, 9102, "CHAR_B_TITLE");
        clock.advanceMillis(200L);
        require(facade.flushDue() == 1 && sent.size() == 1 && sent.get(0).characterId() == 9102,
            "New character HeroB must receive its own frame");
        sent.clear();

        // 3. Single onSessionUnbind(session) clears all 4 modules & revokes epoch
        facade.badges().publishCompleteTitleSubGroup("sess-facade-player", 9001L, 9102, "UNBIND_TITLE");
        facade.dailyBattlePass().onDailyAccepted(
            playerSession,
            List.of(new DailyMissionService.State("Todo_Unbind", false, Map.of("S3", 1))));
        facade.guild().publishGuildNoticeChanged(50L, "FacadeGuild", "HeroB", "断线前公告", "不应送达");

        facade.onSessionUnbind(playerSession);
        require(sharedGuard.currentEpoch(playerSession) == 0L, "Epoch must be 0 after onSessionUnbind");
        clock.advanceMillis(200L);
        require(facade.flushDue() == 0 && sent.isEmpty(), "Zero frames delivered after onSessionUnbind");

        // 4. close() releases resources and uninstalls static hooks idempotently
        facade.close();
        facade.close();
        require(facade.isClosed(), "Facade must report closed after close()");
        require(!P12SocialService.hasSocialPacketPusher(), "close() must uninstall P12SocialService pusher");
        require(facade.flushDue() == 0, "Closed facade flushDue() must return 0");
      }
    } finally {
      chPlayer.finishAndReleaseAll();
      chFriend.finishAndReleaseAll();
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private record SentRecord(String sessionId, int characterId, int opcode) {}

  private static final class MutableClock extends Clock {
    private Instant now;

    private MutableClock(Instant initial) {
      this.now = initial;
    }

    private void advanceMillis(long deltaMillis) {
      this.now = this.now.plusMillis(deltaMillis);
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
      return now;
    }
  }

  private static Session activeSession(
      String id, EmbeddedChannel channel, long accountId, int characterId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account("acc-" + accountId);
    session.accountId(accountId);
    session.characterId(characterId);
    return session;
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    ASSERTIONS.incrementAndGet();
  }
}

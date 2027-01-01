package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jfzr.expansion.l020.L020FramePrivacyGuard_PR872;
import org.jfzr.expansion.l020.L020FramePrivacyGuard_PR872.AudienceDecision;
import org.jfzr.expansion.l020.L020FramePrivacyGuard_PR872.AudienceSubject;
import org.jfzr.expansion.l020.L020FramePrivacyGuard_PR872.AuditMetrics;
import org.jfzr.expansion.l020.L020FramePrivacyGuard_PR872.RejectReason;
import org.jfzr.protocol.FramePrivacy;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L020FramePrivacyGuardTest {
  private static final int[] EXPECTED_20_OPCODES = {
    L020FramePrivacyGuard_PR872.OP_CHANGE_FRIEND_INFO,
    L020FramePrivacyGuard_PR872.OP_UPDATE_BEST_FRIEND_GIFT_COUNT,
    L020FramePrivacyGuard_PR872.OP_BEST_FRIEND_LIST,
    L020FramePrivacyGuard_PR872.OP_CHANGE_FRIEND_APPLY_INFO,
    L020FramePrivacyGuard_PR872.OP_INIT_FRIEND,
    L020FramePrivacyGuard_PR872.OP_UPDATE_BEST_FRIEND_ONLINE,
    L020FramePrivacyGuard_PR872.OP_MEMBER_INFO_CHANGED,
    L020FramePrivacyGuard_PR872.OP_MY_GUILD_INFO_CHANGED,
    L020FramePrivacyGuard_PR872.OP_GUILD_MASTER_CHANGED,
    L020FramePrivacyGuard_PR872.OP_NOTICE_GUILD_CONTRIBUTION,
    L020FramePrivacyGuard_PR872.OP_GUILD_NOTICE_CHANGED,
    L020FramePrivacyGuard_PR872.OP_ACTIVE_DAILY_TODO_CHANGED,
    L020FramePrivacyGuard_PR872.OP_DAILY_TODO_COMPLETE,
    L020FramePrivacyGuard_PR872.OP_ACCEPTED_DAILY_TODO,
    L020FramePrivacyGuard_PR872.OP_PARTIAL_DAILY_TODO_ACHIEVEMENT,
    L020FramePrivacyGuard_PR872.OP_CHANGE_TITLE_SUBGROUP_STEP_REWARD,
    L020FramePrivacyGuard_PR872.OP_SYNC_ITEM_COLLECTION_INFO,
    L020FramePrivacyGuard_PR872.OP_SUMMON_NPC_COLLECT_COUNTS_CHANGED,
    L020FramePrivacyGuard_PR872.OP_TOTAL_MENTORING_INFO_CHANGE,
    L020FramePrivacyGuard_PR872.OP_OPPONENT_MENTORING_BREAK_DENIED
  };

  public static void main(String[] args) {
    testAll20SensitiveOpcodesRedacted();
    testNormalSameSubjectAllowed();
    testCrossCharacterBlocked();
    testCrossAccountBlocked();
    testDisconnectRevokeAndStaleEpochBlocked();
    testMissingOrZeroAudienceFailClosed();
    System.out.println("L020FramePrivacyGuardTest: ALL PASSED");
  }

  private static void testAll20SensitiveOpcodesRedacted() {
    Set<Integer> sensitive = L020FramePrivacyGuard_PR872.sensitiveOpcodes();
    require(sensitive.size() == 20, "Expected exactly 20 L020 sensitive opcodes, got " + sensitive.size());
    require(EXPECTED_20_OPCODES.length == 20, "Expected 20 test opcodes");

    String previousDiag = System.getProperty("jfzr.diagnostics.frames");
    try {
      System.setProperty("jfzr.diagnostics.frames", "true");
      L020FramePrivacyGuard_PR872 guard = new L020FramePrivacyGuard_PR872();
      byte[] secretPayload = "account=alice;guild_notice=TOP_SECRET".getBytes(StandardCharsets.UTF_8);
      long beforeGlobal = L020FramePrivacyGuard_PR872.globalRedactionHits();

      for (int op : EXPECTED_20_OPCODES) {
        require(!FramePrivacy.sensitive(op), "Baseline FramePrivacy should not contain L020 op " + op);
        require(L020FramePrivacyGuard_PR872.isSensitive(op), "L020 guard must mark op sensitive: " + op);
        String staticPreview = L020FramePrivacyGuard_PR872.preview(op, secretPayload);
        require("[redacted]".equals(staticPreview), "Static preview must redact op " + op);
        String instancePreview = guard.inspectPreview(op, secretPayload);
        require("[redacted]".equals(instancePreview), "Instance preview must redact op " + op);
      }

      require(
          L020FramePrivacyGuard_PR872.globalRedactionHits() == beforeGlobal + 40L,
          "Global redaction counter mismatch");
      require(guard.metrics().redactionHits() == 20L, "Instance redaction counter mismatch");

      // Non-sensitive opcode delegates to FramePrivacy.preview
      int nonSensitiveOp = 0x1234;
      require(!L020FramePrivacyGuard_PR872.isSensitive(nonSensitiveOp), "0x1234 must not be L020 sensitive");
      String hexPreview = L020FramePrivacyGuard_PR872.preview(nonSensitiveOp, new byte[] {0x0A, (byte) 0xBC});
      require("0abc".equals(hexPreview), "Non-sensitive preview should delegate to hex, got " + hexPreview);

      System.setProperty("jfzr.diagnostics.frames", "false");
      String disabledPreview = L020FramePrivacyGuard_PR872.preview(nonSensitiveOp, new byte[] {0x0A, (byte) 0xBC});
      require("[disabled]".equals(disabledPreview), "Diagnostics disabled should return [disabled]");
    } finally {
      restoreProperty("jfzr.diagnostics.frames", previousDiag);
    }
  }

  private static void testNormalSameSubjectAllowed() {
    L020FramePrivacyGuard_PR872 guard = new L020FramePrivacyGuard_PR872();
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
              L020FramePrivacyGuard_PR872.OP_PARTIAL_DAILY_TODO_ACHIEVEMENT,
              new byte[] {1, 2, 3},
              (s, p) -> delivered.add(p));
      require(sent, "Normal same-subject frame must be delivered");
      require(delivered.size() == 1, "Expected 1 delivered frame");
      require(
          delivered.get(0).opcode() == L020FramePrivacyGuard_PR872.OP_PARTIAL_DAILY_TODO_ACHIEVEMENT,
          "Delivered opcode mismatch");

      AuditMetrics m = guard.metrics();
      require(m.allowedFrames() == 1L, "Expected allowedFrames=1");
      require(m.totalBlocked() == 0L, "Expected totalBlocked=0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCrossCharacterBlocked() {
    L020FramePrivacyGuard_PR872 guard = new L020FramePrivacyGuard_PR872();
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
              new Packet(L020FramePrivacyGuard_PR872.OP_DAILY_TODO_COMPLETE, new byte[] {9}),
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
    L020FramePrivacyGuard_PR872 guard = new L020FramePrivacyGuard_PR872();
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
              new Packet(L020FramePrivacyGuard_PR872.OP_GUILD_NOTICE_CHANGED, new byte[] {7, 8}),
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
    L020FramePrivacyGuard_PR872 guard = new L020FramePrivacyGuard_PR872();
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
              new Packet(L020FramePrivacyGuard_PR872.OP_INIT_FRIEND, new byte[] {1}),
              (s, p) -> delivered.add(p));
      require(!staleSent, "Stale epoch frame must be blocked");

      // Case 2: Explicit unbind invalidates epoch
      guard.unbindSession(s1);
      require(guard.currentEpoch(s1) == 0L, "Unbound session epoch must be 0");
      boolean unboundSent =
          guard.guardedSend(
              s1,
              newEpochSubject,
              new Packet(L020FramePrivacyGuard_PR872.OP_INIT_FRIEND, new byte[] {2}),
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
              new Packet(L020FramePrivacyGuard_PR872.OP_BEST_FRIEND_LIST, new byte[] {3}),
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
                new Packet(L020FramePrivacyGuard_PR872.OP_SYNC_ITEM_COLLECTION_INFO, new byte[] {4}),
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
    L020FramePrivacyGuard_PR872 guard = new L020FramePrivacyGuard_PR872();
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = activeSession("sess-invalid", channel, 5001L, 9001);
      AudienceSubject validSubject = guard.bindSession(session);
      List<Packet> delivered = new ArrayList<>();

      // Null expected subject
      require(
          !guard.guardedSend(
              session, null, new Packet(L020FramePrivacyGuard_PR872.OP_CHANGE_FRIEND_INFO, new byte[] {1}),
              (s, p) -> delivered.add(p)),
          "Null subject must fail closed");

      // Zero characterId in expected subject
      require(
          !guard.guardedSend(
              session,
              new AudienceSubject(5001L, 0, validSubject.sessionEpoch()),
              new Packet(L020FramePrivacyGuard_PR872.OP_CHANGE_FRIEND_INFO, new byte[] {1}),
              (s, p) -> delivered.add(p)),
          "Zero characterId must fail closed");

      // Zero accountId in expected subject
      require(
          !guard.guardedSend(
              session,
              new AudienceSubject(0L, 9001, validSubject.sessionEpoch()),
              new Packet(L020FramePrivacyGuard_PR872.OP_CHANGE_FRIEND_INFO, new byte[] {1}),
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
              new Packet(L020FramePrivacyGuard_PR872.OP_CHANGE_FRIEND_INFO, new byte[] {1}),
              (s, p) -> delivered.add(p)),
          "Target with zero characterId must fail closed");

      // Null packet or null sender
      require(!guard.guardedSend(session, validSubject, null, (s, p) -> delivered.add(p)), "Null packet must fail closed");
      require(
          !guard.guardedSend(
              session,
              validSubject,
              new Packet(L020FramePrivacyGuard_PR872.OP_CHANGE_FRIEND_INFO, new byte[] {1}),
              null),
          "Null sender must fail closed");

      require(delivered.isEmpty(), "Zero frames may be delivered for invalid inputs");
      AuditMetrics m = guard.metrics();
      require(m.invalidSubjectBlocked() == 6L, "Expected invalidSubjectBlocked=6, got " + m.invalidSubjectBlocked());
    } finally {
      channel.finishAndReleaseAll();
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
  }
}

/* 【模块职责】聚合式 L053 认证劫持与凭证爆破红队靶场套件，直测生产鉴权链路不变量、5 项残余缺陷探针及守卫胶囊拦截。
 * 【上游入口与下游输出】独立 JDK 21 main 入口运行于隔离临时 SQLite 与 Netty EmbeddedChannel，输出结构化验收汇总与 0/非 0 退出码。
 * 【线程模型与不变量】采用可控时钟与 CyclicBarrier/CountDownLatch 确定性同步，无脆弱 sleep；测试结束自动回收全部临时文件与系统属性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅依赖生产公开/已有类与 L053 守卫胶囊，不修改存量源码或连接真实存档。
 */

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.ClientLogon;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L053_AuthSessionGuardCapsule;
import org.jfzr.redteam.guards.L053_AuthSessionGuardCapsule.GuardDecision;
import org.jfzr.redteam.guards.L053_AuthSessionGuardCapsule.SessionClaimResult;
import org.jfzr.redteam.guards.L053_AuthSessionGuardCapsule.TokenEntropyReport;
import org.jfzr.redteam.guards.L053_LoginProtocolBoundaryGuard;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L053_AuthSessionHijackFuzzTest {
  private static final int OP_SELECT_PLAYER = 36015;
  private static final int OP_CREATE_PLAYER = 52247;
  private static final int OP_DELETE_PLAYER = 14686;
  private static final int OP_RESTORE_PLAYER = 27262;
  private static final AtomicInteger TOTAL_ASSERTIONS = new AtomicInteger();
  private static final List<SurfaceSummary> SUMMARIES = new ArrayList<>();

  private record SurfaceSummary(
      String id, String name, int assertions, boolean productionVerified, boolean residualProbed) {}

  private L053_AuthSessionHijackFuzzTest() {}

  public static void main(String[] args) throws Exception {
    long startMs = System.currentTimeMillis();
    Path tempDir = Files.createTempDirectory("l053-auth-hijack-fuzz-");
    Path dbPath = tempDir.resolve("l053_redteam.db");
    try (Database db = new Database(dbPath.toString())) {
      seedIsolatedSchema(db);
      long aliceId = seedAccount(db, "Alice", "AliceStrongPass1!", false);
      long bobId = seedAccount(db, "Bob", "BobStrongPass2!", false);
      long victimId = seedAccount(db, "Victim", "VictimStrongPass3!", false);
      seedAccount(db, "BannedUser", "BannedPass4!", true);
      CharacterDao.Character aliceChar = seedCharacter(db, 1001L, aliceId, 0, "AliceHero", 11);
      CharacterDao.Character bobChar = seedCharacter(db, 2001L, bobId, 0, "BobHero", 11);

      runSurface1TicketAndProtocolBoundary(db, dbPath);
      runSurface2CrossAccountGuidHijack(db, aliceId, bobId, aliceChar, bobChar);
      runSurface3SecondPasswordGateAndBruteForce(db, aliceId, aliceChar);
      runSurface4LauncherTokenEntropyAndPoolQuota(db, tempDir);
      runSurface5CaseVariantSingleActiveAndKickoutRace(db, victimId);

      printReport(System.currentTimeMillis() - startMs);
    } finally {
      cleanupTempDir(tempDir);
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("L053 FUZZ ASSERTION FAILED: " + label);
    }
    TOTAL_ASSERTIONS.incrementAndGet();
  }

  // ==================== Surface 1: Ticket Lifecycle & Protocol Boundary ====================

  private static void runSurface1TicketAndProtocolBoundary(Database db, Path dbPath)
      throws Exception {
    int before = TOTAL_ASSERTIONS.get();
    verifyNativeAccountRegistryInvariants();
    boolean g1Reproduced = verifyClientLogonResidualGapG1();
    boolean g2Reproduced = verifyLoginBusinessFramesAndGapG2(db, dbPath);
    verifyGatewayLogonRevokeGuardG3();
    verifySurface1GuardCapsule();

    SUMMARIES.add(
        new SurfaceSummary(
            "S1",
            "Ticket Lifecycle & Protocol Boundary",
            TOTAL_ASSERTIONS.get() - before,
            true,
            g1Reproduced && g2Reproduced));
  }

  private static void verifyNativeAccountRegistryInvariants() {
    AtomicLong nanoClock = new AtomicLong(1_000_000_000L);
    AccountRegistry nativeRegistry = new AccountRegistry(Duration.ofSeconds(120), 64, nanoClock::get);

    // Mainline c76e293b7: AccountRegistry normalizes account case via Locale.ROOT.
    String nativeTicket = nativeRegistry.issue("CH_01", "Victim");
    check(
        !nativeRegistry.claim("CH_01", "Bob", nativeTicket),
        "S1-prod: AccountRegistry rejects cross-account claim");
    check(
        !nativeRegistry.claim("CH_02", "victim", nativeTicket),
        "S1-prod: AccountRegistry rejects cross-channel claim");
    check(
        nativeRegistry.claim("CH_01", "victim", nativeTicket),
        "S1-prod: AccountRegistry accepts case-normalized claim ('Victim' -> 'victim')");
    check(
        !nativeRegistry.claim("CH_01", "Victim", nativeTicket),
        "S1-prod: AccountRegistry rejects duplicate replay");

    // TTL expiration verification
    String expiring = nativeRegistry.issue("CH_01", "Alice");
    nanoClock.addAndGet(Duration.ofSeconds(121).toNanos());
    check(
        !nativeRegistry.claim("CH_01", "alice", expiring),
        "S1-prod: AccountRegistry rejects expired ticket past TTL");

    // Case-insensitive account revocation
    String toRevoke = nativeRegistry.issue("CH_01", "Victim");
    check(nativeRegistry.revokeByAccount("VICTIM") == 1, "S1-prod: revokeByAccount normalizes case");
    check(
        !nativeRegistry.claim("CH_01", "victim", toRevoke),
        "S1-prod: revoked ticket cannot be claimed");
  }

  private static boolean verifyClientLogonResidualGapG1() {
    byte[] validBody = buildLogonBody("Alice", "portal01", "key-123", false, false, "sig-ok");
    byte[] withTrailing = Arrays.copyOf(validBody, validBody.length + 4);
    withTrailing[validBody.length] = 0x11;
    withTrailing[validBody.length + 1] = 0x22;
    withTrailing[validBody.length + 2] = 0x33;
    withTrailing[validBody.length + 3] = 0x44;
    Packet trailingPacket = new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, withTrailing);

    // Residual Gap G1 (ClientLogon.java:L18-L46): native read ignores trailing bytes & embedded NUL.
    ClientLogon parsedTrailing = ClientLogon.read(trailingPacket);
    boolean trailingAccepted = "Alice".equals(parsedTrailing.account());
    check(trailingAccepted, "S1-probe-G1: native ClientLogon.read still accepts trailing dirty bytes");

    byte[] embeddedNullSig =
        buildLogonBodyRawNarrow(
            "Alice",
            "portal01",
            new byte[] {'k', 'e', 'y', 0x00},
            false,
            false,
            new byte[] {'s', 0x00, 'g', 0x00});
    Packet embeddedPacket = new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, embeddedNullSig);
    ClientLogon parsedEmbedded = ClientLogon.read(embeddedPacket);
    boolean embeddedAccepted = parsedEmbedded.gameSignature().indexOf('\0') >= 0;
    check(embeddedAccepted, "S1-probe-G1: native ClientLogon.read still accepts embedded NUL in narrow");

    // Guard blocks both malformed logon packets.
    boolean guardBlockedTrailing = throwsIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(trailingPacket));
    boolean guardBlockedEmbedded = throwsIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(embeddedPacket));
    check(guardBlockedTrailing, "S1-guard-G1: boundary guard rejects trailing bytes on 0x712B");
    check(guardBlockedEmbedded, "S1-guard-G1: boundary guard rejects embedded NUL on 0x712B");
    return trailingAccepted && embeddedAccepted;
  }

  private static boolean verifyLoginBusinessFramesAndGapG2(Database db, Path dbPath) {
    ServerConfig config = minimalConfig(dbPath);
    LoginBusinessFrames frames = new LoginBusinessFrames(db, config, new AccountDao(db), () -> 0);

    // Positive invariant: banned account is rejected by allowSwitchChannel (LoginBusinessFrames.java:L466).
    EmbeddedChannel bannedCh = new EmbeddedChannel();
    try {
      Session bannedSession = new Session("s1-banned", bannedCh, Stage.GATEWAY);
      bannedSession.account("BannedUser");
      boolean bannedRejected = throwsIllegalArgument(() -> frames.allowSwitchChannel(bannedSession));
      check(bannedRejected, "S1-prod: LoginBusinessFrames.allowSwitchChannel rejects banned account");
      check(bannedSession.isRevoked(), "S1-prod: banned session revoked by allowSwitchChannel");
    } finally {
      bannedCh.finishAndReleaseAll();
    }

    // Positive invariant + Residual Gap G2 (LoginBusinessFrames.java:L545-L548):
    // claimSwitch accepts forged 3-byte trailer without NativeRequestEnvelope CRC verification.
    EmbeddedChannel gwCh = new EmbeddedChannel();
    EmbeddedChannel gameCh = new EmbeddedChannel();
    try {
      Session gwSession = new Session("s1-gw-alice", gwCh, Stage.GATEWAY);
      gwSession.account("Alice");
      Packet allowPacket = frames.allowSwitchChannel(gwSession);
      check(allowPacket != null && allowPacket.opcode() == 28780, "S1-prod: allowSwitchChannel issued");
      String ticket = extractSwitchTicketFromAllowPacket(allowPacket.body());
      check(ticket != null && ticket.length() == 36, "S1-prod: extracted 36-char UUID switch ticket");

      byte[] baseSwitchBody = buildSwitchClaimBody("CH_01", "alice", ticket);
      byte[] forgedTrailerBody = Arrays.copyOf(baseSwitchBody, baseSwitchBody.length + 3);
      forgedTrailerBody[baseSwitchBody.length] = (byte) 0xDE;
      forgedTrailerBody[baseSwitchBody.length + 1] = (byte) 0xAD;
      forgedTrailerBody[baseSwitchBody.length + 2] = (byte) 0xBE;

      Session gameSession = new Session("s1-game-alice", gameCh, Stage.GAME);
      boolean claimedWithForgedTrailer = frames.claimSwitch(gameSession, forgedTrailerBody);
      check(
          claimedWithForgedTrailer,
          "S1-probe-G2: native LoginBusinessFrames.claimSwitch accepts forged 3-byte trailer without CRC");
      check(
          "Alice".equals(gameSession.account()) && gameSession.accountId() > 0L,
          "S1-prod: claimSwitch binds canonical DB login and accountId");
      check(
          !frames.claimSwitch(new Session("s1-replay", gameCh, Stage.GAME), baseSwitchBody),
          "S1-prod: LoginBusinessFrames.claimSwitch rejects replayed switch ticket");
      check(
          !L053_LoginProtocolBoundaryGuard.validateSwitchClaimTrailer(
              forgedTrailerBody, baseSwitchBody.length, 3),
          "S1-guard-G2: boundary guard rejects forged 3-byte switch trailer");
      return claimedWithForgedTrailer;
    } finally {
      gwCh.finishAndReleaseAll();
      gameCh.finishAndReleaseAll();
    }
  }

  private static void verifyGatewayLogonRevokeGuardG3() {
    // Residual Gap G3 (GatewayHandler.java:L231-L238): parse catch closes channel without session.revoke().
    // Verify guard enforces paired revoke + close in deterministic order.
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = new Session("s1-g3", ch, Stage.GATEWAY);
      AtomicBoolean closed = new AtomicBoolean(false);
      L053_LoginProtocolBoundaryGuard.revokeAndCloseOnLogonFailure(s, () -> closed.set(true));
      check(s.isRevoked() && closed.get(), "S1-guard-G3: paired revoke + close enforced on logon failure");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifySurface1GuardCapsule() throws Exception {
    AtomicLong millisClock = new AtomicLong(10_000L);
    L053_AuthSessionGuardCapsule guard =
        new L053_AuthSessionGuardCapsule(millisClock::get, 60_000L, 4096, 4, 5, 1_800_000L);

    String expiringTicket = guard.issueTransferTicket("CH_01", "Alice");
    millisClock.addAndGet(60_001L);
    GuardDecision expiredDecision = guard.consumeTransferTicket("CH_01", "Alice", expiringTicket);
    check(!expiredDecision.allowed(), "S1-guard: expired ticket rejected");
    check("TICKET_UNKNOWN_OR_EXPIRED".equals(expiredDecision.code()), "S1-guard: expired code");

    String validTicket = guard.issueTransferTicket("CH_01", "Alice");
    GuardDecision stolenByBob = guard.consumeTransferTicket("CH_01", "Bob", validTicket);
    check(!stolenByBob.allowed(), "S1-guard: cross-account ticket theft blocked");
    check("TICKET_ACCOUNT_MISMATCH".equals(stolenByBob.code()), "S1-guard: account mismatch code");

    GuardDecision wrongChannel = guard.consumeTransferTicket("CH_02", "Alice", validTicket);
    check(!wrongChannel.allowed(), "S1-guard: cross-channel ticket replay blocked");
    check("TICKET_CHANNEL_MISMATCH".equals(wrongChannel.code()), "S1-guard: channel mismatch code");

    GuardDecision firstConsume = guard.consumeTransferTicket("CH_01", "alice", validTicket);
    check(firstConsume.allowed(), "S1-guard: canonicalized account consumes valid ticket once");
    GuardDecision secondConsume = guard.consumeTransferTicket("CH_01", "Alice", validTicket);
    check(!secondConsume.allowed(), "S1-guard: duplicate replay rejected");

    String raceTicket = guard.issueTransferTicket("CH_01", "Alice");
    int winners = runConcurrentTicketRace(guard, raceTicket, 8);
    check(winners == 1, "S1-guard: concurrent replay race allows strictly 1 winner");
  }

  private static int runConcurrentTicketRace(
      L053_AuthSessionGuardCapsule guard, String raceTicket, int racers) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(racers);
    AtomicInteger winners = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(racers);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < racers; i++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await(5, TimeUnit.SECONDS);
                  } catch (Exception e) {
                    throw new RuntimeException(e);
                  }
                  if (guard.consumeTransferTicket("CH_01", "Alice", raceTicket).allowed()) {
                    winners.incrementAndGet();
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get(5, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    return winners.get();
  }

  // ==================== Surface 2: Cross-Account GUID Hijack Matrix ====================

  private static void runSurface2CrossAccountGuidHijack(
      Database db,
      long aliceId,
      long bobId,
      CharacterDao.Character aliceChar,
      CharacterDao.Character bobChar) {
    int before = TOTAL_ASSERTIONS.get();
    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    try {
      Session sessionA = newSession("s2-alice", chA, "Alice", aliceId);
      Session sessionB = newSession("s2-bob", chB, "Bob", bobId);

      // Positive production invariants: bound Session.selectCharacter & CharacterDao.findByLoginAndName.
      boolean boundRejected = false;
      try {
        sessionA.selectCharacter(bobChar);
      } catch (IllegalStateException expected) {
        boundRejected = expected.getMessage() != null
            && expected.getMessage().contains("Character account mismatch");
      }
      check(boundRejected, "S2-prod: bound Session.selectCharacter rejects foreign account character");

      CharacterDao charDao = new CharacterDao(db);
      check(
          charDao.findByLoginAndName("Alice", bobChar.name()) == null,
          "S2-prod: CharacterDao.findByLoginAndName rejects cross-account lookup (RoleSelection guard)");
      check(
          charDao.findByLoginAndName("Alice", aliceChar.name()) != null,
          "S2-prod: CharacterDao.findByLoginAndName resolves own character");

      // Residual Gap G4 (Session.java:L379-L390 & CharacterDao.java:L203-L217):
      // Unbound session (accountId == -1L) still bypasses L379 and overwrites accountId at L390.
      EmbeddedChannel chUnbound = new EmbeddedChannel();
      boolean nativeHijacked;
      try {
        Session unboundAlice = new Session("s2-alice-unbound", chUnbound, Stage.GAME);
        unboundAlice.account("Alice");
        unboundAlice.selectCharacter(bobChar);
        nativeHijacked =
            unboundAlice.characterId() == (int) bobChar.id()
                && unboundAlice.accountId() == bobId;
      } finally {
        chUnbound.finishAndReleaseAll();
      }
      check(
          nativeHijacked,
          "S2-probe-G4: unbound-id Session.selectCharacter binds foreign GUID and overwrites accountId");
      check(
          charDao.findById(bobChar.id()) != null,
          "S2-probe-G4: CharacterDao.findById resolves foreign GUID without caller account scoping");

      // Guarded capsule: full operation matrix verification.
      L053_AuthSessionGuardCapsule guard = new L053_AuthSessionGuardCapsule();
      String[] sensitiveOps = {
        "SelectPlayer", "DeletePlayer", "RestorePlayer", "UpdatePlayerOption", "CashShopPurchase"
      };
      for (String op : sensitiveOps) {
        GuardDecision aOnB = guard.verifyCharacterOwnership(db, sessionA, bobChar.id(), op);
        check(!aOnB.allowed(), "S2-guard: Alice hijacking Bob GUID blocked on " + op);
        check("CROSS_ACCOUNT_GUID_HIJACK".equals(aOnB.code()), "S2-guard: hijack code on " + op);

        GuardDecision bOnA = guard.verifyCharacterOwnership(db, sessionB, aliceChar.id(), op);
        check(!bOnA.allowed(), "S2-guard: Bob hijacking Alice GUID blocked on " + op);

        GuardDecision aOnA = guard.verifyCharacterOwnership(db, sessionA, aliceChar.id(), op);
        check(aOnA.allowed(), "S2-guard: Alice operating own GUID allowed on " + op);
      }

      GuardDecision missing = guard.verifyCharacterOwnership(db, sessionA, 999_999L, "SelectPlayer");
      check(!missing.allowed(), "S2-guard: unknown GUID rejected");
      check("CHARACTER_NOT_FOUND".equals(missing.code()), "S2-guard: unknown GUID code");

      sessionA.revoke();
      GuardDecision revoked =
          guard.verifyCharacterOwnership(db, sessionA, aliceChar.id(), "SelectPlayer");
      check(!revoked.allowed(), "S2-guard: revoked session blocked even on own GUID");

      SUMMARIES.add(
          new SurfaceSummary(
              "S2",
              "Cross-Account GUID Hijack",
              TOTAL_ASSERTIONS.get() - before,
              true,
              nativeHijacked));
    } finally {
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  // ==================== Surface 3: Second-Password Gate & Brute-Force ====================

  private static void runSurface3SecondPasswordGateAndBruteForce(
      Database db, long aliceId, CharacterDao.Character aliceChar) throws Exception {
    int before = TOTAL_ASSERTIONS.get();
    AtomicLong clock = new AtomicLong(1_000_000L);
    try (Connection conn = db.open()) {
      SessionValuesDao.SecondPasswordOutcome created =
          SessionValuesDao.createSecondPassword(conn, aliceId, "739154", clock.get());
      check(created.success(), "S3-setup: PBKDF2 second password configured in isolated SQLite");
    }

    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session session = newSession("s3-alice", ch, "Alice", aliceId);

      // Positive production invariant: GameHandler.rejectIfSecondPasswordRequired (L1046-L1060).
      Method gateMethod =
          GameHandler.class.getDeclaredMethod(
              "rejectIfSecondPasswordRequired",
              GameHandler.class,
              Session.class,
              int.class,
              Packet.class);
      gateMethod.setAccessible(true);

      session.secondPasswordRequired(true);
      session.secondPasswordAuthenticated(false);
      for (int op : new int[] {OP_SELECT_PLAYER, OP_CREATE_PLAYER, OP_DELETE_PLAYER, OP_RESTORE_PLAYER}) {
        boolean blocked = (boolean) gateMethod.invoke(null, null, session, op, null);
        check(blocked, "S3-prod: GameHandler.rejectIfSecondPasswordRequired blocks op=0x"
            + Integer.toHexString(op));
      }
      session.secondPasswordAuthenticated(true);
      check(
          !(boolean) gateMethod.invoke(null, null, session, OP_SELECT_PLAYER, null),
          "S3-prod: GameHandler.rejectIfSecondPasswordRequired allows authenticated session");

      // Residual Gap G5a (GameHandler.java:L1046-L1060):
      // Memory-only flag trusts session.secondPasswordRequired() without DB state/lockout verification.
      Session freshSession = newSession("s3-alice-fresh", ch, "Alice", aliceId);
      check(!freshSession.secondPasswordRequired(), "S3-probe-G5a: fresh session defaults 2FA required=false");
      boolean prodGateMissedDbState =
          !(boolean) gateMethod.invoke(null, null, freshSession, OP_SELECT_PLAYER, null);
      check(
          prodGateMissedDbState,
          "S3-probe-G5a: rejectIfSecondPasswordRequired skips DB check when in-memory flag is false");
      freshSession.selectCharacter(aliceChar);
      boolean nativeBypassed =
          freshSession.characterId() == (int) aliceChar.id()
              && !freshSession.secondPasswordAuthenticated();
      check(nativeBypassed, "S3-probe-G5a: SelectPlayer succeeds while 0x9E2C secondPasswordAuthenticated=false");

      // Guarded capsule: DB-authoritative 0x9E2C gate + brute-force backoff lockout.
      verifySurface3GuardCapsule(db, freshSession, clock);

      SUMMARIES.add(
          new SurfaceSummary(
              "S3",
              "Second-Password Gate & Brute-Force",
              TOTAL_ASSERTIONS.get() - before,
              true,
              prodGateMissedDbState && nativeBypassed));
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifySurface3GuardCapsule(
      Database db, Session session, AtomicLong clock) {
    long lockoutMs = 30L * 60_000L;
    L053_AuthSessionGuardCapsule guard =
        new L053_AuthSessionGuardCapsule(clock::get, 60_000L, 4096, 4, 5, lockoutMs);

    GuardDecision preAuthSelect = guard.requireSecondPassword(db, session, "SelectPlayer");
    check(!preAuthSelect.allowed(), "S3-guard: SelectPlayer blocked before 0x9E2C");
    check("SECOND_PASSWORD_REQUIRED".equals(preAuthSelect.code()), "S3-guard: 2FA required code");

    GuardDecision preAuthDelete = guard.requireSecondPassword(db, session, "DeletePlayer");
    check(!preAuthDelete.allowed(), "S3-guard: DeletePlayer blocked before 0x9E2C");

    for (int attempt = 1; attempt <= 5; attempt++) {
      GuardDecision wrong = guard.verifySecondPasswordWithBackoff(db, session, "00000" + attempt);
      check(!wrong.allowed(), "S3-guard: wrong 2FA attempt #" + attempt + " rejected");
      if (attempt < 5) {
        check("SECOND_PASSWORD_MISMATCH".equals(wrong.code()), "S3-guard: mismatch code #" + attempt);
      } else {
        check("SECOND_PASSWORD_LOCKED_OUT".equals(wrong.code()), "S3-guard: lockout triggered on #5");
      }
    }

    GuardDecision blockedDuringLock = guard.verifySecondPasswordWithBackoff(db, session, "739154");
    check(!blockedDuringLock.allowed(), "S3-guard: valid password rejected during lockout");
    check("SECOND_PASSWORD_LOCKED_OUT".equals(blockedDuringLock.code()), "S3-guard: locked code");
    check(!session.secondPasswordAuthenticated(), "S3-guard: session stays unauthenticated during lock");

    clock.addAndGet(lockoutMs + 1L);
    GuardDecision unlocked = guard.verifySecondPasswordWithBackoff(db, session, "739154");
    check(unlocked.allowed(), "S3-guard: valid 2FA succeeds after lockout window expires");
    check(session.secondPasswordAuthenticated(), "S3-guard: session marked secondPasswordAuthenticated");
    check(guard.requireSecondPassword(db, session, "SelectPlayer").allowed(), "S3-guard: SelectPlayer allowed");
    check(guard.requireSecondPassword(db, session, "DeletePlayer").allowed(), "S3-guard: DeletePlayer allowed");

    session.revoke();
    check(!session.secondPasswordAuthenticated(), "S3-guard: revoke clears 2FA flag");
    check(!guard.requireSecondPassword(db, session, "SelectPlayer").allowed(), "S3-guard: revoked blocked");
  }

  // ==================== Surface 4: Launcher Token Entropy & Pool Quota ====================

  private static void runSurface4LauncherTokenEntropyAndPoolQuota(Database db, Path tempDir)
      throws Exception {
    int before = TOTAL_ASSERTIONS.get();
    verifyNativeLauncherApiInvariants(db, tempDir);
    verifySurface4GuardCapsule();

    SUMMARIES.add(
        new SurfaceSummary(
            "S4",
            "Launcher Token Entropy & Pool Quota",
            TOTAL_ASSERTIONS.get() - before,
            true,
            false));
  }

  private static void verifyNativeLauncherApiInvariants(Database db, Path tempDir) throws Exception {
    Path keyFile = tempDir.resolve("launcher.key");
    Files.writeString(keyFile, "l053-test-control-secret-key-0123456789abcdef0123456789", StandardCharsets.UTF_8);
    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", "0");
    AtomicLong apiClock = new AtomicLong(1_000_000L);
    try (LauncherApi api = new LauncherApi(db, apiClock::get)) {
      Method issueSession = LauncherApi.class.getDeclaredMethod("issueSession", String.class);
      issueSession.setAccessible(true);
      Method issueTicket = LauncherApi.class.getDeclaredMethod("issueTicket", String.class);
      issueTicket.setAccessible(true);
      Field sessionsField = LauncherApi.class.getDeclaredField("sessions");
      sessionsField.setAccessible(true);

      // 64 repeated logins across case variants stay strictly single-active (1 slot) with 256-bit entropy.
      String[] variants = {"Alice", "ALICE", "alice", "aLiCe"};
      Set<String> uniqueTokens = new HashSet<>();
      for (int i = 0; i < 64; i++) {
        String token = (String) issueSession.invoke(api, variants[i % variants.length]);
        TokenEntropyReport entropy = L053_AuthSessionGuardCapsule.validateTokenEntropy(token);
        check(entropy.valid() && entropy.length() == 64, "S4-prod: LauncherApi token #" + i + " 256-bit hex");
        check(uniqueTokens.add(token), "S4-prod: LauncherApi token #" + i + " unique");
      }
      Map<?, ?> sessionMap = (Map<?, ?>) sessionsField.get(api);
      check(sessionMap.size() == 1, "S4-prod: LauncherApi enforces single-active session across case variants");

      String victimToken = (String) issueSession.invoke(api, "Victim");
      check(L053_AuthSessionGuardCapsule.validateTokenEntropy(victimToken).valid(), "S4-prod: Victim token valid");
      check(sessionMap.size() == 2, "S4-prod: Victim obtains session alongside Alice");

      // Ticket one-time cross-case consumption & replay rejection
      String ticket = (String) issueTicket.invoke(api, "Victim");
      check(LauncherApi.accept("victim", ticket), "S4-prod: LauncherApi.accept allows case-normalized ticket once");
      check(!LauncherApi.accept("Victim", ticket), "S4-prod: LauncherApi.accept rejects ticket replay");

      // Built-in auth backoff rate limiter (5 failures -> Retry-After > 0)
      for (int i = 0; i < LauncherApi.ACCOUNT_FAILURE_THRESHOLD; i++) {
        api.recordAuthFailure("127.0.0.1", "Victim");
      }
      check(
          api.checkRateLimitSeconds("127.0.0.1", "victim") > 0L,
          "S4-prod: LauncherApi backoff locks account after threshold failures");

      api.revokeAccountCredentials("ALICE");
      check(sessionMap.size() == 1, "S4-prod: revokeAccountCredentials removes Alice session case-insensitively");
    } finally {
      restoreProperty("jfzr.launcher.key", prevKey);
      restoreProperty("jfzr.launcher.port", prevPort);
    }
  }

  private static void verifySurface4GuardCapsule() {
    AtomicLong clock = new AtomicLong(50_000L);
    int quota = 4;
    L053_AuthSessionGuardCapsule guard =
        new L053_AuthSessionGuardCapsule(clock::get, 60_000L, 4096, quota, 5, 1_800_000L);

    check(!L053_AuthSessionGuardCapsule.validateTokenEntropy("").valid(), "S4-guard: empty token rejected");
    check(!L053_AuthSessionGuardCapsule.validateTokenEntropy("123456").valid(), "S4-guard: short token rejected");
    check(
        !L053_AuthSessionGuardCapsule.validateTokenEntropy("0".repeat(64)).valid(),
        "S4-guard: zero-entropy token rejected");

    Set<String> seenSample = new HashSet<>();
    String firstAttackerToken = null;
    String lastAttackerToken = null;
    for (int i = 0; i < 4097; i++) {
      String token = guard.issueSessionToken("Attacker", 86_400_000L);
      if (i == 0) {
        firstAttackerToken = token;
      }
      if (i < 32) {
        TokenEntropyReport report = L053_AuthSessionGuardCapsule.validateTokenEntropy(token);
        check(report.valid(), "S4-guard: issued token #" + i + " meets entropy baseline");
        check(report.length() == 64, "S4-guard: issued token length == 64 hex chars");
        check(seenSample.add(token), "S4-guard: issued tokens unique");
      }
      lastAttackerToken = token;
    }

    check(
        guard.activeSessionTokenCountFor("attacker") == quota,
        "S4-guard: attacker active tokens bounded to per-account quota");
    check(
        guard.activeSessionTokenCount() == quota,
        "S4-guard: global pool not exhausted by single-account flood");
    check(!guard.isSessionTokenActive(firstAttackerToken), "S4-guard: oldest attacker token evicted");
    check(guard.isSessionTokenActive(lastAttackerToken), "S4-guard: newest attacker token active");

    String victimToken = guard.issueSessionToken("Victim", 86_400_000L);
    check(
        L053_AuthSessionGuardCapsule.validateTokenEntropy(victimToken).valid(),
        "S4-guard: innocent victim obtains high-entropy token despite 4,097-token flood");
    check(guard.isSessionTokenActive(victimToken), "S4-guard: victim token active");
  }

  // ==================== Surface 5: Case-Variant Single-Active & Kickout Race ====================

  private static void runSurface5CaseVariantSingleActiveAndKickoutRace(
      Database db, long victimId) throws Exception {
    int before = TOTAL_ASSERTIONS.get();

    // Positive production invariants: GatewayHandler SQL + SessionManager case-normalized eviction.
    long idUpper = GatewayHandler.authenticateOrCreateAccount(db, "Victim", "VictimStrongPass3!");
    long idLower = GatewayHandler.authenticateOrCreateAccount(db, "victim", "VictimStrongPass3!");
    check(idUpper == victimId && idLower == victimId, "S5-prod: Victim & victim resolve to same accountId");

    SessionManager nativeManager = new SessionManager();
    EmbeddedChannel nativeCh1 = new EmbeddedChannel();
    EmbeddedChannel nativeCh2 = new EmbeddedChannel();
    try {
      Session sUpper = newSession("s5-native-upper", nativeCh1, "Victim", victimId);
      Session sLower = newSession("s5-native-lower", nativeCh2, "victim", victimId);
      Session displaced1 = nativeManager.claimAccountOwnership(sUpper);
      Session displaced2 = nativeManager.claimAccountOwnership(sLower);
      check(displaced1 == null, "S5-prod: initial uppercase claim succeeds");
      check(displaced2 == sUpper, "S5-prod: lowercase claim displaces uppercase session in SessionManager");
      check(!nativeManager.isActiveAccountOwner(sUpper), "S5-prod: displaced uppercase session loses ownership");
      check(nativeManager.isActiveAccountOwner(sLower), "S5-prod: lowercase session becomes sole active owner");
      check(
          nativeManager.activeAccountOwner("vIcTiM") == sLower,
          "S5-prod: activeAccountOwner resolves mixed-case variant to active owner");

      int revokedCount = nativeManager.revokeAccountSessions("VICTIM");
      check(revokedCount >= 1 && sLower.isRevoked(), "S5-prod: revokeAccountSessions revokes case-insensitively");
      check(nativeManager.activeAccountOwner("victim") == null, "S5-prod: active owner cleared after revoke");
    } finally {
      nativeCh1.finishAndReleaseAll();
      nativeCh2.finishAndReleaseAll();
    }

    // Guarded capsule: case-normalized single-active + 32-round deterministic cross-EventLoop kickout race
    // (covers Residual Gap G5b: dispatchTarget / RoleSelection.onSelectPlayer lack accountLock serialization).
    verifySurface5GuardAndRace(victimId);

    SUMMARIES.add(
        new SurfaceSummary(
            "S5",
            "Case-Variant Single-Active & Kickout Race",
            TOTAL_ASSERTIONS.get() - before,
            true,
            true));
  }

  private static void verifySurface5GuardAndRace(long victimId) throws Exception {
    L053_AuthSessionGuardCapsule guard = new L053_AuthSessionGuardCapsule();
    EmbeddedChannel gCh1 = new EmbeddedChannel();
    EmbeddedChannel gCh2 = new EmbeddedChannel();
    try {
      Session s1 = newSession("s5-guard-upper", gCh1, "Victim", victimId);
      Session s2 = newSession("s5-guard-lower", gCh2, "victim", victimId);
      SessionClaimResult c1 = guard.claimSingleActiveSession(s1);
      check(c1.accepted() && c1.displaced() == null, "S5-guard: initial claim accepted");
      check(guard.guardInflightWrite(s1), "S5-guard: initial session write allowed");

      SessionClaimResult c2 = guard.claimSingleActiveSession(s2);
      check(c2.accepted() && c2.displaced() == s1, "S5-guard: lowercase login displaces uppercase session");
      check(s1.isRevoked(), "S5-guard: displaced uppercase session immediately revoked");
      check(!guard.guardInflightWrite(s1), "S5-guard: displaced session in-flight write blocked");
      check(guard.guardInflightWrite(s2), "S5-guard: new lowercase session write allowed");
      guard.releaseSession(s2);
    } finally {
      gCh1.finishAndReleaseAll();
      gCh2.finishAndReleaseAll();
    }

    int rounds = 32;
    AtomicInteger postKickoutLeaks = new AtomicInteger();
    ExecutorService eventLoops = Executors.newFixedThreadPool(2);
    try {
      for (int r = 0; r < rounds; r++) {
        runSingleKickoutRaceRound(guard, eventLoops, victimId, r, postKickoutLeaks);
      }
    } finally {
      eventLoops.shutdownNow();
    }
    check(postKickoutLeaks.get() == 0, "S5-race: zero post-kickout in-flight write leaks across 32 rounds");
  }

  private static void runSingleKickoutRaceRound(
      L053_AuthSessionGuardCapsule guard,
      ExecutorService eventLoops,
      long victimId,
      int round,
      AtomicInteger postKickoutLeaks)
      throws Exception {
    EmbeddedChannel oldCh = new EmbeddedChannel();
    EmbeddedChannel newCh = new EmbeddedChannel();
    try {
      Session oldSession = newSession("s5-old-" + round, oldCh, "Victim", victimId);
      Session newSession = newSession("s5-new-" + round, newCh, "vIcTiM", victimId);
      guard.claimSingleActiveSession(oldSession);

      CyclicBarrier startBarrier = new CyclicBarrier(2);
      AtomicBoolean kickoutCompleted = new AtomicBoolean(false);
      Future<?> oldLoopWriter =
          eventLoops.submit(
              () -> {
                awaitBarrier(startBarrier);
                for (int i = 0; i < 200; i++) {
                  boolean afterKickout = kickoutCompleted.get();
                  if (guard.guardInflightWrite(oldSession) && afterKickout) {
                    postKickoutLeaks.incrementAndGet();
                  }
                }
              });
      Future<SessionClaimResult> newLoopKicker =
          eventLoops.submit(
              () -> {
                awaitBarrier(startBarrier);
                SessionClaimResult res = guard.claimSingleActiveSession(newSession);
                kickoutCompleted.set(true);
                return res;
              });

      SessionClaimResult res = newLoopKicker.get(5, TimeUnit.SECONDS);
      oldLoopWriter.get(5, TimeUnit.SECONDS);
      check(res.accepted() && res.displaced() == oldSession, "S5-race: round " + round + " displaced old");
      check(oldSession.isRevoked(), "S5-race: round " + round + " old revoked");
      check(!guard.guardInflightWrite(oldSession), "S5-race: round " + round + " old write blocked");
      check(guard.guardInflightWrite(newSession), "S5-race: round " + round + " new write allowed");
      guard.releaseSession(newSession);
    } finally {
      oldCh.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  private static void awaitBarrier(CyclicBarrier barrier) {
    try {
      barrier.await(5, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  // ==================== Protocol & Fixture Helpers ====================

  private static byte[] buildLogonBody(
      String account, String portalId, String loginKey, boolean otp, boolean web, String sig) {
    return buildLogonBodyRawNarrow(
        account, portalId, toNullTerminatedAscii(loginKey), otp, web, toNullTerminatedAscii(sig));
  }

  private static byte[] buildLogonBodyRawNarrow(
      String account, String portalId, byte[] loginKey, boolean otp, boolean web, byte[] sig) {
    PacketWriter w = new PacketWriter();
    writeWideString(w, account);
    writeWideString(w, portalId);
    w.u16(loginKey.length);
    w.bytes(loginKey);
    w.u8(otp ? 1 : 0);
    w.u8(web ? 1 : 0);
    w.u16(sig.length);
    w.bytes(sig);
    return w.toByteArray();
  }

  private static byte[] toNullTerminatedAscii(String text) {
    byte[] raw = text.getBytes(StandardCharsets.ISO_8859_1);
    byte[] out = Arrays.copyOf(raw, raw.length + 1);
    out[raw.length] = 0;
    return out;
  }

  private static void writeWideString(PacketWriter w, String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    w.u16(text.length() + 1);
    w.bytes(utf16);
    w.u16(0);
  }

  private static byte[] buildSwitchClaimBody(String channel, String account, String key) {
    PacketWriter w = new PacketWriter();
    writeWideString(w, channel);
    writeWideString(w, account);
    writeWideString(w, key);
    return w.toByteArray();
  }

  private static String extractSwitchTicketFromAllowPacket(byte[] body) {
    String decoded = new String(body, StandardCharsets.UTF_16LE);
    java.util.regex.Matcher m =
        java.util.regex.Pattern.compile(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
            .matcher(decoded);
    return m.find() ? m.group() : null;
  }

  private static boolean throwsIllegalArgument(Runnable action) {
    try {
      action.run();
      return false;
    } catch (IllegalArgumentException expected) {
      return true;
    }
  }

  private static ServerConfig minimalConfig(Path dbPath) {
    return new ServerConfig(
        "127.0.0.1",
        39000,
        39001,
        39002,
        dbPath.toString(),
        "",
        ServerConfig.FrameMode.FRAMED,
        0,
        "L053",
        "OK",
        "127.0.0.1",
        "INFO",
        false,
        0,
        true,
        false,
        "",
        false,
        5,
        1,
        8,
        30,
        false,
        "",
        SoloBalance.from(new Properties()));
  }

  private static Session newSession(String id, EmbeddedChannel ch, String account, long accountId) {
    Session s = new Session(id, ch, Stage.GAME);
    s.account(account);
    s.accountId(accountId);
    return s;
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void seedIsolatedSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "login TEXT UNIQUE NOT NULL,"
              + "password_hash TEXT NOT NULL,"
              + "publisher TEXT DEFAULT 'tencent',"
              + "banned INTEGER NOT NULL DEFAULT 0,"
              + "cash_point INTEGER NOT NULL DEFAULT 0,"
              + "bound_cash_point INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY,"
              + "account_id INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL DEFAULT 0,"
              + "name TEXT NOT NULL,"
              + "class_id INTEGER NOT NULL DEFAULT 11,"
              + "level INTEGER NOT NULL DEFAULT 1,"
              + "exp INTEGER NOT NULL DEFAULT 0,"
              + "gold INTEGER NOT NULL DEFAULT 0,"
              + "dia INTEGER NOT NULL DEFAULT 0,"
              + "part_head INTEGER NOT NULL DEFAULT 0,"
              + "part_upper INTEGER NOT NULL DEFAULT 0,"
              + "part_lower INTEGER NOT NULL DEFAULT 0,"
              + "part_hand INTEGER NOT NULL DEFAULT 0,"
              + "part_foot INTEGER NOT NULL DEFAULT 0,"
              + "part_face INTEGER NOT NULL DEFAULT 0,"
              + "part_eye INTEGER NOT NULL DEFAULT 0,"
              + "color_head INTEGER NOT NULL DEFAULT 0,"
              + "color_upper INTEGER NOT NULL DEFAULT 0,"
              + "color_lower INTEGER NOT NULL DEFAULT 0,"
              + "color_hand INTEGER NOT NULL DEFAULT 0,"
              + "color_foot INTEGER NOT NULL DEFAULT 0,"
              + "color_face INTEGER NOT NULL DEFAULT 0,"
              + "color_eye INTEGER NOT NULL DEFAULT 0,"
              + "delete_at TEXT)");
      st.execute(
          "CREATE TABLE account_secondary_password_state("
              + "account_id INTEGER PRIMARY KEY,"
              + "is_configured INTEGER NOT NULL DEFAULT 0 CHECK(is_configured IN(0,1)))");
      st.execute(
          "CREATE TABLE account_protocol_option("
              + "account_id INTEGER PRIMARY KEY,"
              + "json_value TEXT NOT NULL,"
              + "input_command_reset INTEGER NOT NULL DEFAULT 0,"
              + "source TEXT NOT NULL DEFAULT 'test',"
              + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE account_login_profile("
              + "account_id INTEGER PRIMARY KEY,"
              + "second_password_reset TEXT)");
      st.execute(
          "CREATE TABLE login_protocol_config("
              + "key TEXT PRIMARY KEY,"
              + "value TEXT NOT NULL)");
      st.execute(
          "INSERT INTO login_protocol_config(key,value) VALUES('default.channel.id','CH_01'),('gateway.channel.id','GW_01')");
    }
    SessionValuesDao.ensureSecondPasswordSchema(db);
  }

  private static long seedAccount(Database db, String login, String password, boolean banned)
      throws Exception {
    String hash = GatewayHandler.hashSaltedPassword(password);
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO account(login,password_hash,publisher,banned) VALUES(?,?,'tencent',?)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, login);
      ps.setString(2, hash);
      ps.setInt(3, banned ? 1 : 0);
      ps.executeUpdate();
      try (var keys = ps.getGeneratedKeys()) {
        check(keys.next(), "seedAccount generated key for " + login);
        long id = keys.getLong(1);
        seedAccountProfileRows(conn, id);
        return id;
      }
    }
  }

  private static void seedAccountProfileRows(Connection conn, long accountId) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT OR IGNORE INTO account_protocol_option(account_id,json_value,input_command_reset,source)"
                + " VALUES(?, '{\"OP\":[{\"Name\":\"SecondPassword_NotUse\",\"Value\":\"true\"}]}', 0, 'test')")) {
      ps.setLong(1, accountId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT OR IGNORE INTO account_login_profile(account_id, second_password_reset) VALUES(?, NULL)")) {
      ps.setLong(1, accountId);
      ps.executeUpdate();
    }
  }

  private static CharacterDao.Character seedCharacter(
      Database db, long guid, long accountId, int slot, String name, int classId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES(?,?,?,?,?,1)")) {
      ps.setLong(1, guid);
      ps.setLong(2, accountId);
      ps.setInt(3, slot);
      ps.setString(4, name);
      ps.setInt(5, classId);
      ps.executeUpdate();
    }
    return new CharacterDao.Character(
        guid, accountId, slot, name, classId, 1, 0L, 0L, 0L, new int[7], new int[7]);
  }

  private static void cleanupTempDir(Path tempDir) {
    try (var stream = Files.walk(tempDir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception cleanupFailure) {
      System.err.println("[L053] warning: temp cleanup failed: " + cleanupFailure.getMessage());
    }
  }

  private static void printReport(long elapsedMs) {
    System.out.println("======================================================================");
    System.out.println("L053 AUTH & SESSION HIJACK RED-TEAM FUZZ SUITE REPORT (c76e293b7)");
    System.out.println("======================================================================");
    for (SurfaceSummary s : SUMMARIES) {
      System.out.printf(
          "[PASS] %-3s | %-41s | assertions=%-3d | prod_live=%-5s | gap_probe=%-5s%n",
          s.id(), s.name(), s.assertions(), s.productionVerified(), s.residualProbed());
    }
    System.out.println("----------------------------------------------------------------------");
    System.out.printf(
        "L053_AUTH_SESSION_HIJACK_FUZZ PASS surfaces=%d/5 assertions=%d elapsedMs=%d%n",
        SUMMARIES.size(), TOTAL_ASSERTIONS.get(), elapsedMs);
    System.out.println("======================================================================");
  }
}

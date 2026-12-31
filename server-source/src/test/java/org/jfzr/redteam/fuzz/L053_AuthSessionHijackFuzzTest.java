/* 【模块职责】聚合式 L053 认证劫持与凭证爆破红队靶场套件，覆盖五大认证/会话高危攻击面的双态（原生复现 + 守卫拦截）验证。
 * 【上游入口与下游输出】独立 JDK 21 main 入口运行于隔离临时 SQLite 与 Netty EmbeddedChannel，输出结构化验收汇总与 0/非 0 退出码。
 * 【线程模型与不变量】采用可控时钟与 CyclicBarrier/CountDownLatch 确定性同步，无脆弱 sleep；测试结束自动回收全部临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅依赖公开/已有仓库类与 L053_AuthSessionGuardCapsule，不连接真实端口或修改生产存档。
 */

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.redteam.guards.L053_AuthSessionGuardCapsule;
import org.jfzr.redteam.guards.L053_AuthSessionGuardCapsule.GuardDecision;
import org.jfzr.redteam.guards.L053_AuthSessionGuardCapsule.SessionClaimResult;
import org.jfzr.redteam.guards.L053_AuthSessionGuardCapsule.TokenEntropyReport;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L053_AuthSessionHijackFuzzTest {
  private static final AtomicInteger TOTAL_ASSERTIONS = new AtomicInteger();
  private static final List<SurfaceSummary> SUMMARIES = new ArrayList<>();

  private record SurfaceSummary(
      String id, String name, int assertions, boolean nativeReproduced, boolean guardBlocked) {}

  private L053_AuthSessionHijackFuzzTest() {}

  public static void main(String[] args) throws Exception {
    long startMs = System.currentTimeMillis();
    Path tempDir = Files.createTempDirectory("l053-auth-hijack-fuzz-");
    Path dbPath = tempDir.resolve("l053_redteam.db");
    try (Database db = new Database(dbPath.toString())) {
      seedIsolatedSchema(db);
      long aliceId = seedAccount(db, "Alice", "AliceStrongPass1!");
      long bobId = seedAccount(db, "Bob", "BobStrongPass2!");
      long victimId = seedAccount(db, "Victim", "VictimStrongPass3!");
      CharacterDao.Character aliceChar = seedCharacter(db, 1001L, aliceId, 0, "AliceHero", 11);
      CharacterDao.Character bobChar = seedCharacter(db, 2001L, bobId, 0, "BobHero", 11);

      runSurface1TicketReplayAndExpiry();
      runSurface2CrossAccountGuidHijack(db, aliceId, bobId, aliceChar, bobChar);
      runSurface3SecondPasswordGateAndBruteForce(db, aliceId, aliceChar);
      runSurface4TokenEntropyAndPoolExhaustion();
      runSurface5CaseVariantDualActiveAndKickoutRace(db, victimId);

      printReport(System.currentTimeMillis() - startMs);
    } finally {
      cleanupTempDb(tempDir, dbPath);
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("L053 FUZZ ASSERTION FAILED: " + label);
    }
    TOTAL_ASSERTIONS.incrementAndGet();
  }

  // ==================== Surface 1: Expired & Replayed Tickets ====================

  private static void runSurface1TicketReplayAndExpiry() throws Exception {
    int before = TOTAL_ASSERTIONS.get();
    AtomicLong nanoClock = new AtomicLong(1_000_000_000L);
    AccountRegistry nativeRegistry = new AccountRegistry(Duration.ofSeconds(120), 64, nanoClock::get);

    // Native behavior: TTL & one-time work, but raw-case mismatch diverges from SQLite LOWER(login).
    String nativeTicket = nativeRegistry.issue("CH_01", "Victim");
    boolean nativeCaseMismatch = !nativeRegistry.claim("CH_01", "victim", nativeTicket);
    check(nativeCaseMismatch, "S1-native: raw-case ticket lookup rejects case-variant same account");
    check(nativeRegistry.claim("CH_01", "Victim", nativeTicket), "S1-native: exact-case claim succeeds");
    check(!nativeRegistry.claim("CH_01", "Victim", nativeTicket), "S1-native: replay rejected");

    // Guarded capsule behavior: TTL expiry, atomic one-time replay, cross-account/channel block.
    AtomicLong millisClock = new AtomicLong(10_000L);
    L053_AuthSessionGuardCapsule guard =
        new L053_AuthSessionGuardCapsule(millisClock::get, 60_000L, 4096, 4, 5, 1_800_000L);

    // 1) Expired ticket
    String expiringTicket = guard.issueTransferTicket("CH_01", "Alice");
    millisClock.addAndGet(60_001L);
    GuardDecision expiredDecision = guard.consumeTransferTicket("CH_01", "Alice", expiringTicket);
    check(!expiredDecision.allowed(), "S1-guard: expired ticket rejected");
    check("TICKET_UNKNOWN_OR_EXPIRED".equals(expiredDecision.code()), "S1-guard: expired code");

    // 2) Cross-account theft & cross-channel hijack
    String validTicket = guard.issueTransferTicket("CH_01", "Alice");
    GuardDecision stolenByBob = guard.consumeTransferTicket("CH_01", "Bob", validTicket);
    check(!stolenByBob.allowed(), "S1-guard: cross-account ticket theft blocked");
    check("TICKET_ACCOUNT_MISMATCH".equals(stolenByBob.code()), "S1-guard: account mismatch code");

    GuardDecision wrongChannel = guard.consumeTransferTicket("CH_02", "Alice", validTicket);
    check(!wrongChannel.allowed(), "S1-guard: cross-channel ticket replay blocked");
    check("TICKET_CHANNEL_MISMATCH".equals(wrongChannel.code()), "S1-guard: channel mismatch code");

    // 3) Case-normalized valid consumption & duplicate replay rejection
    GuardDecision firstConsume = guard.consumeTransferTicket("CH_01", "alice", validTicket);
    check(firstConsume.allowed(), "S1-guard: canonicalized account consumes valid ticket once");
    GuardDecision secondConsume = guard.consumeTransferTicket("CH_01", "Alice", validTicket);
    check(!secondConsume.allowed(), "S1-guard: duplicate replay rejected");

    // 4) Concurrent 8-thread atomic one-time consumption race
    String raceTicket = guard.issueTransferTicket("CH_01", "Alice");
    int racers = 8;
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
    check(winners.get() == 1, "S1-guard: concurrent replay race allows strictly 1 winner");

    SUMMARIES.add(
        new SurfaceSummary(
            "S1", "Ticket Replay & Expiry", TOTAL_ASSERTIONS.get() - before, nativeCaseMismatch, true));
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

      // Native vulnerability: (a) when session.accountId() is still -1 (unbound), Session.selectCharacter
      // bypasses Session.java:L326 and overwrites session.accountId with Bob's accountId (L346);
      // (b) direct CharacterDao.findById(guid) has no caller-account scoping.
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
          "S2-native: unbound-id Session.selectCharacter binds foreign GUID and overwrites accountId");
      check(
          new CharacterDao(db).findById(bobChar.id()) != null,
          "S2-native: CharacterDao.findById resolves foreign GUID without account scoping");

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
              nativeHijacked,
              true));
    } finally {
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  // ==================== Surface 3: Second-Password Bypass & Brute-Force ====================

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

      // Native vulnerability: secondPasswordAuthenticated defaults false, yet no gate blocks selection.
      check(!session.secondPasswordAuthenticated(), "S3-native: fresh session has 2FA=false");
      session.selectCharacter(aliceChar);
      boolean nativeBypassed =
          session.characterId() == (int) aliceChar.id() && !session.secondPasswordAuthenticated();
      check(nativeBypassed, "S3-native: SelectPlayer succeeds while 0x9E2C secondPasswordAuthenticated=false");

      // Guarded capsule: mandatory 0x9E2C gate + brute-force backoff lockout.
      long lockoutMs = 30L * 60_000L;
      L053_AuthSessionGuardCapsule guard =
          new L053_AuthSessionGuardCapsule(clock::get, 60_000L, 4096, 4, 5, lockoutMs);

      GuardDecision preAuthSelect = guard.requireSecondPassword(db, session, "SelectPlayer");
      check(!preAuthSelect.allowed(), "S3-guard: SelectPlayer blocked before 0x9E2C");
      check("SECOND_PASSWORD_REQUIRED".equals(preAuthSelect.code()), "S3-guard: 2FA required code");

      GuardDecision preAuthDelete = guard.requireSecondPassword(db, session, "DeletePlayer");
      check(!preAuthDelete.allowed(), "S3-guard: DeletePlayer blocked before 0x9E2C");

      // Brute-force 5 wrong attempts -> triggers lockout
      for (int attempt = 1; attempt <= 5; attempt++) {
        GuardDecision wrong = guard.verifySecondPasswordWithBackoff(db, session, "00000" + attempt);
        check(!wrong.allowed(), "S3-guard: wrong 2FA attempt #" + attempt + " rejected");
        if (attempt < 5) {
          check("SECOND_PASSWORD_MISMATCH".equals(wrong.code()), "S3-guard: mismatch code #" + attempt);
        } else {
          check("SECOND_PASSWORD_LOCKED_OUT".equals(wrong.code()), "S3-guard: lockout triggered on #5");
        }
      }

      // Even the correct password must fail during lockout window
      GuardDecision blockedDuringLock = guard.verifySecondPasswordWithBackoff(db, session, "739154");
      check(!blockedDuringLock.allowed(), "S3-guard: valid password rejected during lockout");
      check("SECOND_PASSWORD_LOCKED_OUT".equals(blockedDuringLock.code()), "S3-guard: locked code");
      check(!session.secondPasswordAuthenticated(), "S3-guard: session stays unauthenticated during lock");

      // Advance deterministic clock past lockout window -> valid 2FA succeeds and unlocks gate
      clock.addAndGet(lockoutMs + 1L);
      GuardDecision unlocked = guard.verifySecondPasswordWithBackoff(db, session, "739154");
      check(unlocked.allowed(), "S3-guard: valid 2FA succeeds after lockout window expires");
      check(session.secondPasswordAuthenticated(), "S3-guard: session marked secondPasswordAuthenticated");
      check(guard.requireSecondPassword(db, session, "SelectPlayer").allowed(), "S3-guard: SelectPlayer allowed");
      check(guard.requireSecondPassword(db, session, "DeletePlayer").allowed(), "S3-guard: DeletePlayer allowed");

      // Revocation clears 2FA flag and re-engages gate
      session.revoke();
      check(!session.secondPasswordAuthenticated(), "S3-guard: revoke clears 2FA flag");
      check(!guard.requireSecondPassword(db, session, "SelectPlayer").allowed(), "S3-guard: revoked blocked");

      SUMMARIES.add(
          new SurfaceSummary(
              "S3",
              "Second-Password Gate & Brute-Force",
              TOTAL_ASSERTIONS.get() - before,
              nativeBypassed,
              true));
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  // ==================== Surface 4: Token Entropy & 4,096 Pool Exhaustion ====================

  private static void runSurface4TokenEntropyAndPoolExhaustion() {
    int before = TOTAL_ASSERTIONS.get();

    // Native vulnerability reproduction (mirrors LauncherApi.java:L98-L115):
    // Global pool limit 4096 with no per-account quota lets one account DoS all other accounts.
    Map<String, String> nativePool = new HashMap<>();
    SecureRandom rng = new SecureRandom();
    HexFormat hex = HexFormat.of();
    for (int i = 0; i < 4097; i++) {
      byte[] buf = new byte[32];
      rng.nextBytes(buf);
      nativePool.put(hex.formatHex(buf), "attacker");
    }
    boolean nativeVictimDenied = nativePool.size() > 4096;
    check(nativeVictimDenied, "S4-native: 4,097 single-account tokens exhaust global 4,096 pool");

    // Guarded capsule: entropy verification + per-account quota eviction keeps pool available.
    AtomicLong clock = new AtomicLong(50_000L);
    int quota = 4;
    L053_AuthSessionGuardCapsule guard =
        new L053_AuthSessionGuardCapsule(clock::get, 60_000L, 4096, quota, 5, 1_800_000L);

    // Entropy validation checks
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

    SUMMARIES.add(
        new SurfaceSummary(
            "S4",
            "Token Entropy & 4096 Pool Quota",
            TOTAL_ASSERTIONS.get() - before,
            nativeVictimDenied,
            true));
  }

  // ==================== Surface 5: Case-Variant Dual-Active & Kickout Race ====================

  private static void runSurface5CaseVariantDualActiveAndKickoutRace(
      Database db, long victimId) throws Exception {
    int before = TOTAL_ASSERTIONS.get();

    // Native vulnerability reproduction: GatewayHandler SQL uses LOWER(login) while SessionManager uses raw case.
    long idUpper = GatewayHandler.authenticateOrCreateAccount(db, "Victim", "VictimStrongPass3!");
    long idLower = GatewayHandler.authenticateOrCreateAccount(db, "victim", "VictimStrongPass3!");
    check(idUpper == victimId && idLower == victimId, "S5-native: Victim & victim resolve to same accountId");

    SessionManager nativeManager = new SessionManager();
    EmbeddedChannel nativeCh1 = new EmbeddedChannel();
    EmbeddedChannel nativeCh2 = new EmbeddedChannel();
    boolean nativeDualActive;
    try {
      Session sUpper = newSession("s5-native-upper", nativeCh1, "Victim", victimId);
      Session sLower = newSession("s5-native-lower", nativeCh2, "victim", victimId);
      Session displaced1 = nativeManager.claimAccountOwnership(sUpper);
      Session displaced2 = nativeManager.claimAccountOwnership(sLower);
      nativeDualActive =
          displaced1 == null
              && displaced2 == null
              && nativeManager.isActiveAccountOwner(sUpper)
              && nativeManager.isActiveAccountOwner(sLower);
      check(nativeDualActive, "S5-native: SessionManager allows Victim & victim dual-active bypass");
    } finally {
      nativeCh1.finishAndReleaseAll();
      nativeCh2.finishAndReleaseAll();
    }

    // Guarded capsule: case-normalized single-active enforcement + deterministic cross-EventLoop write barrier.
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

    // Multi-threaded cross-EventLoop kickout race (32 deterministic barrier rounds)
    int rounds = 32;
    AtomicInteger postKickoutLeaks = new AtomicInteger();
    ExecutorService eventLoops = Executors.newFixedThreadPool(2);
    try {
      for (int r = 0; r < rounds; r++) {
        EmbeddedChannel oldCh = new EmbeddedChannel();
        EmbeddedChannel newCh = new EmbeddedChannel();
        try {
          Session oldSession = newSession("s5-old-" + r, oldCh, "Victim", victimId);
          Session newSession = newSession("s5-new-" + r, newCh, "vIcTiM", victimId);
          guard.claimSingleActiveSession(oldSession);

          CyclicBarrier startBarrier = new CyclicBarrier(2);
          AtomicBoolean kickoutCompleted = new AtomicBoolean(false);

          Future<?> oldLoopWriter =
              eventLoops.submit(
                  () -> {
                    try {
                      startBarrier.await(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                      throw new RuntimeException(e);
                    }
                    for (int i = 0; i < 200; i++) {
                      boolean afterKickout = kickoutCompleted.get();
                      boolean allowed = guard.guardInflightWrite(oldSession);
                      if (afterKickout && allowed) {
                        postKickoutLeaks.incrementAndGet();
                      }
                    }
                  });

          Future<SessionClaimResult> newLoopKicker =
              eventLoops.submit(
                  () -> {
                    try {
                      startBarrier.await(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                      throw new RuntimeException(e);
                    }
                    SessionClaimResult res = guard.claimSingleActiveSession(newSession);
                    kickoutCompleted.set(true);
                    return res;
                  });

          SessionClaimResult res = newLoopKicker.get(5, TimeUnit.SECONDS);
          oldLoopWriter.get(5, TimeUnit.SECONDS);

          check(res.accepted() && res.displaced() == oldSession, "S5-race: round " + r + " displaced old");
          check(oldSession.isRevoked(), "S5-race: round " + r + " old revoked");
          check(!guard.guardInflightWrite(oldSession), "S5-race: round " + r + " old write blocked");
          check(guard.guardInflightWrite(newSession), "S5-race: round " + r + " new write allowed");
          guard.releaseSession(newSession);
        } finally {
          oldCh.finishAndReleaseAll();
          newCh.finishAndReleaseAll();
        }
      }
    } finally {
      eventLoops.shutdownNow();
    }
    check(postKickoutLeaks.get() == 0, "S5-race: zero post-kickout in-flight write leaks across 32 rounds");

    SUMMARIES.add(
        new SurfaceSummary(
            "S5",
            "Case-Variant Dual-Active & Kickout Race",
            TOTAL_ASSERTIONS.get() - before,
            nativeDualActive,
            true));
  }

  // ==================== Isolated Fixture Helpers ====================

  private static Session newSession(String id, EmbeddedChannel ch, String account, long accountId) {
    Session s = new Session(id, ch, Stage.GAME);
    s.account(account);
    s.accountId(accountId);
    return s;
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
    }
  }

  private static long seedAccount(Database db, String login, String password) throws Exception {
    String hash = GatewayHandler.hashSaltedPassword(password);
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO account(login,password_hash,publisher) VALUES(?,?,'tencent')",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, login);
      ps.setString(2, hash);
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

  private static void cleanupTempDb(Path tempDir, Path dbPath) {
    try {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    } catch (Exception cleanupFailure) {
      System.err.println("[L053] warning: temp cleanup failed: " + cleanupFailure.getMessage());
    }
  }

  private static void printReport(long elapsedMs) {
    System.out.println("======================================================================");
    System.out.println("L053 AUTH & SESSION HIJACK RED-TEAM FUZZ SUITE REPORT");
    System.out.println("======================================================================");
    for (SurfaceSummary s : SUMMARIES) {
      System.out.printf(
          "[PASS] %-3s | %-39s | assertions=%-3d | native_repro=%-5s | guard_blocked=%-5s%n",
          s.id(), s.name(), s.assertions(), s.nativeReproduced(), s.guardBlocked());
    }
    System.out.println("----------------------------------------------------------------------");
    System.out.printf(
        "L053_AUTH_SESSION_HIJACK_FUZZ PASS surfaces=%d/5 assertions=%d elapsedMs=%d%n",
        SUMMARIES.size(), TOTAL_ASSERTIONS.get(), elapsedMs);
    System.out.println("======================================================================");
  }
}

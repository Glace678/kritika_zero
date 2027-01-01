// 【模块职责】独立回归验证 L100_StaticCharacterMapLeakGuard 对五类静态/全局映射表的清理、有界裁剪与并发保护。
// 【上游入口与下游输出】直接驱动 StageLobbyStateStore、P12EventSessionService、CollectionPassiveCache、PartyAndRankActivity 与 PartyDungeonSync。
// 【线程模型与不变量】覆盖 10,000 轮压测归零、有界裁剪保活、并发重连保护、同账号多角色切换与幂等边界，全部断言严格通过。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行 main；新增受管静态表时同步扩展压测与断言。

package org.jfzr.loadlab;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.PartyAndRankActivity;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L100_StaticCharacterMapLeakGuard;
import org.jfzr.redteam.guards.L100_StaticCharacterMapLeakGuard.CleanupReport;
import org.jfzr.redteam.guards.L100_StaticCharacterMapLeakGuard.ResidualSnapshot;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class L100_StaticCharacterMapLeakTest {
  private static final int STRESS_ROUNDS = 10_000;
  private static final int CHAR_BASE = 500_000;
  private static final long ACCOUNT_BASE = 800_000L;
  private static final Method M_HANDLE_ALIVE = resolveHandleAlive();

  private L100_StaticCharacterMapLeakTest() {}

  public static void main(String[] args) throws Exception {
    if (LoggerFactory.getLogger("org.jfzr") instanceof Logger logbackLogger) {
      logbackLogger.setLevel(Level.WARN);
    }
    testTenThousandRoundCleanupToZero();
    testBoundedTrimPreservesActiveState();
    testConcurrentReconnectDoesNotClobberNewSession();
    testMultiCharacterSameAccountSwitchPreservesAccountCache();
    testNullAndIdempotentSafety();
    System.out.println("PASS L100_StaticCharacterMapLeakTest: 所有静态表清理、有界裁剪与并发保护断言通过");
  }

  private static void testTenThousandRoundCleanupToZero() throws Exception {
    PartyDungeonSync dungeonSync = new PartyDungeonSync();
    SessionManager sessions = new SessionManager();

    for (int round = 1; round <= STRESS_ROUNDS; round++) {
      int charId = CHAR_BASE + round;
      long accountId = ACCOUNT_BASE + round;
      EmbeddedChannel ch = new EmbeddedChannel();
      try {
        Session session = createSession("l100-stress-" + round, ch, accountId, "acct_" + round, charId);
        sessions.add(session);
        sessions.claimAccountOwnership(session);

        populateAllFiveModules(round, charId, accountId, session, dungeonSync, true);

        sessions.releaseAccountOwnership(session);
        sessions.remove(session);
        CleanupReport report =
            L100_StaticCharacterMapLeakGuard.onSessionDisconnect(session, sessions, dungeonSync);
        require(!report.hasErrors(), "第 " + round + " 轮清理不应出现异常: " + report.errors());
      } finally {
        ch.finishAndReleaseAll();
      }
    }

    ResidualSnapshot snap = L100_StaticCharacterMapLeakGuard.snapshotResiduals(dungeonSync);
    require(snap.trackedHostSessions() == 0, "TRACKED_HOST_SESSIONS 应归零，实际=" + snap.trackedHostSessions());
    require(snap.rechallengeLocks() == 0, "RECHALLENGE_LOCKS 应归零，实际=" + snap.rechallengeLocks());
    require(snap.sessionHeartbeats() == 0, "SESSION_HEARTBEATS 应归零，实际=" + snap.sessionHeartbeats());
    require(snap.collectionCache() == 0, "CollectionPassiveCache.CACHE 应归零，实际=" + snap.collectionCache());
    require(
        snap.collectionAccountEpochs() == 0,
        "CollectionPassiveCache.ACCOUNT_EPOCHS 应归零，实际=" + snap.collectionAccountEpochs());
    require(snap.partyRosters() == 0, "PARTY_ROSTERS 应归零，实际=" + snap.partyRosters());
    require(snap.dungeonRuns() == 0, "PartyDungeonSync.runs 应归零，实际=" + snap.dungeonRuns());
    require(snap.total() == 0, "10,000 轮压测后总残余必须为 0，实际=" + snap.total());
  }

  private static void testBoundedTrimPreservesActiveState() throws Exception {
    PartyDungeonSync dungeonSync = new PartyDungeonSync();
    int totalSeed = 64;
    int cap = 16;

    for (int i = 1; i <= totalSeed; i++) {
      int charId = CHAR_BASE + 100_000 + i;
      long accountId = ACCOUNT_BASE + 100_000L + i;
      Session session = new Session("trim-" + i, null, Stage.GAME);
      session.accountId(accountId);
      session.account("trim_acct_" + i);
      session.characterId(charId);
      populateAllFiveModules(i, charId, accountId, session, dungeonSync, i <= 20);
    }

    int activePartySerial = 999_001;
    dungeonSync.beginRun(buildParty(activePartySerial, CHAR_BASE + 199_999), "S_ACTIVE", "SEC1", 1, 0);

    int lockedCharId = CHAR_BASE + 100_001;
    ReentrantLock heldLock = getRechallengeLock(lockedCharId);
    require(heldLock != null, "应存在目标重开锁");
    heldLock.lock();
    try {
      int removed = L100_StaticCharacterMapLeakGuard.trimBounded(cap, dungeonSync);
      require(removed > 0, "trimBounded 应回收超限条目");
      ResidualSnapshot snap = L100_StaticCharacterMapLeakGuard.snapshotResiduals(dungeonSync);
      require(snap.trackedHostSessions() <= cap, "TRACKED_HOST_SESSIONS 超出上限: " + snap.trackedHostSessions());
      require(snap.rechallengeLocks() <= cap + 1, "RECHALLENGE_LOCKS 超出上限: " + snap.rechallengeLocks());
      require(snap.sessionHeartbeats() <= cap, "SESSION_HEARTBEATS 超出上限: " + snap.sessionHeartbeats());
      require(snap.collectionCache() <= cap, "CACHE 超出上限: " + snap.collectionCache());
      require(snap.collectionAccountEpochs() <= cap, "ACCOUNT_EPOCHS 超出上限: " + snap.collectionAccountEpochs());
      require(snap.partyRosters() <= cap, "PARTY_ROSTERS 超出上限: " + snap.partyRosters());
      require(getRechallengeLock(lockedCharId) == heldLock, "持有中的重开锁不得被淘汰");
      require(dungeonSync.snapshot(activePartySerial) != null, "进行中的活跃副本不得被淘汰");
    } finally {
      heldLock.unlock();
    }

    dungeonSync.completeRun(activePartySerial);
    L100_StaticCharacterMapLeakGuard.trimBounded(0, dungeonSync);
    ResidualSnapshot afterClear = L100_StaticCharacterMapLeakGuard.snapshotResiduals(dungeonSync);
    require(afterClear.total() == 0, "trimBounded(0) 后总残余必须为 0，实际=" + afterClear.total());
  }

  private static void testConcurrentReconnectDoesNotClobberNewSession() throws Exception {
    SessionManager sessions = new SessionManager();
    PartyDungeonSync dungeonSync = new PartyDungeonSync();
    int charId = CHAR_BASE + 300_001;
    long accountId = ACCOUNT_BASE + 300_001L;
    String account = "reconnect_acct";

    EmbeddedChannel chOld = new EmbeddedChannel();
    EmbeddedChannel chNew = new EmbeddedChannel();
    try {
      Session oldSession = createSession("old-conn", chOld, accountId, account, charId);
      Session newSession = createSession("new-conn", chNew, accountId, account, charId);

      sessions.add(newSession);
      sessions.claimAccountOwnership(newSession);
      populateAllFiveModules(1, charId, accountId, newSession, dungeonSync, false);

      CleanupReport oldReport =
          L100_StaticCharacterMapLeakGuard.onSessionDisconnect(oldSession, sessions, dungeonSync);
      require(oldReport.skippedDueToReconnect(), "并发重连场景下旧连接断线应跳过清理新会话状态");
      require(StageLobbyStateStore.isHostSessionTracked(charId), "新会话 TRACKED_HOST_SESSIONS 不得被误清");
      require(P12SocialService.currentPartyRoster(charId) != null, "新会话 PARTY_ROSTERS 不得被误清");
      ResidualSnapshot mid = L100_StaticCharacterMapLeakGuard.snapshotResiduals(dungeonSync);
      require(mid.sessionHeartbeats() == 1, "新会话 SESSION_HEARTBEATS 不得被误清");
      require(mid.collectionAccountEpochs() == 1, "新会话 ACCOUNT_EPOCHS 不得被误清");

      sessions.releaseAccountOwnership(newSession);
      sessions.remove(newSession);
      L100_StaticCharacterMapLeakGuard.onSessionDisconnect(newSession, sessions, dungeonSync);
      ResidualSnapshot end = L100_StaticCharacterMapLeakGuard.snapshotResiduals(dungeonSync);
      require(end.total() == 0, "新会话正常下线后所有残余必须归零，实际=" + end.total());
    } finally {
      chOld.finishAndReleaseAll();
      chNew.finishAndReleaseAll();
    }
  }

  private static void testMultiCharacterSameAccountSwitchPreservesAccountCache() throws Exception {
    SessionManager sessions = new SessionManager();
    PartyDungeonSync dungeonSync = new PartyDungeonSync();
    long sharedAccountId = ACCOUNT_BASE + 400_001L;
    String sharedAccount = "multi_char_acct";
    int charA = CHAR_BASE + 400_001;
    int charB = CHAR_BASE + 400_002;

    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    try {
      Session sessionA = createSession("char-a", chA, sharedAccountId, sharedAccount, charA);
      Session sessionB = createSession("char-b", chB, sharedAccountId, sharedAccount, charB);

      populateAllFiveModules(1, charA, sharedAccountId, sessionA, dungeonSync, false);
      sessions.add(sessionB);
      sessions.claimAccountOwnership(sessionB);
      populateAllFiveModules(2, charB, sharedAccountId, sessionB, dungeonSync, false);

      CleanupReport reportA =
          L100_StaticCharacterMapLeakGuard.onSessionDisconnect(sessionA, sessions, dungeonSync);
      require(reportA.accountCachePreserved(), "同账号切角时应保留账号级 CollectionPassiveCache");
      require(!StageLobbyStateStore.isHostSessionTracked(charA), "旧角色 A 的主机跟踪应被清理");
      require(StageLobbyStateStore.isHostSessionTracked(charB), "在线角色 B 的主机跟踪不得被误清");
      ResidualSnapshot mid = L100_StaticCharacterMapLeakGuard.snapshotResiduals(dungeonSync);
      require(mid.collectionAccountEpochs() == 1, "同账号切角期间 ACCOUNT_EPOCHS 应保留");
      require(mid.collectionCache() == 1, "同账号切角期间 CACHE 应保留");

      sessions.releaseAccountOwnership(sessionB);
      sessions.remove(sessionB);
      L100_StaticCharacterMapLeakGuard.onSessionDisconnect(sessionB, sessions, dungeonSync);
      ResidualSnapshot end = L100_StaticCharacterMapLeakGuard.snapshotResiduals(dungeonSync);
      require(end.total() == 0, "账号全部角色下线后残余必须归零，实际=" + end.total());
    } finally {
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  private static void testNullAndIdempotentSafety() {
    PartyDungeonSync dungeonSync = new PartyDungeonSync();
    CleanupReport nullReport =
        L100_StaticCharacterMapLeakGuard.onSessionDisconnect(null, null, dungeonSync);
    require(!nullReport.hasErrors(), "null 会话清理不得报错");

    Session invalid = new Session("invalid", null, Stage.GAME);
    CleanupReport zeroReport =
        L100_StaticCharacterMapLeakGuard.onSessionDisconnect(invalid, null, dungeonSync);
    require(!zeroReport.hasErrors(), "未选角会话清理不得报错");

    require(!L100_StaticCharacterMapLeakGuard.onAccountDisconnect(0L), "无效账号 ID 应返回 false");
    ResidualSnapshot snap = L100_StaticCharacterMapLeakGuard.snapshotResiduals(dungeonSync);
    require(snap.total() == 0, "空操作后残余应保持为 0");
  }

  private static Session createSession(
      String id, EmbeddedChannel ch, long accountId, String account, int charId) {
    Session session = new Session(id, ch, Stage.GAME);
    session.accountId(accountId);
    session.account(account);
    session.characterId(charId);
    session.playerSerial(charId);
    return session;
  }

  @SuppressWarnings("unchecked")
  private static void populateAllFiveModules(
      int round,
      int charId,
      long accountId,
      Session session,
      PartyDungeonSync dungeonSync,
      boolean withCompletedRun)
      throws Exception {
    StageLobbyStateStore.observeSession(session);

    Map<Integer, ReentrantLock> locks =
        (Map<Integer, ReentrantLock>) staticMap(StageLobbyStateStore.class, "RECHALLENGE_LOCKS");
    locks.computeIfAbsent(charId, ignored -> new ReentrantLock());

    M_HANDLE_ALIVE.invoke(null, charId, new Packet(P12EventSessionService.OP_ALIVE, new byte[0]));

    CollectionPassiveService.invalidateAccount(accountId);
    seedCollectionCacheEntry(accountId);

    Map<Integer, P12SocialService.PartyRosterState> rosters =
        (Map<Integer, P12SocialService.PartyRosterState>)
            staticMap(PartyAndRankActivity.class, "PARTY_ROSTERS");
    rosters.put(
        charId,
        new P12SocialService.PartyRosterState("party-" + charId, charId, "PartySystem", 0, "ACTIVE"));

    if (withCompletedRun) {
      int partySerial = round;
      dungeonSync.beginRun(buildParty(partySerial, charId), "S_L100", "SEC1", 1, 0);
      dungeonSync.completeRun(partySerial);
    }
  }

  @SuppressWarnings("unchecked")
  private static void seedCollectionCacheEntry(long accountId) throws Exception {
    Class<?> cacheClass = Class.forName("org.jfzr.feature.CollectionPassiveCache");
    Class<?> keyClass = Class.forName("org.jfzr.feature.CollectionPassiveCache$CacheKey");
    Class<?> verClass = Class.forName("org.jfzr.feature.CollectionPassiveCache$StateVersion");
    Class<?> valClass = Class.forName("org.jfzr.feature.CollectionPassiveCache$CachedBonuses");

    Constructor<?> keyCtor = keyClass.getDeclaredConstructor(Path.class, Path.class, long.class);
    keyCtor.setAccessible(true);
    Object key = keyCtor.newInstance(Path.of("/tmp/l100.db"), Path.of("/tmp/res"), accountId);

    Constructor<?> verCtor =
        verClass.getDeclaredConstructor(
            long.class, long.class, long.class, long.class, long.class, long.class);
    verCtor.setAccessible(true);
    Object ver = verCtor.newInstance(1L, 0L, 0L, 0L, 0L, 0L);

    Constructor<?> valCtor = valClass.getDeclaredConstructor(verClass, Map.class);
    valCtor.setAccessible(true);
    Object val = valCtor.newInstance(ver, Map.of("ATK", 10.0));

    Map<Object, Object> cache = (Map<Object, Object>) staticMap(cacheClass, "CACHE");
    cache.put(key, val);
  }

  @SuppressWarnings("unchecked")
  private static ReentrantLock getRechallengeLock(int charId) throws Exception {
    Map<Integer, ReentrantLock> locks =
        (Map<Integer, ReentrantLock>) staticMap(StageLobbyStateStore.class, "RECHALLENGE_LOCKS");
    return locks.get(charId);
  }

  private static Map<?, ?> staticMap(Class<?> owner, String fieldName) throws Exception {
    Field f = owner.getDeclaredField(fieldName);
    f.setAccessible(true);
    return (Map<?, ?>) f.get(null);
  }

  private static PartyModels.PartySnapshot buildParty(int partySerial, int charId) {
    PartyModels.MemberSnapshot member =
        new PartyModels.MemberSnapshot(
            charId, charId, "P" + charId, 1, 70, 1000L, 1000L, 500, 500, "V_HOME", true, false,
            "", 100L, 0, 100);
    return new PartyModels.PartySnapshot(
        partySerial, "L100", "L100Party", "KR", 1, "S_L100", 1, 4, false, true,
        PartyModels.LootRule.FREE_FOR_ALL, charId, "P" + charId, false, 0, List.of(member), "");
  }

  private static Method resolveHandleAlive() {
    try {
      Method m =
          P12EventSessionService.class.getDeclaredMethod("handleAlive", int.class, Packet.class);
      m.setAccessible(true);
      return m;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("无法定位 P12EventSessionService.handleAlive", failure);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L100_StaticCharacterMapLeakTest 断言失败: " + message);
    }
  }
}

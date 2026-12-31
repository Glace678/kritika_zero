/* 【模块职责】L020 统一实时推送门面：持有单一权威 L020FramePrivacyGuard，统一编排称号/图鉴、每日待办/战令、公会、好友/师徒 4 套推送模块的会话生命周期与定时刷出。
 * 【上游入口与下游输出】启动期调用 install(GameContext) 装配；角色绑定/切角/解绑经 onCharacterBind/onCharacterSwitch/onSessionUnbind 同步作用于全部 4 套子模块，定时任务调用 flushDue()。
 * 【线程模型与不变量】按 sessionId 细粒度加锁，onCharacterSwitch 与 onSessionUnbind 严格 fail-closed（先撤销旧纪元、清理全部子模块缓冲，再绑定新纪元），杜绝切换间隙旧帧漏发。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更生命周期顺序或子模块装配后运行全部 5 套 L020*Test 并核对 docs/expansion_wiring/L020_wiring.md。
 */

package org.jfzr.expansion.l020;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.AudienceSubject;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.SessionAudience;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

/**
 * Unified facade managing all 4 L020 push sub-modules behind a single authoritative {@link
 * L020FramePrivacyGuard} instance and consistent session lifecycle hooks.
 */
public final class L020SocialPushFacade implements AutoCloseable {
  private record TrackedSession(Session session, long accountId, int characterId) {}

  private final L020FramePrivacyGuard privacyGuard;
  private final SocialBadgePushDispatcher badges;
  private final L020DailyBattlePassPushModule dailyBattlePass;
  private final L020GuildPushModule guild;
  private final L020FriendMentorPushModule friendMentor;

  private final ConcurrentHashMap<String, TrackedSession> trackedSessions =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Object> sessionLocks = new ConcurrentHashMap<>();
  private final AtomicBoolean closed = new AtomicBoolean(false);

  private L020SocialPushFacade(
      L020FramePrivacyGuard privacyGuard,
      SocialBadgePushDispatcher badges,
      L020DailyBattlePassPushModule dailyBattlePass,
      L020GuildPushModule guild,
      L020FriendMentorPushModule friendMentor) {
    this.privacyGuard = Objects.requireNonNull(privacyGuard, "privacyGuard");
    this.badges = Objects.requireNonNull(badges, "badges");
    this.dailyBattlePass = Objects.requireNonNull(dailyBattlePass, "dailyBattlePass");
    this.guild = Objects.requireNonNull(guild, "guild");
    this.friendMentor = Objects.requireNonNull(friendMentor, "friendMentor");
  }

  /** Production factory wiring all 4 L020 push sub-modules onto {@link GameContext}. */
  public static L020SocialPushFacade install(GameContext gameContext) {
    Objects.requireNonNull(gameContext, "gameContext must not be null");
    return install(
        gameContext.database(),
        gameContext.sessions(),
        gameContext::sendPacket,
        Clock.systemUTC(),
        L020SessionBadgeCoalescer.DEFAULT_WINDOW_MILLIS,
        L020DailyBattlePassDispatcher.DEFAULT_WINDOW_MILLIS,
        L020GuildPushModule.DEFAULT_COALESCE_WINDOW_MS,
        L020BroadcastDebouncer.DEFAULT_COOLDOWN);
  }

  /** Configurable/testable factory sharing a single {@link L020FramePrivacyGuard} instance. */
  public static L020SocialPushFacade install(
      Database database,
      SessionManager sessions,
      BiConsumer<Session, Packet> packetSender,
      Clock clock,
      long badgeWindowMillis,
      long dailyWindowMillis,
      long guildWindowMillis,
      Duration friendCooldown) {
    Objects.requireNonNull(database, "database must not be null");
    Objects.requireNonNull(sessions, "sessions must not be null");
    Objects.requireNonNull(packetSender, "packetSender must not be null");
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;

    L020FramePrivacyGuard guard = new L020FramePrivacyGuard();

    SocialBadgePushDispatcher.FrameTransport badgeTransport =
        frame -> {
          Session target = sessions.get(frame.sessionId());
          if (target == null || target.isRevoked()) {
            return;
          }
          if (target.accountId() != frame.accountOid()
              || target.characterId() != frame.characterOid()) {
            return;
          }
          packetSender.accept(target, frame.packet());
        };
    SocialBadgePushDispatcher badges =
        new SocialBadgePushDispatcher(
            new L020SessionBadgeCoalescer(badgeWindowMillis, effectiveClock::millis),
            guard,
            badgeTransport);

    L020DailyBattlePassPushModule dailyBattlePass =
        new L020DailyBattlePassPushModule(
            dailyWindowMillis, effectiveClock, packetSender, false, guard);

    L020GuildPushModule guild =
        new L020GuildPushModule(
            database,
            sessions::all,
            packetSender,
            effectiveClock::millis,
            guildWindowMillis,
            guard);

    L020FriendMentorPushModule friendMentor =
        L020FriendMentorPushModule.install(
            database, sessions, packetSender, effectiveClock, friendCooldown, guard);

    return new L020SocialPushFacade(guard, badges, dailyBattlePass, guild, friendMentor);
  }

  public L020FramePrivacyGuard privacyGuard() {
    return privacyGuard;
  }

  public SocialBadgePushDispatcher badges() {
    return badges;
  }

  public L020DailyBattlePassPushModule dailyBattlePass() {
    return dailyBattlePass;
  }

  public L020GuildPushModule guild() {
    return guild;
  }

  public L020FriendMentorPushModule friendMentor() {
    return friendMentor;
  }

  public boolean isClosed() {
    return closed.get();
  }

  /**
   * Binds an authenticated character session across the shared {@link L020FramePrivacyGuard} and
   * badge coalescer.
   */
  public AudienceSubject onCharacterBind(Session session) {
    ensureOpen();
    Objects.requireNonNull(session, "session must not be null");
    String sessionId = requireSessionId(session);
    synchronized (lockFor(sessionId)) {
      AudienceSubject subject = privacyGuard.bindSession(session);
      trackedSessions.put(
          sessionId, new TrackedSession(session, subject.accountId(), subject.characterId()));
      badges
          .coalescer()
          .bindSession(
              new SessionAudience(
                  sessionId,
                  subject.accountId(),
                  subject.characterId(),
                  subject.sessionEpoch()));
      return subject;
    }
  }

  /**
   * Fail-closed character switch: revokes old epoch and clears pending buffers across all 4
   * sub-modules before binding the newly selected character.
   */
  public AudienceSubject onCharacterSwitch(Session session) {
    ensureOpen();
    Objects.requireNonNull(session, "session must not be null");
    String sessionId = requireSessionId(session);
    synchronized (lockFor(sessionId)) {
      // 1. Fail-closed: immediately invalidate previous binding so concurrent flushes drop stale frames.
      privacyGuard.unbindSession(session);
      privacyGuard.unbind(sessionId);

      // 2. Purge all pending buffers for the previous character across all 4 sub-modules.
      TrackedSession previous = trackedSessions.remove(sessionId);
      clearSubModuleBuffers(session, sessionId, previous);

      // 3. Bind new character with a strictly advancing epoch.
      AudienceSubject subject = privacyGuard.bindSession(session);
      trackedSessions.put(
          sessionId, new TrackedSession(session, subject.accountId(), subject.characterId()));
      badges
          .coalescer()
          .bindSession(
              new SessionAudience(
                  sessionId,
                  subject.accountId(),
                  subject.characterId(),
                  subject.sessionEpoch()));
      return subject;
    }
  }

  /**
   * Fail-closed session unbind: revokes epoch in the shared privacy guard and purges all pending
   * buffers across all 4 sub-modules.
   */
  public void onSessionUnbind(Session session) {
    if (session == null) {
      return;
    }
    String sessionId = session.id();
    if (sessionId == null || sessionId.isBlank()) {
      return;
    }
    synchronized (lockFor(sessionId)) {
      privacyGuard.unbindSession(session);
      privacyGuard.unbind(sessionId);
      TrackedSession previous = trackedSessions.remove(sessionId);
      clearSubModuleBuffers(session, sessionId, previous);
    }
    sessionLocks.remove(sessionId);
  }

  /** Flushes all due coalesced/debounced frames across all 4 push sub-modules. */
  public int flushDue() {
    if (closed.get()) {
      return 0;
    }
    int delivered = 0;
    delivered += badges.flushDue();
    delivered += dailyBattlePass.flushDue();
    delivered += guild.flushDue();
    delivered += friendMentor.flushDue();
    return delivered;
  }

  /** Releases background resources, uninstalls static hooks, and unbinds all tracked sessions. */
  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    for (TrackedSession tracked : trackedSessions.values()) {
      onSessionUnbind(tracked.session());
    }
    trackedSessions.clear();
    dailyBattlePass.close();
    friendMentor.uninstall();
    sessionLocks.clear();
  }

  private void clearSubModuleBuffers(
      Session session, String sessionId, TrackedSession previous) {
    badges.coalescer().unbindSession(sessionId);
    dailyBattlePass.clearSession(session);
    if (previous != null) {
      guild.onSessionUnbind(previous.characterId());
      friendMentor.onSessionUnbind(previous.accountId(), previous.characterId());
    }
    int currentCharId = session.characterId();
    long currentAccountId = session.accountId();
    if (previous == null || previous.characterId() != currentCharId) {
      if (currentCharId > 0) {
        guild.onSessionUnbind(currentCharId);
      }
      if (currentAccountId > 0L || currentCharId > 0) {
        friendMentor.onSessionUnbind(currentAccountId, currentCharId);
      }
    }
  }

  private Object lockFor(String sessionId) {
    return sessionLocks.computeIfAbsent(sessionId, ignored -> new Object());
  }

  private static String requireSessionId(Session session) {
    String id = session.id();
    if (id == null || id.isBlank()) {
      throw new IllegalArgumentException("Session id must not be blank");
    }
    return id;
  }

  private void ensureOpen() {
    if (closed.get()) {
      throw new IllegalStateException("L020SocialPushFacade is already closed");
    }
  }
}

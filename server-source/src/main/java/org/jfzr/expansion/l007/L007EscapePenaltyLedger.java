// 【模块职责】维护组队小游戏逃逸防重置账本与二人局留局保底结算状态机。
// 【上游入口与下游输出】L007PartySyncLifecycleGuard 与断线回调调用；委托 L007EscapeLedgerStore 并只读复用 DailyGrants.businessDay。
// 【线程模型与不变量】ensureSchema 在事务外幂等建表；单局单角色逃逸记录严格幂等，禁止拔线重置每日次数与 60s 冷却。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更日切、冷却或保底档位后运行 L007PartyMiniGameLifecycleTest。
package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.function.BiConsumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l007.L007EscapeLedgerStore.MatchPlayerSnapshot;
import org.jfzr.expansion.l007.L007EscapeLedgerStore.PlayingMatchSnapshot;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.GoldSender;
import org.jfzr.game.GameContext;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.session.Session;

public final class L007EscapePenaltyLedger {
  public static final long ESCAPE_COOLDOWN_MS = PartyMiniGameService.MINIGAME_REWARD_COOLDOWN_MS;
  public static final long FLOOR_PARTICIPATION_BASE_GOLD = 200L;
  public static final String REASON_DISCONNECT = "DISCONNECT";
  public static final String REASON_PARTY_LEAVE = "PARTY_LEAVE";
  public static final String REASON_PARTY_KICK = "PARTY_KICK";

  private L007EscapePenaltyLedger() {}

  public record EscapePenaltyRecord(
      boolean newlyRecorded,
      String businessDay,
      long matchId,
      int characterId,
      long accountId,
      String reason,
      long escapedAt,
      long cooldownUntil) {}

  public record EscapeResolution(
      boolean escaped,
      long matchId,
      int escaperCharId,
      int dailyConsumedCount,
      long cooldownUntilMs,
      boolean floorSettled,
      int survivorCharId,
      long survivorRewardGold) {
    public static EscapeResolution none(int characterId) {
      return new EscapeResolution(false, 0L, characterId, 0, 0L, false, 0, 0L);
    }
  }

  public record RewardEligibility(
      boolean eligible,
      String reason,
      long remainingCooldownMs,
      int dailyConsumedCount) {
    static RewardEligibility allow(int dailyConsumedCount) {
      return new RewardEligibility(true, "OK", 0L, dailyConsumedCount);
    }

    static RewardEligibility deny(String reason, long remainingCooldownMs, int dailyConsumedCount) {
      return new RewardEligibility(false, reason, Math.max(0L, remainingCooldownMs), dailyConsumedCount);
    }
  }

  public static void ensureSchema(P12WaveStateDao dao) {
    L007EscapeLedgerStore.ensureSchema(dao);
  }

  public static String businessDayKey(long nowMillis) {
    LocalDate day = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis));
    return day.toString();
  }

  public static EscapePenaltyRecord recordEscape(
      P12WaveStateDao dao, long matchId, int characterId, String reason, long nowMillis) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      throw new IllegalArgumentException("Invalid escape penalty parameters");
    }
    ensureSchema(dao);
    String dayKey = businessDayKey(nowMillis);
    String safeReason = reason == null || reason.isBlank() ? REASON_DISCONNECT : reason;
    long cooldownUntil = nowMillis + ESCAPE_COOLDOWN_MS;
    return dao.runAtomic(true, conn -> {
      long accountId = L007EscapeLedgerStore.resolveAccountIdSafe(conn, characterId);
      int inserted = L007EscapeLedgerStore.insertEscapeRow(
          conn, dayKey, matchId, characterId, accountId, safeReason, nowMillis, cooldownUntil);
      return new EscapePenaltyRecord(
          inserted == 1, dayKey, matchId, characterId, accountId,
          safeReason, nowMillis, cooldownUntil);
    });
  }

  public static int countDailyConsumedMatches(
      P12WaveStateDao dao, int characterId, long nowMillis) {
    if (dao == null || characterId <= 0) {
      return 0;
    }
    ensureSchema(dao);
    LocalDate day = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis));
    long dayStartMs = DailyGrants.dayStartEpochSecond(day) * 1000L;
    long dayEndMs = DailyGrants.nextDayStartEpochSecond(day) * 1000L;
    return dao.runAtomic(false, conn -> {
      long accountId = L007EscapeLedgerStore.resolveAccountIdSafe(conn, characterId);
      int rewarded = L007EscapeLedgerStore.countRewardedMatchesInDay(
          conn, characterId, accountId, dayStartMs, dayEndMs);
      int escaped = L007EscapeLedgerStore.countEscapesInDay(
          conn, characterId, accountId, day.toString());
      return rewarded + escaped;
    });
  }

  public static long remainingCooldownMs(P12WaveStateDao dao, int characterId, long nowMillis) {
    if (dao == null || characterId <= 0) {
      return 0L;
    }
    ensureSchema(dao);
    long until = dao.runAtomic(false, conn -> {
      long accountId = L007EscapeLedgerStore.resolveAccountIdSafe(conn, characterId);
      return L007EscapeLedgerStore.queryLatestCooldownUntil(conn, characterId, accountId);
    });
    return until > nowMillis ? until - nowMillis : 0L;
  }

  public static boolean isInEscapeCooldown(P12WaveStateDao dao, int characterId, long nowMillis) {
    return remainingCooldownMs(dao, characterId, nowMillis) > 0L;
  }

  public static RewardEligibility evaluateRewardEligibility(
      Connection conn, long matchId, int charId, long nowMillis) throws SQLException {
    if (conn == null || charId <= 0) {
      return RewardEligibility.deny("INVALID_PLAYER", 0L, 0);
    }
    long accountId = L007EscapeLedgerStore.resolveAccountIdSafe(conn, charId);
    LocalDate day = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis));
    long dayStartMs = DailyGrants.dayStartEpochSecond(day) * 1000L;
    long dayEndMs = DailyGrants.nextDayStartEpochSecond(day) * 1000L;
    int rewarded = L007EscapeLedgerStore.countRewardedMatchesInDay(
        conn, charId, accountId, dayStartMs, dayEndMs);
    int escaped = L007EscapeLedgerStore.countEscapesInDay(conn, charId, accountId, day.toString());
    int consumed = rewarded + escaped;

    long escapeCooldownUntil = L007EscapeLedgerStore.queryLatestCooldownUntil(conn, charId, accountId);
    if (escapeCooldownUntil > nowMillis) {
      return RewardEligibility.deny("ESCAPE_COOLDOWN", escapeCooldownUntil - nowMillis, consumed);
    }
    long lastRewardEndedAt = L007EscapeLedgerStore.queryLastRewardedMatchEndedAt(
        conn, charId, accountId, matchId);
    long rewardCooldownUntil = lastRewardEndedAt > 0L ? lastRewardEndedAt + ESCAPE_COOLDOWN_MS : 0L;
    if (rewardCooldownUntil > nowMillis) {
      return RewardEligibility.deny("REWARD_COOLDOWN", rewardCooldownUntil - nowMillis, consumed);
    }
    if (consumed >= PartyMiniGameService.DAILY_REWARD_MATCH_LIMIT) {
      return RewardEligibility.deny("DAILY_LIMIT_REACHED", 0L, consumed);
    }
    return RewardEligibility.allow(consumed);
  }

  public static boolean canClaimReward(P12WaveStateDao dao, int characterId, long nowMillis) {
    if (dao == null || characterId <= 0) {
      return false;
    }
    ensureSchema(dao);
    return dao.runAtomic(
        false, conn -> evaluateRewardEligibility(conn, 0L, characterId, nowMillis).eligible());
  }

  public static EscapeResolution handleMidMatchEscape(
      P12WaveStateDao dao,
      GameContext ctx,
      long matchIdHint,
      int escaperCharId,
      String reason,
      boolean kicked,
      long nowMillis) {
    BiConsumer<Integer, Long> walletSync = ctx == null ? null
        : (charId, gold) -> syncOnlineWallet(ctx, charId);
    return handleMidMatchEscape(
        dao, matchIdHint, escaperCharId, reason, kicked, nowMillis, walletSync);
  }

  public static EscapeResolution handleMidMatchEscape(
      P12WaveStateDao dao,
      long matchIdHint,
      int escaperCharId,
      String reason,
      boolean kicked,
      long nowMillis,
      BiConsumer<Integer, Long> walletSyncCallback) {
    if (dao == null || escaperCharId <= 0) {
      return EscapeResolution.none(escaperCharId);
    }
    ensureSchema(dao);
    PlayingMatchSnapshot snapshot =
        L007EscapeLedgerStore.loadActiveMatchSnapshot(dao, matchIdHint, escaperCharId);
    if (snapshot == null) {
      return EscapeResolution.none(escaperCharId);
    }
    if (!"PLAYING".equals(snapshot.state())) {
      removePlayerFromMiniGame(dao, snapshot.matchId(), escaperCharId, kicked);
      return new EscapeResolution(false, snapshot.matchId(), escaperCharId, 0, 0L, false, 0, 0L);
    }
    EscapePenaltyRecord penalty =
        recordEscape(dao, snapshot.matchId(), escaperCharId, reason, nowMillis);
    removePlayerFromMiniGame(dao, snapshot.matchId(), escaperCharId, kicked);
    int dailyCount = countDailyConsumedMatches(dao, escaperCharId, nowMillis);
    long[] floorResult = trySettleTwoPlayerFloor(
        dao, snapshot, escaperCharId, nowMillis, walletSyncCallback);
    return new EscapeResolution(
        true,
        snapshot.matchId(),
        escaperCharId,
        dailyCount,
        penalty.cooldownUntil(),
        floorResult[1] > 0L,
        (int) floorResult[0],
        floorResult[1]);
  }

  private static void removePlayerFromMiniGame(
      P12WaveStateDao dao, long matchId, int characterId, boolean kicked) {
    if (kicked) {
      PartyMiniGameService.kickPlayer(dao, matchId, characterId);
      return;
    }
    PartyMiniGameService.onDisconnect(dao, characterId);
  }

  private static long[] trySettleTwoPlayerFloor(
      P12WaveStateDao dao,
      PlayingMatchSnapshot snapshot,
      int escaperCharId,
      long nowMillis,
      BiConsumer<Integer, Long> walletSyncCallback) {
    if (snapshot.players().size() != PartyMiniGameService.MIN_PLAYERS) {
      return new long[] {0L, 0L};
    }
    MatchPlayerSnapshot survivor = findSurvivor(snapshot.players(), escaperCharId);
    if (survivor == null || survivor.validActions() < 1) {
      return new long[] {0L, 0L};
    }
    long elapsedMs = snapshot.startedAt() > 0L ? nowMillis - snapshot.startedAt() : 0L;
    if (elapsedMs < PartyMiniGameService.MIN_REWARD_DURATION_MS || snapshot.hasSameAccountPlayers()) {
      return new long[] {survivor.characterId(), 0L};
    }
    long floorGold = FLOOR_PARTICIPATION_BASE_GOLD + Math.max(0L, survivor.score());
    boolean credited = dao.runAtomic(true, conn -> {
      if (L007EscapeLedgerStore.hasSameAccountPlayersInMatch(conn, snapshot.matchId())
          || L007EscapeLedgerStore.hasSameAccountCharacters(conn, snapshot.players())) {
        return false;
      }
      RewardEligibility eligibility =
          evaluateRewardEligibility(conn, snapshot.matchId(), survivor.characterId(), nowMillis);
      if (!eligibility.eligible()) {
        return false;
      }
      return L007EscapeLedgerStore.creditSurvivorFloorInConn(
          conn, snapshot.matchId(), survivor.characterId(), floorGold, nowMillis);
    });
    if (!credited) {
      return new long[] {survivor.characterId(), 0L};
    }
    if (walletSyncCallback != null) {
      walletSyncCallback.accept(survivor.characterId(), floorGold);
    }
    return new long[] {survivor.characterId(), floorGold};
  }

  private static MatchPlayerSnapshot findSurvivor(
      List<MatchPlayerSnapshot> players, int escaperCharId) {
    for (MatchPlayerSnapshot player : players) {
      if (player.characterId() != escaperCharId) {
        return player;
      }
    }
    return null;
  }

  private static void syncOnlineWallet(GameContext ctx, int characterId) {
    if (ctx == null || ctx.sessions() == null || characterId <= 0) {
      return;
    }
    for (Session session : ctx.sessions().all()) {
      if (session != null && !session.isRevoked() && session.characterId() == characterId) {
        GoldSender.sendVerbatim(ctx, session);
        return;
      }
    }
  }
}

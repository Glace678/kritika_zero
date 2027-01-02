// 【模块职责】组队小游戏队伍联动守护：只读校验真实队伍入场门槛，并将退队/踢人同步为离场与防逃逸结算。
// 【上游入口与下游输出】入场校验与退队回调/轮询调用；只读复用 PartyRuntimeService，委托 PartyMiniGameService 与 L007EscapePenaltyLedger。
// 【线程模型与不变量】内部追踪表基于 ConcurrentHashMap 线程安全；不持有 PartyRuntimeService 内部锁，不修改存量共享类。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更队伍人数门槛或离场同步逻辑后运行 L007PartyMiniGameLifecycleTest。
package org.jfzr.expansion.l007;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.pvp.PartyMiniGameService;

public final class L007PartySyncLifecycleGuard {
  private static final ConcurrentHashMap<Long, TrackedPartyMatch> TRACKED_MATCHES =
      new ConcurrentHashMap<>();
  private static final Set<Integer> PENDING_KICKED_CHARS = ConcurrentHashMap.newKeySet();

  private L007PartySyncLifecycleGuard() {}

  public record PartyEntryValidation(
      boolean allowed,
      String reason,
      int partySerial,
      int leaderCharId,
      Set<Integer> memberIds,
      int requiredMinPlayers) {
    static PartyEntryValidation reject(String reason, int requiredMin) {
      return new PartyEntryValidation(false, reason, 0, 0, Set.of(), requiredMin);
    }

    static PartyEntryValidation ok(
        int partySerial, int leaderCharId, Set<Integer> memberIds, int requiredMin) {
      return new PartyEntryValidation(
          true, "OK", partySerial, leaderCharId, Set.copyOf(memberIds), requiredMin);
    }
  }

  public record PartyEntryResult(
      boolean entered,
      String reason,
      long matchId,
      int partySerial,
      Set<Integer> memberIds) {}

  public record DepartureOutcome(
      boolean departed,
      long matchId,
      int characterId,
      boolean kicked,
      L007EscapePenaltyLedger.EscapeResolution escapeResolution) {}

  private record TrackedPartyMatch(
      long matchId, int partySerial, Set<Integer> memberIds) {}

  public static int minPlayersForMode(int modeType) {
    return PartyMiniGameService.MIN_PLAYERS;
  }

  public static PartyEntryValidation validatePartyEntry(
      PartyRuntimeService partyService, int leaderCharId, int modeType) {
    int minRequired = minPlayersForMode(modeType);
    if (partyService == null || leaderCharId <= 0) {
      return PartyEntryValidation.reject("INVALID_PARTY_CONTEXT", minRequired);
    }
    if (modeType < PartyMiniGameService.MIN_MODE_TYPE
        || modeType > PartyMiniGameService.MAX_MODE_TYPE) {
      return PartyEntryValidation.reject("INVALID_MODE_TYPE", minRequired);
    }
    PartySnapshot snapshot = partyService.getMyPartyInfo(leaderCharId);
    if (snapshot == null) {
      return PartyEntryValidation.reject("PARTY_REQUIRED", minRequired);
    }
    if (snapshot.leaderCharId() != leaderCharId) {
      return PartyEntryValidation.reject("LEADER_ONLY", minRequired);
    }
    Set<Integer> memberIds = partyService.memberIdsOf(leaderCharId);
    if (memberIds.size() < minRequired) {
      return PartyEntryValidation.reject("INSUFFICIENT_PARTY_MEMBERS", minRequired);
    }
    if (memberIds.size() > PartyMiniGameService.MAX_PLAYERS) {
      return PartyEntryValidation.reject("PARTY_EXCEEDS_MAX_PLAYERS", minRequired);
    }
    return PartyEntryValidation.ok(
        snapshot.partySerial(), snapshot.leaderCharId(), memberIds, minRequired);
  }

  public static PartyEntryResult enterPartyLobby(
      P12WaveStateDao dao,
      PartyRuntimeService partyService,
      int leaderCharId,
      int modeType) {
    PartyEntryValidation check = validatePartyEntry(partyService, leaderCharId, modeType);
    if (!check.allowed()) {
      return new PartyEntryResult(false, check.reason(), 0L, 0, Set.of());
    }
    if (dao == null) {
      return new PartyEntryResult(false, "DAO_REQUIRED", 0L, check.partySerial(), Set.of());
    }
    pruneEndedMatches(dao);
    PartySnapshot snapshot = partyService.getMyPartyInfo(leaderCharId);
    if (snapshot == null || snapshot.partySerial() != check.partySerial()) {
      return new PartyEntryResult(false, "PARTY_CHANGED", 0L, 0, Set.of());
    }
    long matchId = PartyMiniGameService.autoMatch(
        dao, leaderCharId, resolveMemberName(snapshot, leaderCharId), modeType);
    if (matchId <= 0L) {
      return new PartyEntryResult(false, "AUTO_MATCH_FAILED", 0L, check.partySerial(), Set.of());
    }
    Set<Integer> joined = new LinkedHashSet<>();
    joined.add(leaderCharId);
    for (int memberId : check.memberIds()) {
      if (memberId == leaderCharId) {
        continue;
      }
      long joinedMatchId = PartyMiniGameService.autoMatch(
          dao, memberId, resolveMemberName(snapshot, memberId), modeType);
      if (joinedMatchId == matchId) {
        joined.add(memberId);
      }
    }
    bindMatchParty(matchId, check.partySerial(), joined);
    joined.forEach(PENDING_KICKED_CHARS::remove);
    return new PartyEntryResult(true, "OK", matchId, check.partySerial(), Set.copyOf(joined));
  }

  public static void bindMatchParty(long matchId, int partySerial, Set<Integer> memberIds) {
    if (matchId <= 0L || partySerial <= 0 || memberIds == null || memberIds.isEmpty()) {
      return;
    }
    Set<Integer> tracked = ConcurrentHashMap.newKeySet();
    tracked.addAll(memberIds);
    TRACKED_MATCHES.put(matchId, new TrackedPartyMatch(matchId, partySerial, tracked));
  }

  public static void untrackMatch(long matchId) {
    if (matchId > 0L) {
      TRACKED_MATCHES.remove(matchId);
    }
  }

  public static void clearTrackedMatches() {
    TRACKED_MATCHES.clear();
    PENDING_KICKED_CHARS.clear();
  }

  public static void markPartyMemberKicked(int characterId) {
    if (characterId > 0) {
      PENDING_KICKED_CHARS.add(characterId);
    }
  }

  public static int pruneEndedMatches(P12WaveStateDao dao) {
    if (dao == null || TRACKED_MATCHES.isEmpty()) {
      return 0;
    }
    Set<Long> ended = L007EscapeLedgerStore.findEndedMatchIds(
        dao, List.copyOf(TRACKED_MATCHES.keySet()));
    for (long endedId : ended) {
      untrackMatch(endedId);
    }
    return ended.size();
  }

  public static int trackedMatchCount() {
    return TRACKED_MATCHES.size();
  }

  public static boolean isMatchTracked(long matchId) {
    return matchId > 0L && TRACKED_MATCHES.containsKey(matchId);
  }

  public static DepartureOutcome onPartyMemberLeft(
      P12WaveStateDao dao,
      PartyRuntimeService partyService,
      int departedCharId,
      boolean kicked) {
    return onPartyMemberLeft(dao, null, partyService, departedCharId, kicked, System.currentTimeMillis());
  }

  public static DepartureOutcome onPartyMemberLeft(
      P12WaveStateDao dao,
      GameContext ctx,
      PartyRuntimeService partyService,
      int departedCharId,
      boolean kicked,
      long nowMillis) {
    if (dao == null || departedCharId <= 0) {
      return new DepartureOutcome(
          false, 0L, departedCharId, kicked, L007EscapePenaltyLedger.EscapeResolution.none(departedCharId));
    }
    pruneEndedMatches(dao);
    long trackedMatchId = findTrackedMatchId(departedCharId);
    if (partyService != null && trackedMatchId > 0L && isStillInTrackedParty(partyService, trackedMatchId, departedCharId)) {
      return new DepartureOutcome(
          false, trackedMatchId, departedCharId, kicked,
          L007EscapePenaltyLedger.EscapeResolution.none(departedCharId));
    }
    PENDING_KICKED_CHARS.remove(departedCharId);
    String reason = kicked
        ? L007EscapePenaltyLedger.REASON_PARTY_KICK
        : L007EscapePenaltyLedger.REASON_PARTY_LEAVE;
    L007EscapePenaltyLedger.EscapeResolution resolution =
        L007EscapePenaltyLedger.handleMidMatchEscape(
            dao, ctx, trackedMatchId, departedCharId, reason, kicked, nowMillis);
    long resolvedMatchId = resolution.matchId();
    boolean departed = resolvedMatchId > 0L;
    cleanupTrackedAfterDeparture(dao, trackedMatchId, resolvedMatchId, departedCharId);
    return new DepartureOutcome(departed, resolvedMatchId, departedCharId, kicked, resolution);
  }

  /**
   * 巡检全部被追踪对局并同步离队成员。
   *
   * <p>边界语义：普通巡检仅能通过只读队伍快照观测到成员已不在原队伍，无法单独区分主动退队与队长踢出；
   * 若未通过 {@link #markPartyMemberKicked(int)} 预登记踢人标记，默认按普通退队（{@code kicked=false}）处理。
   */
  public static List<DepartureOutcome> reconcileActiveMatches(
      P12WaveStateDao dao,
      GameContext ctx,
      PartyRuntimeService partyService,
      long nowMillis) {
    return reconcileActiveMatches(dao, ctx, partyService, Set.of(), nowMillis);
  }

  /**
   * 巡检全部被追踪对局，先回收已 {@code ENDED} 对局，再同步离队/被踢成员。
   *
   * <p>对于在 {@code kickedCharacterIds} 中或已通过 {@link #markPartyMemberKicked(int)} 登记的成员，
   * 保留 {@code kicked=true}（{@code PARTY_KICK} 与 {@code 0x623D} 踢出广播语义）；
   * 其余仅由队伍快照推断的离队成员按普通退队（{@code kicked=false} / {@code PARTY_LEAVE}）处理。
   */
  public static List<DepartureOutcome> reconcileActiveMatches(
      P12WaveStateDao dao,
      GameContext ctx,
      PartyRuntimeService partyService,
      Set<Integer> kickedCharacterIds,
      long nowMillis) {
    if (dao == null || partyService == null || TRACKED_MATCHES.isEmpty()) {
      return List.of();
    }
    pruneEndedMatches(dao);
    if (TRACKED_MATCHES.isEmpty()) {
      return List.of();
    }
    List<DepartureOutcome> outcomes = new ArrayList<>();
    for (TrackedPartyMatch tracked : List.copyOf(TRACKED_MATCHES.values())) {
      reconcileSingleMatch(dao, ctx, partyService, tracked, kickedCharacterIds, nowMillis, outcomes);
    }
    return outcomes;
  }

  private static void reconcileSingleMatch(
      P12WaveStateDao dao,
      GameContext ctx,
      PartyRuntimeService partyService,
      TrackedPartyMatch tracked,
      Set<Integer> kickedCharacterIds,
      long nowMillis,
      List<DepartureOutcome> outcomes) {
    for (int memberId : List.copyOf(tracked.memberIds())) {
      if (isStillInTrackedParty(partyService, tracked.matchId(), memberId)) {
        continue;
      }
      boolean pendingKick = PENDING_KICKED_CHARS.remove(memberId);
      boolean kicked = pendingKick
          || (kickedCharacterIds != null && kickedCharacterIds.contains(memberId));
      DepartureOutcome outcome =
          onPartyMemberLeft(dao, ctx, partyService, memberId, kicked, nowMillis);
      if (outcome.departed()) {
        outcomes.add(outcome);
      }
    }
  }

  private static void cleanupTrackedAfterDeparture(
      P12WaveStateDao dao, long trackedMatchId, long resolvedMatchId, int departedCharId) {
    if (trackedMatchId > 0L) {
      removeTrackedMember(trackedMatchId, departedCharId);
    }
    if (resolvedMatchId > 0L && resolvedMatchId != trackedMatchId) {
      removeTrackedMember(resolvedMatchId, departedCharId);
    }
    if (resolvedMatchId > 0L && L007EscapeLedgerStore.isMatchEnded(dao, resolvedMatchId)) {
      untrackMatch(resolvedMatchId);
    }
  }

  private static boolean isStillInTrackedParty(
      PartyRuntimeService partyService, long matchId, int characterId) {
    TrackedPartyMatch tracked = TRACKED_MATCHES.get(matchId);
    if (tracked == null) {
      return false;
    }
    PartySnapshot current = partyService.getMyPartyInfo(characterId);
    if (current == null || current.partySerial() != tracked.partySerial()) {
      return false;
    }
    return partyService.memberIdsOf(characterId).contains(characterId);
  }

  private static long findTrackedMatchId(int characterId) {
    long latestMatchId = 0L;
    for (Map.Entry<Long, TrackedPartyMatch> entry : TRACKED_MATCHES.entrySet()) {
      if (entry.getValue().memberIds().contains(characterId) && entry.getKey() > latestMatchId) {
        latestMatchId = entry.getKey();
      }
    }
    return latestMatchId;
  }

  private static void removeTrackedMember(long matchId, int characterId) {
    if (matchId <= 0L) {
      return;
    }
    TRACKED_MATCHES.computeIfPresent(
        matchId,
        (key, tracked) -> {
          tracked.memberIds().remove(characterId);
          return tracked.memberIds().isEmpty() ? null : tracked;
        });
  }

  private static String resolveMemberName(PartySnapshot snapshot, int characterId) {
    if (snapshot == null || snapshot.members() == null) {
      return "Player-" + characterId;
    }
    for (MemberSnapshot member : snapshot.members()) {
      if (member.characterId() == characterId && member.name() != null && !member.name().isEmpty()) {
        return member.name();
      }
    }
    return "Player-" + characterId;
  }
}

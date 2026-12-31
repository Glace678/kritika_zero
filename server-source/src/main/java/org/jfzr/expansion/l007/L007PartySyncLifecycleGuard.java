// 【模块职责】组队小游戏队伍联动守护：只读校验真实队伍入场门槛，并将退队/踢人同步为离场与防逃逸结算。
// 【上游入口与下游输出】入场校验与退队回调/轮询调用；只读复用 PartyRuntimeService，委托 PartyMiniGameService 与 L007EscapePenaltyLedger。
// 【线程模型与不变量】内部追踪表基于 ConcurrentHashMap 线程安全；不持有 PartyRuntimeService 内部锁，不修改存量共享类。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更队伍人数门槛或离场同步逻辑后运行 L007PartyMiniGameLifecycleTest。
package org.jfzr.expansion.l007;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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
    PartySnapshot snapshot = partyService.getMyPartyInfo(leaderCharId);
    if (snapshot == null || snapshot.partySerial() != check.partySerial()) {
      return new PartyEntryResult(false, "PARTY_CHANGED", 0L, 0, Set.of());
    }
    long matchId = PartyMiniGameService.autoMatch(
        dao, leaderCharId, resolveMemberName(snapshot, leaderCharId), modeType);
    if (matchId <= 0L) {
      return new PartyEntryResult(false, "AUTO_MATCH_FAILED", 0L, check.partySerial(), Set.of());
    }
    Map<Integer, Long> enteredByChar = new LinkedHashMap<>();
    enteredByChar.put(leaderCharId, matchId);
    Set<Integer> joined = new LinkedHashSet<>();
    joined.add(leaderCharId);
    boolean splitOrFailed = false;
    for (int memberId : check.memberIds()) {
      if (memberId == leaderCharId) {
        continue;
      }
      long joinedMatchId = PartyMiniGameService.autoMatch(
          dao, memberId, resolveMemberName(snapshot, memberId), modeType);
      if (joinedMatchId > 0L) {
        enteredByChar.put(memberId, joinedMatchId);
      }
      if (joinedMatchId == matchId) {
        joined.add(memberId);
      } else {
        splitOrFailed = true;
        break;
      }
    }
    if (splitOrFailed
        || joined.size() < check.requiredMinPlayers()
        || joined.size() != check.memberIds().size()) {
      rollbackEnteredMembers(dao, enteredByChar);
      return new PartyEntryResult(
          false, "PARTY_SPLIT_OR_ROOM_FULL", 0L, check.partySerial(), Set.of());
    }
    bindMatchParty(matchId, check.partySerial(), joined);
    return new PartyEntryResult(true, "OK", matchId, check.partySerial(), Set.copyOf(joined));
  }

  private static void rollbackEnteredMembers(P12WaveStateDao dao, Map<Integer, Long> enteredByChar) {
    for (int memberId : enteredByChar.keySet()) {
      PartyMiniGameService.onDisconnect(dao, memberId);
    }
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
    long trackedMatchId = findTrackedMatchId(departedCharId);
    if (partyService != null && trackedMatchId > 0L && isStillInTrackedParty(partyService, trackedMatchId, departedCharId)) {
      return new DepartureOutcome(
          false, trackedMatchId, departedCharId, kicked,
          L007EscapePenaltyLedger.EscapeResolution.none(departedCharId));
    }
    String reason = kicked
        ? L007EscapePenaltyLedger.REASON_PARTY_KICK
        : L007EscapePenaltyLedger.REASON_PARTY_LEAVE;
    L007EscapePenaltyLedger.EscapeResolution resolution =
        L007EscapePenaltyLedger.handleMidMatchEscape(
            dao, ctx, trackedMatchId, departedCharId, reason, kicked, nowMillis);
    long resolvedMatchId = resolution.matchId() > 0L ? resolution.matchId() : trackedMatchId;
    removeTrackedMember(resolvedMatchId, departedCharId);
    boolean departed = resolvedMatchId > 0L;
    return new DepartureOutcome(departed, resolvedMatchId, departedCharId, kicked, resolution);
  }

  public static List<DepartureOutcome> reconcileActiveMatches(
      P12WaveStateDao dao,
      GameContext ctx,
      PartyRuntimeService partyService,
      long nowMillis) {
    if (dao == null || partyService == null || TRACKED_MATCHES.isEmpty()) {
      return List.of();
    }
    List<DepartureOutcome> outcomes = new ArrayList<>();
    for (TrackedPartyMatch tracked : List.copyOf(TRACKED_MATCHES.values())) {
      List<Integer> snapshotMembers = List.copyOf(tracked.memberIds());
      for (int memberId : snapshotMembers) {
        if (!isStillInTrackedParty(partyService, tracked.matchId(), memberId)) {
          DepartureOutcome outcome =
              onPartyMemberLeft(dao, ctx, partyService, memberId, false, nowMillis);
          if (outcome.departed()) {
            outcomes.add(outcome);
          }
        }
      }
    }
    return outcomes;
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
    for (Map.Entry<Long, TrackedPartyMatch> entry : TRACKED_MATCHES.entrySet()) {
      if (entry.getValue().memberIds().contains(characterId)) {
        return entry.getKey();
      }
    }
    return 0L;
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

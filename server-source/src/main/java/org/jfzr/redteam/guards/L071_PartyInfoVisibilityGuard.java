// 【模块职责】提供 L071 队伍详情查询（0xC3A1）的可见性守卫与只读查询写副作用隔离判定。
// 【上游入口与下游输出】供 PartyRuntimeService.getPartyInfo 与红队回归测试调用，输出纯函数放行/拒绝决策与脱敏摘要。
// 【线程模型与不变量】全静态无状态纯函数，线程安全；非本队成员不得查看密码队或活跃副本队，且只读查询永不触发写副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 org.jfzr.redteam.fuzz.PartyRaidDungeonFuzzTest 验证。

package org.jfzr.redteam.guards;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;

/**
 * L071 defense capsule for {@code OP_C2S_REQUEST_PARTY_INFO (0xC3A1)}.
 *
 * <p>Prevents sequential {@code partySerial} enumeration (B-02) from leaking password-protected or
 * active-dungeon-run party details to outsiders, and enforces strict read-only side-effect
 * isolation for party inspection queries.
 */
public final class L071_PartyInfoVisibilityGuard {
  private L071_PartyInfoVisibilityGuard() {}

  public enum DenyReason {
    NONE,
    INVALID_REQUEST,
    PASSWORD_PROTECTED,
    ACTIVE_RUN,
    PASSWORD_AND_ACTIVE_RUN
  }

  public record InspectDecision(
      boolean allowed,
      boolean isMember,
      boolean allowWriteSideEffects,
      DenyReason denyReason) {}

  /**
   * Determines whether {@code requesterCharId} may inspect a party's full details.
   *
   * <ul>
   *   <li>Invalid requester ({@code <= 0}) or empty/null member set is denied fail-closed.
   *   <li>Current party members are always allowed to inspect their own party.
   *   <li>Outsiders may only inspect open recruiting parties ({@code !hasPassword && !hasActiveRun}).
   * </ul>
   */
  public static boolean canInspectParty(
      int requesterCharId, Set<Integer> memberIds, boolean hasPassword, boolean hasActiveRun) {
    return evaluateInspect(requesterCharId, memberIds, hasPassword, hasActiveRun).allowed();
  }

  /** Evaluates party inspection visibility together with the read-only mutation policy. */
  public static InspectDecision evaluateInspect(
      int requesterCharId, Set<Integer> memberIds, boolean hasPassword, boolean hasActiveRun) {
    if (requesterCharId <= 0 || memberIds == null || memberIds.isEmpty()) {
      return new InspectDecision(false, false, false, DenyReason.INVALID_REQUEST);
    }
    if (memberIds.contains(requesterCharId)) {
      return new InspectDecision(true, true, false, DenyReason.NONE);
    }
    if (hasPassword && hasActiveRun) {
      return new InspectDecision(false, false, false, DenyReason.PASSWORD_AND_ACTIVE_RUN);
    }
    if (hasPassword) {
      return new InspectDecision(false, false, false, DenyReason.PASSWORD_PROTECTED);
    }
    if (hasActiveRun) {
      return new InspectDecision(false, false, false, DenyReason.ACTIVE_RUN);
    }
    return new InspectDecision(true, false, false, DenyReason.NONE);
  }

  /**
   * Read-only query mutation gate: {@code OP_C2S_REQUEST_PARTY_INFO} must never trigger write side
   * effects such as {@code resolveMemberProfiles}, {@code applyRefreshedProfilesLocked}, {@code
   * purgeExpiredDisconnectedLocked}, or {@code broadcastLeaderReconcile}.
   */
  public static boolean shouldAllowMutationInReadQuery(
      int requesterCharId, Set<Integer> memberIds, boolean hasPassword, boolean hasActiveRun) {
    return evaluateInspect(requesterCharId, memberIds, hasPassword, hasActiveRun)
        .allowWriteSideEffects();
  }

  /**
   * Verifies that a read-only party info lookup triggered zero state mutations or side-effect
   * broadcasts.
   */
  public static boolean isReadOnlyQuerySideEffectFree(
      boolean profileRefreshTriggered,
      boolean disconnectPurgeTriggered,
      boolean broadcastTriggered) {
    return !profileRefreshTriggered && !disconnectPurgeTriggered && !broadcastTriggered;
  }

  /**
   * One-line snapshot guard for {@code PartyRuntimeService.getPartyInfo} or {@code
   * PartyWireDispatcher.onPartyInfo}. Returns {@code snapshot} when allowed, or {@code null} when
   * blocked.
   */
  public static PartySnapshot guardPartyInfo(
      int requesterCharId, PartySnapshot snapshot, boolean hasActiveRun) {
    if (snapshot == null) {
      return null;
    }
    Set<Integer> memberIds = extractMemberIds(snapshot.members());
    boolean allowed =
        canInspectParty(requesterCharId, memberIds, snapshot.hasPassword(), hasActiveRun);
    if (!allowed) {
      return null;
    }
    return snapshot;
  }

  /**
   * Optional redaction helper for password-protected parties before password join ({@code 0x6FCB}):
   * strips private member roster and room code while preserving basic public summary metadata.
   */
  public static PartySnapshot redactToPublicSummary(PartySnapshot snapshot) {
    if (snapshot == null) {
      return null;
    }
    return new PartySnapshot(
        snapshot.partySerial(),
        "",
        snapshot.title(),
        snapshot.region(),
        snapshot.stageHash(),
        snapshot.stageId(),
        snapshot.difficulty(),
        snapshot.maxMemberCount(),
        snapshot.hasPassword(),
        snapshot.autoAccept(),
        snapshot.lootRule(),
        snapshot.leaderCharId(),
        snapshot.leaderName(),
        snapshot.enterWaiting(),
        snapshot.parallelMazeStep(),
        List.of(),
        snapshot.benefitType());
  }

  private static Set<Integer> extractMemberIds(List<MemberSnapshot> members) {
    if (members == null || members.isEmpty()) {
      return Set.of();
    }
    Set<Integer> ids = new HashSet<>(members.size() * 2);
    for (MemberSnapshot member : members) {
      if (member != null) {
        ids.add(member.characterId());
      }
    }
    return ids;
  }
}

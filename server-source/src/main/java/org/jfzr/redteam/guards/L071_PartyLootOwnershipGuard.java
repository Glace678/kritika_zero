// 【模块职责】提供组队副本掉落归属、在场成员过滤、跨队/跨实例认领校验与离队成员状态原子清理防线。
// 【上游入口与下游输出】供 PartyDungeonSync 与未来多人掉落链路调用；输出不可变归属判定、认领校验与清理结果。
// 【线程模型与不变量】无共享可变静态状态，纯函数式过滤与校验；离场/断线成员永不获分配，跨队/跨实例认领恒拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 PartyRaidDungeonFuzzTest 与 python3 server-source/build.py 验证。

package org.jfzr.redteam.guards;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.party.PartyModels.LootRule;

/**
 * L071 组队掉落归属与在场状态防线胶囊。
 *
 * <p>用于在零冲突写锁下封装 D-02（离场/断线分赃过滤）、D-03（移除成员状态原子清理）以及跨队/跨实例
 * 掉落认领三重拦截逻辑。
 */
public final class L071_PartyLootOwnershipGuard {
  private static final SecureRandom DEFAULT_RANDOM = new SecureRandom();

  public record DropResolution(
      int ownerCharId,
      int nextRoundRobinCursor,
      boolean freeForAll,
      boolean allowed,
      String rejectReason) {
    public static DropResolution rejected(int cursor, String reason) {
      return new DropResolution(0, Math.max(0, cursor), false, false, reason);
    }

    public static DropResolution accepted(int ownerCharId, int nextCursor, boolean freeForAll) {
      return new DropResolution(ownerCharId, Math.max(0, nextCursor), freeForAll, true, "OK");
    }
  }

  public record ClaimVerification(boolean allowed, String reason) {
    public static ClaimVerification allow() {
      return new ClaimVerification(true, "OK");
    }

    public static ClaimVerification deny(String reason) {
      return new ClaimVerification(false, reason);
    }
  }

  public record CleanupResult(
      boolean removedFromOrder,
      boolean removedFromInDungeon,
      boolean removedFromDisconnected,
      boolean shouldCompleteRun) {}

  private L071_PartyLootOwnershipGuard() {}

  /**
   * 过滤当前仍在副本内且未断线的合法参战成员列表，严格保持 {@code memberOrder} 原始顺序并去重。
   */
  public static List<Integer> filterEligibleInDungeonMembers(
      List<Integer> memberOrder, Set<Integer> inDungeon, Set<Integer> disconnected) {
    if (memberOrder == null || memberOrder.isEmpty() || inDungeon == null || inDungeon.isEmpty()) {
      return List.of();
    }
    Set<Integer> offline = disconnected == null ? Set.of() : disconnected;
    Set<Integer> seen = new LinkedHashSet<>();
    List<Integer> eligible = new ArrayList<>(memberOrder.size());
    for (Integer memberId : memberOrder) {
      if (isEligibleMember(memberId, inDungeon, offline) && seen.add(memberId)) {
        eligible.add(memberId);
      }
    }
    return List.copyOf(eligible);
  }

  private static boolean isEligibleMember(
      Integer memberId, Set<Integer> inDungeon, Set<Integer> offline) {
    return memberId != null
        && memberId > 0
        && inDungeon.contains(memberId)
        && !offline.contains(memberId);
  }

  /**
   * 按组队拾取规则解析战利品归属，仅允许在场且未断线成员参与分配，且击杀者必须在场。
   *
   * <p>当 {@code lootRule == LEADER_MASTER} 且队长已离场或断线时，安全回退至击杀者或在场首位成员。
   */
  public static DropResolution resolveEligibleDropOwner(
      LootRule lootRule,
      List<Integer> memberOrder,
      Set<Integer> inDungeon,
      Set<Integer> disconnected,
      int leaderCharId,
      int killerCharId,
      int roundRobinCursor,
      RandomGenerator random) {
    int safeCursor = Math.max(0, roundRobinCursor);
    if (lootRule == null) {
      return DropResolution.rejected(safeCursor, "INVALID_LOOT_RULE");
    }
    List<Integer> eligible = filterEligibleInDungeonMembers(memberOrder, inDungeon, disconnected);
    if (eligible.isEmpty()) {
      return DropResolution.rejected(0, "NO_ELIGIBLE_MEMBERS");
    }
    if (killerCharId <= 0 || !eligible.contains(killerCharId)) {
      return DropResolution.rejected(safeCursor % eligible.size(), "KILLER_NOT_ELIGIBLE");
    }
    return selectByRule(lootRule, eligible, leaderCharId, killerCharId, roundRobinCursor, random);
  }

  private static DropResolution selectByRule(
      LootRule lootRule,
      List<Integer> eligible,
      int leaderCharId,
      int killerCharId,
      int roundRobinCursor,
      RandomGenerator random) {
    int normalizedCursor = Math.floorMod(roundRobinCursor, eligible.size());
    return switch (lootRule) {
      case FREE_FOR_ALL -> DropResolution.accepted(0, normalizedCursor, true);
      case LEADER_MASTER -> {
        int owner = resolveLeaderFallback(eligible, leaderCharId, killerCharId);
        yield DropResolution.accepted(owner, normalizedCursor, false);
      }
      case ROUND_ROBIN -> {
        int owner = eligible.get(normalizedCursor);
        int nextCursor = (normalizedCursor + 1) % eligible.size();
        yield DropResolution.accepted(owner, nextCursor, false);
      }
      case RANDOM -> {
        RandomGenerator rng = random == null ? DEFAULT_RANDOM : random;
        int owner = eligible.get(rng.nextInt(eligible.size()));
        yield DropResolution.accepted(owner, normalizedCursor, false);
      }
    };
  }

  private static int resolveLeaderFallback(
      List<Integer> eligible, int leaderCharId, int killerCharId) {
    if (leaderCharId > 0 && eligible.contains(leaderCharId)) {
      return leaderCharId;
    }
    if (eligible.contains(killerCharId)) {
      return killerCharId;
    }
    return eligible.get(0);
  }

  /**
   * 校验掉落认领的副本实例一致性与合法归属名单，拦截跨队与跨实例抢劫。
   */
  public static ClaimVerification verifyLootClaimOwnership(
      String expectedRunId,
      String actualRunId,
      int claimerCharId,
      Set<Integer> eligibleOwners) {
    if (expectedRunId == null || expectedRunId.isBlank()
        || actualRunId == null || actualRunId.isBlank()) {
      return ClaimVerification.deny("INVALID_RUN_ID");
    }
    if (!expectedRunId.equals(actualRunId)) {
      return ClaimVerification.deny("RUN_ID_MISMATCH");
    }
    if (claimerCharId <= 0) {
      return ClaimVerification.deny("INVALID_CLAIMER");
    }
    if (eligibleOwners == null || eligibleOwners.isEmpty()
        || !eligibleOwners.contains(claimerCharId)) {
      return ClaimVerification.deny("CLAIMER_NOT_ELIGIBLE");
    }
    return ClaimVerification.allow();
  }

  /**
   * 三重拦截校验：在 {@code runId} 与合法归属名单校验之前先验证会话可见性白名单。
   */
  public static ClaimVerification verifyLootClaimOwnership(
      String expectedRunId,
      String actualRunId,
      int claimerCharId,
      Set<Integer> eligibleOwners,
      Set<Integer> visibleDropSerials,
      int dropSerial) {
    if (dropSerial <= 0 || visibleDropSerials == null || !visibleDropSerials.contains(dropSerial)) {
      return ClaimVerification.deny("DROP_NOT_VISIBLE_IN_SESSION");
    }
    return verifyLootClaimOwnership(expectedRunId, actualRunId, claimerCharId, eligibleOwners);
  }

  /**
   * 原子清理被移除成员在活跃副本中的全部成员集合状态，并返回活跃副本是否应立即完结。
   *
   * <p>修复 D-03：确保同时清理 {@code memberOrder}、{@code inDungeon} 与 {@code disconnected}，
   * 避免遗留成员导致僵尸活跃副本无法自动完结。
   */
  public static CleanupResult cleanupRemovedMemberState(
      List<Integer> memberOrder,
      Set<Integer> inDungeon,
      Map<Integer, ?> disconnected,
      int removedCharId) {
    boolean removedOrder = false;
    boolean removedInDungeon = false;
    boolean removedDisconnected = false;
    if (removedCharId > 0) {
      if (memberOrder != null) {
        removedOrder = memberOrder.removeIf(id -> id != null && id == removedCharId);
      }
      if (inDungeon != null) {
        removedInDungeon = inDungeon.remove(removedCharId);
      }
      if (disconnected != null) {
        removedDisconnected = disconnected.remove(removedCharId) != null;
      }
    }
    boolean orderEmpty = memberOrder == null || memberOrder.isEmpty();
    boolean dungeonEmpty = inDungeon != null && inDungeon.isEmpty();
    return new CleanupResult(
        removedOrder, removedInDungeon, removedDisconnected, orderEmpty || dungeonEmpty);
  }
}

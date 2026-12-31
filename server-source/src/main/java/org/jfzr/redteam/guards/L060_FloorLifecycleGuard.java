// 【模块职责】提供 L060 地板生命周期清理与宽字符串上限防御胶囊，防止断线孤儿地板耗尽全局池与大字符串堆放大。
// 【上游入口与下游输出】供 P12CombatReports 断线清理与 OP_ADD_FLOOR 入池接线调用；下游委派至 BuffTickScheduler。
// 【线程模型与不变量】内部锁同步账号配额核验与活跃序列号索引，受 MAX_TRACKED_ACCOUNTS 上限约束；断线清理幂等且不干扰测试时钟。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改常量、校验顺序或开关后须重跑 L060_FloorLifecycleFuzzTest 与 build.py。
package org.jfzr.redteam.guards;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.session.Session;

/**
 * Standalone L060 defense capsule guarding floor-effect registration and disconnect lifecycle.
 * Zero external dependencies beyond JDK 21 and existing {@link BuffTickScheduler}/{@link Session}.
 */
public final class L060_FloorLifecycleGuard {
  public static final int MAX_FLOOR_ID_CHARS = 128;
  public static final int MAX_FLOORS_PER_ACCOUNT = 64;
  public static final float MAX_FLOOR_DURATION_SEC = 600.0F;
  public static final int MAX_TRACKED_ACCOUNTS = 16_384;

  private static final String PROP_GUARD_ENABLED = "jfzr.l060.floorGuard";
  private static final String PROP_MAX_FLOOR_ID_CHARS = "jfzr.l060.maxFloorIdChars";
  private static final long MAX_FLOOR_DURATION_MS = (long) (MAX_FLOOR_DURATION_SEC * 1000.0F);

  private static final Object QUOTA_LOCK = new Object();
  private static final ConcurrentHashMap<String, Set<Integer>> ACCOUNT_OWNERS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> OWNER_TO_ACCOUNT =
      new ConcurrentHashMap<>();

  public enum Decision {
    ACCEPTED,
    REJECTED_NON_COMBAT,
    REJECTED_OWNER_MISMATCH,
    REJECTED_FLOOR_ID_TOO_LONG,
    REJECTED_ACCOUNT_QUOTA,
    REJECTED_INVALID_PAYLOAD
  }

  public record FloorValidationResult(Decision decision, int currentAccountFloors) {}

  private L060_FloorLifecycleGuard() {}

  /**
   * Pure validator for floor {@code infoId}: non-null, length {@code 1..effectiveMaxFloorIdChars},
   * and free of NUL or ISO control characters.
   */
  public static boolean isValidFloorId(String floorId) {
    if (floorId == null || floorId.isEmpty()) {
      return false;
    }
    int maxChars = effectiveMaxFloorIdChars();
    if (floorId.length() > maxChars) {
      return false;
    }
    for (int i = 0; i < floorId.length(); i++) {
      char ch = floorId.charAt(i);
      if (ch == '\0' || Character.isISOControl(ch)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Validates combat state, owner binding, {@code floorId} bounds, payload sanity, and cross-reconnect
   * per-account quota before registering a floor effect into {@link BuffTickScheduler}.
   */
  public static FloorValidationResult validateAndRegisterFloor(
      Session session,
      BuffTickScheduler scheduler,
      BuffTickScheduler.FloorEffect candidate,
      long nowMs) {
    if (scheduler == null) {
      return new FloorValidationResult(Decision.REJECTED_INVALID_PAYLOAD, 0);
    }
    if (!isGuardEnabled()) {
      return passthroughRegister(scheduler, candidate);
    }
    Decision preCheck = preValidate(session, candidate, nowMs);
    if (preCheck != null) {
      return new FloorValidationResult(preCheck, 0);
    }
    String accountKey = resolveAccountKey(session);
    int ownerSerial = session.playerSerial();
    return registerWithAccountQuota(accountKey, ownerSerial, scheduler, candidate, nowMs);
  }

  /**
   * Immediately removes all buffs and floor effects for {@code session.playerSerial()} from
   * {@link BuffTickScheduler} and unregisters the serial from account tracking. Idempotent and
   * thread-safe.
   *
   * @return {@code 1} if the serial was actively tracked and cleaned, {@code 0} otherwise
   */
  public static int onSessionDetach(Session session, BuffTickScheduler scheduler) {
    if (!isGuardEnabled() || session == null || scheduler == null) {
      return 0;
    }
    int ownerSerial = session.playerSerial();
    if (ownerSerial <= 0) {
      return 0;
    }
    synchronized (QUOTA_LOCK) {
      scheduler.removeActor(ownerSerial);
      boolean removed = unregisterOwnerLocked(ownerSerial, resolveAccountKey(session));
      return removed ? 1 : 0;
    }
  }

  public static int trackedAccountCount() {
    return ACCOUNT_OWNERS.size();
  }

  private static FloorValidationResult passthroughRegister(
      BuffTickScheduler scheduler, BuffTickScheduler.FloorEffect candidate) {
    if (candidate == null) {
      return new FloorValidationResult(Decision.REJECTED_INVALID_PAYLOAD, 0);
    }
    scheduler.addFloor(candidate);
    return new FloorValidationResult(Decision.ACCEPTED, 0);
  }

  private static Decision preValidate(
      Session session, BuffTickScheduler.FloorEffect candidate, long nowMs) {
    if (!isInCombatInstance(session)) {
      return Decision.REJECTED_NON_COMBAT;
    }
    if (candidate == null) {
      return Decision.REJECTED_INVALID_PAYLOAD;
    }
    if (candidate.ownerSerial() != session.playerSerial()) {
      return Decision.REJECTED_OWNER_MISMATCH;
    }
    String floorId = candidate.floorId();
    if (floorId == null || floorId.isEmpty()) {
      return Decision.REJECTED_INVALID_PAYLOAD;
    }
    if (floorId.length() > effectiveMaxFloorIdChars()) {
      return Decision.REJECTED_FLOOR_ID_TOO_LONG;
    }
    if (!isValidFloorId(floorId) || !isValidCandidatePayload(candidate, nowMs)) {
      return Decision.REJECTED_INVALID_PAYLOAD;
    }
    return null;
  }

  private static FloorValidationResult registerWithAccountQuota(
      String accountKey,
      int ownerSerial,
      BuffTickScheduler scheduler,
      BuffTickScheduler.FloorEffect candidate,
      long nowMs) {
    synchronized (QUOTA_LOCK) {
      List<BuffTickScheduler.FloorEffect> activeBefore = scheduler.activeFloors(nowMs);
      Set<Integer> trackedSerials = collectAccountSerialsLocked(accountKey, ownerSerial);
      int currentFloors = countFloorsForOwners(activeBefore, trackedSerials);
      boolean isUpdate = containsFloor(activeBefore, candidate.ownerSerial(), candidate.floorSerial());
      if (!isUpdate && currentFloors >= MAX_FLOORS_PER_ACCOUNT) {
        return new FloorValidationResult(Decision.REJECTED_ACCOUNT_QUOTA, currentFloors);
      }

      scheduler.addFloor(candidate);
      List<BuffTickScheduler.FloorEffect> activeAfter = scheduler.activeFloors(nowMs);
      boolean stored = containsFloor(activeAfter, candidate.ownerSerial(), candidate.floorSerial());
      int updatedFloors = countFloorsForOwners(activeAfter, trackedSerials);
      if (!stored) {
        return new FloorValidationResult(Decision.REJECTED_INVALID_PAYLOAD, updatedFloors);
      }

      bindOwnerToAccountLocked(accountKey, ownerSerial, activeAfter);
      return new FloorValidationResult(Decision.ACCEPTED, updatedFloors);
    }
  }

  private static boolean isInCombatInstance(Session session) {
    return session != null
        && session.playerSerial() > 0
        && !session.villageEntry()
        && session.stageRoom() != null;
  }

  private static boolean isValidCandidatePayload(
      BuffTickScheduler.FloorEffect candidate, long nowMs) {
    if (!hasFiniteCoords(candidate)) {
      return false;
    }
    long endTimeMs = candidate.endTimeMs();
    if (endTimeMs <= 0L || endTimeMs == Long.MAX_VALUE || endTimeMs <= nowMs) {
      return false;
    }
    long maxEndMs = saturatingAdd(nowMs, MAX_FLOOR_DURATION_MS);
    return endTimeMs <= maxEndMs;
  }

  private static boolean hasFiniteCoords(BuffTickScheduler.FloorEffect floor) {
    return Float.isFinite(floor.posX())
        && Float.isFinite(floor.posY())
        && Float.isFinite(floor.posZ())
        && Float.isFinite(floor.dirX())
        && Float.isFinite(floor.dirY())
        && Float.isFinite(floor.dirZ());
  }

  private static Set<Integer> collectAccountSerialsLocked(String accountKey, int ownerSerial) {
    Set<Integer> result = new HashSet<>();
    Set<Integer> existing = ACCOUNT_OWNERS.get(accountKey);
    if (existing != null) {
      result.addAll(existing);
    }
    result.add(ownerSerial);
    return result;
  }

  private static void bindOwnerToAccountLocked(
      String accountKey, int ownerSerial, List<BuffTickScheduler.FloorEffect> activeFloors) {
    String previousAccount = OWNER_TO_ACCOUNT.put(ownerSerial, accountKey);
    if (previousAccount != null && !previousAccount.equals(accountKey)) {
      removeOwnerFromAccountSetLocked(previousAccount, ownerSerial);
    }
    if (!ACCOUNT_OWNERS.containsKey(accountKey) && ACCOUNT_OWNERS.size() >= MAX_TRACKED_ACCOUNTS) {
      pruneInactiveAccountsLocked(activeFloors);
    }
    if (ACCOUNT_OWNERS.containsKey(accountKey) || ACCOUNT_OWNERS.size() < MAX_TRACKED_ACCOUNTS) {
      ACCOUNT_OWNERS.computeIfAbsent(accountKey, ignored -> new HashSet<>()).add(ownerSerial);
    }
  }

  private static boolean unregisterOwnerLocked(int ownerSerial, String fallbackAccountKey) {
    boolean removed = false;
    String boundAccount = OWNER_TO_ACCOUNT.remove(ownerSerial);
    if (boundAccount != null) {
      removed = removeOwnerFromAccountSetLocked(boundAccount, ownerSerial);
    }
    if (fallbackAccountKey != null && !fallbackAccountKey.equals(boundAccount)) {
      if (removeOwnerFromAccountSetLocked(fallbackAccountKey, ownerSerial)) {
        removed = true;
      }
    }
    return removed;
  }

  private static boolean removeOwnerFromAccountSetLocked(String accountKey, int ownerSerial) {
    Set<Integer> owners = ACCOUNT_OWNERS.get(accountKey);
    if (owners == null) {
      return false;
    }
    boolean removed = owners.remove(ownerSerial);
    if (owners.isEmpty()) {
      ACCOUNT_OWNERS.remove(accountKey);
    }
    return removed;
  }

  private static void pruneInactiveAccountsLocked(List<BuffTickScheduler.FloorEffect> activeFloors) {
    Set<Integer> activeOwners = new HashSet<>();
    for (BuffTickScheduler.FloorEffect floor : activeFloors) {
      activeOwners.add(floor.ownerSerial());
    }
    var iterator = ACCOUNT_OWNERS.entrySet().iterator();
    while (iterator.hasNext()) {
      Map.Entry<String, Set<Integer>> entry = iterator.next();
      Set<Integer> owners = entry.getValue();
      owners.removeIf(serial -> {
        boolean inactive = !activeOwners.contains(serial);
        if (inactive) {
          OWNER_TO_ACCOUNT.remove(serial, entry.getKey());
        }
        return inactive;
      });
      if (owners.isEmpty()) {
        iterator.remove();
      }
    }
  }

  private static int countFloorsForOwners(
      List<BuffTickScheduler.FloorEffect> activeFloors, Set<Integer> owners) {
    int count = 0;
    for (BuffTickScheduler.FloorEffect floor : activeFloors) {
      if (owners.contains(floor.ownerSerial())) {
        count++;
      }
    }
    return count;
  }

  private static boolean containsFloor(
      List<BuffTickScheduler.FloorEffect> activeFloors, int ownerSerial, int floorSerial) {
    for (BuffTickScheduler.FloorEffect floor : activeFloors) {
      if (floor.ownerSerial() == ownerSerial && floor.floorSerial() == floorSerial) {
        return true;
      }
    }
    return false;
  }

  private static String resolveAccountKey(Session session) {
    long accountId = session.accountId();
    if (accountId > 0L) {
      return "acc:" + accountId;
    }
    int characterId = session.characterId();
    if (characterId > 0) {
      return "char:" + characterId;
    }
    String accountName = session.account();
    if (accountName != null && !accountName.isBlank()) {
      return "login:" + accountName;
    }
    return "serial:" + session.playerSerial();
  }

  private static boolean isGuardEnabled() {
    return Boolean.parseBoolean(System.getProperty(PROP_GUARD_ENABLED, "true"));
  }

  private static int effectiveMaxFloorIdChars() {
    String raw = System.getProperty(PROP_MAX_FLOOR_ID_CHARS);
    if (raw == null || raw.isBlank()) {
      return MAX_FLOOR_ID_CHARS;
    }
    try {
      int parsed = Integer.parseInt(raw.trim());
      return parsed > 0 ? parsed : MAX_FLOOR_ID_CHARS;
    } catch (NumberFormatException invalid) {
      return MAX_FLOOR_ID_CHARS;
    }
  }

  private static long saturatingAdd(long base, long delta) {
    long sum = base + delta;
    if (((base ^ sum) & (delta ^ sum)) < 0L) {
      return delta >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
    }
    return sum;
  }
}

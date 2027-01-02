// 【模块职责】提供 L060 有界会话投射物存储与原子双表账号-序列号注册表，消除静态 Map 容量突破、孤儿键与重复快照。
// 【上游入口与下游输出】供 L060_ProjectileBoundGuard 与 L060_FloorLifecycleGuard 次日接线委托调用，下游协作 BuffTickScheduler。
// 【线程模型与不变量】线程安全；会话桶严格 <= maxTrackedSessions（锁序 capacityLock -> bucket），双表严格双射且每包仅 1 次 activeFloors 快照。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改驱逐策略或双表绑定后须执行 build.py 与 L060_GuardStateHygieneGuardTest 回归验证。
package org.jfzr.redteam.guards;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.BuffTickScheduler.FloorEffect;
import org.jfzr.redteam.guards.L060_FloorLifecycleGuard.Decision;
import org.jfzr.redteam.guards.L060_FloorLifecycleGuard.FloorValidationResult;

/**
 * Zero-conflict L060 state-hygiene capsule unifying bounded session projectile buckets and atomic
 * account-to-owner bijection tracking with single-snapshot floor quota checks.
 */
public final class L060_GuardStateHygieneGuard {
  public static final int DEFAULT_MAX_TRACKED_SESSIONS = 16_384;
  public static final long DEFAULT_SESSION_TTL_MS = 30_000L;
  public static final int DEFAULT_MAX_TRACKED_ACCOUNTS = 16_384;
  public static final int DEFAULT_MAX_SERIALS_PER_ACCOUNT = 8;

  private L060_GuardStateHygieneGuard() {}

  /** Bounded session projectile timestamp store with TTL pruning and oldest-bucket eviction. */
  public static final class BoundedSessionProjectileStore {
    private final int maxTrackedSessions;
    private final long ttlMs;
    private final boolean evictOldestOnFull;
    private final Object capacityLock = new Object();
    private final ConcurrentHashMap<String, SessionBucket> buckets = new ConcurrentHashMap<>();

    public BoundedSessionProjectileStore(int maxTrackedSessions, long ttlMs) {
      this(maxTrackedSessions, ttlMs, true);
    }

    public BoundedSessionProjectileStore(
        int maxTrackedSessions, long ttlMs, boolean evictOldestOnFull) {
      if (maxTrackedSessions <= 0 || ttlMs <= 0L) {
        throw new IllegalArgumentException("maxTrackedSessions and ttlMs must be positive");
      }
      this.maxTrackedSessions = maxTrackedSessions;
      this.ttlMs = ttlMs;
      this.evictOldestOnFull = evictOldestOnFull;
    }

    /** Per-session projectile timestamp bucket with monotonic touch tracking. */
    public static final class SessionBucket {
      private final ConcurrentHashMap<Integer, Long> timestamps = new ConcurrentHashMap<>();
      private volatile long lastTouchMs;

      SessionBucket(long nowMs) {
        this.lastTouchMs = nowMs;
      }

      public ConcurrentHashMap<Integer, Long> timestamps() { return timestamps; }
      public long lastTouchMs() { return lastTouchMs; }
      public boolean isEmpty() { return timestamps.isEmpty(); }
      public int size() { return timestamps.size(); }

      public void touch(long nowMs) {
        if (nowMs > lastTouchMs) {
          lastTouchMs = nowMs;
        }
      }

      /** Caller must hold monitor on this bucket. */
      public int evictExpired(long nowMs, long ttlMs, Set<Integer> activeProjectiles) {
        int evicted = 0;
        Iterator<Map.Entry<Integer, Long>> it = timestamps.entrySet().iterator();
        while (it.hasNext()) {
          Map.Entry<Integer, Long> entry = it.next();
          if (nowMs - entry.getValue() >= ttlMs) {
            it.remove();
            if (activeProjectiles != null) {
              activeProjectiles.remove(entry.getKey());
            }
            evicted++;
          } else if (activeProjectiles != null && !activeProjectiles.contains(entry.getKey())) {
            it.remove();
          }
        }
        return evicted;
      }
    }

    public int maxTrackedSessions() { return maxTrackedSessions; }
    public long ttlMs() { return ttlMs; }
    public int size() { return buckets.size(); }
    public SessionBucket get(String sessionKey) { return buckets.get(normalizeKey(sessionKey)); }

    public int trackedCount(String sessionKey) {
      SessionBucket bucket = buckets.get(normalizeKey(sessionKey));
      return bucket == null ? 0 : bucket.size();
    }

    /** Returns an existing or newly allocated bucket, or null when fail-closed at capacity. */
    public SessionBucket acquireOrCreate(String sessionKey, long nowMs) {
      String key = normalizeKey(sessionKey);
      SessionBucket existing = buckets.get(key);
      if (existing != null) {
        existing.touch(nowMs);
        return existing;
      }
      synchronized (capacityLock) {
        SessionBucket raced = buckets.get(key);
        if (raced != null) {
          raced.touch(nowMs);
          return raced;
        }
        if (!ensureSlotAvailableLocked(nowMs)) {
          return null;
        }
        SessionBucket created = new SessionBucket(nowMs);
        buckets.put(key, created);
        return created;
      }
    }

    public void clearSession(String sessionKey) {
      SessionBucket removed = buckets.remove(normalizeKey(sessionKey));
      if (removed == null) {
        return;
      }
      synchronized (removed) {
        removed.timestamps().clear();
      }
    }

    public void removeIfEmpty(String sessionKey, SessionBucket bucket) {
      if (bucket != null && bucket.isEmpty()) {
        buckets.remove(normalizeKey(sessionKey), bucket);
      }
    }

    public int pruneExpired(long nowMs) {
      synchronized (capacityLock) {
        return pruneExpiredAndEmptyLocked(nowMs);
      }
    }

    private boolean ensureSlotAvailableLocked(long nowMs) {
      if (buckets.size() < maxTrackedSessions) {
        return true;
      }
      pruneExpiredAndEmptyLocked(nowMs);
      if (buckets.size() < maxTrackedSessions) {
        return true;
      }
      if (!evictOldestOnFull) {
        return false;
      }
      while (buckets.size() >= maxTrackedSessions && evictOldestBucketLocked()) {
        // Evict oldest buckets until one slot is available.
      }
      return buckets.size() < maxTrackedSessions;
    }

    private int pruneExpiredAndEmptyLocked(long nowMs) {
      int removedBuckets = 0;
      for (Map.Entry<String, SessionBucket> entry : buckets.entrySet()) {
        SessionBucket bucket = entry.getValue();
        boolean emptyAfterPrune;
        synchronized (bucket) {
          bucket.evictExpired(nowMs, ttlMs, null);
          emptyAfterPrune = bucket.isEmpty();
        }
        if (emptyAfterPrune && buckets.remove(entry.getKey(), bucket)) {
          removedBuckets++;
        }
      }
      return removedBuckets;
    }

    private boolean evictOldestBucketLocked() {
      String oldestKey = null;
      SessionBucket oldestBucket = null;
      long oldestTouch = Long.MAX_VALUE;
      for (Map.Entry<String, SessionBucket> entry : buckets.entrySet()) {
        long touch = entry.getValue().lastTouchMs();
        if (oldestBucket == null || touch < oldestTouch) {
          oldestTouch = touch;
          oldestKey = entry.getKey();
          oldestBucket = entry.getValue();
        }
      }
      if (oldestKey == null || !buckets.remove(oldestKey, oldestBucket)) {
        return false;
      }
      synchronized (oldestBucket) {
        oldestBucket.timestamps().clear();
      }
      return true;
    }

    private static String normalizeKey(String sessionKey) {
      return (sessionKey == null || sessionKey.isEmpty()) ? "anonymous" : sessionKey;
    }
  }

  /** Atomic dual-table account/owner registry with strict bijection and single-snapshot quota. */
  public static final class AtomicAccountOwnerRegistry {
    private final int maxTrackedAccounts;
    private final int maxSerialsPerAccount;
    private final Object lock = new Object();
    private final ConcurrentHashMap<String, LinkedHashSet<Integer>> accountOwners =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> ownerToAccount = new ConcurrentHashMap<>();

    public AtomicAccountOwnerRegistry(int maxTrackedAccounts, int maxSerialsPerAccount) {
      if (maxTrackedAccounts <= 0 || maxSerialsPerAccount <= 0) {
        throw new IllegalArgumentException("account and serial limits must be positive");
      }
      this.maxTrackedAccounts = maxTrackedAccounts;
      this.maxSerialsPerAccount = maxSerialsPerAccount;
    }

    public int maxTrackedAccounts() { return maxTrackedAccounts; }
    public int maxSerialsPerAccount() { return maxSerialsPerAccount; }
    public int trackedAccountCount() { return accountOwners.size(); }
    public int ownerMapSize() { return ownerToAccount.size(); }
    public boolean containsOwner(int ownerSerial) { return ownerToAccount.containsKey(ownerSerial); }

    public boolean containsAccount(String accountKey) {
      return accountKey != null && accountOwners.containsKey(accountKey);
    }

    public int accountSerialCount(String accountKey) {
      if (accountKey == null) {
        return 0;
      }
      synchronized (lock) {
        LinkedHashSet<Integer> owners = accountOwners.get(accountKey);
        return owners == null ? 0 : owners.size();
      }
    }

    public Set<Integer> collectAccountSerials(String accountKey, int ownerSerial) {
      synchronized (lock) {
        return collectAccountSerialsLocked(accountKey, ownerSerial);
      }
    }

    /** Prunes inactive serials for accountKey, checks capacity, then writes both maps atomically. */
    public boolean bindOwner(String accountKey, int ownerSerial, List<FloorEffect> activeFloors) {
      if (accountKey == null || accountKey.isEmpty() || ownerSerial <= 0) {
        return false;
      }
      synchronized (lock) {
        return bindOwnerLocked(accountKey, ownerSerial, activeFloors);
      }
    }

    /** Registers a floor effect using exactly one activeFloors(nowMs) snapshot under lock. */
    public FloorValidationResult registerFloorWithSingleSnapshot(
        String accountKey,
        int ownerSerial,
        BuffTickScheduler scheduler,
        FloorEffect candidate,
        int maxFloorsPerAccount,
        long nowMs) {
      if (scheduler == null || candidate == null) {
        return new FloorValidationResult(Decision.REJECTED_INVALID_PAYLOAD, 0);
      }
      return registerFloorWithSingleSnapshot(
          accountKey,
          ownerSerial,
          () -> scheduler.activeFloors(nowMs),
          scheduler::tryAddFloor,
          candidate,
          maxFloorsPerAccount);
    }

    public FloorValidationResult registerFloorWithSingleSnapshot(
        String accountKey,
        int ownerSerial,
        Supplier<List<FloorEffect>> activeFloorsSupplier,
        Predicate<FloorEffect> floorAdder,
        FloorEffect candidate,
        int maxFloorsPerAccount) {
      if (accountKey == null || accountKey.isEmpty() || ownerSerial <= 0
          || activeFloorsSupplier == null || floorAdder == null || candidate == null) {
        return new FloorValidationResult(Decision.REJECTED_INVALID_PAYLOAD, 0);
      }
      synchronized (lock) {
        List<FloorEffect> active = activeFloorsSupplier.get();
        List<FloorEffect> safeActive = active == null ? List.of() : active;
        int currentFloors = countFloorsForOwners(safeActive, collectAccountSerialsLocked(accountKey, ownerSerial));
        boolean isUpdate = containsFloor(safeActive, candidate.ownerSerial(), candidate.floorSerial());
        if (!isUpdate && currentFloors >= maxFloorsPerAccount) {
          return new FloorValidationResult(Decision.REJECTED_ACCOUNT_QUOTA, currentFloors);
        }
        if (!floorAdder.test(candidate)) {
          return new FloorValidationResult(Decision.REJECTED_INVALID_PAYLOAD, currentFloors);
        }
        bindOwnerLocked(accountKey, ownerSerial, safeActive);
        int updatedFloors = isUpdate ? currentFloors : currentFloors + 1;
        return new FloorValidationResult(Decision.ACCEPTED, updatedFloors);
      }
    }

    public boolean unregisterOwner(int ownerSerial, String fallbackAccountKey) {
      if (ownerSerial <= 0) {
        return false;
      }
      synchronized (lock) {
        return unregisterOwnerLocked(ownerSerial, fallbackAccountKey);
      }
    }

    public int onSessionDetach(
        int ownerSerial, String fallbackAccountKey, BuffTickScheduler scheduler) {
      if (ownerSerial <= 0 || scheduler == null) {
        return 0;
      }
      synchronized (lock) {
        scheduler.removeActor(ownerSerial);
        return unregisterOwnerLocked(ownerSerial, fallbackAccountKey) ? 1 : 0;
      }
    }

    /** Verifies strict bijection and capacity invariants across both maps. */
    public boolean isBijectionConsistent() {
      synchronized (lock) {
        if (accountOwners.size() > maxTrackedAccounts) {
          return false;
        }
        int totalSerials = 0;
        for (Map.Entry<String, LinkedHashSet<Integer>> entry : accountOwners.entrySet()) {
          LinkedHashSet<Integer> owners = entry.getValue();
          if (owners.isEmpty() || owners.size() > maxSerialsPerAccount
              || !allSerialsMatchAccount(owners, entry.getKey())) {
            return false;
          }
          totalSerials += owners.size();
        }
        return totalSerials == ownerToAccount.size();
      }
    }

    private boolean allSerialsMatchAccount(Set<Integer> owners, String accountKey) {
      for (Integer serial : owners) {
        if (!accountKey.equals(ownerToAccount.get(serial))) {
          return false;
        }
      }
      return true;
    }

    private boolean bindOwnerLocked(
        String accountKey, int ownerSerial, List<FloorEffect> activeFloors) {
      Set<Integer> activeOwners = collectActiveOwners(activeFloors);
      pruneInactiveSerialsForAccountLocked(accountKey, ownerSerial, activeOwners);
      if (isAlreadyBoundLocked(accountKey, ownerSerial)) {
        return true;
      }
      if (!hasCapacityForBindLocked(accountKey, activeOwners)) {
        return false;
      }
      String previousAccount = ownerToAccount.get(ownerSerial);
      if (previousAccount != null && !previousAccount.equals(accountKey)) {
        removeOwnerFromAccountSetLocked(previousAccount, ownerSerial);
      }
      accountOwners.computeIfAbsent(accountKey, ignored -> new LinkedHashSet<>()).add(ownerSerial);
      ownerToAccount.put(ownerSerial, accountKey);
      return true;
    }

    private boolean isAlreadyBoundLocked(String accountKey, int ownerSerial) {
      LinkedHashSet<Integer> existing = accountOwners.get(accountKey);
      return existing != null
          && existing.contains(ownerSerial)
          && accountKey.equals(ownerToAccount.get(ownerSerial));
    }

    private boolean hasCapacityForBindLocked(String accountKey, Set<Integer> activeOwners) {
      LinkedHashSet<Integer> existing = accountOwners.get(accountKey);
      if (existing != null) {
        return existing.size() < maxSerialsPerAccount;
      }
      if (accountOwners.size() >= maxTrackedAccounts) {
        pruneInactiveAccountsLocked(activeOwners);
      }
      return accountOwners.size() < maxTrackedAccounts;
    }

    private void pruneInactiveSerialsForAccountLocked(
        String accountKey, int incomingSerial, Set<Integer> activeOwners) {
      LinkedHashSet<Integer> owners = accountOwners.get(accountKey);
      if (owners == null) {
        return;
      }
      owners.removeIf(
          serial -> {
            boolean stale = serial != incomingSerial && !activeOwners.contains(serial);
            if (stale) {
              ownerToAccount.remove(serial, accountKey);
            }
            return stale;
          });
      if (owners.isEmpty()) {
        accountOwners.remove(accountKey);
      }
    }

    private void pruneInactiveAccountsLocked(Set<Integer> activeOwners) {
      Iterator<Map.Entry<String, LinkedHashSet<Integer>>> it = accountOwners.entrySet().iterator();
      while (it.hasNext()) {
        Map.Entry<String, LinkedHashSet<Integer>> entry = it.next();
        LinkedHashSet<Integer> owners = entry.getValue();
        owners.removeIf(
            serial -> {
              boolean inactive = !activeOwners.contains(serial);
              if (inactive) {
                ownerToAccount.remove(serial, entry.getKey());
              }
              return inactive;
            });
        if (owners.isEmpty()) {
          it.remove();
        }
      }
    }

    private boolean unregisterOwnerLocked(int ownerSerial, String fallbackAccountKey) {
      boolean removed = false;
      String boundAccount = ownerToAccount.remove(ownerSerial);
      if (boundAccount != null) {
        removed = removeOwnerFromAccountSetLocked(boundAccount, ownerSerial);
      }
      if (fallbackAccountKey != null && !fallbackAccountKey.equals(boundAccount)
          && removeOwnerFromAccountSetLocked(fallbackAccountKey, ownerSerial)) {
        removed = true;
      }
      return removed;
    }

    private boolean removeOwnerFromAccountSetLocked(String accountKey, int ownerSerial) {
      LinkedHashSet<Integer> owners = accountOwners.get(accountKey);
      if (owners == null) {
        return false;
      }
      boolean removed = owners.remove(ownerSerial);
      if (owners.isEmpty()) {
        accountOwners.remove(accountKey);
      }
      return removed;
    }

    private Set<Integer> collectAccountSerialsLocked(String accountKey, int ownerSerial) {
      Set<Integer> result = new HashSet<>();
      LinkedHashSet<Integer> existing = accountOwners.get(accountKey);
      if (existing != null) {
        result.addAll(existing);
      }
      result.add(ownerSerial);
      return result;
    }

    private static Set<Integer> collectActiveOwners(List<FloorEffect> activeFloors) {
      Set<Integer> activeOwners = new HashSet<>();
      if (activeFloors == null) {
        return activeOwners;
      }
      for (FloorEffect floor : activeFloors) {
        activeOwners.add(floor.ownerSerial());
      }
      return activeOwners;
    }

    private static int countFloorsForOwners(List<FloorEffect> activeFloors, Set<Integer> owners) {
      int count = 0;
      for (FloorEffect floor : activeFloors) {
        if (owners.contains(floor.ownerSerial())) {
          count++;
        }
      }
      return count;
    }

    private static boolean containsFloor(
        List<FloorEffect> activeFloors, int ownerSerial, int floorSerial) {
      for (FloorEffect floor : activeFloors) {
        if (floor.ownerSerial() == ownerSerial && floor.floorSerial() == floorSerial) {
          return true;
        }
      }
      return false;
    }
  }
}

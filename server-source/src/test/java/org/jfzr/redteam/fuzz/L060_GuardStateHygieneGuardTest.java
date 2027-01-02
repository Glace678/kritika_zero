package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L060_FloorLifecycleGuard;
import org.jfzr.redteam.guards.L060_FloorLifecycleGuard.Decision;
import org.jfzr.redteam.guards.L060_FloorLifecycleGuard.FloorValidationResult;
import org.jfzr.redteam.guards.L060_GuardStateHygieneGuard.AtomicAccountOwnerRegistry;
import org.jfzr.redteam.guards.L060_GuardStateHygieneGuard.BoundedSessionProjectileStore;
import org.jfzr.redteam.guards.L060_GuardStateHygieneGuard.BoundedSessionProjectileStore.SessionBucket;
import org.jfzr.redteam.guards.L060_ProjectileBoundGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Live-fire regression and concurrency suite for {@code L060_GuardStateHygieneGuard}.
 *
 * <p>Reproduces all three B2 state-hygiene leaks and verifies hard bounds and 0 orphan keys:
 * 1. Projectile store cap=4 under 10 non-empty sessions (baseline leaks 10 vs bounded <= 4).
 * 2. Same-account 50x ownerSerial rotation (inactive pruning + active serial cap + bijection).
 * 3. Full-capacity 16,384 overflow write (0 orphan keys in OWNER_TO_ACCOUNT + prune recovery).
 * 4. Single activeFloors(nowMs) snapshot per floor registration inside quota lock.
 * 5. Multi-threaded stress on both components verifying bounds and bijection consistency.
 */
public final class L060_GuardStateHygieneGuardTest {
  private static final int B2_PROJ_CAP = 4;
  private static final int B2_PROJ_SESSIONS = 10;
  private static final long TTL_MS = 30_000L;
  private static final int B2_ROTATION_COUNT = 50;
  private static final int MAX_SERIALS_PER_ACCOUNT = 4;
  private static final int FULL_ACCOUNT_CAP = 16_384;
  private static final int CONCURRENT_THREADS = 8;

  private L060_GuardStateHygieneGuardTest() {}

  public static void main(String[] args) throws Exception {
    testB2ProjectileBucketCapAndTtlEviction();
    testB2SameAccountSerialRotation();
    testB2FullCapacity16384OverflowZeroOrphans();
    testSingleSnapshotFloorQuotaRegistration();
    testConcurrentHygieneStress();
    System.out.println("L060_GuardStateHygieneGuardTest: ALL 5 SUITES PASS");
  }

  private static void testB2ProjectileBucketCapAndTtlEviction() {
    // 1. Reproduce baseline B2 leak on existing L060_ProjectileBoundGuard (cap=4, 10 sessions -> 10)
    L060_ProjectileBoundGuard legacyGuard =
        new L060_ProjectileBoundGuard(256, 64, TTL_MS, B2_PROJ_CAP);
    byte[] singleSerialBody = buildSerialBatch(100, 1);
    long nowMs = 100_000L;
    for (int i = 0; i < B2_PROJ_SESSIONS; i++) {
      Session session = newCombatSession("b2-legacy-" + i, 1000 + i);
      P12CombatReports.ActorReportState state = new P12CombatReports.ActorReportState();
      legacyGuard.trackBoundedInstance(session, state, singleSerialBody, true, nowMs + i);
    }
    int legacyBuckets = legacyGuard.activeSessionBucketsInstance();
    check(
        legacyBuckets == B2_PROJ_SESSIONS,
        "baseline B2 expected legacy projGuard_buckets=10(cap=4), got " + legacyBuckets);

    // 2. BoundedSessionProjectileStore with evictOldestOnFull=true strictly enforces size <= 4
    BoundedSessionProjectileStore store = new BoundedSessionProjectileStore(B2_PROJ_CAP, TTL_MS);
    for (int i = 0; i < B2_PROJ_SESSIONS; i++) {
      String key = "b2-hygiene-" + i;
      SessionBucket bucket = store.acquireOrCreate(key, nowMs + i);
      check(bucket != null, "evicting store must return bucket for " + key);
      synchronized (bucket) {
        bucket.timestamps().put(100 + i, nowMs + i);
      }
      check(
          store.size() <= B2_PROJ_CAP,
          "buckets exceeded cap=" + B2_PROJ_CAP + " at session " + i + ": " + store.size());
    }
    check(store.size() == B2_PROJ_CAP, "final buckets expected 4, got " + store.size());
    for (int i = 0; i < B2_PROJ_SESSIONS - B2_PROJ_CAP; i++) {
      check(store.get("b2-hygiene-" + i) == null, "oldest bucket should be evicted: " + i);
    }
    for (int i = B2_PROJ_SESSIONS - B2_PROJ_CAP; i < B2_PROJ_SESSIONS; i++) {
      check(store.get("b2-hygiene-" + i) != null, "newest bucket should remain: " + i);
    }

    // 3. TTL expiry reclaims stale non-empty buckets before eviction
    long afterTtlMs = nowMs + B2_PROJ_SESSIONS + TTL_MS + 1L;
    SessionBucket fresh = store.acquireOrCreate("b2-fresh", afterTtlMs);
    check(fresh != null, "fresh bucket after TTL must be created");
    synchronized (fresh) {
      fresh.timestamps().put(999, afterTtlMs);
    }
    check(store.size() == 1, "expired buckets must be pruned on capacity check, got " + store.size());

    // 4. Fail-closed mode rejects new buckets when all existing buckets are still active
    BoundedSessionProjectileStore failClosed =
        new BoundedSessionProjectileStore(B2_PROJ_CAP, TTL_MS, false);
    for (int i = 0; i < B2_PROJ_CAP; i++) {
      SessionBucket b = failClosed.acquireOrCreate("fc-" + i, nowMs + i);
      check(b != null, "fail-closed initial bucket " + i + " must succeed");
      synchronized (b) {
        b.timestamps().put(i + 1, nowMs + i);
      }
    }
    check(
        failClosed.acquireOrCreate("fc-overflow", nowMs + 10) == null,
        "fail-closed store must reject overflow while all buckets are active");
    check(failClosed.size() == B2_PROJ_CAP, "fail-closed store size must stay at cap");

    System.out.printf(
        "[PASS] B2-1 ProjectileStore: legacy=%d(cap=%d) bounded=%d(cap=%d) afterTtl=%d%n",
        legacyBuckets, B2_PROJ_CAP, B2_PROJ_CAP, B2_PROJ_CAP, store.size());
  }

  private static void testB2SameAccountSerialRotation() {
    long nowMs = 200_000L;
    long endMs = nowMs + 60_000L;
    String accountKey = "acc:rotate-50";

    // Case A: 50 rotations where previous serials no longer have active floors -> pruned to 1
    AtomicAccountOwnerRegistry registry =
        new AtomicAccountOwnerRegistry(FULL_ACCOUNT_CAP, MAX_SERIALS_PER_ACCOUNT);
    for (int i = 1; i <= B2_ROTATION_COUNT; i++) {
      List<BuffTickScheduler.FloorEffect> active =
          List.of(newFloor(i, 1, "FLOOR_ROT_" + i, endMs));
      boolean bound = registry.bindOwner(accountKey, i, active);
      check(bound, "inactive rotation bind must succeed at step " + i);
      check(
          registry.accountSerialCount(accountKey) == 1,
          "inactive serials must be pruned to 1 at step " + i
              + ", got " + registry.accountSerialCount(accountKey));
      check(registry.ownerMapSize() == 1, "ownerMapSize must remain 1, got " + registry.ownerMapSize());
      check(registry.isBijectionConsistent(), "bijection must hold at step " + i);
    }

    // Case B: 50 rotations where ALL previous serials keep active floors -> capped at maxSerialsPerAccount
    AtomicAccountOwnerRegistry activeRegistry =
        new AtomicAccountOwnerRegistry(FULL_ACCOUNT_CAP, MAX_SERIALS_PER_ACCOUNT);
    List<BuffTickScheduler.FloorEffect> activeFloors = new ArrayList<>();
    int accepted = 0;
    int rejected = 0;
    for (int i = 1; i <= B2_ROTATION_COUNT; i++) {
      activeFloors.add(newFloor(i, 1, "FLOOR_ACTIVE_" + i, endMs));
      boolean bound = activeRegistry.bindOwner(accountKey, i, activeFloors);
      if (bound) {
        accepted++;
      } else {
        rejected++;
        check(
            !activeRegistry.containsOwner(i),
            "rejected serial must not leak into OWNER_TO_ACCOUNT: " + i);
      }
      check(
          activeRegistry.accountSerialCount(accountKey) <= MAX_SERIALS_PER_ACCOUNT,
          "sameAcctSerials exceeded maxSerialsPerAccount: "
              + activeRegistry.accountSerialCount(accountKey));
      check(activeRegistry.isBijectionConsistent(), "bijection must hold on active rotation " + i);
    }
    check(accepted == MAX_SERIALS_PER_ACCOUNT, "expected 4 accepted active serials, got " + accepted);
    check(
        rejected == B2_ROTATION_COUNT - MAX_SERIALS_PER_ACCOUNT,
        "expected 46 rejected active serials, got " + rejected);
    check(
        activeRegistry.ownerMapSize() == MAX_SERIALS_PER_ACCOUNT,
        "ownerMapSize must equal maxSerialsPerAccount, got " + activeRegistry.ownerMapSize());

    System.out.printf(
        "[PASS] B2-2 SameAccountRotation(50): inactivePruned=%d activeCapped=%d/%d ownerMap=%d%n",
        registry.accountSerialCount(accountKey),
        activeRegistry.accountSerialCount(accountKey),
        MAX_SERIALS_PER_ACCOUNT,
        activeRegistry.ownerMapSize());
  }

  private static void testB2FullCapacity16384OverflowZeroOrphans() {
    AtomicAccountOwnerRegistry registry =
        new AtomicAccountOwnerRegistry(FULL_ACCOUNT_CAP, MAX_SERIALS_PER_ACCOUNT);
    long endMs = 500_000L;
    List<BuffTickScheduler.FloorEffect> activeFloors = new ArrayList<>(FULL_ACCOUNT_CAP);

    for (int i = 1; i <= FULL_ACCOUNT_CAP; i++) {
      activeFloors.add(newFloor(i, 1, "F_" + i, endMs));
      boolean bound = registry.bindOwner("acc:" + i, i, activeFloors);
      check(bound, "initial fill must succeed at account " + i);
    }
    check(
        registry.trackedAccountCount() == FULL_ACCOUNT_CAP,
        "expected 16384 tracked accounts, got " + registry.trackedAccountCount());
    check(
        registry.ownerMapSize() == FULL_ACCOUNT_CAP,
        "expected 16384 owner entries, got " + registry.ownerMapSize());

    // Overflow write while all 16,384 accounts have active floors -> reject with 0 orphan keys
    int overflowSerial = FULL_ACCOUNT_CAP + 100;
    String overflowAccount = "acc:overflow";
    boolean overflowBound = registry.bindOwner(overflowAccount, overflowSerial, activeFloors);
    check(!overflowBound, "overflow bind at 16384 active accounts must fail closed");
    check(
        !registry.containsOwner(overflowSerial),
        "overflow_orphan_in_ownerMap must be false");
    check(
        !registry.containsAccount(overflowAccount),
        "overflow account must not be present in ACCOUNT_OWNERS");
    check(
        registry.trackedAccountCount() == FULL_ACCOUNT_CAP,
        "trackedAccountCount must remain 16384");
    check(registry.ownerMapSize() == FULL_ACCOUNT_CAP, "ownerMapSize must remain 16384");
    check(registry.isBijectionConsistent(), "bijection must remain consistent after overflow");

    // Once active floors expire (empty snapshot), global prune reclaims inactive accounts and admits new one
    boolean recovered = registry.bindOwner(overflowAccount, overflowSerial, List.of());
    check(recovered, "bind must succeed after inactive accounts are pruned");
    check(registry.trackedAccountCount() == 1, "expected 1 account after prune, got " + registry.trackedAccountCount());
    check(registry.ownerMapSize() == 1, "expected 1 owner after prune, got " + registry.ownerMapSize());
    check(registry.containsOwner(overflowSerial), "recovered owner must be present");
    check(registry.isBijectionConsistent(), "bijection must hold after global prune recovery");

    System.out.println(
        "[PASS] B2-3 FullCapacity16384: overflow_orphan_in_ownerMap=false in_acctMap=false pruneRecovery=1");
  }

  private static void testSingleSnapshotFloorQuotaRegistration() {
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    AtomicAccountOwnerRegistry registry =
        new AtomicAccountOwnerRegistry(FULL_ACCOUNT_CAP, MAX_SERIALS_PER_ACCOUNT);
    long nowMs = System.currentTimeMillis();
    long endMs = nowMs + 60_000L;
    String accountKey = "acc:single-snap";
    int ownerSerial = 7001;
    AtomicInteger snapshotCalls = new AtomicInteger();

    for (int floorSerial = 1; floorSerial <= L060_FloorLifecycleGuard.MAX_FLOORS_PER_ACCOUNT; floorSerial++) {
      snapshotCalls.set(0);
      BuffTickScheduler.FloorEffect candidate =
          newFloor(ownerSerial, floorSerial, "SNAP_FLOOR_" + floorSerial, endMs);
      FloorValidationResult res =
          registry.registerFloorWithSingleSnapshot(
              accountKey,
              ownerSerial,
              () -> {
                snapshotCalls.incrementAndGet();
                return scheduler.activeFloors(nowMs);
              },
              scheduler::tryAddFloor,
              candidate,
              L060_FloorLifecycleGuard.MAX_FLOORS_PER_ACCOUNT);
      check(res.decision() == Decision.ACCEPTED, "floor " + floorSerial + " must be ACCEPTED");
      check(res.currentAccountFloors() == floorSerial, "count mismatch at " + floorSerial);
      check(snapshotCalls.get() == 1, "expected exactly 1 activeFloors snapshot, got " + snapshotCalls.get());
    }

    // Update existing floor serial -> allowed, count stays 64, still 1 snapshot
    snapshotCalls.set(0);
    FloorValidationResult updateRes =
        registry.registerFloorWithSingleSnapshot(
            accountKey,
            ownerSerial,
            () -> {
              snapshotCalls.incrementAndGet();
              return scheduler.activeFloors(nowMs);
            },
            scheduler::tryAddFloor,
            newFloor(ownerSerial, 1, "SNAP_FLOOR_1_UPD", endMs),
            L060_FloorLifecycleGuard.MAX_FLOORS_PER_ACCOUNT);
    check(updateRes.decision() == Decision.ACCEPTED, "update of existing floor must be ACCEPTED");
    check(updateRes.currentAccountFloors() == 64, "update count must stay 64");
    check(snapshotCalls.get() == 1, "update must invoke activeFloors once");

    // 65th distinct floor -> rejected by quota, still 1 snapshot
    snapshotCalls.set(0);
    FloorValidationResult quotaRes =
        registry.registerFloorWithSingleSnapshot(
            accountKey,
            ownerSerial,
            () -> {
              snapshotCalls.incrementAndGet();
              return scheduler.activeFloors(nowMs);
            },
            scheduler::tryAddFloor,
            newFloor(ownerSerial, 65, "SNAP_FLOOR_65", endMs),
            L060_FloorLifecycleGuard.MAX_FLOORS_PER_ACCOUNT);
    check(quotaRes.decision() == Decision.REJECTED_ACCOUNT_QUOTA, "65th floor must hit quota");
    check(snapshotCalls.get() == 1, "quota rejection must invoke activeFloors once");
    check(registry.isBijectionConsistent(), "bijection must hold after quota checks");

    // Detach cleans scheduler and registry atomically
    check(registry.onSessionDetach(ownerSerial, accountKey, scheduler) == 1, "first detach returns 1");
    check(registry.onSessionDetach(ownerSerial, accountKey, scheduler) == 0, "second detach is idempotent");
    check(scheduler.activeFloors(nowMs).isEmpty(), "scheduler must be empty after detach");
    check(registry.trackedAccountCount() == 0 && registry.ownerMapSize() == 0, "registry empty after detach");

    System.out.println("[PASS] SingleSnapshotQuota: activeFloorsCallsPerPacket=1 quota=64 detachClean=true");
  }

  private static void testConcurrentHygieneStress() throws Exception {
    BoundedSessionProjectileStore store = new BoundedSessionProjectileStore(16, TTL_MS);
    AtomicAccountOwnerRegistry registry = new AtomicAccountOwnerRegistry(32, 4);
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    long baseNowMs = 900_000L;

    try {
      for (int t = 0; t < CONCURRENT_THREADS; t++) {
        int workerId = t;
        futures.add(
            pool.submit(
                () -> {
                  awaitLatch(start);
                  for (int iter = 0; iter < 200; iter++) {
                    String sKey = "w" + workerId + "-s" + (iter % 40);
                    long ts = baseNowMs + iter * 500L;
                    SessionBucket bucket = store.acquireOrCreate(sKey, ts);
                    if (bucket != null) {
                      synchronized (bucket) {
                        bucket.timestamps().put(iter, ts);
                      }
                    }
                    check(store.size() <= 16, "concurrent store exceeded cap 16: " + store.size());

                    int serial = workerId * 1000 + iter + 1;
                    String acct = "acct-" + ((workerId * 13 + iter) % 64);
                    List<BuffTickScheduler.FloorEffect> snap =
                        List.of(newFloor(serial, 1, "CF", baseNowMs + 60_000L));
                    registry.bindOwner(acct, serial, snap);
                    if (iter % 5 == 0) {
                      registry.unregisterOwner(serial, acct);
                    }
                  }
                }));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    check(store.size() <= 16, "post-stress store size must be <= 16, got " + store.size());
    check(registry.trackedAccountCount() <= 32, "post-stress tracked accounts <= 32");
    check(registry.isBijectionConsistent(), "post-stress registry bijection must hold");
    System.out.printf(
        "[PASS] ConcurrentStress(%d threads): store=%d/16 accounts=%d/32 ownerMap=%d bijection=true%n",
        CONCURRENT_THREADS, store.size(), registry.trackedAccountCount(), registry.ownerMapSize());
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for worker start", interrupted);
    }
  }

  private static Session newCombatSession(String id, int playerSerial) {
    Session session = new Session(id, null, Stage.GAME);
    session.playerSerial(playerSerial);
    session.villageEntry(false);
    return session;
  }

  private static byte[] buildSerialBatch(int startSerial, int count) {
    PacketWriter writer = new PacketWriter();
    writer.u32(0x11223344L);
    writer.u32(count);
    for (int i = 0; i < count; i++) {
      writer.u32(Integer.toUnsignedLong(startSerial + i));
    }
    return writer.toByteArray();
  }

  private static BuffTickScheduler.FloorEffect newFloor(
      int ownerSerial, int floorSerial, String floorId, long endMs) {
    return new BuffTickScheduler.FloorEffect(
        ownerSerial, floorSerial, floorId, 1.0F, 2.0F, 3.0F, 0.0F, 0.0F, 1.0F, endMs, true);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L060_GuardStateHygieneGuardTest FAILED: " + message);
    }
  }
}

// 【模块职责】验证 BuffTickScheduler 全局地板表满载（4096）时的按最早过期与孤儿 owner 公平淘汰逻辑。
// 【上游入口与下游输出】直接调用 BuffTickScheduler 地板读写与过期清理接口，断言有界容量与正常玩家可用性。
// 【线程模型与不变量】单线程隔离内存实例，不读写正式数据库，不启动守护线程池。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整地板配额或淘汰顺序后须重跑本测试与 PhaseCCombatAiRegression。
package org.jfzr.hardening;

import java.util.List;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.BuffTickScheduler.FloorEffect;

public final class L129FloorCapFairnessTest {
  private static final int MAX_FLOORS = 4096;
  private static final int MAX_PER_OWNER = 64;
  private static final long MAX_DURATION_MS = 600_000L;

  private static int assertions;

  private static void check(boolean ok, String label) {
    assertions++;
    if (!ok) {
      throw new AssertionError("L129FloorCapFairnessTest failed: " + label);
    }
  }

  private static FloorEffect floor(int owner, int serial, String id, long endTimeMs) {
    return new FloorEffect(owner, serial, id, 1.0f, 2.0f, 3.0f, 0.0f, 0.0f, 1.0f, endTimeMs, true);
  }

  private static void fillZombieOwners(BuffTickScheduler buffs, long nowMs, int startOwner, int ownerCount) {
    long endTimeMs = nowMs + MAX_DURATION_MS;
    for (int i = 0; i < ownerCount; i++) {
      int owner = startOwner + i;
      for (int s = 0; s < MAX_PER_OWNER; s++) {
        buffs.addFloor(floor(owner, s + 1, "Zombie_" + owner + "_" + s, endTimeMs));
      }
    }
  }

  private static void verifyZombieFloodDoesNotBlockNormalPlayer() {
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, null, null)) {
      long now = 10_000L;
      buffs.tickOnce(now);

      // 64 zombie owners x 64 floors of 600s = 4096 (fills MAX_FLOORS)
      fillZombieOwners(buffs, now, 1001, 64);
      List<FloorEffect> filled = buffs.activeFloors(now);
      check(filled.size() == MAX_FLOORS, "64 zombie owners fill table to 4096");

      // 65th normal player adds a floor and must succeed while table stays strictly bounded at 4096
      int normalPlayer = 2001;
      buffs.addFloor(floor(normalPlayer, 1, "Normal_Skill_1", now + 15_000L));
      List<FloorEffect> afterFirst = buffs.activeFloors(now);
      check(afterFirst.size() == MAX_FLOORS, "floor count remains strictly bounded at 4096 after eviction");
      check(
          afterFirst.stream().anyMatch(f -> f.ownerSerial() == normalPlayer && f.floorSerial() == 1),
          "65th normal player floor accepted when table is full");
      long zombie1Remaining = afterFirst.stream().filter(f -> f.ownerSerial() == 1001).count();
      check(zombie1Remaining == 63L, "oldest zombie owner 1001 evicted first");
      check(
          afterFirst.stream().noneMatch(f -> f.ownerSerial() == 1001 && f.floorSerial() == 1),
          "oldest zombie owner earliest FIFO floor (serial 1) evicted");

      // Normal player can cast up to their full 64-floor quota, evicting zombie 1001 completely
      for (int s = 2; s <= MAX_PER_OWNER; s++) {
        buffs.addFloor(floor(normalPlayer, s, "Normal_Skill_" + s, now + 15_000L));
      }
      List<FloorEffect> afterNormalQuota = buffs.activeFloors(now);
      check(afterNormalQuota.size() == MAX_FLOORS, "floor count stays 4096 after normal player adds 64");
      long normalCount = afterNormalQuota.stream().filter(f -> f.ownerSerial() == normalPlayer).count();
      check(normalCount == MAX_PER_OWNER, "normal player gets full 64-floor quota");
      check(
          afterNormalQuota.stream().noneMatch(f -> f.ownerSerial() == 1001),
          "zombie owner 1001 fully evicted before touching newer owners");

      // Normal player's 65th floor is still rejected by MAX_FLOORS_PER_OWNER without evicting others
      buffs.addFloor(floor(normalPlayer, 65, "Normal_OverQuota", now + 15_000L));
      List<FloorEffect> afterOverQuota = buffs.activeFloors(now);
      check(afterOverQuota.size() == MAX_FLOORS, "table stays 4096 after over-quota drop");
      check(
          afterOverQuota.stream().filter(f -> f.ownerSerial() == normalPlayer).count() == MAX_PER_OWNER,
          "per-owner quota 64 still strictly enforced");
      check(
          afterOverQuota.stream().filter(f -> f.ownerSerial() == 1002).count() == MAX_PER_OWNER,
          "over-quota request does not evict another owner");

      // A 66th normal player at the same timestamp evicts zombie 1002, NOT recent normalPlayer 2001
      int normalPlayer2 = 2002;
      buffs.addFloor(floor(normalPlayer2, 1, "Normal2_Skill_1", now + 10_000L));
      List<FloorEffect> afterSecondPlayer = buffs.activeFloors(now);
      check(afterSecondPlayer.size() == MAX_FLOORS, "table stays 4096 after 66th player");
      check(
          afterSecondPlayer.stream().filter(f -> f.ownerSerial() == normalPlayer).count() == MAX_PER_OWNER,
          "recently active normal player 2001 is protected over older zombie owner 1002");
      check(
          afterSecondPlayer.stream().filter(f -> f.ownerSerial() == 1002).count() == 63L,
          "next oldest zombie owner 1002 evicted for 66th player");
    }
  }

  private static void verifyEarliestExpiryAndActiveOwnerProtection() {
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, null, null)) {
      long t0 = 50_000L;
      buffs.tickOnce(t0);

      // Owner 3001 writes 64 floors at t0; floorSerial 10 has earliest expiry (t0 + 20_000)
      for (int s = 1; s <= MAX_PER_OWNER; s++) {
        long expiry = (s == 10) ? (t0 + 20_000L) : (t0 + MAX_DURATION_MS);
        buffs.addFloor(floor(3001, s, "Mixed_" + s, expiry));
      }
      // Fill remaining 63 owners at t0 + 1_000
      long t1 = t0 + 1_000L;
      buffs.tickOnce(t1);
      fillZombieOwners(buffs, t1, 3002, 63);
      check(buffs.activeFloors(t1).size() == MAX_FLOORS, "mixed table filled to 4096");

      // New owner 4001 writes at t1 -> must evict owner 3001's earliest-expiring floor (serial 10)
      buffs.addFloor(floor(4001, 1, "Fresh_4001", t1 + 30_000L));
      List<FloorEffect> afterEvict = buffs.activeFloors(t1);
      check(afterEvict.size() == MAX_FLOORS, "table remains 4096");
      check(
          afterEvict.stream().noneMatch(f -> f.ownerSerial() == 3001 && f.floorSerial() == 10),
          "earliest-expiring floor of least-recently-active owner evicted first");
      check(
          afterEvict.stream().anyMatch(f -> f.ownerSerial() == 4001 && f.floorSerial() == 1),
          "incoming floor inserted after earliest-expiring eviction");

      // Updating an existing floor at capacity does not evict any other owner's floor
      long owner3001Before = afterEvict.stream().filter(f -> f.ownerSerial() == 3001).count();
      buffs.addFloor(floor(4001, 1, "Fresh_4001_Updated", t1 + 40_000L));
      List<FloorEffect> afterUpdate = buffs.activeFloors(t1);
      check(afterUpdate.size() == MAX_FLOORS, "in-place update keeps size 4096");
      check(
          afterUpdate.stream().filter(f -> f.ownerSerial() == 3001).count() == owner3001Before,
          "in-place update does not evict another owner");
      FloorEffect updated =
          afterUpdate.stream()
              .filter(f -> f.ownerSerial() == 4001 && f.floorSerial() == 1)
              .findFirst()
              .orElseThrow();
      check("Fresh_4001_Updated".equals(updated.floorId()), "in-place update persists new floorId");
    }
  }

  private static void verifyValidationGuardsAtCapacity() {
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, null, null)) {
      long now = 100_000L;
      buffs.tickOnce(now);
      fillZombieOwners(buffs, now, 5001, 64);
      check(buffs.activeFloors(now).size() == MAX_FLOORS, "guard test table filled to 4096");

      // Invalid requests at capacity must be rejected without evicting any valid floor
      buffs.addFloor(null);
      buffs.addFloor(new FloorEffect(6001, 1, "Bad_NaN", Float.NaN, 0, 0, 0, 0, 1, now + 5000L, true));
      buffs.addFloor(floor(6001, 2, "Bad_NonPositive", 0L));
      buffs.addFloor(floor(6001, 3, "Bad_MaxLong", Long.MAX_VALUE));
      buffs.addFloor(floor(6001, 4, "Bad_OverCap", now + MAX_DURATION_MS + 1L));

      List<FloorEffect> afterInvalid = buffs.activeFloors(now);
      check(afterInvalid.size() == MAX_FLOORS, "invalid adds keep table at 4096");
      check(
          afterInvalid.stream().noneMatch(f -> f.ownerSerial() == 6001),
          "invalid adds never insert floors");
      check(
          afterInvalid.stream().filter(f -> f.ownerSerial() == 5001).count() == MAX_PER_OWNER,
          "invalid adds do not evict existing valid floors");
    }
  }

  public static void main(String[] args) {
    verifyZombieFloodDoesNotBlockNormalPlayer();
    verifyEarliestExpiryAndActiveOwnerProtection();
    verifyValidationGuardsAtCapacity();
    System.out.println("{\"status\":\"PASS\",\"assertions\":" + assertions + "}");
  }
}

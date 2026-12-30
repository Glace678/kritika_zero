// 【模块职责】确定性单元测试 L095_AoiFanoutBudgetGuard 的分层预算、字节封顶、预编码一致性与超 512 溢出保护。
// 【上游入口与下游输出】直接调用 L095_AoiFanoutBudgetGuard 与 StageLifecycleNativeCodec(3872) 核对逐字节等价与边界行为。
// 【线程模型与不变量】单线程确定性夹具，不依赖外部数据库或网络，全量断言失败即抛出 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更默认预算、字节封顶公式或 3872 协议布局后必须复跑本测试。
package org.jfzr.loadlab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.redteam.guards.L095_AoiFanoutBudgetGuard;
import org.jfzr.redteam.guards.L095_AoiFanoutBudgetGuard.AdmissionResult;
import org.jfzr.redteam.guards.L095_AoiFanoutBudgetGuard.AdmissionStatus;
import org.jfzr.redteam.guards.L095_AoiFanoutBudgetGuard.BudgetConfig;
import org.jfzr.redteam.guards.L095_AoiFanoutBudgetGuard.BudgetedFrame;
import org.jfzr.redteam.guards.L095_AoiFanoutBudgetGuard.GuardStats;
import org.jfzr.redteam.guards.L095_AoiFanoutBudgetGuard.NeighborSnapshot;
import org.jfzr.redteam.guards.L095_AoiFanoutBudgetGuard.Tier;

public final class L095_AoiFanoutBudgetGuardTest {
  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void test500NeighborsTieredBudgetAndOrdering() {
    BudgetConfig cfg = new BudgetConfig(32, 16, 8, 56, 2000, 512);
    L095_AoiFanoutBudgetGuard guard = new L095_AoiFanoutBudgetGuard(cfg);

    List<NeighborSnapshot> candidates = new ArrayList<>(500);
    for (int i = 0; i < 200; i++) {
      double distSq = (i + 1) * 1.5;
      candidates.add(
          new NeighborSnapshot(1000 + i, 1L, Tier.NEAR, distSq, 10f + i, 0f, 5f, 0f, 1f));
    }
    for (int i = 0; i < 150; i++) {
      double distSq = 400.0 + i * 3.0;
      candidates.add(
          new NeighborSnapshot(2000 + i, 1L, Tier.MID, distSq, 30f + i, 0f, 10f, 1f, 0f));
    }
    for (int i = 0; i < 150; i++) {
      double distSq = 2500.0 + i * 5.0;
      candidates.add(
          new NeighborSnapshot(3000 + i, 1L, Tier.FAR, distSq, 70f + i, 0f, 20f, 0f, -1f));
    }
    Collections.shuffle(candidates, new Random(9501L));

    BudgetedFrame frame = guard.selectAndEncode3872(candidates);
    require(frame.selected().size() == 56, "expected 56 selected neighbors, got " + frame.selected().size());
    require(frame.droppedByTier() == 444, "expected 444 dropped by tier, got " + frame.droppedByTier());
    require(frame.droppedByEntityCap() == 0, "unexpected entity cap drop");
    require(frame.droppedByByteCap() == 0, "unexpected byte cap drop");

    int near = 0;
    int mid = 0;
    int far = 0;
    double lastDist = -1.0;
    Tier lastTier = Tier.NEAR;
    for (NeighborSnapshot s : frame.selected()) {
      if (s.tier() != lastTier) {
        require(s.tier().ordinal() > lastTier.ordinal(), "tier priority violated");
        lastTier = s.tier();
        lastDist = -1.0;
      }
      require(s.distanceSq() >= lastDist, "distance ordering violated within tier " + s.tier());
      lastDist = s.distanceSq();
      if (s.tier() == Tier.NEAR) {
        near++;
      } else if (s.tier() == Tier.MID) {
        mid++;
      } else {
        far++;
      }
    }
    require(near == 32 && mid == 16 && far == 8,
        "expected NEAR=32 MID=16 FAR=8, got " + near + "/" + mid + "/" + far);
    require(frame.selected().get(0).actorSerial() == 1000, "closest NEAR neighbor must be first");
    require(frame.selected().get(31).actorSerial() == 1031, "32nd NEAR neighbor mismatch");
    require(frame.selected().get(32).actorSerial() == 2000, "closest MID neighbor must follow NEAR");
    require(frame.selected().get(48).actorSerial() == 3000, "closest FAR neighbor must follow MID");
    System.out.println("PASS: 500-neighbor tiered budget (NEAR=32, MID=16, FAR=8, total=56)");
  }

  private static void testByteCapEnforcement() {
    // 8 + 28 * 10 = 288 <= 300 < 8 + 28 * 11 = 316
    BudgetConfig tight = new BudgetConfig(32, 16, 8, 56, 300, 512);
    L095_AoiFanoutBudgetGuard guard = new L095_AoiFanoutBudgetGuard(tight);

    List<NeighborSnapshot> candidates = new ArrayList<>(40);
    for (int i = 0; i < 40; i++) {
      candidates.add(
          new NeighborSnapshot(5000 + i, 2L, Tier.NEAR, (i + 1) * 2.0, i * 1.5f, 0.25f, -i, 0f, 1f));
    }

    BudgetedFrame frame = guard.selectAndEncode3872(candidates);
    require(frame.selected().size() == 10, "byte cap 300 should select 10 entries, got " + frame.selected().size());
    require(frame.payload3872().length == 288, "expected 288B payload, got " + frame.payload3872().length);
    require(frame.payload3872().length <= 300, "payload exceeded maxFrameBytes");
    require(frame.droppedByByteCap() == 30, "expected 30 dropped by byte cap, got " + frame.droppedByByteCap());
    require(frame.droppedByTier() == 0, "expected 0 dropped by tier cap, got " + frame.droppedByTier());
    require(frame.selected().get(0).actorSerial() == 5000 && frame.selected().get(9).actorSerial() == 5009,
        "byte cap must retain nearest 10 neighbors");
    System.out.println("PASS: byte cap enforcement (maxFrameBytes=300 -> 10 entries, 288B)");
  }

  private static void testPreEncodedWireParityAndCacheReuse() {
    L095_AoiFanoutBudgetGuard guard = new L095_AoiFanoutBudgetGuard();
    List<NeighborSnapshot> viewerANeighbors = List.of(
        new NeighborSnapshot(0x70000001, 10L, Tier.NEAR, 4.0, 123.5f, -1.25f, 456.75f, 0.6f, 0.8f),
        new NeighborSnapshot(0x80000002, 11L, Tier.MID, 500.0, -42.0f, 0.0f, 99.125f, -1.0f, 0.0f),
        new NeighborSnapshot(42, 12L, Tier.FAR, 3600.0, 0.0f, 3.5f, -888.5f, 0.0f, -1.0f));

    BudgetedFrame frameA = guard.selectAndEncode3872(viewerANeighbors);
    byte[] nativeA = encodeNative3872(frameA.selected());
    require(Arrays.equals(frameA.payload3872(), nativeA),
        "guard 3872 bytes must match StageLifecycleNativeCodec byte-for-byte (viewer A)");

    // Verify native decode round-trip succeeds cleanly.
    var decoded = StageLifecycleNativeCodec.decode(3872, frameA.payload3872()).values();
    List<?> positions = (List<?>) decoded.get("Positions");
    require(positions.size() == 3, "decoded 3872 must contain 3 positions");

    // Viewer B observes a different ordering/subset of the exact same revisions -> 100% cache hit!
    List<NeighborSnapshot> viewerBNeighbors = List.of(
        new NeighborSnapshot(42, 12L, Tier.NEAR, 1.0, 0.0f, 3.5f, -888.5f, 0.0f, -1.0f),
        new NeighborSnapshot(0x70000001, 10L, Tier.MID, 400.0, 123.5f, -1.25f, 456.75f, 0.6f, 0.8f));
    BudgetedFrame frameB = guard.selectAndEncode3872(viewerBNeighbors);
    byte[] nativeB = encodeNative3872(frameB.selected());
    require(Arrays.equals(frameB.payload3872(), nativeB),
        "guard 3872 bytes must match StageLifecycleNativeCodec byte-for-byte (viewer B reordered)");

    GuardStats stats = guard.stats();
    require(stats.cacheMisses() == 3, "expected 3 initial cache misses, got " + stats.cacheMisses());
    require(stats.cacheHits() == 2, "expected 2 cache hits for viewer B, got " + stats.cacheHits());

    // Revision bump invalidates and re-encodes cleanly.
    List<NeighborSnapshot> viewerCNeighbors = List.of(
        new NeighborSnapshot(42, 13L, Tier.NEAR, 1.0, 1.0f, 3.5f, -880.0f, 0.0f, -1.0f));
    BudgetedFrame frameC = guard.selectAndEncode3872(viewerCNeighbors);
    require(Arrays.equals(frameC.payload3872(), encodeNative3872(frameC.selected())),
        "revision-updated 3872 must match native codec byte-for-byte");
    require(guard.stats().cacheMisses() == 4, "revision bump must trigger cache miss");
    System.out.println("PASS: pre-encoded 3872 wire parity & cross-observer cache reuse");
  }

  private static void testOverflow513ExplicitProtectionAndNearestReplacement() {
    L095_AoiFanoutBudgetGuard guard = new L095_AoiFanoutBudgetGuard();
    for (int i = 1; i <= 512; i++) {
      AdmissionResult res = guard.admitOrReplace(i, i * 1.0, 0.0, 0.0, 0.0);
      require(res.status() == AdmissionStatus.ADMITTED, "first 512 must be admitted");
      require(res.overflowCount() == 0, "no overflow before 512");
    }
    require(guard.activeMemberCount() == 512, "expected 512 active members");

    // 513th member is FARTHER than all 512 (x=600 > 512) -> explicit rejection + overflow counter.
    AdmissionResult rejected = guard.admitOrReplace(513, 600.0, 0.0, 0.0, 0.0);
    require(rejected.status() == AdmissionStatus.REJECTED_OVERFLOW,
        "farther 513th member must be explicitly rejected, got " + rejected.status());
    require(rejected.overflowCount() == 1, "overflowCount must increment on rejection");
    require(rejected.evictedSerial() == -1, "rejected overflow must not evict anyone");
    require(!guard.containsMember(513) && guard.containsMember(512), "membership unchanged on reject");

    // 514th member is CLOSER (x=0.5 < 512) -> nearest-neighbor replacement evicts farthest (512).
    AdmissionResult replaced = guard.admitOrReplace(514, 0.5, 0.0, 0.0, 0.0);
    require(replaced.status() == AdmissionStatus.REPLACED_FARTHEST,
        "closer newcomer must replace farthest, got " + replaced.status());
    require(replaced.evictedSerial() == 512, "farthest member 512 must be evicted, got " + replaced.evictedSerial());
    require(replaced.overflowCount() == 2, "overflowCount must be 2");
    require(replaced.activeMembers() == 512, "active member count must stay capped at 512");
    require(guard.containsMember(514) && !guard.containsMember(512), "514 must replace 512");

    GuardStats stats = guard.stats();
    require(stats.overflowEvents() == 2
        && stats.overflowRejections() == 1
        && stats.overflowReplacements() == 1,
        "overflow telemetry mismatch: " + stats);
    System.out.println("PASS: 513+ capacity overflow explicit accounting & nearest-neighbor replacement");
  }

  private static byte[] encodeNative3872(List<NeighborSnapshot> selected) {
    List<Map<String, Object>> entries = new ArrayList<>(selected.size());
    for (NeighborSnapshot s : selected) {
      entries.add(
          VillagePositionStream.entry(
              s.actorSerial(),
              new float[] {s.posX(), s.posY(), s.posZ()},
              new float[] {s.dirX(), 0f, s.dirZ()}));
    }
    return StageLifecycleNativeCodec.encode(3872, Map.of("Positions", entries));
  }

  public static void main(String[] args) {
    test500NeighborsTieredBudgetAndOrdering();
    testByteCapEnforcement();
    testPreEncodedWireParityAndCacheReuse();
    testOverflow513ExplicitProtectionAndNearestReplacement();
    System.out.println("ALL PASS: L095_AoiFanoutBudgetGuardTest");
  }
}

// 【模块职责】为已相互可见的村庄角色计算定向位置更新。坐标先换算为米，网格本身不创建角色。
// 【上游入口与下游输出】村庄流提供已登记的槽号与场景；每个观察者按 60 Hz 逻辑时钟取出待发槽号。
// 【线程模型与不变量】同一实例由调用方串行访问。移动和查询不分配；回收槽时同步撤销全部双向可见关系。
// 【安全修改指南（供人类与轻量 AI 阅读）】改半径或周期时，同时检查负坐标、跨格、迟滞两侧和休眠后回访。
package org.jfzr.net.aoi;

import java.util.Arrays;

final class TieredInterestGrid {
  static final byte UNKNOWN = 0;
  static final byte ASLEEP = 1;
  static final byte FAR = 2;
  static final byte MID = 3;
  static final byte NEAR = 4;
  static final int CELL_METRES = 12;
  private static final double BAND = 2.5;
  private static final int OUTER = 90;
  static final double EVICT_DIST = 120.0;
  static final double EVICT_DIST_SQ = EVICT_DIST * EVICT_DIST;
  private static final int SPAN = (int) Math.ceil((OUTER + BAND) / CELL_METRES);
  private static final int[] PERIOD = {0, 0, 12, 3, 1};

  private final int size;
  private final int[] heads;
  private final int[] next;
  private final int[] previous;
  private final int[] bucket;
  private final int[] cellX;
  private final int[] cellZ;
  private final double[] x;
  private final double[] z;
  private final String[] villages;
  private final String[] sectors;
  private final int[] subscriptions;
  private final long[] revision;
  private final long[] scan;
  private final byte[] tier;
  private final long[] delivered;
  private final long[] visited;
  private final long[] lastTick;
  private final boolean[] pending;
  private final int[] subList;
  private final int[] subPos;
  private final int[] drainCursor;
  private final int[] nearBuf;
  private final int[] midBuf;
  private final int[] farBuf;

  TieredInterestGrid(int capacity) {
    if (capacity < 2 || capacity > 512) {
      throw new IllegalArgumentException("capacity must be 2..512");
    }
    size = capacity;
    heads = emptyList(Integer.highestOneBit(capacity) * 16);
    next = emptyList(size);
    previous = emptyList(size);
    bucket = emptyList(size);
    cellX = new int[size];
    cellZ = new int[size];
    x = new double[size];
    z = new double[size];
    villages = new String[size];
    sectors = new String[size];
    subscriptions = new int[size];
    revision = new long[size];
    scan = new long[size];
    tier = new byte[size * size];
    delivered = new long[tier.length];
    visited = new long[tier.length];
    lastTick = new long[tier.length];
    pending = new boolean[size];
    subList = emptyList(tier.length);
    subPos = emptyList(tier.length);
    drainCursor = new int[size];
    nearBuf = new int[size];
    midBuf = new int[size];
    farBuf = new int[size];
  }

  private static int[] emptyList(int capacity) {
    int[] entries = new int[capacity];
    Arrays.fill(entries, -1);
    return entries;
  }

  static boolean usable(double x, double z) {
    return Double.isFinite(x) && Double.isFinite(z) && Math.abs(x) <= 1e7 && Math.abs(z) <= 1e7;
  }

  private int hash(int column, int row) {
    int mixed = (column * 0x9e3779b1) ^ Integer.rotateLeft(row * 0x85ebca6b, 16);
    return mixed & (heads.length - 1);
  }

  private void unlink(int actor) {
    int index = bucket[actor];
    if (index < 0) {
      return;
    }
    int left = previous[actor];
    int right = next[actor];
    if (left < 0) {
      heads[index] = right;
    } else {
      next[left] = right;
    }
    if (right >= 0) {
      previous[right] = left;
    }
    previous[actor] = -1;
    next[actor] = -1;
    bucket[actor] = -1;
  }

  private void index(int actor) {
    int column = (int) Math.floor(x[actor] / CELL_METRES);
    int row = (int) Math.floor(z[actor] / CELL_METRES);
    int index = hash(column, row);
    cellX[actor] = column;
    cellZ[actor] = row;
    if (bucket[actor] == index) {
      return;
    }
    unlink(actor);
    bucket[actor] = index;
    next[actor] = heads[index];
    if (next[actor] >= 0) {
      previous[next[actor]] = actor;
    }
    heads[index] = actor;
  }

  void place(int actor, String village, String sector, double mx, double mz) {
    if (village == null || village.isBlank() || sector == null || sector.isBlank() || !usable(mx, mz)) {
      forget(actor);
      return;
    }
    if (!village.equals(villages[actor]) || !sector.equals(sectors[actor])) {
      forget(actor);
      villages[actor] = village;
      sectors[actor] = sector;
    }
    x[actor] = mx;
    z[actor] = mz;
    revision[actor]++;
    index(actor);
  }

  private void addSubscription(int viewer, int other, int key) {
    int pos = subscriptions[viewer];
    int base = viewer * size;
    subList[base + pos] = other;
    subPos[key] = pos;
    subscriptions[viewer] = pos + 1;
  }

  private void unlinkSubscription(int viewer, int other, int key) {
    if (tier[key] == UNKNOWN) {
      return;
    }
    tier[key] = UNKNOWN;
    delivered[key] = 0;
    visited[key] = 0;
    lastTick[key] = 0;
    int base = viewer * size;
    int pos = subPos[key];
    int lastIdx = subscriptions[viewer] - 1;
    if (pos >= 0 && pos <= lastIdx) {
      int lastPeer = subList[base + lastIdx];
      subList[base + pos] = lastPeer;
      subPos[base + lastPeer] = pos;
      subList[base + lastIdx] = -1;
    }
    subPos[key] = -1;
    subscriptions[viewer] = lastIdx;
    if (lastIdx == 0) {
      drainCursor[viewer] = 0;
      pending[viewer] = false;
    } else if (drainCursor[viewer] >= lastIdx) {
      drainCursor[viewer] = 0;
    }
  }

  void forget(int actor) {
    if (bucket[actor] < 0) {
      return;
    }
    unlink(actor);
    villages[actor] = null;
    sectors[actor] = null;
    int base = actor * size;
    for (int i = subscriptions[actor] - 1; i >= 0; i--) {
      int target = subList[base + i];
      unlinkSubscription(actor, target, base + target);
    }
    drainCursor[actor] = 0;
    pending[actor] = false;
    for (int viewer = 0; viewer < size; viewer++) {
      int link = viewer * size + actor;
      if (tier[link] != UNKNOWN) {
        unlinkSubscription(viewer, actor, link);
      }
    }
  }

  boolean watching(int viewer) {
    return subscriptions[viewer] != 0;
  }

  boolean follows(int viewer, int actor) {
    return tier[viewer * size + actor] != UNKNOWN;
  }

  void invalidate(int viewer, int actor) {
    delivered[viewer * size + actor] = -1;
  }

  boolean deferred(int viewer) {
    return pending[viewer];
  }

  private static boolean inside(double square, int limit, byte oldTier, byte target) {
    double radius = limit;
    if (oldTier != UNKNOWN) {
      if (oldTier >= target) {
        radius += BAND;
      } else {
        radius -= BAND;
      }
    }
    return square <= radius * radius;
  }

  static byte band(double square, byte previousTier) {
    if (inside(square, 18, previousTier, NEAR)) {
      return NEAR;
    }
    if (inside(square, 45, previousTier, MID)) {
      return MID;
    }
    if (inside(square, OUTER, previousTier, FAR)) {
      return FAR;
    }
    return ASLEEP;
  }

  private double distanceSquared(int first, int second) {
    double dx = x[first] - x[second];
    double dz = z[first] - z[second];
    return dx * dx + dz * dz;
  }

  private boolean sameScene(int first, int second) {
    return bucket[first] >= 0 && bucket[second] >= 0
        && villages[first] != null && villages[first].equals(villages[second])
        && sectors[first] != null && sectors[first].equals(sectors[second]);
  }

  boolean evictIfFar(int viewer, int other) {
    int key = viewer * size + other;
    if (tier[key] == UNKNOWN) {
      return false;
    }
    if (!sameScene(viewer, other) || distanceSquared(viewer, other) > EVICT_DIST_SQ) {
      unlinkSubscription(viewer, other, key);
      return true;
    }
    return false;
  }

  void evictFarForActor(int actor) {
    int base = actor * size;
    for (int i = subscriptions[actor] - 1; i >= 0; i--) {
      evictIfFar(actor, subList[base + i]);
    }
    for (int viewer = 0; viewer < size; viewer++) {
      if (tier[viewer * size + actor] != UNKNOWN) {
        evictIfFar(viewer, actor);
      }
    }
  }

  boolean introduce(int viewer, int other, long tick) {
    if (tick < 0 || viewer == other || !sameScene(viewer, other)) {
      return false;
    }
    int key = viewer * size + other;
    if (tier[key] == UNKNOWN) {
      addSubscription(viewer, other, key);
    }
    tier[key] = band(distanceSquared(viewer, other), UNKNOWN);
    delivered[key] = revision[other];
    visited[key] = scan[viewer];
    lastTick[key] = tick;
    return true;
  }

  private boolean due(int viewer, int other, long tick) {
    int key = viewer * size + other;
    byte before = tier[key];
    if (before == UNKNOWN) {
      return false;
    }
    // 上次扫描连外圈格子也不在：回访必须走内侧边界，不能利用已过期的近域标记。
    if (visited[key] != scan[viewer] - 1) {
      before = ASLEEP;
    }
    visited[key] = scan[viewer];
    byte now = band(distanceSquared(viewer, other), before);
    tier[key] = now;
    if (now == ASLEEP || delivered[key] == revision[other]) {
      return false;
    }
    if (tick - lastTick[key] < PERIOD[now]) {
      pending[viewer] = true;
      return false;
    }
    delivered[key] = revision[other];
    lastTick[key] = tick;
    return true;
  }

  private int append(int viewer, int keyX, int keyZ, long tick, int[] result, int count) {
    for (int peer = heads[hash(keyX, keyZ)]; peer >= 0; peer = next[peer]) {
      if (cellX[peer] != keyX || cellZ[peer] != keyZ) {
        continue;
      }
      if (due(viewer, peer, tick)) {
        result[count++] = peer;
      }
    }
    return count;
  }

  int drain(int viewer, long tick, int[] result) {
    if (result.length < size || tick < 0) {
      throw new IllegalArgumentException("invalid output or clock");
    }
    pending[viewer] = false;
    if (!watching(viewer)) {
      return 0;
    }
    scan[viewer]++;
    int count = 0;
    for (int i = cellX[viewer] - SPAN; i <= cellX[viewer] + SPAN; i++) {
      for (int j = cellZ[viewer] - SPAN; j <= cellZ[viewer] + SPAN; j++) {
        count = append(viewer, i, j, tick, result, count);
      }
    }
    return count;
  }

  private byte evaluateBand(int viewer, int other, int key) {
    byte before = tier[key];
    if (visited[key] != scan[viewer] - 1) {
      before = ASLEEP;
    }
    visited[key] = scan[viewer];
    byte now = band(distanceSquared(viewer, other), before);
    tier[key] = now;
    return now;
  }

  private int packTier(int viewer, long tick, int[] buf, int bufCount, int[] result, int count, int budget) {
    int base = viewer * size;
    for (int i = 0; i < bufCount && count < budget; i++) {
      int peer = buf[i];
      int key = base + peer;
      delivered[key] = revision[peer];
      lastTick[key] = tick;
      result[count++] = peer;
    }
    return count;
  }

  private static int midQuotaBase(int budget) {
    if (budget >= 20) {
      return Math.max(3, budget * 3 / 20);
    }
    if (budget >= 8) {
      return 2;
    }
    return budget >= 3 ? 1 : 0;
  }

  private static int farQuotaBase(int budget) {
    if (budget >= 20) {
      return Math.max(1, budget / 20);
    }
    return budget >= 4 ? 1 : 0;
  }

  private int offsetFrom(int base, int peer, int start, int subCount) {
    return (subPos[base + peer] - start + subCount) % subCount;
  }

  private int nextDrainCursor(
      int base, int start, int subCount, int nearTake, int nearCount,
      int midTake, int midCount, int farTake, int farCount, int[] result, int count) {
    int bestOffset = Integer.MAX_VALUE;
    if (nearTake < nearCount) {
      bestOffset = Math.min(bestOffset, offsetFrom(base, nearBuf[nearTake], start, subCount));
    }
    if (midTake < midCount) {
      bestOffset = Math.min(bestOffset, offsetFrom(base, midBuf[midTake], start, subCount));
    }
    if (farTake < farCount) {
      bestOffset = Math.min(bestOffset, offsetFrom(base, farBuf[farTake], start, subCount));
    }
    if (bestOffset < Integer.MAX_VALUE) {
      return (start + bestOffset) % subCount;
    }
    int maxOffset = 0;
    for (int i = 0; i < count; i++) {
      maxOffset = Math.max(maxOffset, offsetFrom(base, result[i], start, subCount));
    }
    return (start + maxOffset + 1) % subCount;
  }

  private int packDueTiers(
      int viewer, long tick, int base, int start, int subCount,
      int nearCount, int midCount, int farCount, int[] result, int budget) {
    int midReserve = Math.min(midCount, midQuotaBase(budget));
    int farReserve = Math.min(farCount, farQuotaBase(budget));
    int nearTake = Math.min(nearCount, budget - midReserve - farReserve);
    int midTake = Math.min(midCount, budget - nearTake - farReserve);
    int farTake = Math.min(farCount, budget - nearTake - midTake);
    int count = packTier(viewer, tick, nearBuf, nearTake, result, 0, budget);
    count = packTier(viewer, tick, midBuf, midTake, result, count, budget);
    count = packTier(viewer, tick, farBuf, farTake, result, count, budget);
    if (nearCount + midCount + farCount > count) {
      pending[viewer] = true;
    }
    if (count > 0) {
      drainCursor[viewer] = nextDrainCursor(
          base, start, subCount, nearTake, nearCount, midTake, midCount, farTake, farCount, result, count);
    }
    return count;
  }

  int drain(int viewer, long tick, int[] result, int maxEntries) {
    if (maxEntries < 1 || result.length < Math.min(size, maxEntries) || tick < 0) {
      throw new IllegalArgumentException("invalid output or clock");
    }
    pending[viewer] = false;
    if (!watching(viewer) || bucket[viewer] < 0) {
      return 0;
    }
    int base = viewer * size;
    for (int i = subscriptions[viewer] - 1; i >= 0; i--) {
      evictIfFar(viewer, subList[base + i]);
    }
    int subCount = subscriptions[viewer];
    if (subCount == 0) {
      return 0;
    }
    scan[viewer]++;
    int start = drainCursor[viewer] % subCount;
    int nearCount = 0;
    int midCount = 0;
    int farCount = 0;
    for (int step = 0; step < subCount; step++) {
      int peer = subList[base + (start + step) % subCount];
      int key = base + peer;
      byte now = evaluateBand(viewer, peer, key);
      if (now == ASLEEP || delivered[key] == revision[peer]) {
        continue;
      }
      if (tick - lastTick[key] < PERIOD[now]) {
        pending[viewer] = true;
        continue;
      }
      if (now == NEAR) {
        nearBuf[nearCount++] = peer;
      } else if (now == MID) {
        midBuf[midCount++] = peer;
      } else {
        farBuf[farCount++] = peer;
      }
    }
    int budget = Math.min(maxEntries, result.length);
    return packDueTiers(viewer, tick, base, start, subCount, nearCount, midCount, farCount, result, budget);
  }
}

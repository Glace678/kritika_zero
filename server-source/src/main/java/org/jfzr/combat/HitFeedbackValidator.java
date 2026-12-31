// 【模块职责】给技能段、目标及普攻回执去重，并提供姿态、距离辅助判定。
// 【上游入口与下游输出】ToughnessEngine 申领命中组合；EncounterGeometry 读取角度和位移判定结果。
// 【线程模型与不变量】同步维护定长历史，普通与技能分别记退休序号；房间重置才清理两组状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】不能以客户端报文次数代替合法命中；修改保留 ToughnessRegression 重复回执用例。

package org.jfzr.combat;

import java.util.*;

/**
 * Feedback uses server-issued contact identities; raw client damage/critical/back bits are never
 * trusted.
 */
public final class HitFeedbackValidator {
  public record ContactId(long cast, int segment, int target, boolean basic) {}

  public static final long BASIC_MIN_INTERVAL_NANOS = 100_000_000L;

  private final LinkedHashMap<ContactId, Long> seenSkill = new LinkedHashMap<>();
  private final LinkedHashMap<ContactId, Long> seenBasic = new LinkedHashMap<>();
  private final LinkedHashMap<Integer, Long> lastBasicByTarget = new LinkedHashMap<>();
  private final LinkedHashMap<Long, Long> lastPairContact = new LinkedHashMap<>();
  private static final long RETENTION = 8_000_000_000L;
  private static final int LIMIT = 8192;
  private static final int STREAM_LIMIT = LIMIT / 2;

  // IDs are minted by the room. Retire a cast monotonically per independent ID stream so eviction
  // cannot make an old contact new again. Timer comparisons use differences (nanoTime wrap-safe).
  private final long[] retired = new long[2];

  public synchronized boolean claimBasic(int target, long now) {
    return claimBasic(target, now, BASIC_MIN_INTERVAL_NANOS);
  }

  public synchronized boolean claimBasic(int target, long now, long windowNanos) {
    if (target <= 0 || windowNanos <= 0) {
      return false;
    }
    Long last = lastBasicByTarget.get(target);
    if (last != null && !(now - last >= windowNanos)) {
      return false;
    }
    evictExpired(lastBasicByTarget, now, windowNanos);
    if (lastBasicByTarget.size() >= LIMIT && !lastBasicByTarget.containsKey(target)) {
      var oldestEntry = lastBasicByTarget.entrySet().iterator().next();
      if (now - oldestEntry.getValue() < windowNanos) {
        return false;
      }
      lastBasicByTarget.remove(oldestEntry.getKey());
    }
    lastBasicByTarget.remove(target);
    lastBasicByTarget.put(target, now);
    return true;
  }

  public synchronized boolean claimPair(int attacker, int target, long now) {
    return claimPair(attacker, target, now, BASIC_MIN_INTERVAL_NANOS);
  }

  public synchronized boolean claimPair(int attacker, int target, long now, long windowNanos) {
    if (attacker <= 0 || target <= 0 || attacker == target || windowNanos <= 0) {
      return false;
    }
    long key = (((long) attacker) << 32) | (target & 0xFFFFFFFFL);
    Long last = lastPairContact.get(key);
    if (last != null && !(now - last >= windowNanos)) {
      return false;
    }
    evictExpired(lastPairContact, now, windowNanos);
    if (lastPairContact.size() >= LIMIT && !lastPairContact.containsKey(key)) {
      var oldestEntry = lastPairContact.entrySet().iterator().next();
      if (now - oldestEntry.getValue() < windowNanos) {
        return false;
      }
      lastPairContact.remove(oldestEntry.getKey());
    }
    lastPairContact.remove(key);
    lastPairContact.put(key, now);
    return true;
  }

  private static void evictExpired(LinkedHashMap<?, Long> map, long now, long windowNanos) {
    long retention = Math.max(RETENTION, windowNanos);
    var it = map.entrySet().iterator();
    while (it.hasNext()) {
      if (now - it.next().getValue() >= retention) {
        it.remove();
      } else {
        break;
      }
    }
  }

  public synchronized boolean claim(long cast, int segment, int target, long now) {
    return claim(cast, segment, target, now, false);
  }

  public synchronized boolean claim(long cast, int segment, int target, long now, boolean basic) {
    int stream = basic ? 1 : 0;
    if (cast <= retired[stream] || segment < 0 || target <= 0) {
      return false;
    }

    LinkedHashMap<ContactId, Long> streamSeen = basic ? seenBasic : seenSkill;
    var it = streamSeen.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      if (now - entry.getValue() < RETENTION) {
        break;
      }

      retire(entry.getKey());
      it.remove();
    }
    ContactId id = new ContactId(cast, segment, target, basic);
    if (cast <= retired[stream] || streamSeen.containsKey(id)) {
      return false;
    }

    if (streamSeen.size() >= STREAM_LIMIT) {
      var oldest = streamSeen.keySet().iterator().next();
      if (oldest.cast() >= cast) {
        return false;
      }

      retire(oldest);
      streamSeen.remove(oldest);
    }
    streamSeen.put(id, now);
    return true;
  }

  private void retire(ContactId key) {
    int stream = key.basic() ? 1 : 0;
    retired[stream] = Math.max(retired[stream], key.cast());
  }

  public synchronized void reset() {
    seenSkill.clear();
    seenBasic.clear();
    lastBasicByTarget.clear();
    lastPairContact.clear();
    Arrays.fill(retired, 0);
  }

  public synchronized int size() {
    return seenSkill.size() + seenBasic.size();
  }

  /**
   * No position packet, missing orientation or unknown target height may manufacture a rear/air
   * bonus.
   */
  public static boolean behind(
      EncounterGeometry.Pose attacker,
      EncounterGeometry.Pose defender,
      double maxDistance,
      double cosineLimit) {
    if (attacker == null
        || defender == null
        || !attacker.valid()
        || !defender.valid()
        || maxDistance <= 0
        || !Double.isFinite(maxDistance)
        || !Double.isFinite(cosineLimit)
        || cosineLimit < -1
        || cosineLimit > 0) {
      return false;
    }

    double x = attacker.x() - defender.x(), z = attacker.z() - defender.z();
    double distance = Math.hypot(x, z), facing = Math.hypot(defender.dx(), defender.dz());
    double actorFacing = Math.hypot(attacker.dx(), attacker.dz());
    return Double.isFinite(distance)
        && Double.isFinite(facing)
        && Double.isFinite(actorFacing)
        && distance > .01
        && distance <= maxDistance
        && facing > .01
        && actorFacing > .01
        && (x * defender.dx() + z * defender.dz()) / (distance * facing) < cosineLimit
        && x * attacker.dx() + z * attacker.dz() < 0;
  }

  /** Distance spent from the existing motion credit, including vertical travel in solo mode. */
  public static double travel(double dx, double dy, double dz) {
    if (!Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)) {
      return Double.POSITIVE_INFINITY;
    }

    return Math.hypot(Math.hypot(dx, dz), dy);
  }

  public static boolean airborne(double playerY, double targetY, double reach) {
    if (!Double.isFinite(playerY)
        || !Double.isFinite(targetY)
        || !Double.isFinite(reach)
        || reach < 0
        || Math.abs(playerY) > EncounterGeometry.MAX_WORLD_COORD
        || Math.abs(targetY) > EncounterGeometry.MAX_WORLD_COORD) {
      return false;
    }
    double verticalGap = Math.abs(playerY - targetY);
    return Double.isFinite(verticalGap) && verticalGap <= reach;
  }

  public static boolean airborneAboveGround(
      double playerY, double targetY, double groundY, double minLift, double reach) {
    if (!Double.isFinite(playerY)
        || !Double.isFinite(targetY)
        || !Double.isFinite(groundY)
        || !Double.isFinite(minLift)
        || !Double.isFinite(reach)
        || Math.abs(playerY) > EncounterGeometry.MAX_WORLD_COORD
        || Math.abs(targetY) > EncounterGeometry.MAX_WORLD_COORD
        || Math.abs(groundY) > EncounterGeometry.MAX_WORLD_COORD) {
      return false;
    }
    double lift = targetY - groundY;
    double verticalGap = Math.abs(playerY - targetY);
    return Double.isFinite(lift)
        && Double.isFinite(verticalGap)
        && minLift > 0
        && reach >= 0
        && lift >= minLift
        && verticalGap <= reach;
  }
}

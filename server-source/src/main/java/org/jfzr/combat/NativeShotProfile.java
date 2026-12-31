// 【模块职责】按固定小端顺序解码原始弹体前缀；保留标量、形状、命中时钟和动作引用，尾部交给独立验证。
// 【上游入口与下游输出】NativeLaunchBook 与全表回读共用同一解析器。加载期间验证标识、有限数与分隔符。
// 【线程模型与不变量】只读独立缓冲区，不缓存资源路径。可解析不等于可激活，零尺寸和特殊值不得用于普通命中。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要把 TTL、冻结动画速度或特效缩放误当作存续时间、发射速度或碰撞尺寸。
package org.jfzr.combat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jfzr.protocol.ItemHash;

public record NativeShotProfile(
    String id, String type, float sx, float sy, float sz, String shape, List<Double> size,
    String freeze, float freezeTime, float animation, float speed, float duration,
    float interval, int contacts, int ttl, String actionGroup, String action, int prefixEnd) {

  public static final double MELEE_CONTACT_OFFSET = 100.0;

  static NativeShotProfile decode(ByteBuffer packet, int hash) {
    require(packet.position() == 0 && packet.limit() > 0 && packet.limit() <= 65536 && packet.limit() % 1024 == 0);
    var body = packet.duplicate().order(ByteOrder.LITTLE_ENDIAN);
    String id = NativeEffectReader.wide(body);
    require(!id.isBlank() && ItemHash.of(id) == hash);
    String kind = NativeEffectReader.wide(body);
    require(kind.equals("ATTACK") || kind.equals("DUMMY"));
    NativeEffectReader.wide(body);
    require(body.getInt() == 1 && body.getShort() == 0);
    float x = finite(body);
    float y = finite(body);
    float z = finite(body);
    require(body.getInt() == 1 && body.getLong() == 0 && body.getInt() == 0);
    require(body.getShort() == 0 && body.get() == 0);
    String dimensions = NativeEffectReader.wide(body);
    String shape = NativeEffectReader.wide(body);
    List<Double> size = parseSize(shape, dimensions);
    require(body.getLong() == 0);
    String target = NativeEffectReader.wide(body);
    require(Set.of("NONE", "ATTACKER", "DEFENDER", "ALL").contains(target));
    float freezeTime = finite(body);
    float animation = finite(body);
    float speed = finite(body);
    float duration = finite(body);
    float interval = finite(body);
    int hits = body.getInt();
    int ttl = body.getInt();
    String group = NativeEffectReader.wide(body);
    String action = NativeEffectReader.wide(body);
    require(!group.isEmpty() && !action.isEmpty());
    return new NativeShotProfile(id, kind, x, y, z, shape, size, target, freezeTime, animation,
        speed, duration, interval, hits, ttl, group, action, body.position());
  }

  private static float finite(ByteBuffer body) {
    float value = body.getFloat();
    require(Float.isFinite(value));
    return value;
  }

  private static List<Double> parseSize(String kind, String text) {
    int count = switch (kind) {
      case "SPHERE" -> 1;
      case "BOX", "DONUT" -> 3;
      case "ARC" -> 5;
      default -> throw new IllegalArgumentException("Unknown collision type");
    };
    if (count > 1) {
      require(text.startsWith("(") && text.endsWith(")"));
      text = text.substring(1, text.length() - 1);
    }
    String[] components = text.split(",", -1);
    require(components.length == count);
    var values = new ArrayList<Double>(count);
    for (String component : components) {
      String value = component.trim();
      require(value.matches("-?[0-9]{1,9}\\.[0-9]{6}"));
      double n = Double.parseDouble(value);
      require(Double.isFinite(n));
      values.add(n);
    }
    return List.copyOf(values);
  }

  boolean simpleStationary() {
    return "ATTACK".equals(type) && ("SPHERE".equals(shape) || "BOX".equals(shape))
        && size.stream().allMatch(number -> number > 0.0) && speed == 0
        && duration > 0 && duration <= 6 && interval > 0 && interval <= duration
        && contacts > 0 && contacts <= 256 && (contacts - 1) * (double) interval < duration && ttl > 0;
  }

  public boolean movingProjectile() {
    return "ATTACK".equals(type) && speed > 0f && duration > 0f && contacts > 0 && ttl > 0;
  }

  public int maxPierceContacts() {
    return Math.max(0, contacts);
  }

  public double maxTravelDistance() {
    if (!movingProjectile()) {
      return 0.0;
    }
    double travel = (double) speed * (double) duration;
    return Double.isFinite(travel) && travel > 0.0 ? travel : 0.0;
  }

  /**
   * 计算移动弹体飞行给定非负距离所需的最小物理时间（纳秒），扣除 {@link #MELEE_CONTACT_OFFSET} 与延迟容差。
   * 调用方须传入非负物理距离（如绝对飞行距离或无符号距离差）；非有限值或小于等于 {@link #MELEE_CONTACT_OFFSET}
   * 的距离将返回 {@code 0L}。
   */
  public static long minFlightTimeNanos(double distance, double speed, long latencyToleranceNanos) {
    if (!Double.isFinite(distance)
        || !Double.isFinite(speed)
        || distance <= MELEE_CONTACT_OFFSET
        || speed <= 0.0) {
      return 0L;
    }
    double rawNanos = ((distance - MELEE_CONTACT_OFFSET) / speed) * 1_000_000_000.0;
    if (!Double.isFinite(rawNanos) || rawNanos <= 0.0) {
      return 0L;
    }
    long travelNanos = rawNanos >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.round(rawNanos);
    long tolerance = Math.max(0L, latencyToleranceNanos);
    return travelNanos <= tolerance ? 0L : travelNanos - tolerance;
  }

  private static void require(boolean valid) {
    if (!valid) {
      throw new IllegalArgumentException("Projectile prefix outside known layout");
    }
  }
}

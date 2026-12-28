// 【模块职责】只读原始动作中的顺序状态数组和原始投射中的倍率、关联技能列表；不猜测其余字段。
// 【上游入口与下游输出】NativeLaunchBook 已按哈希取唯一记录。再验完整名字、类型、时间和关联关系。
// 【线程模型与不变量】只在启动时处理限长缓冲；重复锚点、未识别的必选状态、截断或未知参数均不给证明。
// 【安全修改指南（供人类与轻量 AI 阅读）】动作状态的键值用窄字串，外层标识用 UTF-16。扩展格式须补双端反例。
package org.jfzr.combat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

final class NativeLaunchSdb {
  private NativeLaunchSdb() {}

  static Map<String, String> direct(ByteBuffer body, String expected) {
    require(NativeEffectReader.wide(body).equals(expected));
    require(NativeEffectReader.wide(body).equals("ALL") && NativeEffectReader.wide(body).equals("ATTACK_SPEED"));
    // Supported transition into Stand. Do not search independently for a free-floating projectile name.
    var boundary = BlessingSdb.words("Stand").putInt(0).putInt(100);
    body.position(BlessingSdb.unique(body, boundary));
    int count = body.getInt();
    require(count > 0 && count <= 128);
    var shots = new HashMap<String, String>();
    for (int i = 0; i < count; i++) {
      String kind = narrow(body);
      float start = body.getFloat();
      float end = body.getFloat();
      require(Float.isFinite(start) && Float.isFinite(end) && body.get() == 1);
      var params = dictionary(body);
      if ("CreateProjectile".equals(kind)) {
        String shot = unconditional(start, end, params);
        require(shots.putIfAbsent(shot, params.get("StartTime")) == null);
      } else if (!kind.equals("CreateProjectileHasBuff")) {
        require(!kind.contains("Projectile") && !params.containsKey("ProjectileId"));
      }
    }
    return Map.copyOf(shots);
  }

  private static String unconditional(float start, float end, Map<String, String> values) {
    require(values.keySet().equals(Set.of(
        "ActionPlayTime", "Direction", "EndTime", "Position", "ProjectileId", "StartTime")));
    float duration = Float.parseFloat(values.get("ActionPlayTime"));
    require(Float.isFinite(duration) && start >= 0 && start <= duration && end == -1);
    require(Float.parseFloat(values.get("StartTime")) == start && Float.parseFloat(values.get("EndTime")) == end);
    String name = values.get("ProjectileId");
    require(!name.isBlank());
    return name;
  }

  private static Map<String, String> dictionary(ByteBuffer body) {
    int count = body.getInt();
    require(count >= 0 && count <= 64);
    var result = new HashMap<String, String>();
    for (int i = 0; i < count; i++) {
      String key = narrow(body);
      require(!key.isBlank() && result.putIfAbsent(key, narrow(body)) == null);
    }
    return result;
  }

  private static String narrow(ByteBuffer body) {
    int length = body.getInt();
    require(length > 0 && length <= 512 && length <= body.remaining());
    byte[] bytes = new byte[length - 1];
    body.get(bytes);
    for (byte b : bytes) {
      require(b >= 32 && b < 127);
    }
    require(body.get() == 0);
    return new String(bytes, StandardCharsets.US_ASCII);
  }

  static void attack(ByteBuffer data, String expected, int power, String skill) {
    require(NativeEffectReader.wide(data).equals(expected));
    require(NativeEffectReader.wide(data).equals("ATTACK"));
    int field = -1;
    // Locate by fixed reserved columns, not by the rate we hope to find.
    for (int p = data.position() + 12; p <= data.limit() - 24; p++) {
      if (data.getInt(p + 4) == -1 && data.getLong(p + 8) == -1L && data.getInt(p + 16) == 0
          && data.getLong(p - 12) == 0 && data.getInt(p - 4) == 0) {
        require(field < 0);
        field = p;
      }
    }
    require(field >= 0 && data.getInt(field) == power);
    data.position(field + 20);
    int count = data.getInt();
    if (skill == null) {
      require(count == 0);
    } else {
      require(count == 1 && skill.equals(NativeEffectReader.wide(data)));
    }
  }

  private static void require(boolean condition) {
    if (!condition) {
      throw new IllegalArgumentException("Unverified native projectile");
    }
  }
}

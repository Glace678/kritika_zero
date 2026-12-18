// 【模块职责】对已明确过期的已有返场资料隐藏登录界面标记，不决定资格、签到或奖励。
// 【上游入口与下游输出】LoginBusinessFrames 传入已有资料、管理员明示的存档时区和服务器时刻；只返回显示标记。
// 【线程模型与不变量】无状态、无写库；时区未知、时间模糊或尚未过期时保留所有原值。
// 【安全修改指南】原 DateTime 是无时区的 1400 年纪元微秒；禁止使用宿主默认时区推断存档语义。
package org.jfzr.protocol;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

final class ReturneePanel {
  private ReturneePanel() {}

  static ZoneId explicitZone(String setting) {
    if (setting == null || setting.isBlank()) {
      return null;
    }
    try {
      return ZoneId.of(setting);
    } catch (DateTimeException unknownZone) {
      return null;
    }
  }

  static boolean visible(boolean stored, String expiration, ZoneId zone, Instant now) {
    if (!stored || zone == null || expiration == null || !exactTimestamp(expiration)) {
      return stored;
    }
    try {
      var stamp = LocalDateTime.parse(expiration.replace(' ', 'T'));
      if (LoginProtocolCodec.appleMicroseconds(stamp) <= 0) {
        return true;
      }
      var offsets = zone.getRules().getValidOffsets(stamp);
      if (offsets.size() != 1) {
        return true;
      }
      return stamp.toInstant(offsets.getFirst()).isAfter(now);
    } catch (DateTimeException unknownTime) {
      return true;
    }
  }

  private static boolean exactTimestamp(String raw) {
    return raw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}[ T][0-9]{2}:[0-9]{2}:[0-9]{2}");
  }
}

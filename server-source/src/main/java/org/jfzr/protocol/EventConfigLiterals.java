// 【职责】为活动 XML 正文与 SQLite 缺省行提供相同的布尔及整数向量语义。
// 【上下游】两个来源分别处理自身外层语法，之后调用此类，得到实际展示使用的类型。
// 【不变量】不将非法布尔降成 false，不丢弃尾逗号或多余分量，不改变正常数值。
// 【复核】正常大厅配置五种帧及缺省值专项，和旧版逐字节比对。

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;

public final class EventConfigLiterals {
  private EventConfigLiterals() {}

  public static boolean bool(String value) {
    return switch (value) {
      case "true", "1" -> true;
      case "false", "0" -> false;
      default -> throw new IllegalArgumentException("Invalid event configuration bool: " + value);
    };
  }

  public static List<Long> integerVector(String contents, int dimensions) {
    String[] parts = contents.split(",", -1);
    if (parts.length != dimensions) {
      throw new IllegalArgumentException("Invalid event configuration vector dimension");
    }
    var values = new ArrayList<Long>(dimensions);
    for (String part : parts) {
      values.add(Long.parseLong(part.trim()));
    }
    return values;
  }
}

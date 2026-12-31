// 【模块职责】解释库存扩展、商店和付费权益共用的每周和每日售卖时段。
// 【输入输出】使用调用方的本地业务时钟；日期有效期、VIP、配额与价格仍归各自业务。
// 【不变量】跨周、跨午夜及 24:00 的老语义不变；任何无效分段使整条时段失效。
// 【复核】运行 CashShopCatalogPolicyRegression；目录可见性和购买条件应一致。
package org.jfzr.economy;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

public final class SaleSchedule {
  private static final Pattern WEEK_SEPARATOR = Pattern.compile("[,;|/\\s]+");
  private static final Pattern TIME_SEPARATOR = Pattern.compile("[,;]+");
  private static final DateTimeFormatter MINUTES = DateTimeFormatter.ofPattern("H:mm");
  private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("H:mm:ss");

  private SaleSchedule() {}

  public static boolean allows(String week, String hours, LocalDateTime now) {
    Objects.requireNonNull(now, "sale evaluation time");
    if (week != null && !week.isBlank() && !includesDay(week, now.getDayOfWeek().getValue())) {
      return false;
    }
    return hours == null || hours.isBlank() || includesTime(hours, now.toLocalTime());
  }

  private static boolean includesDay(String week, int today) {
    boolean matched = false;
    for (String token : WEEK_SEPARATOR.split(week.trim())) {
      int dash = token.indexOf('-');
      int first = day(dash < 0 ? token : token.substring(0, dash));
      int last = dash < 0 ? first : day(token.substring(dash + 1));
      if (first == 0 || last == 0) {
        return false;
      }
      if (first <= last) {
        matched |= today >= first && today <= last;
      } else {
        matched |= today >= first || today <= last;
      }
    }
    return matched;
  }

  private static int day(String token) {
    return switch (token.trim().toUpperCase(Locale.ROOT)) {
      case "1", "MON", "MONDAY" -> 1;
      case "2", "TUE", "TUES", "TUESDAY" -> 2;
      case "3", "WED", "WEDNESDAY" -> 3;
      case "4", "THU", "THUR", "THURS", "THURSDAY" -> 4;
      case "5", "FRI", "FRIDAY" -> 5;
      case "6", "SAT", "SATURDAY" -> 6;
      case "0", "7", "SUN", "SUNDAY" -> 7;
      default -> 0;
    };
  }

  private static boolean includesTime(String hours, LocalTime now) {
    boolean matched = false;
    for (String raw : TIME_SEPARATOR.split(hours.trim())) {
      String window = raw.trim();
      int separator = window.indexOf('-');
      if (separator < 0) {
        separator = window.indexOf('~');
      }
      if (separator <= 0 || separator == window.length() - 1) {
        return false;
      }
      LocalTime first = parseTime(window.substring(0, separator));
      LocalTime last = parseTime(window.substring(separator + 1));
      if (first == null || last == null) {
        return false;
      }
      if (first.isAfter(last)) {
        matched |= !now.isBefore(first) || !now.isAfter(last);
      } else {
        matched |= !now.isBefore(first) && !now.isAfter(last);
      }
    }
    return matched;
  }

  private static LocalTime parseTime(String raw) {
    String value = raw.trim();
    if ("24:00".equals(value) || "24:00:00".equals(value)) {
      return LocalTime.MAX;
    }
    int secondColon = value.indexOf(':', value.indexOf(':') + 1);
    var format = secondColon >= 0 ? SECONDS : MINUTES;
    try {
      return LocalTime.parse(value, format);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }
}

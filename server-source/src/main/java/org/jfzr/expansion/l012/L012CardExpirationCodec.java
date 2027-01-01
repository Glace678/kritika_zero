// 【模块职责】统一处理 account_login_redraw_card.expiration_time 的 UTC ISO-8601 读写、过期判定与 Apple::DateTime 微秒编码。
// 【上下游】由 L012CardDrawStateMachine 与 L012CardProtocolRouter_PR994 调用，与 LobbyAccountViews.redrawCards() 保持逐字节一致。
// 【线程模型与不变量】无状态纯函数工具；NULL/空白兼容旧数据永不过期且编码为 0，非法非空文本按已过期安全拒单。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更时间格式或微秒换算后须运行 L012PendingDrawClosureTest 核对与大厅登录视图逐字节一致。
package org.jfzr.expansion.l012;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.PacketWriter;

public final class L012CardExpirationCodec {
  public static final Duration DEFAULT_TTL = Duration.ofHours(24);
  private static final String SQL_TRIMMED_EXPIRATION =
      "trim(expiration_time, ' ' || char(9, 10, 11, 12, 13))";
  public static final String SQL_ACTIVE_FILTER =
      "(expiration_time IS NULL OR "
          + SQL_TRIMMED_EXPIRATION
          + " = '' OR ("
          + SQL_TRIMMED_EXPIRATION
          + " GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]*' AND coalesce(datetime("
          + SQL_TRIMMED_EXPIRATION
          + ") > datetime(?), 0)))";
  public static final String SQL_INACTIVE_FILTER = "NOT " + SQL_ACTIVE_FILTER;

  private static final DateTimeFormatter UTC_ISO_SECONDS = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

  private L012CardExpirationCodec() {}

  public static String formatUtcIso(Instant instant) {
    Objects.requireNonNull(instant, "instant");
    LocalDateTime utc = LocalDateTime.ofInstant(instant, ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    return UTC_ISO_SECONDS.format(utc);
  }

  public static String nowUtcIso(Clock clock) {
    Clock effective = clock == null ? Clock.systemUTC() : clock;
    return formatUtcIso(effective.instant());
  }

  public static String defaultExpirationIso(Clock clock) {
    Clock effective = clock == null ? Clock.systemUTC() : clock;
    return formatUtcIso(effective.instant().plus(DEFAULT_TTL));
  }

  public static Instant parseUtcInstant(String rawExpiration) {
    if (rawExpiration == null || rawExpiration.isBlank()) {
      return null;
    }
    String normalized = rawExpiration.trim().replace(' ', 'T');
    try {
      if (normalized.length() == 10) {
        return LocalDate.parse(normalized).atStartOfDay().toInstant(ZoneOffset.UTC);
      }
      if (hasZoneOrOffset(normalized)) {
        return OffsetDateTime.parse(normalized).toInstant();
      }
      return LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  public static LocalDateTime parse(String rawExpiration) {
    Instant instant = parseUtcInstant(rawExpiration);
    return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  public static boolean isActive(String rawExpiration, Instant now) {
    Objects.requireNonNull(now, "now");
    if (rawExpiration == null || rawExpiration.isBlank()) {
      return true;
    }
    Instant expiry = parseUtcInstant(rawExpiration);
    if (expiry == null) {
      return false;
    }
    return expiry.truncatedTo(ChronoUnit.SECONDS).isAfter(now.truncatedTo(ChronoUnit.SECONDS));
  }

  public static boolean isExpired(String rawExpiration, Clock clock) {
    Clock effective = clock == null ? Clock.systemUTC() : clock;
    return !isActive(rawExpiration, effective.instant());
  }

  public static long toAppleMicroseconds(String rawExpiration) {
    LocalDateTime expiry = parse(rawExpiration);
    if (expiry == null) {
      return 0L;
    }
    return Math.max(0L, LoginProtocolCodec.appleMicroseconds(expiry));
  }

  public static PacketWriter writeAppleDateTime(
      PacketWriter writer, String fieldTag, String rawExpiration) {
    Objects.requireNonNull(writer, "writer");
    Objects.requireNonNull(fieldTag, "fieldTag");
    return writer
        .fieldTag(fieldTag)
        .fieldTag("Apple::DateTime")
        .u64(toAppleMicroseconds(rawExpiration));
  }

  private static boolean hasZoneOrOffset(String normalized) {
    if (normalized.endsWith("Z")) {
      return true;
    }
    int tIndex = normalized.indexOf('T');
    if (tIndex < 0) {
      return false;
    }
    return normalized.indexOf('+', tIndex) >= 0 || normalized.indexOf('-', tIndex) >= 0;
  }
}

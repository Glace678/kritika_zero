// 【模块职责】统一处理 account_login_redraw_card.expiration_time 的 UTC ISO-8601 读写、过期判定与 Apple::DateTime 微秒编码。
// 【上下游】由 L012CardDrawStateMachine 与 L012CardProtocolRouter_PR994 调用，与 LobbyAccountViews.redrawCards() 保持逐字节一致。
// 【线程模型与不变量】无状态纯函数工具；NULL/空白兼容旧数据永不过期且编码为 0，非法非空文本按已过期安全拒单。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更时间格式或微秒换算后须运行 L012PendingDrawClosureTest 核对与大厅登录视图逐字节一致。
package org.jfzr.expansion.l012;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.PacketWriter;

public final class L012CardExpirationCodec {
  public static final Duration DEFAULT_TTL = Duration.ofHours(24);
  public static final String SQL_ACTIVE_FILTER =
      "(expiration_time IS NULL OR replace(expiration_time, ' ', 'T') > ?)";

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

  public static LocalDateTime parse(String rawExpiration) {
    if (rawExpiration == null || rawExpiration.isBlank()) {
      return null;
    }
    try {
      return FeaturePackets.parseExpire(rawExpiration);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  public static boolean isActive(String rawExpiration, Instant now) {
    Objects.requireNonNull(now, "now");
    if (rawExpiration == null || rawExpiration.isBlank()) {
      return true;
    }
    LocalDateTime expiry = parse(rawExpiration);
    if (expiry == null) {
      return false;
    }
    LocalDateTime utcNow = LocalDateTime.ofInstant(now, ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    return expiry.isAfter(utcNow);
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
    return LoginProtocolCodec.appleMicroseconds(expiry);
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
}

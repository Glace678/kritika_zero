/* 【模块职责】提供聊天发件人头衔 NFKC 严格防伪隔离与 GM 活跃权限吊销/封禁双检胶囊（L074）。
 * 【上游入口与下游输出】供聊天策略与副本 GM 鉴权入口单行接入；输出隔离后的发件人名与 Fail-Closed 鉴权结果。
 * 【线程模型与不变量】无状态纯函数加只读库检查，线程安全；吊销会话、FairPlay 封禁或数据库异常一律 Fail-Closed 拒绝。
 * 【修改后的验证入口】编译 server-source 并运行 org.jfzr.redteam.fuzz.L074_ChatWhisperChannelFuzzTest。
 */
package org.jfzr.redteam.guards;

import java.net.InetSocketAddress;
import java.sql.Connection;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L074_GmAuthorityGuard {
  private static final Logger log = LoggerFactory.getLogger(L074_GmAuthorityGuard.class);
  public static final int MAX_SENDER_NAME_CODE_POINTS = 32;

  private static final Set<String> RESERVED_ASCII_TITLES =
      Set.of("system", "guide", "perf", "room", "gm", "admin", "notice");

  private static final Set<String> RESERVED_CJK_TITLES =
      Set.of("系统", "公告", "官方", "客服", "管理员");

  private L074_GmAuthorityGuard() {}

  public static String sanitizeSenderNameStrict(String rawName, int charId) {
    String stripped = stripDisallowedCodePoints(rawName).strip();
    if (stripped.isEmpty()) {
      return fallbackName(charId);
    }
    if (stripped.codePointCount(0, stripped.length()) > MAX_SENDER_NAME_CODE_POINTS) {
      int endIndex = stripped.offsetByCodePoints(0, MAX_SENDER_NAME_CODE_POINTS);
      stripped = stripped.substring(0, endIndex).strip();
      if (stripped.isEmpty()) {
        return fallbackName(charId);
      }
    }
    String escaped = escapeMarkup(stripped);
    if (isReservedSenderTitleStrict(stripped)) {
      String isolated = "Player:" + escaped;
      log.warn(
          "[L074][Chat] Reserved sender title isolated (characterId={}, sanitized={})",
          charId,
          isolated);
      return isolated;
    }
    return escaped;
  }

  public static boolean isReservedSenderTitleStrict(String value) {
    if (value == null || value.isEmpty()) {
      return false;
    }
    String cleaned = stripDisallowedCodePoints(value);
    if (cleaned.isEmpty()) {
      return false;
    }
    String normalized = Normalizer.normalize(cleaned, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    String core = stripLeadingNonLetterOrDigit(normalized);
    if (core.isEmpty()) {
      return false;
    }
    return matchesAsciiReservedTitle(core) || matchesCjkReservedTitle(core);
  }

  public static boolean hasActiveGmPrivilege(
      Database db, Session session, String remoteIp, BooleanSupplier baseGmCheck) {
    if (session == null || session.isRevoked() || baseGmCheck == null) {
      return false;
    }
    String account = safeTrim(session.account());
    if (account.isEmpty()) {
      return false;
    }
    String effectiveIp = resolveEffectiveIp(session, remoteIp);
    if (db != null && isBannedOrUnavailable(db, account, session.characterId(), effectiveIp)) {
      return false;
    }
    try {
      return baseGmCheck.getAsBoolean();
    } catch (RuntimeException ex) {
      log.warn("[L074][GM] Base GM check failed account='{}': {}", account, ex.getMessage());
      return false;
    }
  }

  private static boolean isBannedOrUnavailable(
      Database db, String account, long characterId, String ip) {
    try (Connection ignored = db.open()) {
      return FairPlayBanStore.isBanned(db, account, characterId, ip);
    } catch (Exception ex) {
      log.warn(
          "[L074][GM] Fail-closed on DB error during ban check account='{}' charId={}: {}",
          account,
          characterId,
          ex.getMessage());
      return true;
    }
  }

  private static boolean matchesAsciiReservedTitle(String core) {
    for (String reserved : RESERVED_ASCII_TITLES) {
      if (core.startsWith(reserved) && isAsciiTitleBoundary(core, reserved.length())) {
        return true;
      }
    }
    return false;
  }

  private static boolean isAsciiTitleBoundary(String core, int nextIdx) {
    if (nextIdx >= core.length()) {
      return true;
    }
    int nextCp = core.codePointAt(nextIdx);
    return nextCp < 'a' || nextCp > 'z';
  }

  private static boolean matchesCjkReservedTitle(String core) {
    for (String reserved : RESERVED_CJK_TITLES) {
      if (core.startsWith(reserved)) {
        return true;
      }
    }
    return false;
  }

  private static String stripLeadingNonLetterOrDigit(String text) {
    int start = 0;
    while (start < text.length()) {
      int cp = text.codePointAt(start);
      if (Character.isLetterOrDigit(cp)) {
        break;
      }
      start += Character.charCount(cp);
    }
    return text.substring(start);
  }

  private static String stripDisallowedCodePoints(String rawName) {
    if (rawName == null || rawName.isEmpty()) {
      return "";
    }
    StringBuilder out = new StringBuilder(rawName.length());
    for (int i = 0; i < rawName.length(); ) {
      int cp = rawName.codePointAt(i);
      i += Character.charCount(cp);
      if (!isDisallowedCodePoint(cp)) {
        out.appendCodePoint(cp);
      }
    }
    return out.toString();
  }

  private static boolean isDisallowedCodePoint(int cp) {
    return Character.isISOControl(cp)
        || Character.getType(cp) == Character.FORMAT
        || Character.getType(cp) == Character.SURROGATE
        || cp == 0x2028
        || cp == 0x2029;
  }

  private static String escapeMarkup(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private static String fallbackName(int charId) {
    return "Player#" + charId;
  }

  private static String safeTrim(String value) {
    return value == null ? "" : value.trim();
  }

  private static String resolveEffectiveIp(Session session, String remoteIp) {
    String explicit = safeTrim(remoteIp);
    if (!explicit.isEmpty()) {
      return explicit;
    }
    if (session.channel() == null) {
      return "";
    }
    if (session.channel().remoteAddress() instanceof InetSocketAddress isa
        && isa.getAddress() != null) {
      return isa.getAddress().getHostAddress();
    }
    return "";
  }
}

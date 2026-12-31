/* 【模块职责】处理聊天下边界的文本长度、敏感词与按账号合并的单频道/跨频道限频规则。
 * 【上游入口与下游输出】普通聊天、斜杠元命令与私有攻略复用同一文本与频控策略；不改接收人或持久化状态。
 * 【线程模型与不变量】限频按会话管理器与规范化账号记账，受静态同步锁保护并按访问序 LRU 驱逐防占满拒服。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持代码点上限、单频道与跨频道窗口及单调时钟语义，避免把控制信息当聊天内容。
 */
package org.jfzr.economy;

import static org.jfzr.economy.ChatSync.*;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.regex.Pattern;
import org.jfzr.util.TextSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class ChatMessagePolicy {
  private static final Logger log = LoggerFactory.getLogger(ChatMessagePolicy.class);
  private static final int MAX_ACCOUNT_BUCKETS = 4096;
  private static final Set<String> ALLOWED_MEGAPHONE_DESIGNS = Set.of("", "standard");
  static final int MAX_UTF8_BYTES = 480;
  static final int MAX_SENDER_NAME_CODE_POINTS = 32;
  static final int MAX_SENDER_NAME_UTF8_BYTES = 128;
  private static final int MAX_SENDER_NAME_RAW_LENGTH = 256;
  private static final Set<String> RESERVED_SENDER_TITLES =
      Set.of("system", "guide", "perf", "room", "gm", "admin", "notice");
  private static final String DECORATIVE_PREFIX_CHARS =
      " \t[]【】()（）{}<>《》「」『』〈〉［］:：-_—·•*|/!！";
  private static final long NORMAL_WINDOW = Duration.ofSeconds(5).toNanos();
  private static final long MEGAPHONE_WINDOW = Duration.ofSeconds(10).toNanos();
  private static final long MEGAPHONE_REJECT_WINDOW = Duration.ofSeconds(5).toNanos();
  private static final int MEGAPHONE_REJECT_LIMIT = 3;
  private static final long CROSS_CHANNEL_WINDOW = NORMAL_WINDOW;
  private static final int CROSS_CHANNEL_LIMIT = 8;

  private static final class AccountQuota {
    private final EnumMap<Channel, ArrayDeque<Long>> byChannel = new EnumMap<>(Channel.class);
    private final ArrayDeque<Long> allChannels = new ArrayDeque<>();
    private final ArrayDeque<Long> megaphoneRejects = new ArrayDeque<>();

    boolean tryAcquire(Channel channel, long now) {
      prune(allChannels, now, CROSS_CHANNEL_WINDOW);
      var deque = byChannel.computeIfAbsent(channel, k -> new ArrayDeque<>());
      prune(deque, now, windowFor(channel));
      if (allChannels.size() >= CROSS_CHANNEL_LIMIT || deque.size() >= limitFor(channel)) {
        return false;
      }
      allChannels.addLast(now);
      deque.addLast(now);
      return true;
    }

    boolean tryReserveMegaphone(long now) {
      prune(allChannels, now, CROSS_CHANNEL_WINDOW);
      var deque = byChannel.computeIfAbsent(Channel.MEGAPHONE, k -> new ArrayDeque<>());
      prune(deque, now, MEGAPHONE_WINDOW);
      prune(megaphoneRejects, now, MEGAPHONE_REJECT_WINDOW);
      if (allChannels.size() >= CROSS_CHANNEL_LIMIT
          || deque.size() >= limitFor(Channel.MEGAPHONE)
          || megaphoneRejects.size() >= MEGAPHONE_REJECT_LIMIT) {
        return false;
      }
      allChannels.addLast(now);
      deque.addLast(now);
      return true;
    }

    void releaseMegaphoneReject(long reservedStamp, long now) {
      prune(allChannels, now, CROSS_CHANNEL_WINDOW);
      allChannels.removeFirstOccurrence(reservedStamp);
      var deque = byChannel.get(Channel.MEGAPHONE);
      if (deque != null) {
        prune(deque, now, MEGAPHONE_WINDOW);
        deque.removeFirstOccurrence(reservedStamp);
      }
      prune(megaphoneRejects, now, MEGAPHONE_REJECT_WINDOW);
      megaphoneRejects.addLast(now);
    }

    boolean isExpired(long now) {
      if (!allChannels.isEmpty() && now - allChannels.peekLast() < CROSS_CHANNEL_WINDOW) {
        return false;
      }
      if (!megaphoneRejects.isEmpty() && now - megaphoneRejects.peekLast() < MEGAPHONE_REJECT_WINDOW) {
        return false;
      }
      for (var entry : byChannel.entrySet()) {
        var deque = entry.getValue();
        if (!deque.isEmpty() && now - deque.peekLast() < windowFor(entry.getKey())) {
          return false;
        }
      }
      return true;
    }

    private static void prune(ArrayDeque<Long> deque, long now, long window) {
      while (!deque.isEmpty() && now - deque.peekFirst() >= window) {
        deque.removeFirst();
      }
    }
  }

  private static final Map<Object, LinkedHashMap<String, AccountQuota>> BUCKETS =
      new WeakHashMap<>();
  private static volatile List<Pattern> profanityPatterns =
      compileProfanity(List.of("spamword", "cheatgold", "hacktool"));

  static void setProfanityTerms(Set<String> terms) {
    profanityPatterns = terms == null ? List.of() : compileProfanity(terms);
  }

  private static List<Pattern> compileProfanity(Collection<String> terms) {
    Set<String> unique = new LinkedHashSet<>();
    for (String term : terms) {
      if (term != null && !term.isBlank()) {
        unique.add(term.strip());
      }
    }
    List<Pattern> compiled = new ArrayList<>(unique.size());
    for (String cleaned : unique) {
      compiled.add(
          Pattern.compile(
              Pattern.quote(cleaned), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
    }
    return List.copyOf(compiled);
  }

  static String plain(String text) {
    if (text == null || text.length() > MAX_RAW_LENGTH) {
      throw new IllegalArgumentException("Chat is too long");
    }
    String value = text.strip();
    if (value.isEmpty()) {
      throw new IllegalArgumentException("Invalid chat text");
    }
    TextSanitizer.validateText(value, MAX_CODE_POINTS, MAX_UTF8_BYTES);
    String escaped = escapeMarkup(maskProfanity(value));
    if (escaped.length() > MAX_RAW_LENGTH) {
      throw new IllegalArgumentException("Chat is too long");
    }
    if (TextSanitizer.utf8Length(escaped) > MAX_UTF8_BYTES) {
      throw new IllegalArgumentException("Chat exceeds UTF-8 byte limit");
    }
    return escaped;
  }

  static String plainDesignType(String designType) {
    if (designType == null) {
      return "";
    }
    if (designType.length() > MAX_RAW_LENGTH) {
      throw new IllegalArgumentException("Design type is too long");
    }
    if (TextSanitizer.hasDisallowedCodePoint(designType)) {
      throw new IllegalArgumentException("Invalid design type");
    }
    String normalized = designType.strip().toLowerCase(Locale.ROOT);
    if (!ALLOWED_MEGAPHONE_DESIGNS.contains(normalized)) {
      throw new IllegalArgumentException("Unsupported megaphone design type");
    }
    return normalized;
  }

  static String sanitizeSenderName(String rawName, int characterId) {
    boolean rawTruncated = rawName != null && rawName.length() > MAX_SENDER_NAME_RAW_LENGTH;
    String stripped = stripDisallowedCodePoints(rawName).strip();
    if (stripped.isEmpty()) {
      return fallbackSenderName(characterId);
    }
    boolean reserved = isReservedSenderTitle(stripped);
    String prefix = reserved ? "Player:" : "";
    String bounded = escapeWithinLimits(prefix, stripped);
    if (bounded.isEmpty()) {
      return fallbackSenderName(characterId);
    }
    if (reserved) {
      log.warn(
          "[Chat] Reserved sender title isolated (characterId={}, sanitized={})",
          characterId,
          bounded);
      return bounded;
    }
    boolean truncated =
        rawTruncated || stripped.codePointCount(0, stripped.length()) > MAX_SENDER_NAME_CODE_POINTS;
    if (truncated || !bounded.equals(rawName)) {
      log.warn(
          "[Chat] Sender name sanitized (characterId={}, truncated={}, sanitized={})",
          characterId,
          truncated,
          bounded);
    }
    return bounded;
  }

  private static String fallbackSenderName(int characterId) {
    String fallback = "Player#" + characterId;
    log.warn(
        "[Chat] Sender name empty after sanitization; fallback applied (characterId={}, fallback={})",
        characterId,
        fallback);
    return fallback;
  }

  private static String stripDisallowedCodePoints(String rawName) {
    if (rawName == null || rawName.isEmpty()) {
      return "";
    }
    int limit = Math.min(rawName.length(), MAX_SENDER_NAME_RAW_LENGTH);
    if (limit < rawName.length() && Character.isHighSurrogate(rawName.charAt(limit - 1))) {
      limit--;
    }
    StringBuilder out = new StringBuilder(Math.min(limit, MAX_SENDER_NAME_CODE_POINTS * 2));
    for (int i = 0; i < limit; ) {
      int cp = rawName.codePointAt(i);
      i += Character.charCount(cp);
      if (!TextSanitizer.isDisallowedCodePoint(cp)) {
        out.appendCodePoint(cp);
      }
    }
    return out.toString();
  }

  private static String escapeWithinLimits(String prefix, String value) {
    StringBuilder out = new StringBuilder(MAX_SENDER_NAME_CODE_POINTS * 2);
    out.append(prefix);
    int codePoints = prefix.codePointCount(0, prefix.length());
    int utf8Bytes = TextSanitizer.utf8Length(prefix);
    for (int i = 0; i < value.length(); ) {
      int cp = value.codePointAt(i);
      i += Character.charCount(cp);
      String piece = escapeCodePoint(cp);
      int pieceCp = piece.codePointCount(0, piece.length());
      int pieceBytes = TextSanitizer.utf8Length(piece);
      if (codePoints + pieceCp > MAX_SENDER_NAME_CODE_POINTS
          || utf8Bytes + pieceBytes > MAX_SENDER_NAME_UTF8_BYTES) {
        break;
      }
      out.append(piece);
      codePoints += pieceCp;
      utf8Bytes += pieceBytes;
    }
    return out.toString().strip();
  }

  private static String escapeCodePoint(int cp) {
    if (cp == '&') {
      return "&amp;";
    }
    if (cp == '<') {
      return "&lt;";
    }
    if (cp == '>') {
      return "&gt;";
    }
    return new String(Character.toChars(cp));
  }

  private static boolean isReservedSenderTitle(String value) {
    String folded = value.toLowerCase(Locale.ROOT);
    int start = 0;
    while (start < folded.length() && DECORATIVE_PREFIX_CHARS.indexOf(folded.charAt(start)) >= 0) {
      start++;
    }
    String core = folded.substring(start);
    for (String reserved : RESERVED_SENDER_TITLES) {
      if (core.startsWith(reserved)) {
        int nextIdx = reserved.length();
        if (nextIdx == core.length()) {
          return true;
        }
        char next = core.charAt(nextIdx);
        if (next < 'a' || next > 'z') {
          return true;
        }
      }
    }
    return false;
  }

  static String escapeMarkup(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private static String maskProfanity(String value) {
    String result = value;
    for (Pattern pattern : profanityPatterns) {
      result = pattern.matcher(result).replaceAll("***");
    }
    return result;
  }

  private static long windowFor(Channel channel) {
    return channel == Channel.MEGAPHONE ? MEGAPHONE_WINDOW : NORMAL_WINDOW;
  }

  private static int limitFor(Channel channel) {
    if (channel == Channel.MEGAPHONE) {
      return 2;
    }
    if (channel == Channel.WHISPER) {
      return 6;
    }
    return 4;
  }

  private static String normalizeAccount(String account) {
    if (account == null) {
      return "";
    }
    return account.strip().toLowerCase(Locale.ROOT);
  }

  private static void evictIfFull(LinkedHashMap<String, AccountQuota> map, long now) {
    if (map.size() < MAX_ACCOUNT_BUCKETS) {
      return;
    }
    map.entrySet().removeIf(e -> e.getValue().isExpired(now));
    if (map.size() < MAX_ACCOUNT_BUCKETS) {
      return;
    }
    var oldest = map.entrySet().iterator();
    if (oldest.hasNext()) {
      oldest.next();
      oldest.remove();
    }
  }

  private static AccountQuota getOrCreateQuota(Object ownerKey, String accountKey, long now) {
    var map = BUCKETS.computeIfAbsent(ownerKey, k -> new LinkedHashMap<>(64, 0.75f, true));
    var quota = map.get(accountKey);
    if (quota == null) {
      evictIfFull(map, now);
      quota = new AccountQuota();
      map.put(accountKey, quota);
    }
    return quota;
  }

  static synchronized boolean allow(Object ownerKey, String account, Channel channel, long now) {
    String accountKey = normalizeAccount(account);
    if (accountKey.isEmpty()) {
      return false;
    }
    return getOrCreateQuota(ownerKey, accountKey, now).tryAcquire(channel, now);
  }

  static synchronized boolean tryReserveMegaphone(Object ownerKey, String account, long now) {
    String accountKey = normalizeAccount(account);
    if (accountKey.isEmpty()) {
      return false;
    }
    return getOrCreateQuota(ownerKey, accountKey, now).tryReserveMegaphone(now);
  }

  static synchronized void releaseMegaphoneReject(
      Object ownerKey, String account, long reservedStamp, long now) {
    String accountKey = normalizeAccount(account);
    if (accountKey.isEmpty()) {
      return;
    }
    getOrCreateQuota(ownerKey, accountKey, now).releaseMegaphoneReject(reservedStamp, now);
  }

  private ChatMessagePolicy() {}
}

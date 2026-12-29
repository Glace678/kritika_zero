/* 【模块职责】处理聊天下边界的文本长度、敏感词与原频道限频规则。
 * 【上游入口与下游输出】普通聊天和私有服务命令复用同一文本策略；不改接收人或持久化状态。
 * 【线程模型与不变量】限频按会话集合和当前角色分别记账；敏感词变更仍通过公开入口。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持代码点上限、频道窗口和默认词，避免把控制信息当聊天内容。
 */
package org.jfzr.economy;

import static org.jfzr.economy.ChatSync.*;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.regex.Pattern;

final class ChatMessagePolicy {
  private static final int MAX_BUCKETS = 512;
  private static final int MAX_DESIGN_CODE_POINTS = 32;
  private static final long NORMAL_WINDOW = Duration.ofSeconds(5).toNanos();
  private static final long MEGAPHONE_WINDOW = Duration.ofSeconds(10).toNanos();

  private record BucketKey(int characterId, Channel channel) {}

  private static final Map<Object, Map<BucketKey, ArrayDeque<Long>>> BUCKETS =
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
    int n = value.codePointCount(0, value.length());
    if (n == 0 || n > MAX_CODE_POINTS || hasControlOrFormat(value)) {
      throw new IllegalArgumentException("Invalid chat text");
    }
    return escapeMarkup(maskProfanity(value));
  }

  static String plainDesignType(String designType) {
    if (designType == null) {
      return "";
    }
    if (designType.length() > MAX_RAW_LENGTH) {
      throw new IllegalArgumentException("Design type is too long");
    }
    if (hasControlOrFormat(designType)) {
      throw new IllegalArgumentException("Invalid design type");
    }
    String value = designType.strip();
    if (value.isEmpty()) {
      return "";
    }
    if (value.codePointCount(0, value.length()) > MAX_DESIGN_CODE_POINTS) {
      int endIndex = value.offsetByCodePoints(0, MAX_DESIGN_CODE_POINTS);
      value = value.substring(0, endIndex);
    }
    return escapeMarkup(value);
  }

  static String escapeMarkup(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private static boolean hasControlOrFormat(String value) {
    return value
        .codePoints()
        .anyMatch(
            c ->
                Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT
                    || Character.getType(c) == Character.SURROGATE
                    || c == 0x2028
                    || c == 0x2029);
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

  static synchronized boolean canAllow(Object ownerKey, int role, Channel channel, long now) {
    var map = BUCKETS.get(ownerKey);
    if (map == null) {
      return true;
    }
    var deque = map.get(new BucketKey(role, channel));
    if (deque == null) {
      if (map.size() >= MAX_BUCKETS) {
        evictExpired(map, now);
      }
      return map.size() < MAX_BUCKETS;
    }
    trimExpired(deque, windowFor(channel), now);
    return deque.size() < limitFor(channel);
  }

  static synchronized void record(Object ownerKey, int role, Channel channel, long now) {
    var map = BUCKETS.computeIfAbsent(ownerKey, k -> new HashMap<>());
    var key = new BucketKey(role, channel);
    var deque = map.get(key);
    if (deque == null) {
      if (map.size() >= MAX_BUCKETS) {
        evictExpired(map, now);
      }
      if (map.size() >= MAX_BUCKETS) {
        return;
      }
      deque = new ArrayDeque<>();
      map.put(key, deque);
    }
    trimExpired(deque, windowFor(channel), now);
    deque.addLast(now);
  }

  static synchronized boolean allow(Object ownerKey, int role, Channel channel, long now) {
    if (!canAllow(ownerKey, role, channel, now)) {
      return false;
    }
    record(ownerKey, role, channel, now);
    return true;
  }

  private static void evictExpired(Map<BucketKey, ArrayDeque<Long>> map, long now) {
    map.entrySet()
        .removeIf(
            e -> e.getValue().isEmpty() || now - e.getValue().peekLast() >= windowFor(e.getKey().channel()));
  }

  private static void trimExpired(ArrayDeque<Long> deque, long window, long now) {
    while (!deque.isEmpty() && now - deque.peekFirst() >= window) {
      deque.removeFirst();
    }
  }

  private ChatMessagePolicy() {}
}

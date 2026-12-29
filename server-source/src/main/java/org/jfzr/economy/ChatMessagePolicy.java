/* 【模块职责】处理聊天下边界的文本长度、敏感词与按账号合并的单频道/跨频道限频规则。
 * 【上游入口与下游输出】普通聊天、斜杠元命令与私有攻略复用同一文本与频控策略；不改接收人或持久化状态。
 * 【线程模型与不变量】限频按会话管理器与规范化账号记账，受静态同步锁保护并按访问序 LRU 驱逐防占满拒服。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持代码点上限、单频道与跨频道窗口及单调时钟语义，避免把控制信息当聊天内容。
 */
package org.jfzr.economy;

import static org.jfzr.economy.ChatSync.*;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

final class ChatMessagePolicy {
  private static final int MAX_ACCOUNT_BUCKETS = 4096;
  private static final long NORMAL_WINDOW = Duration.ofSeconds(5).toNanos();
  private static final long MEGAPHONE_WINDOW = Duration.ofSeconds(10).toNanos();
  private static final long CROSS_CHANNEL_WINDOW = NORMAL_WINDOW;
  private static final int CROSS_CHANNEL_LIMIT = 8;

  private static final class AccountQuota {
    private final EnumMap<Channel, ArrayDeque<Long>> byChannel = new EnumMap<>(Channel.class);
    private final ArrayDeque<Long> allChannels = new ArrayDeque<>();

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

    boolean isExpired(long now) {
      if (!allChannels.isEmpty() && now - allChannels.peekLast() < CROSS_CHANNEL_WINDOW) {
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
  private static final Set<String> PROFANITY = ConcurrentHashMap.newKeySet();
  static {
    PROFANITY.addAll(List.of("spamword", "cheatgold", "hacktool"));
  }

  static void setProfanityTerms(Set<String> terms) {
    PROFANITY.clear();
    if (terms == null) {
      return;
    }
    for (String term : terms) {
      if (term != null && !term.isBlank()) {
        PROFANITY.add(term.strip().toLowerCase(Locale.ROOT));
      }
    }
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
    String filtered = maskProfanity(value);
    return filtered.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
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
    for (String term : PROFANITY) {
      if (term.isEmpty()) {
        continue;
      }
      int idx = result.toLowerCase(Locale.ROOT).indexOf(term);
      while (idx >= 0) {
        result = result.substring(0, idx) + "***" + result.substring(idx + term.length());
        idx = result.toLowerCase(Locale.ROOT).indexOf(term, idx + 3);
      }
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

  static synchronized boolean allow(Object ownerKey, String account, Channel channel, long now) {
    String accountKey = normalizeAccount(account);
    if (accountKey.isEmpty()) {
      return false;
    }
    var map = BUCKETS.computeIfAbsent(ownerKey, k -> new LinkedHashMap<>(64, 0.75f, true));
    var quota = map.get(accountKey);
    if (quota == null) {
      evictIfFull(map, now);
      quota = new AccountQuota();
      map.put(accountKey, quota);
    }
    return quota.tryAcquire(channel, now);
  }

  private ChatMessagePolicy() {}
}

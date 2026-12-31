// 【模块职责】提供 L071 在线角色名 O(1) 大小写无关索引、单发送者离线查找滑动窗限流器与可邀玩家列表裁剪工具。
// 【上游入口与下游输出】供 PartyState.findSessionByName、PartyDirectoryOps.listPlayersForInvite 及会话上下线钩子即插即用接入。
// 【线程模型与不变量】基于 ConcurrentHashMap 与每发送者同步滑动窗实现线程安全；失活会话在查询时惰性清理且不触达数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改编码字节估算须与 PartyModels.encodePlayerListForInviteResult 帧格式保持一致，并通过 PartyRaidDungeonFuzzTest 验证。

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.ToIntFunction;
import org.jfzr.party.PartyModels;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** L071 在线角色名索引、离线查找限流与可邀列表帧字节上限防线胶囊。 */
public final class L071_PartyLookupThrottleGuard {
  public static final int DEFAULT_MAX_OFFLINE_LOOKUPS = 10;
  public static final long DEFAULT_WINDOW_MS = 10_000L;
  public static final int DEFAULT_MAX_INVITE_CANDIDATES = 50;
  public static final int DEFAULT_MAX_LIST_FRAME_BYTES = PartyModels.MAX_LIST_FRAME_BYTES;
  public static final int INVITE_LIST_FRAME_HEADER_BYTES = 8;
  public static final int CODE_OK = 0;
  public static final int CODE_TARGET_OFFLINE = 2;
  public static final int CODE_LOOKUP_THROTTLED = 429;
  public static final String REASON_OK = "OK";
  public static final String REASON_TARGET_OFFLINE = "TARGET_OFFLINE";
  public static final String REASON_LOOKUP_THROTTLED = "LOOKUP_RATE_LIMITED";

  private static final int INVITE_ENTRY_FIXED_BYTES = 12;
  private static final int GENERIC_ENTRY_OVERHEAD_BYTES = 16;

  public enum LookupStatus {
    FOUND,
    OFFLINE,
    RATE_LIMITED
  }

  public record LookupResult(
      LookupStatus status, Session session, int statusCode, String reason) {
    public boolean found() {
      return status == LookupStatus.FOUND && session != null;
    }

    public boolean throttled() {
      return status == LookupStatus.RATE_LIMITED;
    }
  }

  private final ConcurrentHashMap<String, Session> nameIndex = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Session, String> sessionToKey = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Deque<Long>> offlineLookupWindows =
      new ConcurrentHashMap<>();
  private final int maxOfflineLookupsPerWindow;
  private final long windowMs;
  private final LongSupplier clockMs;

  public L071_PartyLookupThrottleGuard() {
    this(DEFAULT_MAX_OFFLINE_LOOKUPS, DEFAULT_WINDOW_MS, System::currentTimeMillis);
  }

  public L071_PartyLookupThrottleGuard(
      int maxOfflineLookupsPerWindow, long windowMs, LongSupplier clockMs) {
    if (maxOfflineLookupsPerWindow <= 0) {
      throw new IllegalArgumentException("maxOfflineLookupsPerWindow must be positive");
    }
    if (windowMs <= 0L) {
      throw new IllegalArgumentException("windowMs must be positive");
    }
    this.maxOfflineLookupsPerWindow = maxOfflineLookupsPerWindow;
    this.windowMs = windowMs;
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
  }

  /** 将角色名与活跃游戏会话写入大小写无关索引，自动清理同一会话的旧名映射。 */
  public void register(String characterName, Session session) {
    String key = normalizeName(characterName);
    if (key == null || session == null) {
      return;
    }
    String previousKey = sessionToKey.put(session, key);
    if (previousKey != null && !previousKey.equals(key)) {
      nameIndex.remove(previousKey, session);
    }
    Session replaced = nameIndex.put(key, session);
    if (replaced != null && replaced != session) {
      sessionToKey.remove(replaced, key);
    }
  }

  /** 角色改名或切角时原子更新索引，移除旧名条目并写入新名。 */
  public void rename(Session session, String oldName, String newName) {
    if (session == null) {
      return;
    }
    String oldKey = normalizeName(oldName);
    if (oldKey != null) {
      nameIndex.remove(oldKey, session);
    }
    String newKey = normalizeName(newName);
    if (newKey == null) {
      unregister(session);
      return;
    }
    register(newName, session);
  }

  /** 按角色名移除索引条目。 */
  public void unregister(String characterName) {
    String key = normalizeName(characterName);
    if (key == null) {
      return;
    }
    Session removed = nameIndex.remove(key);
    if (removed != null) {
      sessionToKey.remove(removed, key);
    }
  }

  /** 按角色名与期望会话精确移除索引条目，避免误删已重登的新会话。 */
  public void unregister(String characterName, Session expectedSession) {
    String key = normalizeName(characterName);
    if (key == null || expectedSession == null) {
      return;
    }
    if (nameIndex.remove(key, expectedSession)) {
      sessionToKey.remove(expectedSession, key);
    }
  }

  /** 按会话实例注销索引条目（适用于断线或切角清理）。 */
  public void unregister(Session session) {
    if (session == null) {
      return;
    }
    String key = sessionToKey.remove(session);
    if (key != null) {
      nameIndex.remove(key, session);
    }
  }

  /** O(1) 大小写无关查找在线角色会话；若会话已失活则惰性清理并返回 null。 */
  public Session findByName(String characterName) {
    String key = normalizeName(characterName);
    if (key == null) {
      return null;
    }
    Session session = nameIndex.get(key);
    if (session == null) {
      return null;
    }
    if (!isActiveGameSession(session)) {
      nameIndex.remove(key, session);
      sessionToKey.remove(session, key);
      return null;
    }
    return session;
  }

  /**
   * 组合执行在线 O(1) 查找与单发送者离线查找滑动窗限流。
   * 在线命中不消耗离线配额；离线超限时返回标准 429 冷却状态码而非静默丢包。
   */
  public LookupResult lookupForSender(long senderId, String targetName) {
    Session found = findByName(targetName);
    if (found != null) {
      return new LookupResult(LookupStatus.FOUND, found, CODE_OK, REASON_OK);
    }
    if (!allowOfflineLookup(senderId)) {
      return new LookupResult(
          LookupStatus.RATE_LIMITED, null, CODE_LOOKUP_THROTTLED, REASON_LOOKUP_THROTTLED);
    }
    return new LookupResult(
        LookupStatus.OFFLINE, null, CODE_TARGET_OFFLINE, REASON_TARGET_OFFLINE);
  }

  /** 判断指定发送者当前是否允许执行一次离线目标查找，并记录滑动窗时间戳。 */
  public boolean allowOfflineLookup(long senderId) {
    long nowMs = clockMs.getAsLong();
    Deque<Long> window =
        offlineLookupWindows.computeIfAbsent(senderId, ignored -> new ArrayDeque<>());
    synchronized (window) {
      evictExpired(window, nowMs - windowMs);
      if (window.size() >= maxOfflineLookupsPerWindow) {
        return false;
      }
      window.addLast(nowMs);
      return true;
    }
  }

  /** 清理指定发送者的离线查找限流窗口（断线时可选调用）。 */
  public void clearSenderWindow(long senderId) {
    offlineLookupWindows.remove(senderId);
  }

  /** 当前已注册在线角色索引条目数。 */
  public int indexedSize() {
    return nameIndex.size();
  }

  /**
   * 按最大条目数与最大响应帧字节数裁剪可邀玩家候选列表。
   * 对 PartyModels.MemberSnapshot 按 0xFE29 真实线协议精确累计字节数。
   */
  public static <T> List<T> capCandidates(
      List<T> candidates, int maxItems, int maxFrameBytes) {
    return capCandidates(
        candidates, maxItems, maxFrameBytes, L071_PartyLookupThrottleGuard::estimateCandidateBytes);
  }

  /** 使用自定义条目字节估算器裁剪候选列表，确保总帧字节不超过 maxFrameBytes。 */
  public static <T> List<T> capCandidates(
      List<T> candidates,
      int maxItems,
      int maxFrameBytes,
      ToIntFunction<T> entryByteEstimator) {
    if (candidates == null
        || candidates.isEmpty()
        || maxItems <= 0
        || maxFrameBytes <= INVITE_LIST_FRAME_HEADER_BYTES) {
      return List.of();
    }
    Objects.requireNonNull(entryByteEstimator, "entryByteEstimator");
    int limit = Math.min(candidates.size(), maxItems);
    List<T> capped = new ArrayList<>(limit);
    int usedBytes = INVITE_LIST_FRAME_HEADER_BYTES;
    for (int i = 0; i < candidates.size() && capped.size() < limit; i++) {
      T candidate = candidates.get(i);
      if (candidate == null) {
        continue;
      }
      int entryBytes = Math.max(0, entryByteEstimator.applyAsInt(candidate));
      if (usedBytes + entryBytes > maxFrameBytes) {
        break;
      }
      capped.add(candidate);
      usedBytes += entryBytes;
    }
    return List.copyOf(capped);
  }

  /** 精确计算单条候选玩家在 OP_S2C_PLAYER_LIST_FOR_INVITE_RESULT 中的编码字节数。 */
  public static int estimateCandidateBytes(Object candidate) {
    if (candidate instanceof PartyModels.MemberSnapshot snapshot) {
      return INVITE_ENTRY_FIXED_BYTES
          + estimateWStringBytes(snapshot.name())
          + estimateWStringBytes(snapshot.villageId());
    }
    String text = String.valueOf(candidate);
    return GENERIC_ENTRY_OVERHEAD_BYTES + text.getBytes(StandardCharsets.UTF_8).length;
  }

  private static int estimateWStringBytes(String text) {
    if (text == null || text.isEmpty()) {
      return 4;
    }
    int len = text.length();
    if (len > PartyModels.MAX_WSTRING_CHARS) {
      len = PartyModels.MAX_WSTRING_CHARS;
      if (Character.isHighSurrogate(text.charAt(len - 1))) {
        len--;
      }
    }
    return 4 + (len * 2);
  }

  private static String normalizeName(String name) {
    if (name == null) {
      return null;
    }
    String trimmed = name.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    return trimmed.toLowerCase(Locale.ROOT);
  }

  private static boolean isActiveGameSession(Session session) {
    return session != null
        && session.stage() == Stage.GAME
        && session.characterId() > 0
        && session.channel() != null
        && session.channel().isActive()
        && !session.isRevoked();
  }

  private static void evictExpired(Deque<Long> window, long cutoffMs) {
    while (!window.isEmpty() && window.peekFirst() <= cutoffMs) {
      window.removeFirst();
    }
  }
}

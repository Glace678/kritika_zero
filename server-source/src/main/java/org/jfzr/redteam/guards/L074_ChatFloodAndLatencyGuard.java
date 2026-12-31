/* 【模块职责】提供聊天防洪限流、喇叭宽字符越界前瞻拦截、O(1)在线角色名索引与审计表索引裁剪护栏。
 * 【上游入口与下游输出】供 ChatAudience/ChatSync/ChatHistory 最小接线或独立压测调用；不直接修改存量网络管线与 Database。
 * 【线程模型与不变量】OnlineNameIndex 基于 ConcurrentHashMap 按引用比对删除防顶号误删；拒绝限流桶受私有锁保护并硬限 4096 LRU。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更阈值或索引 SQL 后执行 L074_ChatWhisperChannelFuzzTest 全量验证。
 */
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.economy.ChatSync;
import org.jfzr.session.Session;

/**
 * 零冲突独立交付的 L074 聊天防洪与低延迟护栏胶囊。
 */
public final class L074_ChatFloodAndLatencyGuard {
  public static final int MAX_RAW_WCHAR_COUNT = ChatSync.MAX_RAW_LENGTH;
  public static final long MEGAPHONE_REJECT_WINDOW_MS = 5_000L;
  public static final int MEGAPHONE_REJECT_LIMIT = 3;
  public static final int MAX_ACCOUNT_BUCKETS = 4096;
  public static final String AUDIT_INDEX_NAME = "idx_chat_audit_channel_id";

  private static final String CREATE_AUDIT_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS "
          + AUDIT_INDEX_NAME
          + " ON chat_audit_log(channel, id)";
  private static final String PRUNE_AUDIT_SQL =
      "DELETE FROM chat_audit_log WHERE id <= ("
          + "SELECT id FROM chat_audit_log ORDER BY id DESC LIMIT 1 OFFSET ?)";

  private final OnlineNameIndex onlineNameIndex = new OnlineNameIndex();
  private final Object rejectLock = new Object();
  private final LinkedHashMap<String, ArrayDeque<Long>> rejectBuckets =
      new LinkedHashMap<>(64, 0.75f, true);

  public OnlineNameIndex onlineNameIndex() {
    return this.onlineNameIndex;
  }

  /**
   * 零分配前瞻 0xFE79 (UseMegaphone) 载荷中消息体的 UTF-16LE 宽字符计数（偏移 6..7）。
   * 载荷为空或不足 8 字节时返回 -1。
   */
  public static int peekMegaphoneMessageWCharCount(byte[] body) {
    if (body == null || body.length < 8) {
      return -1;
    }
    return (body[6] & 0xFF) | ((body[7] & 0xFF) << 8);
  }

  /**
   * 在 readWString 分配前拦截非法/超长喇叭（count <= 0 或 count > 480），
   * 并将非法/超长喇叭同样计入 3/5s 拒绝限流桶。
   */
  public ChatSync.Status checkMegaphoneRawBoundsAndThrottle(
      String account, int rawWCharCount, long nowMs) {
    String accountKey = normalizeAccount(account);
    if (accountKey.isEmpty()) {
      return ChatSync.Status.INVALID_SENDER;
    }
    synchronized (this.rejectLock) {
      ArrayDeque<Long> rejects = getOrCreateBucket(accountKey, nowMs);
      pruneExpired(rejects, nowMs);
      if (rejects.size() >= MEGAPHONE_REJECT_LIMIT) {
        return ChatSync.Status.RATE_LIMITED;
      }
      if (rawWCharCount <= 0 || rawWCharCount > MAX_RAW_WCHAR_COUNT) {
        rejects.addLast(nowMs);
        return ChatSync.Status.INVALID_TEXT;
      }
      return ChatSync.Status.OK;
    }
  }

  /**
   * 供外部在其它拒绝分支（如非法文本、非法样式、道具扣减失败）记入同一 3/5s 拒绝限流桶。
   */
  public void recordMegaphoneReject(String account, long nowMs) {
    String accountKey = normalizeAccount(account);
    if (accountKey.isEmpty()) {
      return;
    }
    synchronized (this.rejectLock) {
      ArrayDeque<Long> rejects = getOrCreateBucket(accountKey, nowMs);
      pruneExpired(rejects, nowMs);
      rejects.addLast(nowMs);
    }
  }

  public int bucketCount() {
    synchronized (this.rejectLock) {
      return this.rejectBuckets.size();
    }
  }

  /**
   * 按需创建 chat_audit_log(channel, id) 复合索引，并按最大行数裁剪最旧历史记录。
   * 返回实际裁剪删除的行数；若表尚未创建则返回 0。
   */
  public static int ensureAuditIndexAndPrune(Connection conn, int maxRows) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (maxRows < 0) {
      throw new IllegalArgumentException("maxRows must be >= 0");
    }
    if (!tableExists(conn, "chat_audit_log")) {
      return 0;
    }
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_AUDIT_INDEX_SQL);
    }
    if (maxRows == 0) {
      try (Statement st = conn.createStatement()) {
        return st.executeUpdate("DELETE FROM chat_audit_log");
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(PRUNE_AUDIT_SQL)) {
      ps.setInt(1, maxRows);
      return ps.executeUpdate();
    }
  }

  private ArrayDeque<Long> getOrCreateBucket(String accountKey, long nowMs) {
    ArrayDeque<Long> existing = this.rejectBuckets.get(accountKey);
    if (existing != null) {
      return existing;
    }
    evictIfFull(nowMs);
    ArrayDeque<Long> created = new ArrayDeque<>(MEGAPHONE_REJECT_LIMIT + 1);
    this.rejectBuckets.put(accountKey, created);
    return created;
  }

  private void evictIfFull(long nowMs) {
    if (this.rejectBuckets.size() < MAX_ACCOUNT_BUCKETS) {
      return;
    }
    this.rejectBuckets.entrySet().removeIf(entry -> isBucketExpired(entry.getValue(), nowMs));
    if (this.rejectBuckets.size() < MAX_ACCOUNT_BUCKETS) {
      return;
    }
    Iterator<Map.Entry<String, ArrayDeque<Long>>> it = this.rejectBuckets.entrySet().iterator();
    if (it.hasNext()) {
      it.next();
      it.remove();
    }
  }

  private static boolean isBucketExpired(ArrayDeque<Long> rejects, long nowMs) {
    if (rejects.isEmpty()) {
      return true;
    }
    return nowMs - rejects.peekLast() >= MEGAPHONE_REJECT_WINDOW_MS;
  }

  private static void pruneExpired(ArrayDeque<Long> rejects, long nowMs) {
    while (!rejects.isEmpty() && nowMs - rejects.peekFirst() >= MEGAPHONE_REJECT_WINDOW_MS) {
      rejects.removeFirst();
    }
  }

  private static String normalizeAccount(String account) {
    if (account == null) {
      return "";
    }
    return account.strip().toLowerCase(Locale.ROOT);
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * 基于 ConcurrentHashMap 的 O(1) 在线角色名索引。
   * 删除旧键时严格按 Session 引用比对，防止并发顶号重连时旧会话断线误删新会话。
   */
  public static final class OnlineNameIndex {
    private final ConcurrentHashMap<String, Session> byName = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Session, String> bySession = new ConcurrentHashMap<>();

    public boolean register(String characterName, Session session) {
      String normalized = normalizeName(characterName);
      if (normalized == null || session == null) {
        return false;
      }
      String previousName = this.bySession.put(session, normalized);
      if (previousName != null && !previousName.equals(normalized)) {
        this.byName.remove(previousName, session);
      }
      Session displaced = this.byName.put(normalized, session);
      if (displaced != null && displaced != session) {
        this.bySession.remove(displaced, normalized);
      }
      return true;
    }

    public boolean rename(String oldName, String newName, Session session) {
      String normalizedNew = normalizeName(newName);
      if (normalizedNew == null || session == null) {
        return false;
      }
      String normalizedOld = normalizeName(oldName);
      if (normalizedOld != null && !normalizedOld.equals(normalizedNew)) {
        this.byName.remove(normalizedOld, session);
      }
      return register(normalizedNew, session);
    }

    public boolean unregister(String characterName, Session session) {
      if (session == null) {
        return false;
      }
      String normalized = normalizeName(characterName);
      boolean removed = false;
      if (normalized != null) {
        removed = this.byName.remove(normalized, session);
      }
      String tracked = this.bySession.remove(session);
      if (tracked != null && !tracked.equals(normalized)) {
        removed = this.byName.remove(tracked, session) || removed;
      }
      return removed;
    }

    public boolean unregister(Session session) {
      if (session == null) {
        return false;
      }
      String tracked = this.bySession.remove(session);
      if (tracked == null) {
        return false;
      }
      return this.byName.remove(tracked, session);
    }

    public Session lookup(String targetName) {
      String normalized = normalizeName(targetName);
      if (normalized == null) {
        return null;
      }
      Session session = this.byName.get(normalized);
      if (session == null) {
        return null;
      }
      if (!isSessionLive(session)) {
        this.byName.remove(normalized, session);
        this.bySession.remove(session, normalized);
        return null;
      }
      return session;
    }

    public int size() {
      return this.byName.size();
    }

    public void clear() {
      this.byName.clear();
      this.bySession.clear();
    }

    private static boolean isSessionLive(Session session) {
      if (session.isRevoked()) {
        return false;
      }
      var channel = session.channel();
      return channel == null || channel.isActive();
    }

    private static String normalizeName(String name) {
      if (name == null) {
        return null;
      }
      String stripped = name.strip();
      return stripped.isEmpty() ? null : stripped;
    }
  }
}

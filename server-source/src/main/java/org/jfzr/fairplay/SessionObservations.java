// 【模块职责】保留有限会话观察历史供管理界面读取。
// 【上游入口与下游输出】FairPlayBanStore 记录现有决定的观察，ConsoleData 读取列表与修订号。
// 【线程模型与不变量】同步维护有界数据，不是持久审计或封禁清单。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增展示字段不可引入原始报文或真实身份，核对快照与修订一致。

package org.jfzr.fairplay;

import java.util.*;
import java.security.GeneralSecurityException;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;

/**
 * Session-local telemetry. A bounded, linked history is not a ban list or a permanent audit store.
 */
public final class SessionObservations {
  private static final class History {
    final Deque<Map<String, Object>> rows = new ArrayDeque<>();
    String head = "0".repeat(64);
    long revision;
  }

  private static final Map<Database, History> TABLE = new WeakHashMap<>();

  private SessionObservations() {}

  public static synchronized void add(Database db, FairPlayEnforcementEngine.Decision decision) {
    if (decision.signal().allowedEvent()) {
      return;
    }

    var buffer = TABLE.computeIfAbsent(db, key -> new History());
    var row = new LinkedHashMap<String, Object>();
    row.put("id", buffer.revision + 1);
    row.put("at", decision.at());
    row.put("owner", decision.owner());
    row.put("category", decision.signal().kind());
    row.put("observed", decision.signal().observed());
    row.put("allowance", decision.signal().allowed());
    row.put("verdict", decision.grade());
    row.put("score", decision.score());
    row.put("previous", buffer.head);
    try {
      buffer.head = AdminSupport.sha(AdminSupport.json(row));
    } catch (GeneralSecurityException generalSecurityException) {
      throw new IllegalStateException("SHA-256 unavailable", generalSecurityException);
    }
    row.put("digest", buffer.head);
    if (buffer.rows.size() >= 100) {
      buffer.rows.removeLast();
    }

    buffer.rows.addFirst(Collections.unmodifiableMap(row));
    buffer.revision++;
  }

  public static synchronized List<Map<String, Object>> list(Database db) {
    var found = TABLE.get(db);
    return found == null ? List.of() : List.copyOf(found.rows);
  }

  public static synchronized long revision(Database db) {
    var found = TABLE.get(db);
    return found == null ? 0 : found.revision;
  }
}

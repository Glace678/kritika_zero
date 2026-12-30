// 【模块职责】管理本机在线会话登记、阶段视图及场景序号。
// 【上游入口与下游输出】连接和业务入口登记会话，查询按会话或阶段返回结果。
// 【线程模型与不变量】序号分配保持线程安全；增删应和通道生命周期相符。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整索引后验证正常多会话登记、分流和删除。
package org.jfzr.session;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SessionManager {
  private static final Logger log = LoggerFactory.getLogger(SessionManager.class);
  private final Map<String, Session> sessions = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Session> activeGameByAccount = new ConcurrentHashMap<>();
  private final AtomicLong sequence = new AtomicLong();

  private final int maxSceneSerial;
  private int nextSceneSerial = 1;

  public SessionManager() {
    this(499_999);
  }

  public static String accountKey(String account) {
    if (account == null) {
      return "";
    }
    return account.trim().toLowerCase(Locale.ROOT);
  }

  SessionManager(int maxSceneSerial) {
    if (maxSceneSerial < 1 || maxSceneSerial >= 500_000) {
      throw new IllegalArgumentException("invalid scene serial limit");
    }

    this.maxSceneSerial = maxSceneSerial;
  }

  /** A serial belongs to this server and stays stable throughout its active character selection. */
  public synchronized int sceneSerial(Session owner) {
    int assigned = owner.playerSerial();
    if (assigned != 0) {
      return assigned;
    }

    var live = new java.util.HashSet<Integer>();
    for (Session session : sessions.values()) {
      int serial = session.playerSerial();
      if (serial > 0) {
        live.add(serial);
      }
    }
    for (int tries = 0; tries < maxSceneSerial; tries++) {
      int candidate = nextSceneSerial;
      nextSceneSerial = candidate == maxSceneSerial ? 1 : candidate + 1;
      if (!live.contains(candidate)) {
        owner.playerSerial(candidate);
        return candidate;
      }
    }
    throw new IllegalStateException("Player scene serial namespace in use");
  }

  public String nextId() {
    return Long.toHexString(this.sequence.incrementAndGet());
  }

  public void add(Session clientSession) {
    this.sessions.put(clientSession.id(), clientSession);
    log.info(
        "\u8fde\u63a5\u5efa\u7acb {} (\u5f53\u524d {} \u6761)",
        clientSession,
        this.sessions.size());
  }

  public Session claimAccountOwnership(Session incoming) {
    if (incoming == null || incoming.isRevoked() || incoming.stage() != Stage.GAME) {
      return null;
    }
    String key = accountKey(incoming.account());
    if (key.isEmpty()) {
      return null;
    }
    Session previous = this.activeGameByAccount.put(key, incoming);
    return previous != null && previous != incoming ? previous : null;
  }

  public Session activeAccountOwner(String account) {
    String key = accountKey(account);
    if (key.isEmpty()) {
      return null;
    }
    return this.activeGameByAccount.get(key);
  }

  public boolean isActiveAccountOwner(Session session) {
    if (session == null) {
      return false;
    }
    String key = accountKey(session.account());
    if (key.isEmpty()) {
      return false;
    }
    return this.activeGameByAccount.get(key) == session;
  }

  public boolean releaseAccountOwnership(Session closing) {
    if (closing == null) {
      return false;
    }
    String key = accountKey(closing.account());
    if (key.isEmpty()) {
      return false;
    }
    return this.activeGameByAccount.remove(key, closing);
  }

  public void remove(Session clientSession) {
    this.sessions.remove(clientSession.id());
    String key = accountKey(clientSession.account());
    if (!key.isEmpty()) {
      this.activeGameByAccount.remove(key, clientSession);
    }
    log.info(
        "\u8fde\u63a5\u5173\u95ed {} {} (\u5269\u4f59 {} \u6761)",
        new Object[] {clientSession, clientSession.stats(), this.sessions.size()});
  }

  public Session get(String getKey) {
    return this.sessions.get(getKey);
  }

  public Collection<Session> all() {
    return List.copyOf(this.sessions.values());
  }

  public List<Session> byStage(Stage stage) {
    return this.sessions.values().stream()
        .filter(clientSession -> clientSession.stage() == stage)
        .toList();
  }

  public int size() {
    return this.sessions.size();
  }
}

// 【模块职责】管理本机在线会话登记、阶段视图及场景序号。
// 【上游入口与下游输出】连接和业务入口登记会话，查询按会话或阶段返回结果。
// 【线程模型与不变量】序号分配保持线程安全；增删应和通道生命周期相符。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整索引后验证正常多会话登记、分流和删除。
package org.jfzr.session;

import io.netty.channel.Channel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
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

    var live = new HashSet<Integer>();
    for (Session session : sessions.values()) {
      if (!session.isLive()) {
        evictDeadSession(session);
        continue;
      }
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
    if (incoming == null
        || !incoming.isLive()
        || incoming.stage() != Stage.GAME
        || incoming.account().isBlank()) {
      return null;
    }
    Session previous = this.activeGameByAccount.put(incoming.account(), incoming);
    return previous != null && previous != incoming ? previous : null;
  }

  public Session activeAccountOwner(String account) {
    if (account == null || account.isBlank()) {
      return null;
    }
    Session owner = this.activeGameByAccount.get(account);
    if (owner == null) {
      return null;
    }
    if (!owner.isLive()) {
      boolean removed = this.activeGameByAccount.remove(account, owner);
      this.sessions.remove(owner.id(), owner);
      if (removed) {
        return null;
      }
      Session current = this.activeGameByAccount.get(account);
      return current != null && current.isLive() ? current : null;
    }
    return owner;
  }

  public boolean isActiveAccountOwner(Session session) {
    if (session == null || session.account().isBlank()) {
      return false;
    }
    Session owner = this.activeGameByAccount.get(session.account());
    if (owner == null) {
      return false;
    }
    if (!owner.isLive()) {
      this.activeGameByAccount.remove(session.account(), owner);
      this.sessions.remove(owner.id(), owner);
      return false;
    }
    return owner == session;
  }

  public boolean releaseAccountOwnership(Session closing) {
    if (closing == null || closing.account().isBlank()) {
      return false;
    }
    return this.activeGameByAccount.remove(closing.account(), closing);
  }

  public void remove(Session clientSession) {
    if (clientSession == null) {
      return;
    }
    this.sessions.remove(clientSession.id(), clientSession);
    if (!clientSession.account().isBlank()) {
      this.activeGameByAccount.remove(clientSession.account(), clientSession);
    }
    log.info(
        "\u8fde\u63a5\u5173\u95ed {} {} (\u5269\u4f59 {} \u6761)",
        new Object[] {clientSession, clientSession.stats(), this.sessions.size()});
  }

  public Session get(String getKey) {
    return this.sessions.get(getKey);
  }

  public Collection<Session> all() {
    List<Session> live = new ArrayList<>();
    for (Session clientSession : this.sessions.values()) {
      if (!clientSession.isLive()) {
        evictDeadSession(clientSession);
        continue;
      }
      live.add(clientSession);
    }
    return List.copyOf(live);
  }

  public List<Session> byStage(Stage stage) {
    List<Session> live = new ArrayList<>();
    for (Session clientSession : this.sessions.values()) {
      if (!clientSession.isLive()) {
        evictDeadSession(clientSession);
        continue;
      }
      if (clientSession.stage() == stage) {
        live.add(clientSession);
      }
    }
    return List.copyOf(live);
  }

  public List<Session> reapInactive(Duration maxIdle) {
    long maxIdleNanos = toMaxIdleNanos(maxIdle);
    List<Session> reaped = new ArrayList<>();
    for (Session session : List.copyOf(this.sessions.values())) {
      if (!session.isLive() || session.idleNanos() >= maxIdleNanos) {
        if (reapSession(session)) {
          reaped.add(session);
        }
      }
    }
    pruneDeadAccountOwners();
    if (!reaped.isEmpty()) {
      log.info(
          "\u56de\u6536\u50f5\u5c38/\u8d85\u65f6\u4f1a\u8bdd {} \u6761 (\u5269\u4f59 {} \u6761)",
          reaped.size(),
          this.sessions.size());
    }
    return List.copyOf(reaped);
  }

  public int size() {
    return this.sessions.size();
  }

  private void evictDeadSession(Session dead) {
    this.sessions.remove(dead.id(), dead);
    if (!dead.account().isBlank()) {
      this.activeGameByAccount.remove(dead.account(), dead);
    }
  }

  private boolean reapSession(Session session) {
    if (!this.sessions.remove(session.id(), session)) {
      return false;
    }
    session.revoke();
    releaseAccountOwnership(session);
    session.leaveStageRoom();
    Channel channel = session.channel();
    if (channel != null && channel.isOpen()) {
      channel.close();
    }
    return true;
  }

  private void pruneDeadAccountOwners() {
    for (Map.Entry<String, Session> entry : this.activeGameByAccount.entrySet()) {
      Session owner = entry.getValue();
      if (!owner.isLive()) {
        this.activeGameByAccount.remove(entry.getKey(), owner);
      }
    }
  }

  private static long toMaxIdleNanos(Duration maxIdle) {
    if (maxIdle == null || maxIdle.isNegative()) {
      throw new IllegalArgumentException("maxIdle must be non-negative");
    }
    if (maxIdle.getSeconds() > Long.MAX_VALUE / 1_000_000_000L) {
      return Long.MAX_VALUE;
    }
    try {
      return maxIdle.toNanos();
    } catch (ArithmeticException overflow) {
      return Long.MAX_VALUE;
    }
  }
}

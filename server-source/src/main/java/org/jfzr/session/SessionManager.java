// 【模块职责】管理本机在线会话登记、阶段视图及场景序号。
// 【上游入口与下游输出】连接和业务入口登记会话，查询按会话或阶段返回结果。
// 【线程模型与不变量】序号分配保持线程安全；增删应和通道生命周期相符。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整索引后验证正常多会话登记、分流和删除。
package org.jfzr.session;

import io.netty.channel.Channel;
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

  static String normalizeAccount(String account) {
    return account == null ? "" : account.trim().toLowerCase(Locale.ROOT);
  }

  private static boolean isChannelClosed(Session session) {
    Channel channel = session.channel();
    return channel != null && !channel.isOpen();
  }

  public Session claimAccountOwnership(Session incoming) {
    if (incoming == null
        || incoming.isRevoked()
        || incoming.stage() != Stage.GAME
        || isChannelClosed(incoming)) {
      return null;
    }
    String key = normalizeAccount(incoming.account());
    if (key.isEmpty()) {
      return null;
    }
    Session[] previousRef = new Session[1];
    Session.OwnershipBinding[] oldBindingRef = new Session.OwnershipBinding[1];
    boolean[] claimedRef = new boolean[1];
    this.activeGameByAccount.compute(
        key,
        (normalizedKey, existing) -> {
          synchronized (incoming.ownershipLock()) {
            if (incoming.isRevoked()
                || isChannelClosed(incoming)
                || !normalizedKey.equals(normalizeAccount(incoming.account()))) {
              return existing;
            }
            previousRef[0] = existing;
            oldBindingRef[0] = incoming.bindOwnership(this, normalizedKey);
            claimedRef[0] = true;
            return incoming;
          }
        });
    if (!claimedRef[0]) {
      return null;
    }
    Session.OwnershipBinding oldBinding = oldBindingRef[0];
    if (oldBinding != null
        && (oldBinding.manager() != this || !oldBinding.accountKey().equals(key))) {
      oldBinding.manager().releaseAccountOwnershipKey(oldBinding.accountKey(), incoming);
    }
    Session previous = previousRef[0];
    if (previous != null && previous != incoming) {
      previous.clearOwnership(this, key);
      return previous;
    }
    return null;
  }

  public Session activeAccountOwner(String account) {
    String key = normalizeAccount(account);
    if (key.isEmpty()) {
      return null;
    }
    Session owner = this.activeGameByAccount.get(key);
    if (owner != null && owner.isRevoked()) {
      this.activeGameByAccount.remove(key, owner);
      return null;
    }
    return owner;
  }

  public boolean isActiveAccountOwner(Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    String key = normalizeAccount(session.account());
    if (key.isEmpty()) {
      return false;
    }
    return this.activeGameByAccount.get(key) == session;
  }

  public boolean releaseAccountOwnership(Session closing) {
    if (closing == null) {
      return false;
    }
    boolean removed = false;
    String boundKey = closing.detachOwnedKey(this);
    if (boundKey != null && !boundKey.isEmpty()) {
      removed = this.activeGameByAccount.remove(boundKey, closing);
    }
    String currentKey = normalizeAccount(closing.account());
    if (!currentKey.isEmpty() && !currentKey.equals(boundKey)) {
      removed = this.activeGameByAccount.remove(currentKey, closing) || removed;
    }
    return removed;
  }

  void releaseAccountOwnershipKey(String normalizedKey, Session session) {
    if (normalizedKey != null && !normalizedKey.isEmpty() && session != null) {
      this.activeGameByAccount.remove(normalizedKey, session);
    }
  }

  public void remove(Session clientSession) {
    if (clientSession == null) {
      return;
    }
    this.sessions.remove(clientSession.id());
    releaseAccountOwnership(clientSession);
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

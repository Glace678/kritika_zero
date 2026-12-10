package org.jfzr.session;

import io.netty.channel.Channel;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lock-free concurrent session table with deterministic disconnect cleanup callbacks.
 */
public final class SessionManager {
  private static final Logger log = LoggerFactory.getLogger(SessionManager.class);

  private final String serviceName;
  private final Map<String, Session> sessions = new ConcurrentHashMap<>();
  private final AtomicLong sequence = new AtomicLong();
  private final CopyOnWriteArrayList<Consumer<Session>> removeHooks = new CopyOnWriteArrayList<>();

  public SessionManager() {
    this("game");
  }

  public SessionManager(String serviceName) {
    this.serviceName = serviceName == null || serviceName.isBlank() ? "game" : serviceName;
  }

  public String nextId() {
    return Long.toHexString(this.sequence.incrementAndGet());
  }

  public void add(Session session) {
    if (session == null) return;
    this.sessions.put(session.id(), session);
    log.info("连接建立 {} (当前 {} 条)", session, this.sessions.size());
  }

  public Session create(Channel channel) {
    long seq = this.sequence.incrementAndGet();
    Session session = new Session(seq, this.serviceName, channel);
    add(session);
    return session;
  }

  public Session register(Channel channel) {
    return create(channel);
  }

  public Session get(String id) {
    return id == null ? null : this.sessions.get(id);
  }

  public Session get(long sessionId) {
    return this.sessions.get(Long.toHexString(sessionId));
  }

  public Session remove(long sessionId) {
    return removeById(Long.toHexString(sessionId));
  }

  public Session remove(Session session) {
    return session == null ? null : removeById(session.id());
  }

  private Session removeById(String id) {
    if (id == null) return null;
    Session removed = this.sessions.remove(id);
    if (removed == null) return null;
    log.info("连接关闭 {} {} (剩余 {} 条)", removed, removed.stats(), this.sessions.size());
    try {
      for (Consumer<Session> hook : this.removeHooks) {
        try {
          hook.accept(removed);
        } catch (RuntimeException ignored) {
        }
      }
    } finally {
      removed.close();
    }
    return removed;
  }

  public void onRemove(Consumer<Session> hook) {
    if (hook != null) {
      this.removeHooks.add(hook);
    }
  }

  public Collection<Session> all() {
    return List.copyOf(this.sessions.values());
  }

  public List<Session> byStage(Stage stage) {
    return this.sessions.values().stream().filter(s -> s.stage() == stage).toList();
  }

  public int size() {
    return this.sessions.size();
  }

  public boolean hasActiveCharacter(long characterId) {
    return findByCharacterId(characterId) != null;
  }

  public Session findByCharacterId(long characterId) {
    if (characterId <= 0L) return null;
    for (Session session : this.sessions.values()) {
      if (session.characterId() == characterId && !session.isClosed()) {
        return session;
      }
    }
    return null;
  }

  public Session findByAccount(String login) {
    if (login == null || login.isEmpty()) return null;
    for (Session session : this.sessions.values()) {
      if (login.equals(session.account()) && !session.isClosed()) {
        return session;
      }
    }
    return null;
  }

  public int totalActiveCacheEntries() {
    int sum = 0;
    for (Session session : this.sessions.values()) {
      sum += session.activeCacheEntries();
    }
    return sum;
  }

  public void closeAll() {
    for (String id : List.copyOf(this.sessions.keySet())) {
      removeById(id);
    }
  }
}

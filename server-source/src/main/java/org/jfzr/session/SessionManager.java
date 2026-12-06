package org.jfzr.session;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SessionManager {
  private static final Logger log = LoggerFactory.getLogger(SessionManager.class);
  private final Map<String, Session> sessions = new ConcurrentHashMap<>();
  private final AtomicLong sequence = new AtomicLong();

  public SessionManager() {
  }

  public String nextId() {
    return Long.toHexString(this.sequence.incrementAndGet());
  }

  public void add(Session var1) {
    this.sessions.put(var1.id(), var1);
    log.info("\u8fde\u63a5\u5efa\u7acb {} (\u5f53\u524d {} \u6761)", var1, this.sessions.size());
  }

  public void remove(Session var1) {
    this.sessions.remove(var1.id());
    log.info("\u8fde\u63a5\u5173\u95ed {} {} (\u5269\u4f59 {} \u6761)", new Object[]{var1, var1.stats(), this.sessions.size()});
  }

  public Session get(String var1) {
    return this.sessions.get(var1);
  }

  public Collection<Session> all() {
    return List.copyOf(this.sessions.values());
  }

  public List<Session> byStage(Stage var1) {
    return this.sessions.values().stream().filter(var1x -> var1x.stage() == var1).toList();
  }

  public int size() {
    return this.sessions.size();
  }
}

package org.jfzr.concurrency;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Deterministic instance-bound lifecycle attachment container replacing static WeakHashMaps.
 * Guarantees zero retained entries after Session.close() or Database.close() even under
 * concurrent registration races.
 */
public final class SessionLifecycleRegistry<O> {
  private final ConcurrentHashMap<Object, Object> attachments = new ConcurrentHashMap<>();
  private final CopyOnWriteArrayList<Consumer<O>> closeCallbacks = new CopyOnWriteArrayList<>();
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final Object lifecycleLock = new Object();

  @SuppressWarnings("unchecked")
  public <T> T getOrCreate(Object key, O owner, Function<O, T> factory) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(factory, "factory");
    Object existing = attachments.get(key);
    if (existing != null) {
      return (T) existing;
    }
    if (closed.get()) {
      return factory.apply(owner);
    }
    T value = (T) attachments.computeIfAbsent(key, ignored -> factory.apply(owner));
    if (closed.get()) {
      Object removed = attachments.remove(key);
      if (removed != null && removed != value) {
        closeIfPossible(removed);
      }
    }
    return value;
  }

  @SuppressWarnings("unchecked")
  public <T> T get(Object key) {
    return key == null ? null : (T) attachments.get(key);
  }

  public void put(Object key, Object value) {
    Objects.requireNonNull(key, "key");
    if (closed.get()) {
      closeIfPossible(value);
      return;
    }
    if (value == null) {
      Object old = attachments.remove(key);
      closeIfPossible(old);
      return;
    }
    synchronized (lifecycleLock) {
      if (closed.get()) {
        closeIfPossible(value);
        return;
      }
      attachments.put(key, value);
    }
  }

  public Object remove(Object key) {
    if (key == null) {
      return null;
    }
    Object removed = attachments.remove(key);
    closeIfPossible(removed);
    return removed;
  }

  public Map<Object, Object> view() {
    return attachments;
  }

  public int size() {
    return attachments.size();
  }

  public boolean isClosed() {
    return closed.get();
  }

  public void onClose(Consumer<O> callback) {
    if (callback == null) {
      return;
    }
    synchronized (lifecycleLock) {
      if (!closed.get()) {
        closeCallbacks.add(callback);
      }
    }
  }

  public boolean close(O owner) {
    List<Consumer<O>> hooks;
    synchronized (lifecycleLock) {
      if (!closed.compareAndSet(false, true)) {
        return false;
      }
      hooks = List.copyOf(closeCallbacks);
      closeCallbacks.clear();
    }
    for (Consumer<O> hook : hooks) {
      try {
        hook.accept(owner);
      } catch (RuntimeException ignored) {
      }
    }
    for (Object key : Set.copyOf(attachments.keySet())) {
      Object val = attachments.remove(key);
      closeIfPossible(val);
    }
    attachments.clear();
    return true;
  }

  private static void closeIfPossible(Object target) {
    if (target instanceof AutoCloseable closeable) {
      try {
        closeable.close();
      } catch (Exception ignored) {
      }
    } else if (target instanceof Map<?, ?> map) {
      try {
        map.clear();
      } catch (UnsupportedOperationException ignored) {
      }
    } else if (target instanceof Set<?> set) {
      try {
        set.clear();
      } catch (UnsupportedOperationException ignored) {
      }
    }
  }
}

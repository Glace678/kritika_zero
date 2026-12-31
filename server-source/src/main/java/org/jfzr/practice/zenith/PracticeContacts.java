/* 【模块职责】仅在主动开启的本机空白 QA 副本，核对已接受的技能片段和实际伤害使用同一对象。
 * 【上游入口与下游输出】施法成功和已发出的己方扣血各记一次；进程结束时才落独立数值表。
 * 【线程模型与不变量】固定槽位无等待；事件线程不做文件写入。序号只指表内行，不记录任何身份或原始包。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不得回调业务、改变冷却或随机数。溢出、缺行、异常均使证据失效。
 */

package org.jfzr.practice.zenith;

import java.io.BufferedWriter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.jfzr.combat.SkillCast.Contact;
import org.jfzr.session.Session;

public final class PracticeContacts {
  private static final int CAPACITY = 2048;
  private static final Journal ACTIVE = initialize();

  private PracticeContacts() {}

  private static Journal initialize() {
    try {
      if (!Boolean.getBoolean("jfzr.qa.practiceContacts")) {
        return null;
      }
      Path work = Path.of("").toAbsolutePath().normalize();
      Path expected = Path.of(System.getenv("P14_ROOT"), "runs", "social");
      if (!work.getParent().equals(expected)
          || !work.getFileName().toString().matches("combat-minute[0-9]{2}")
          || !work.resolve("test-only.properties").toString().equals(System.getProperty("jfzr.config"))
          || !work.equals(work.toRealPath())) {
        return null;
      }
      Path marker = work.resolve("synthetic-observer");
      if (Files.isSymbolicLink(marker)
          || !Files.isRegularFile(marker)
          || Files.size(marker) != 20
          || !Files.readString(marker, StandardCharsets.US_ASCII).equals("private-empty-roster")) {
        return null;
      }
      Journal journal = new Journal(CAPACITY);
      Thread hook = Thread.ofPlatform()
          .name("practice-local-drain")
          .inheritInheritableThreadLocals(false)
          .unstarted(() -> journal.publish(work));
      Runtime.getRuntime().addShutdownHook(hook);
      return journal;
    } catch (IOException | RuntimeException | LinkageError unavailable) {
      // Missing evidence is a failed QA run, never a failed cast.
      return null;
    }
  }

  private static boolean local(SocketAddress address) {
    return address instanceof InetSocketAddress inet
        && inet.getAddress() != null
        && inet.getAddress().isLoopbackAddress();
  }

  private static boolean eligible(Session session) {
    if (session == null || session.channel() == null) {
      return false;
    }
    var channel = session.channel();
    return local(channel.localAddress()) && local(channel.remoteAddress());
  }

  public static void opened(
      Session session, List<Contact> contacts, int level, long now, long until, long cooldown,
      double before, double cost, double after, boolean mapped) {
    if (ACTIVE == null) {
      return;
    }
    try {
      if (eligible(session)) {
        Window window = new Window(now, until, cooldown, level, before, cost, after, mapped, contacts);
        if (!isValidWindow(window)) {
          ACTIVE.incomplete = true;
          return;
        }
        ACTIVE.append(window);
      }
    } catch (RuntimeException | LinkageError unavailable) {
      ACTIVE.incomplete = true;
    }
  }

  public static void delivered(
      Session session, boolean fromPlayer, Contact contact, long now, double damage, double remaining) {
    if (ACTIVE == null || !fromPlayer) {
      return;
    }
    try {
      if (eligible(session)) {
        Hit hit = new Hit(now, contact, damage, remaining);
        if (!isValidHit(hit)) {
          ACTIVE.incomplete = true;
          return;
        }
        ACTIVE.append(hit);
      }
    } catch (RuntimeException | LinkageError unavailable) {
      ACTIVE.incomplete = true;
    }
  }

  private static List<Contact> freezeContacts(List<Contact> contacts) {
    if (contacts == null) {
      return null;
    }
    for (Contact part : contacts) {
      if (part == null) {
        return Collections.unmodifiableList(new ArrayList<>(contacts));
      }
    }
    return List.copyOf(contacts);
  }

  private static boolean isFiniteNonNegative(double value) {
    return Double.isFinite(value) && value >= 0.0;
  }

  private static boolean isValidWindow(Window value) {
    if (value.now() < 0 || value.until() < value.now() || value.cooldown() < 0 || value.level() < 0) {
      return false;
    }
    if (!isFiniteNonNegative(value.before())
        || !isFiniteNonNegative(value.cost())
        || !isFiniteNonNegative(value.after())) {
      return false;
    }
    List<Contact> contacts = value.contacts();
    if (contacts == null || contacts.isEmpty() || contacts.size() > 256) {
      return false;
    }
    int ordinal = 0;
    for (Contact part : contacts) {
      if (part == null || !isFiniteNonNegative(part.rate()) || part.segment() != ordinal) {
        return false;
      }
      ordinal++;
    }
    return true;
  }

  private static boolean isValidHit(Hit value) {
    if (value.now() < 0
        || !isFiniteNonNegative(value.amount())
        || !isFiniteNonNegative(value.remaining())) {
      return false;
    }
    Contact contact = value.contact();
    return contact == null || isFiniteNonNegative(contact.rate());
  }

  sealed interface Event permits Window, Hit {}

  record Window(
      long now, long until, long cooldown, int level, double before, double cost, double after,
      boolean mapped, List<Contact> contacts) implements Event {
    Window {
      contacts = freezeContacts(contacts);
    }
  }

  record Hit(long now, Contact contact, double amount, double remaining) implements Event {}

  static final class Journal {
    private final AtomicReferenceArray<Event> rows;
    private final AtomicInteger next = new AtomicInteger();
    private volatile boolean incomplete;

    Journal(int capacity) {
      if (capacity < 1 || capacity > CAPACITY) {
        throw new IllegalArgumentException("invalid observation capacity");
      }
      rows = new AtomicReferenceArray<>(capacity);
    }

    void append(Event event) {
      if (incomplete) {
        return;
      }
      int position = next.getAndIncrement();
      if (position >= rows.length()) {
        incomplete = true;
        return;
      }
      rows.set(position, event);
    }

    boolean publish(Path directory) {
      if (incomplete) {
        return false;
      }
      Path pending = directory.resolve("practice-contacts.pending");
      try {
        try (BufferedWriter writer = Files.newBufferedWriter(
            pending, StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW)) {
          encode(writer);
        }
        Files.move(pending, directory.resolve("practice-contacts.tsv"));
        return true;
      } catch (IOException | RuntimeException failure) {
        // The QA verifier requires the completed file, all rows, and its trailer.
        return false;
      }
    }

    private record Origin(int row, long openedAt) {}

    private static void requireFiniteNonNegative(double value) throws IOException {
      if (!isFiniteNonNegative(value)) {
        throw new IOException("invalid numeric observation");
      }
    }

    private static void requireValidWindowTiming(Window value) throws IOException {
      if (value.now() < 0 || value.until() < value.now() || value.cooldown() < 0 || value.level() < 0) {
        throw new IOException("invalid window timing");
      }
      requireFiniteNonNegative(value.before());
      requireFiniteNonNegative(value.cost());
      requireFiniteNonNegative(value.after());
    }

    void encode(Appendable target) throws IOException {
      int count = next.get();
      if (incomplete || count > rows.length()) {
        throw new IOException("incomplete observations");
      }
      target.append("local-contacts-v1\t").append(Integer.toString(count)).append('\n');
      var source = new IdentityHashMap<Contact, Origin>();
      for (int row = 0; row < count; row++) {
        Event event = rows.get(row);
        if (event instanceof Window window) {
          recordWindow(target, window, source, row);
        } else if (event instanceof Hit hit) {
          recordHit(target, hit, source);
        } else {
          throw new IOException("missing observation");
        }
      }
      if (incomplete || count != next.get()) {
        throw new IOException("recording still active");
      }
      target.append("complete\t").append(Integer.toString(count)).append('\n');
    }

    private static void recordWindow(
        Appendable target, Window value, IdentityHashMap<Contact, Origin> source, int row)
        throws IOException {
      requireValidWindowTiming(value);
      List<Contact> contacts = value.contacts();
      if (contacts == null) {
        throw new IOException("invalid contacts");
      }
      if (contacts.isEmpty() || contacts.size() > 256) {
        throw new IOException("invalid segment count");
      }
      target.append("C\t" + value.now() + "\t" + value.until() + "\t" + value.cooldown()
          + "\t" + value.level() + "\t" + value.before() + "\t" + value.cost()
          + "\t" + value.after() + "\t" + value.mapped());
      int ordinal = 0;
      Origin origin = new Origin(row, value.now());
      for (Contact part : contacts) {
        if (part == null) {
          throw new IOException("invalid contacts");
        }
        requireFiniteNonNegative(part.rate());
        if (part.segment() != ordinal || source.put(part, origin) != null) {
          throw new IOException("ambiguous contact");
        }
        target.append('\t').append(Double.toString(part.rate()));
        ordinal++;
      }
      target.append('\n');
    }

    private static void recordHit(
        Appendable target, Hit value, IdentityHashMap<Contact, Origin> source) throws IOException {
      if (value.now() < 0) {
        throw new IOException("invalid hit timestamp");
      }
      requireFiniteNonNegative(value.amount());
      requireFiniteNonNegative(value.remaining());
      Contact contact = value.contact();
      if (contact == null) {
        target.append("B\t" + value.now() + "\t" + value.amount() + "\t" + value.remaining() + "\n");
        return;
      }
      Origin origin = source.remove(contact);
      if (origin == null) {
        throw new IOException("unowned or repeated contact");
      }
      if (value.now() < origin.openedAt()) {
        throw new IOException("hit precedes window");
      }
      target.append("H\t" + value.now() + "\t" + origin.row() + "\t" + contact.segment()
          + "\t" + contact.rate() + "\t" + value.amount() + "\t" + value.remaining() + "\n");
    }
  }
}

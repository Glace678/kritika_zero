// 【职责】只维护已被宿主选定角色的六位房间邀请、四席准备状态及现场测得的延迟；房码不是登录凭据。
// 【上下游】普通已选角色聊天/被批准的宿主传角色与注册关卡核验函数；回复只含房内席号，不含账号。
// 【不变量】每个 GameContext 一个实例，状态转移在同一把短锁内，离开移交队长，空房/过期销毁。
// 【修改指南】不得让房码替代关卡、角色、组队、开战或网络认证。交接仅为建议，需原入口批准。
package org.jfzr.feature.room;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.function.Predicate;

public final class RoomInviteLobbyService {
  public static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
  public static final long TTL = Duration.ofMinutes(10).toNanos();
  private static final int MAX_ROOMS = 2048;
  private final HashMap<String, Room> rooms = new HashMap<>();
  private final HashMap<Integer, Room> membership = new HashMap<>();
  private final SecureRandom random = new SecureRandom();

  public record Seat(int number, boolean leader, boolean ready, Double observedRttMs) {}

  public record View(String status, String code, String stage, long revision, List<Seat> seats) {
    static View empty(String why) {
      return new View(why, "", "", 0, List.of());
    }

    public List<String> chatLines() {
      if (seats.isEmpty()) {
        return List.of(status);
      }
      StringJoiner line = new StringJoiner(" ");
      for (var s : seats) {
        String latency = "?";
        if (s.observedRttMs() != null) {
          latency = String.format(Locale.ROOT, "%.1fms", s.observedRttMs());
        }
        String lamp = "WAIT";
        if (s.ready()) {
          lamp = "READY";
        }
        String leader = "";
        if (s.leader()) {
          leader = "LEAD-";
        }
        line.add(s.number() + ":" + leader + lamp + ":" + latency);
      }
      return List.of(status + " " + code + " #" + revision, stage, line.toString());
    }

    public String summary() {
      return String.join(" | ", chatLines());
    }
  }

  private static final class Member {
    int number;
    boolean ready;
    Double rtt;

    Member(int n) {
      number = n;
    }
  }

  private static final class Room {
    final String code, stage;
    long touched, revision = 1;
    int leader;
    final LinkedHashMap<Integer, Member> members = new LinkedHashMap<>();

    Room(String k, String target, int owner, long now) {
      code = k;
      stage = target;
      leader = owner;
      touched = now;
      members.put(owner, new Member(1));
    }

    View view(String reply) {
      List<Seat> out = new ArrayList<>();
      for (var e : members.entrySet()) {
        var m = e.getValue();
        out.add(new Seat(m.number, e.getKey() == leader, m.ready, m.rtt));
      }
      out.sort(Comparator.comparingInt(Seat::number));
      return new View(reply, code, stage, revision, List.copyOf(out));
    }

    int freeSeat() {
      for (int i = 1; i <= 4; i++) {
        int seat = i;
        if (members.values().stream().noneMatch(m -> m.number == seat)) {
          return i;
        }
      }
      return 0;
    }
  }

  private String code() {
    StringBuilder s = new StringBuilder(6);
    for (int i = 0; i < 6; i++) {
      s.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
    }
    return s.toString();
  }

  private void drop(Room r) {
    rooms.remove(r.code);
    for (int id : r.members.keySet()) {
      membership.remove(id, r);
    }
  }

  private Room fresh(Room r, long now) {
    if (r != null && now - r.touched >= TTL) {
      drop(r);
      return null;
    }
    return r;
  }

  private void reclaim(long now) {
    for (var r : new ArrayList<>(rooms.values())) {
      fresh(r, now);
    }
  }

  public View act(int actor, String text, Predicate<String> knownStage, long now) {
    if (actor <= 0 || text == null || text.length() > 130 || !text.startsWith("/room")) {
      return View.empty("INVALID");
    }
    String[] a = text.strip().split("\\s+", 3);
    if (a.length < 2 || !a[0].equals("/room")) {
      return View.empty("USAGE");
    }
    String arg = a.length == 3 ? a[2] : "";
    if (a[1].equals("create")
        && (knownStage == null
            || !arg.matches("[A-Za-z0-9_./-]{1,80}")
            || !knownStage.test(arg))) {
      return View.empty("UNKNOWN_STAGE");
    }
    return locked(actor, a[1], arg, now);
  }

  private synchronized View locked(int actor, String command, String arg, long now) {
    Room own = fresh(membership.get(actor), now);
    if (command.equals("create")) {
      return create(actor, arg, own, now);
    }
    if (command.equals("join")) {
      return join(actor, arg, own, now);
    }
    if (own == null) {
      return View.empty("NO_ROOM");
    }
    return switch (command) {
      case "status" -> status(own, arg, now);
      case "ready" -> ready(own, actor, arg, now);
      case "leave" -> arg.isEmpty() ? leave(own, actor) : View.empty("USAGE");
      case "launch" -> arg.isEmpty() ? proposal(own, actor, now) : View.empty("USAGE");
      case "kick" -> kick(own, actor, arg, now);
      case "transfer" -> transfer(own, actor, arg, now);
      default -> View.empty("USAGE");
    };
  }

  private View create(int actor, String stage, Room own, long now) {
    if (own != null) {
      return own.view("ALREADY_IN_ROOM");
    }
    if (rooms.size() >= MAX_ROOMS) {
      reclaim(now);
    }
    if (rooms.size() >= MAX_ROOMS) {
      return View.empty("FULL_SERVICE");
    }
    String k = code();
    while (rooms.containsKey(k)) {
      k = code();
    }
    var r = new Room(k, stage, actor, now);
    rooms.put(k, r);
    membership.put(actor, r);
    return r.view("CREATED");
  }

  private View join(int actor, String input, Room own, long now) {
    String k = input.toUpperCase(Locale.ROOT);
    if (k.length() != 6 || k.chars().anyMatch(c -> ALPHABET.indexOf(c) < 0)) {
      return View.empty("INVALID_CODE");
    }
    if (own != null) {
      if (own.code.equals(k)) {
        return own.view("JOINED");
      }
      return own.view("ALREADY_IN_ROOM");
    }
    Room r = fresh(rooms.get(k), now);
    if (r == null) {
      return View.empty("NOT_AVAILABLE");
    }
    int seat = r.freeSeat();
    if (seat == 0) {
      return View.empty("NOT_AVAILABLE");
    }
    r.members.put(actor, new Member(seat));
    membership.put(actor, r);
    r.touched = now;
    r.revision++;
    return r.view("JOINED");
  }

  private View leave(Room r, int actor) {
    r.members.remove(actor);
    membership.remove(actor);
    r.revision++;
    if (r.members.isEmpty()) {
      drop(r);
      return View.empty("LEFT");
    }
    if (actor == r.leader) {
      r.leader = r.members.keySet().iterator().next();
    }
    return View.empty("LEFT");
  }

  private static View status(Room r, String arg, long now) {
    if (!arg.isEmpty()) {
      return View.empty("USAGE");
    }
    r.touched = now;
    return r.view("STATUS");
  }

  private static View ready(Room r, int id, String arg, long now) {
    if (!arg.equals("on") && !arg.equals("off")) {
      return View.empty("USAGE");
    }
    var m = r.members.get(id);
    boolean on = arg.equals("on");
    if (m.ready != on) {
      m.ready = on;
      r.revision++;
    }
    r.touched = now;
    return r.view("READY_STATE");
  }

  private static View proposal(Room r, int actor, long now) {
    if (actor != r.leader) {
      return View.empty("LEADER_ONLY");
    }
    r.touched = now;
    if (r.members.size() < 2 || r.members.values().stream().anyMatch(m -> !m.ready)) {
      return r.view("NOT_READY");
    }
    return r.view("READY_FOR_NATIVE_ENTRY_NOT_STARTED");
  }

  private static int memberIdBySeat(Room r, String arg) {
    if (arg.length() != 1 || arg.charAt(0) < '1' || arg.charAt(0) > '4') {
      return 0;
    }
    int seat = arg.charAt(0) - '0';
    for (var e : r.members.entrySet()) {
      if (e.getValue().number == seat) {
        return e.getKey();
      }
    }
    return 0;
  }

  private View kick(Room r, int actor, String arg, long now) {
    if (actor != r.leader) {
      return View.empty("LEADER_ONLY");
    }
    if (arg.isEmpty()) {
      return View.empty("USAGE");
    }
    int target = memberIdBySeat(r, arg);
    if (target == 0 || target == actor || !r.members.containsKey(target)) {
      return View.empty("INVALID_TARGET");
    }
    r.members.remove(target);
    membership.remove(target, r);
    r.touched = now;
    r.revision++;
    return r.view("KICKED");
  }

  private static View transfer(Room r, int actor, String arg, long now) {
    if (actor != r.leader) {
      return View.empty("LEADER_ONLY");
    }
    if (arg.isEmpty()) {
      return View.empty("USAGE");
    }
    int target = memberIdBySeat(r, arg);
    if (target == 0 || target == actor || !r.members.containsKey(target)) {
      return View.empty("INVALID_TARGET");
    }
    r.leader = target;
    r.touched = now;
    r.revision++;
    return r.view("TRANSFERRED");
  }

  /**
   * Standard host RTT measurement only; there is deliberately no player command to self-assert
   * latency.
   */
  public synchronized boolean observedRoundTrip(int actor, long elapsedNs, long now) {
    Room r = fresh(membership.get(actor), now);
    if (r == null || elapsedNs < 0 || elapsedNs > Duration.ofSeconds(30).toNanos()) {
      return false;
    }
    r.members.get(actor).rtt = elapsedNs / 1e6;
    r.revision++;
    return true;
  }
}

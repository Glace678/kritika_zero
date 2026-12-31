// 【职责】维护已选角色六位房码、私密锁、一次性目标绑定邀请令牌、四席准备状态及猜码/建房限流。
// 【上下游】聊天 `/room` 与 PartyState 桥接调用 `act`/`createPrivate`/`issueInvite`；回复只含席号或令牌，不含账号。
// 【不变量】每个 GameContext 一个实例，状态与限流均在同一短锁内转移，空房/过期销毁房间及关联未核销令牌。
// 【修改指南】不得让房码或邀请令牌替代登录/关卡/组队认证；变更后须回归 Phase18RoomProof、Party 回归与 L035RoomInviteSecurityTest。
package org.jfzr.feature.room;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.function.Predicate;

public final class RoomInviteLobbyService {
  public static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
  public static final long TTL = Duration.ofMinutes(10).toNanos();
  public static final int MAX_JOIN_FAILURES = 5;
  public static final long JOIN_FAIL_WINDOW_NS = Duration.ofSeconds(60).toNanos();
  public static final long JOIN_COOLDOWN_NS = Duration.ofSeconds(60).toNanos();
  public static final int MAX_CREATES_PER_WINDOW = 3;
  public static final long CREATE_WINDOW_NS = Duration.ofSeconds(60).toNanos();
  public static final int MAX_GLOBAL_CREATES_PER_WINDOW = 256;
  public static final long GLOBAL_CREATE_WINDOW_NS = Duration.ofSeconds(10).toNanos();
  public static final long INVITE_TTL_NS = Duration.ofMinutes(2).toNanos();
  public static final String INVITE_PREFIX = "INV-";
  private static final int MAX_ROOMS = 2048;
  private static final int MAX_RATE_ENTRIES = 4096;
  private static final int MAX_INVITES_PER_ROOM = 16;
  private static final int MAX_TOTAL_INVITES = 4096;
  private final HashMap<String, Room> rooms = new HashMap<>();
  private final HashMap<Integer, Room> membership = new HashMap<>();
  private final HashMap<String, InviteToken> invites = new HashMap<>();
  private final LinkedHashMap<Integer, RateWindow> joinFailures = new LinkedHashMap<>();
  private final LinkedHashMap<Integer, RateWindow> createWindows = new LinkedHashMap<>();
  private final SecureRandom random = new SecureRandom();
  private RateWindow globalCreates;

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
        String latency = s.observedRttMs() != null
            ? String.format(Locale.ROOT, "%.1fms", s.observedRttMs()) : "?";
        String lamp = s.ready() ? "READY" : "WAIT";
        String leader = s.leader() ? "LEAD-" : "";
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

  private static final class RateWindow {
    long windowStartNs;
    int count;
    long cooldownDeadlineNs;

    RateWindow(long now) {
      windowStartNs = now;
    }
  }

  private record InviteToken(String token, String roomCode, int targetCharacterId, long expiresAtNs) {}

  private static final class Room {
    final String code, stage;
    long touched, revision = 1;
    int leader;
    boolean privateRoom;
    final LinkedHashMap<Integer, Member> members = new LinkedHashMap<>();
    final HashSet<String> inviteTokens = new HashSet<>();

    Room(String k, String target, int owner, boolean isPrivate, long now) {
      code = k;
      stage = target;
      leader = owner;
      privateRoom = isPrivate;
      touched = now;
      members.put(owner, new Member(1));
    }

    View view(String reply) {
      return view(reply, code);
    }

    View view(String reply, String displayCode) {
      List<Seat> out = new ArrayList<>();
      for (var e : members.entrySet()) {
        var m = e.getValue();
        out.add(new Seat(m.number, e.getKey() == leader, m.ready, m.rtt));
      }
      out.sort(Comparator.comparingInt(Seat::number));
      return new View(reply, displayCode, stage, revision, List.copyOf(out));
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

  private String nextInviteToken() {
    byte[] bytes = new byte[18];
    String token;
    do {
      random.nextBytes(bytes);
      token = INVITE_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    } while (invites.containsKey(token));
    return token;
  }

  private void drop(Room r) {
    rooms.remove(r.code);
    r.members.keySet().forEach(id -> membership.remove(id, r));
    revokeAllInvites(r);
  }

  private Room fresh(Room r, long now) {
    if (r != null && now - r.touched >= TTL) {
      drop(r);
      return null;
    }
    return r;
  }

  private void reclaim(long now) {
    new ArrayList<>(rooms.values()).forEach(r -> fresh(r, now));
  }

  private boolean isJoinRateLimited(int actor, long now) {
    RateWindow w = joinFailures.get(actor);
    if (w == null || w.count < MAX_JOIN_FAILURES) {
      return false;
    }
    if (now - w.cooldownDeadlineNs < 0) {
      return true;
    }
    joinFailures.remove(actor);
    return false;
  }

  private View recordJoinFailure(int actor, long now, String fallbackStatus) {
    RateWindow w = joinFailures.get(actor);
    if (w == null) {
      evictIfFull(joinFailures, entry -> isGuessWindowExpired(entry, now));
      w = new RateWindow(now);
      joinFailures.put(actor, w);
    } else if (now - w.windowStartNs >= JOIN_FAIL_WINDOW_NS) {
      w.windowStartNs = now;
      w.count = 0;
    }
    w.count++;
    if (w.count >= MAX_JOIN_FAILURES) {
      w.cooldownDeadlineNs = now + JOIN_COOLDOWN_NS;
      return View.empty("RATE_LIMITED");
    }
    return View.empty(fallbackStatus);
  }

  private static boolean isGuessWindowExpired(RateWindow w, long now) {
    return w.count >= MAX_JOIN_FAILURES
        ? now - w.cooldownDeadlineNs >= 0
        : now - w.windowStartNs >= JOIN_FAIL_WINDOW_NS;
  }

  private static void evictIfFull(LinkedHashMap<Integer, RateWindow> map, Predicate<RateWindow> expired) {
    if (map.size() < MAX_RATE_ENTRIES) {
      return;
    }
    map.entrySet().removeIf(e -> expired.test(e.getValue()));
    if (map.size() >= MAX_RATE_ENTRIES) {
      map.remove(map.keySet().iterator().next());
    }
  }

  private boolean isCreateRateLimited(int actor, long now) {
    if (globalCreates == null || now - globalCreates.windowStartNs >= GLOBAL_CREATE_WINDOW_NS) {
      globalCreates = new RateWindow(now);
    }
    if (globalCreates.count >= MAX_GLOBAL_CREATES_PER_WINDOW) {
      return true;
    }
    RateWindow w = createWindows.get(actor);
    if (w != null && now - w.windowStartNs >= CREATE_WINDOW_NS) {
      createWindows.remove(actor);
      return false;
    }
    return w != null && w.count >= MAX_CREATES_PER_WINDOW;
  }

  private void recordCreateSuccess(int actor, long now) {
    globalCreates.count++;
    RateWindow w = createWindows.get(actor);
    if (w == null || now - w.windowStartNs >= CREATE_WINDOW_NS) {
      evictIfFull(createWindows, entry -> now - entry.windowStartNs >= CREATE_WINDOW_NS);
      w = new RateWindow(now);
      createWindows.put(actor, w);
    }
    w.count++;
  }

  private void pruneExpiredInvites(Room r, long now) {
    r.inviteTokens.removeIf(tok -> {
      InviteToken inv = invites.get(tok);
      boolean stale = inv == null || now - inv.expiresAtNs >= 0;
      if (stale) {
        invites.remove(tok);
      }
      return stale;
    });
    if (invites.size() >= MAX_TOTAL_INVITES) {
      new ArrayList<>(invites.values()).stream()
          .filter(inv -> !rooms.containsKey(inv.roomCode) || now - inv.expiresAtNs >= 0)
          .forEach(this::removeInvite);
    }
  }

  private static boolean validStage(String stage, Predicate<String> knownStage) {
    return stage != null && knownStage != null
        && stage.matches("[A-Za-z0-9_./-]{1,80}") && knownStage.test(stage);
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
    if (a[1].equals("create") && !validStage(arg, knownStage)) {
      return View.empty("UNKNOWN_STAGE");
    }
    return locked(actor, a[1], arg, now);
  }

  public View createPrivate(int actor, String stage, Predicate<String> knownStage, long now) {
    if (actor <= 0) {
      return View.empty("INVALID");
    }
    if (!validStage(stage, knownStage)) {
      return View.empty("UNKNOWN_STAGE");
    }
    synchronized (this) {
      return create(actor, stage, fresh(membership.get(actor), now), true, now);
    }
  }

  public synchronized View issueInvite(int leader, int targetCharacterId, long now) {
    if (leader <= 0 || targetCharacterId <= 0 || leader == targetCharacterId) {
      return View.empty("INVALID");
    }
    Room own = fresh(membership.get(leader), now);
    if (own == null) {
      return View.empty("NO_ROOM");
    }
    if (own.leader != leader) {
      return View.empty("LEADER_ONLY");
    }
    if (own.members.containsKey(targetCharacterId)) {
      return own.view("ALREADY_IN_ROOM");
    }
    if (own.freeSeat() == 0) {
      return View.empty("NOT_AVAILABLE");
    }
    pruneExpiredInvites(own, now);
    revokeInvitesForTarget(own, targetCharacterId);
    if (own.inviteTokens.size() >= MAX_INVITES_PER_ROOM || invites.size() >= MAX_TOTAL_INVITES) {
      return View.empty("RATE_LIMITED");
    }
    String token = nextInviteToken();
    invites.put(token, new InviteToken(token, own.code, targetCharacterId, now + INVITE_TTL_NS));
    own.inviteTokens.add(token);
    own.touched = now;
    return own.view("INVITED", token);
  }

  private synchronized View locked(int actor, String command, String arg, long now) {
    Room own = fresh(membership.get(actor), now);
    if (command.equals("create")) {
      return create(actor, arg, own, false, now);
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
      case "lock" -> lockRoom(own, actor, arg);
      case "invite" -> inviteByCommand(actor, arg, now);
      default -> View.empty("USAGE");
    };
  }

  private View create(int actor, String stage, Room own, boolean privateRoom, long now) {
    if (own != null) {
      return own.view("ALREADY_IN_ROOM");
    }
    if (isCreateRateLimited(actor, now)) {
      return View.empty("RATE_LIMITED");
    }
    if (rooms.size() >= MAX_ROOMS) {
      reclaim(now);
      if (rooms.size() >= MAX_ROOMS) {
        return View.empty("FULL_SERVICE");
      }
    }
    String k = code();
    while (rooms.containsKey(k)) {
      k = code();
    }
    var r = new Room(k, stage, actor, privateRoom, now);
    rooms.put(k, r);
    membership.put(actor, r);
    recordCreateSuccess(actor, now);
    return r.view("CREATED");
  }

  private View lockRoom(Room r, int actor, String arg) {
    if (actor != r.leader) {
      return View.empty("LEADER_ONLY");
    }
    if (!arg.isEmpty() && !arg.equals("on") && !arg.equals("off")) {
      return View.empty("USAGE");
    }
    boolean nextLock = !arg.equals("off");
    if (r.privateRoom != nextLock) {
      r.privateRoom = nextLock;
      r.revision++;
    }
    return r.view(nextLock ? "LOCKED" : "UNLOCKED");
  }

  private View inviteByCommand(int actor, String arg, long now) {
    if (!arg.matches("[1-9][0-9]{0,9}")) {
      return View.empty("USAGE");
    }
    long parsed = Long.parseLong(arg);
    return parsed > Integer.MAX_VALUE ? View.empty("USAGE") : issueInvite(actor, (int) parsed, now);
  }

  private View join(int actor, String input, Room own, long now) {
    if (isJoinRateLimited(actor, now)) {
      return View.empty("RATE_LIMITED");
    }
    return input.startsWith(INVITE_PREFIX)
        ? joinByToken(actor, input, own, now)
        : joinByCode(actor, input, own, now);
  }

  private View joinByToken(int actor, String token, Room own, long now) {
    if (own != null) {
      return own.view("ALREADY_IN_ROOM");
    }
    InviteToken inv = invites.get(token);
    if (inv != null && now - inv.expiresAtNs >= 0) {
      removeInvite(inv);
      inv = null;
    }
    if (inv == null || inv.targetCharacterId != actor) {
      return recordJoinFailure(actor, now, "NOT_AVAILABLE");
    }
    Room r = fresh(rooms.get(inv.roomCode), now);
    if (r == null) {
      removeInvite(inv);
      return recordJoinFailure(actor, now, "NOT_AVAILABLE");
    }
    return tryAdmitMember(r, actor, inv, now);
  }

  private View joinByCode(int actor, String input, Room own, long now) {
    String k = input.toUpperCase(Locale.ROOT);
    if (k.length() != 6 || k.chars().anyMatch(c -> ALPHABET.indexOf(c) < 0)) {
      return recordJoinFailure(actor, now, "INVALID_CODE");
    }
    if (own != null) {
      return own.code.equals(k) ? own.view("JOINED") : own.view("ALREADY_IN_ROOM");
    }
    Room r = fresh(rooms.get(k), now);
    if (r == null) {
      return recordJoinFailure(actor, now, "NOT_AVAILABLE");
    }
    return r.privateRoom
        ? recordJoinFailure(actor, now, "INVITE_REQUIRED")
        : tryAdmitMember(r, actor, null, now);
  }

  private void removeInvite(InviteToken inv) {
    invites.remove(inv.token);
    Room r = rooms.get(inv.roomCode);
    if (r != null) {
      r.inviteTokens.remove(inv.token);
    }
  }

  private void revokeInvitesForTarget(Room r, int targetCharacterId) {
    r.inviteTokens.removeIf(tok -> {
      InviteToken inv = invites.get(tok);
      if (inv == null || inv.targetCharacterId == targetCharacterId) {
        invites.remove(tok);
        return true;
      }
      return false;
    });
  }

  private void revokeAllInvites(Room r) {
    r.inviteTokens.forEach(invites::remove);
    r.inviteTokens.clear();
  }

  private View tryAdmitMember(Room r, int actor, InviteToken inv, long now) {
    int seat = r.freeSeat();
    if (seat == 0) {
      return recordJoinFailure(actor, now, "NOT_AVAILABLE");
    }
    if (inv != null) {
      removeInvite(inv);
    }
    revokeInvitesForTarget(r, actor);
    joinFailures.remove(actor);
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
    } else if (actor == r.leader) {
      r.leader = r.members.keySet().iterator().next();
      revokeAllInvites(r);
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
    revokeInvitesForTarget(r, target);
    r.touched = now;
    r.revision++;
    return r.view("KICKED");
  }

  private View transfer(Room r, int actor, String arg, long now) {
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
    revokeAllInvites(r);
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

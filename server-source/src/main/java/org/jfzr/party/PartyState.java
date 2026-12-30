// 【模块职责】维护组队运行时可变成员/队伍状态、会话查询及 RoomInviteLobbyService 桥接。
// 【上游入口与下游输出】由 PartyRuntimeService 与 PartyDirectoryOps 在同一锁边界内调用并发送广播帧。
// 【线程模型与不变量】本类不做内部加锁，所有可变字段仅在 PartyRuntimeService 的 synchronized(state) 内访问。
// 【安全修改指南（供人类与轻量 AI 阅读）】桥接房码不得替代组队权限检查；离线或失活会话自动过滤。

package org.jfzr.party;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels.ActionResult;
import org.jfzr.party.PartyModels.InviteRecord;
import org.jfzr.party.PartyModels.JoinRequestRecord;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;

final class PartyState {
  static final class MutableMember {
    final int charId;
    final int actorSerial;
    final String name;
    int classType;
    int level;
    long hp = 1000L;
    long maxHp = 1000L;
    int mp = 500;
    int maxMp = 500;
    String villageId;
    boolean ready;
    boolean inWarpGate;
    String warpGateId = "";
    long dps;
    int overPower;
    int fatigue;

    MutableMember(int charId, int actorSerial, String name, int classType, int level, String village) {
      this.charId = charId;
      this.actorSerial = actorSerial;
      this.name = name;
      this.classType = classType;
      this.level = Math.max(1, level);
      this.villageId = village == null ? "" : village;
    }

    MemberSnapshot snapshot() {
      return new MemberSnapshot(
          charId, actorSerial, name, classType, level, hp, maxHp, mp, maxMp,
          villageId, ready, inWarpGate, warpGateId, dps, overPower, fatigue);
    }
  }

  static final class MutableParty {
    final int serial;
    String roomCode = "";
    String title;
    String region;
    int stageHash;
    String stageId;
    int difficulty;
    int maxMemberCount;
    String password;
    boolean autoAccept;
    LootRule lootRule = LootRule.FREE_FOR_ALL;
    int leaderCharId;
    boolean enterWaiting;
    int parallelMazeStep;
    final LinkedHashMap<Integer, MutableMember> members = new LinkedHashMap<>();
    final Map<Integer, Long> disconnectedMembers = new LinkedHashMap<>();

    MutableParty(int serial, String title, String region, int stageHash, String stageId,
        int difficulty, int maxMembers, String password, boolean autoAccept, MutableMember leader) {
      this.serial = serial;
      this.title = title == null ? "" : title;
      this.region = region == null ? "" : region;
      this.stageHash = stageHash;
      this.stageId = stageId == null ? "" : stageId;
      this.difficulty = difficulty;
      this.maxMemberCount = Math.max(2, Math.min(PartyModels.MAX_PARTY_SIZE, maxMembers));
      this.password = password == null ? "" : password;
      this.autoAccept = autoAccept;
      this.leaderCharId = leader.charId;
      this.members.put(leader.charId, leader);
    }

    PartySnapshot snapshot() {
      List<MemberSnapshot> list = new ArrayList<>(members.size());
      String leaderName = "";
      for (MutableMember m : members.values()) {
        list.add(m.snapshot());
        if (m.charId == leaderCharId) {
          leaderName = m.name;
        }
      }
      return new PartySnapshot(
          serial, roomCode, title, region, stageHash, stageId, difficulty, maxMemberCount,
          !password.isEmpty(), autoAccept, lootRule, leaderCharId, leaderName,
          enterWaiting, parallelMazeStep, List.copyOf(list));
    }
  }

  final SessionManager sessions;
  final RoomInviteLobbyService roomInvites;
  final Predicate<String> knownStage;
  final BiConsumer<Session, Packet> sink;
  final LongSupplier clockNs;
  final LongSupplier clockMs;
  final long disconnectGraceMs;
  final Map<Integer, String> stageHashToId;
  final Map<String, Integer> stageIdToHash;
  final StageReferences.Maze maze;
  final PartyDungeonSync dungeonSync = new PartyDungeonSync();
  final Map<Integer, MutableParty> parties = new LinkedHashMap<>();
  final Map<Integer, MutableParty> byMember = new LinkedHashMap<>();
  final Map<String, InviteRecord> pendingInvites = new LinkedHashMap<>();
  final Map<String, JoinRequestRecord> pendingJoins = new LinkedHashMap<>();
  int nextPartySerial = 1;

  PartyState(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      LongSupplier clockNs) {
    this(sessions, roomInvites, knownStage, sink, clockNs, null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS, Map.of(), null, null);
  }

  PartyState(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      LongSupplier clockNs,
      LongSupplier clockMs,
      long disconnectGraceMs,
      Map<Integer, String> stageHashToId,
      StageReferences.Maze maze,
      Function<String, StageGraph> stageGraphLookup) {
    this.sessions = sessions;
    this.roomInvites = roomInvites;
    this.knownStage = knownStage;
    this.sink = sink;
    this.clockNs = clockNs == null ? System::nanoTime : clockNs;
    this.clockMs = clockMs != null ? clockMs
        : (clockNs != null ? () -> this.clockNs.getAsLong() / 1_000_000L : System::currentTimeMillis);
    this.disconnectGraceMs = disconnectGraceMs >= 0L
        ? disconnectGraceMs : PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS;
    this.stageHashToId = stageHashToId == null ? Map.of() : Map.copyOf(stageHashToId);
    Map<String, Integer> reverse = new LinkedHashMap<>();
    for (var entry : this.stageHashToId.entrySet()) {
      if (entry.getKey() != 0 && entry.getValue() != null && !entry.getValue().isBlank()) {
        reverse.putIfAbsent(entry.getValue(), entry.getKey());
      }
    }
    this.stageIdToHash = Map.copyOf(reverse);
    this.maze = maze;
    this.dungeonSync.configureMazeContext(maze, this.stageIdToHash, stageGraphLookup, this.clockMs);
  }

  long nowNs() {
    return clockNs.getAsLong();
  }

  long nowMs() {
    return clockMs.getAsLong();
  }

  String resolveStageId(int stageHash) {
    if (stageHash == 0 || stageHashToId.isEmpty()) {
      return null;
    }
    return stageHashToId.get(stageHash);
  }

  static String inviteKey(Session session) {
    return session.account() + "#" + session.characterId();
  }

  static boolean inviteKeyMatchesCharId(String key, int charId) {
    int sep = key.lastIndexOf('#');
    if (sep < 0 || sep + 1 >= key.length()) {
      return false;
    }
    return key.substring(sep + 1).equals(Integer.toString(charId));
  }

  static boolean isExpired(long createdAtNs, long nowNs, long ttlNs) {
    return nowNs - createdAtNs >= ttlNs;
  }

  boolean isInviteActiveLocked(InviteRecord inv, long nowNs) {
    if (isExpired(inv.createdAtNs(), nowNs, PartyModels.INVITE_TTL_NS)) {
      return false;
    }
    MutableParty party = parties.get(inv.partySerial());
    return party != null && party.leaderCharId == inv.inviterCharId();
  }

  ActionResult validateInviteAcceptLocked(InviteRecord inv, int inviteeCharId, long nowNs) {
    if (isExpired(inv.createdAtNs(), nowNs, PartyModels.INVITE_TTL_NS)) {
      return new ActionResult(Status.NO_PENDING_INVITE, 1, "INVITE_EXPIRED", null);
    }
    MutableParty p = parties.get(inv.partySerial());
    if (p == null) {
      return new ActionResult(Status.PARTY_NOT_FOUND, 1, "PARTY_NOT_FOUND", null);
    }
    if (p.leaderCharId != inv.inviterCharId()) {
      return new ActionResult(Status.INVALID_STATE, 9, "LEADER_CHANGED", p.snapshot());
    }
    if (byMember.containsKey(inviteeCharId)) {
      return new ActionResult(Status.ALREADY_IN_PARTY, 5, "ALREADY_IN_PARTY", p.snapshot());
    }
    if (p.members.size() >= p.maxMemberCount) {
      return new ActionResult(Status.PARTY_FULL, 4, "PARTY_FULL", p.snapshot());
    }
    return null;
  }

  void clearPendingForParty(int partySerial) {
    pendingInvites.values().removeIf(inv -> inv.partySerial() == partySerial);
    pendingJoins.values().removeIf(req -> req.partySerial() == partySerial);
  }

  void clearPendingInvitesByInviter(int partySerial, int inviterCharId) {
    pendingInvites.values().removeIf(
        inv -> inv.partySerial() == partySerial && inv.inviterCharId() == inviterCharId);
  }

  void clearPendingForMemberInParty(int partySerial, int charId) {
    pendingInvites.entrySet().removeIf(e ->
        e.getValue().partySerial() == partySerial && inviteKeyMatchesCharId(e.getKey(), charId));
    pendingJoins.values().removeIf(
        req -> req.partySerial() == partySerial && req.requesterCharId() == charId);
  }

  void clearPendingInvitesForChar(int charId) {
    pendingInvites.keySet().removeIf(key -> inviteKeyMatchesCharId(key, charId));
  }

  void clearPendingJoinsForChar(int charId) {
    pendingJoins.values().removeIf(req -> req.requesterCharId() == charId);
  }

  void bridgeCreateRoom(MutableParty p, int leaderCharId) {
    String stage = p.stageId == null || p.stageId.isBlank() ? "Village" : p.stageId;
    var view = roomInvites.act(leaderCharId, "/room create " + stage, knownStage, System.nanoTime());
    if (!view.code().isEmpty()) {
      p.roomCode = view.code();
    }
  }

  void bridgeJoinRoom(MutableParty p, int memberCharId) {
    if (!p.roomCode.isEmpty()) {
      roomInvites.act(memberCharId, "/room join " + p.roomCode, knownStage, System.nanoTime());
    }
  }

  void bridgeLeaveRoom(int charId) {
    roomInvites.act(charId, "/room leave", knownStage, System.nanoTime());
  }

  void bridgeReadyRoom(int charId, boolean ready) {
    roomInvites.act(charId, ready ? "/room ready on" : "/room ready off", knownStage, System.nanoTime());
  }

  void bridgeLaunchRoom(int leaderCharId) {
    roomInvites.act(leaderCharId, "/room launch", knownStage, System.nanoTime());
  }

  void emitBlock(Session target, int opcode, int result, String reason) {
    sink.accept(target, PartyModels.encodePartyResultWithBlock(opcode, result, reason, 0L));
  }

  void broadcast(PartySnapshot party, Packet packet, int excludeCharId) {
    for (MemberSnapshot m : party.members()) {
      if (m.characterId() == excludeCharId) {
        continue;
      }
      Session memberSession = findSessionByCharId(m.characterId());
      if (memberSession != null) {
        sink.accept(memberSession, packet);
      }
    }
  }

  MutableMember memberFromSession(Session memberSession) {
    String stage = memberSession.currentStage() == null ? "" : memberSession.currentStage();
    return new MutableMember(memberSession.characterId(), memberSession.playerSerial(), displayName(memberSession), 1, 1, stage);
  }

  static String displayName(Session memberSession) {
    String acc = memberSession.account() == null ? "" : memberSession.account();
    return acc.isEmpty() ? "Player" + memberSession.characterId() : acc;
  }

  record LeaderReconcile(PartySnapshot after, List<MemberSnapshot> pruned, boolean leaderChanged) {
    static final LeaderReconcile NONE = new LeaderReconcile(null, List.of(), false);
  }

  void broadcastLeaderReconcile(LeaderReconcile reconcile) {
    if (reconcile == null || reconcile.after() == null) {
      return;
    }
    PartySnapshot after = reconcile.after();
    for (MemberSnapshot removed : reconcile.pruned()) {
      broadcast(after,
          PartyModels.encodeLeave(removed.name(), removed.actorSerial(), after.leaderName(), false), -1);
    }
    if (reconcile.leaderChanged()) {
      broadcast(after, PartyModels.encodeSetLeader(after.leaderName()), -1);
    }
  }

  static boolean isActiveGameSession(Session session) {
    return session != null
        && session.stage() == Stage.GAME
        && session.characterId() > 0
        && session.channel() != null
        && session.channel().isActive()
        && !session.isRevoked();
  }

  boolean hasOtherActiveSessionForChar(Session excluded, int charId) {
    if (charId <= 0) {
      return false;
    }
    for (Session other : sessions.byStage(Stage.GAME)) {
      if (other != excluded && other.characterId() == charId && isActiveGameSession(other)) {
        return true;
      }
    }
    return false;
  }

  Session findSessionByName(String name) {
    if (name == null || name.isBlank()) {
      return null;
    }
    for (Session memberSession : sessions.byStage(Stage.GAME)) {
      if (isActiveGameSession(memberSession) && name.equals(displayName(memberSession))) {
        return memberSession;
      }
    }
    return null;
  }

  Session findSessionByCharId(int charId) {
    if (charId <= 0) {
      return null;
    }
    for (Session memberSession : sessions.byStage(Stage.GAME)) {
      if (memberSession.characterId() == charId && isActiveGameSession(memberSession)) {
        return memberSession;
      }
    }
    return null;
  }

  List<MemberSnapshot> pruneInactiveMembers(MutableParty p, int keepCharId) {
    List<MemberSnapshot> pruned = List.of();
    boolean activeRun = dungeonSync.hasActiveRun(p.serial);
    var it = p.members.values().iterator();
    while (it.hasNext()) {
      MutableMember m = it.next();
      if (m.charId == keepCharId || findSessionByCharId(m.charId) != null) {
        continue;
      }
      if (activeRun && p.disconnectedMembers.containsKey(m.charId)) {
        continue;
      }
      if (pruned.isEmpty()) {
        pruned = new ArrayList<>();
      }
      pruned.add(m.snapshot());
      it.remove();
      p.disconnectedMembers.remove(m.charId);
      byMember.remove(m.charId, p);
      bridgeLeaveRoom(m.charId);
      dungeonSync.removeDisconnectedMember(p.serial, m.charId);
    }
    return pruned;
  }

  LeaderReconcile purgeExpiredDisconnectedLocked(MutableParty p, long nowMs) {
    if (p == null || p.disconnectedMembers.isEmpty()) {
      return LeaderReconcile.NONE;
    }
    boolean runEnded = !dungeonSync.hasActiveRun(p.serial);
    List<MemberSnapshot> expired = List.of();
    var it = p.disconnectedMembers.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      if (!runEnded && nowMs < entry.getValue()) {
        continue;
      }
      int charId = entry.getKey();
      it.remove();
      dungeonSync.removeDisconnectedMember(p.serial, charId);
      MutableMember removed = p.members.remove(charId);
      if (removed != null) {
        if (expired.isEmpty()) {
          expired = new ArrayList<>();
        }
        expired.add(removed.snapshot());
        byMember.remove(charId, p);
        clearPendingForMemberInParty(p.serial, charId);
        bridgeLeaveRoom(charId);
      }
    }
    if (expired.isEmpty()) {
      return LeaderReconcile.NONE;
    }
    boolean allDisconnected = !p.members.isEmpty()
        && p.members.keySet().stream().allMatch(p.disconnectedMembers::containsKey);
    if (p.members.isEmpty() || allDisconnected) {
      for (MutableMember rem : p.members.values()) {
        byMember.remove(rem.charId, p);
        bridgeLeaveRoom(rem.charId);
      }
      p.members.clear();
      p.disconnectedMembers.clear();
      parties.remove(p.serial);
      clearPendingForParty(p.serial);
      dungeonSync.endRun(p.serial);
      return new LeaderReconcile(null, expired, false);
    }
    boolean leaderChanged = false;
    if (!p.members.containsKey(p.leaderCharId)) {
      int oldLeaderId = p.leaderCharId;
      p.leaderCharId = pickNextLeaderLocked(p);
      leaderChanged = p.leaderCharId != oldLeaderId;
      clearPendingInvitesByInviter(p.serial, oldLeaderId);
    }
    PartySnapshot after = p.snapshot();
    dungeonSync.syncPartyState(p.serial, after);
    return new LeaderReconcile(after, expired, leaderChanged);
  }

  int pickNextLeaderLocked(MutableParty p) {
    for (int charId : p.members.keySet()) {
      if (!p.disconnectedMembers.containsKey(charId)) {
        return charId;
      }
    }
    return p.members.keySet().iterator().next();
  }

  static LeaderReconcile mergeReconcile(LeaderReconcile first, LeaderReconcile second) {
    if (first == null || (first.after() == null && first.pruned().isEmpty())) {
      return second == null ? LeaderReconcile.NONE : second;
    }
    if (second == null || (second.after() == null && second.pruned().isEmpty())) {
      return first;
    }
    List<MemberSnapshot> pruned = new ArrayList<>(first.pruned().size() + second.pruned().size());
    pruned.addAll(first.pruned());
    pruned.addAll(second.pruned());
    return new LeaderReconcile(second.after(), pruned, first.leaderChanged() || second.leaderChanged());
  }

  static MutableMember findMemberByName(MutableParty p, String name) {
    if (name == null || name.isBlank()) {
      return null;
    }
    for (MutableMember m : p.members.values()) {
      if (name.equals(m.name)) {
        return m;
      }
    }
    return null;
  }
}

// 【模块职责】维护组队运行时可变成员/队伍状态、会话查询及 RoomInviteLobbyService 桥接。
// 【上游入口与下游输出】由 PartyRuntimeService 与 PartyDirectoryOps 在同一锁边界内调用并发送广播帧。
// 【线程模型与不变量】本类不做内部加锁，所有可变字段仅在 PartyRuntimeService 的 synchronized(state) 内访问。
// 【安全修改指南（供人类与轻量 AI 阅读）】桥接房码不得替代组队权限检查；离线或失活会话自动过滤。

package org.jfzr.party;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels.ActionResult;
import org.jfzr.party.PartyModels.InviteRecord;
import org.jfzr.party.PartyModels.JoinRequestRecord;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberProfile;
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
    int actorSerial;
    String name;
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
    int tierAttackPower;
    int overPower;
    int fatigue;
    int benefitType;
    boolean isOvercome;

    MutableMember(int charId, int actorSerial, String name, int classType, int level, String village) {
      this.charId = charId;
      this.actorSerial = actorSerial;
      this.name = name;
      this.classType = classType;
      this.level = Math.max(1, level);
      this.villageId = village == null ? "" : village;
    }

    void applyProfile(MemberProfile profile, String village) {
      if (profile == null) {
        return;
      }
      if (profile.name() != null && !profile.name().isBlank()) {
        this.name = profile.name();
      }
      this.classType = profile.classType();
      this.level = Math.max(1, profile.level());
      this.maxHp = Math.max(1L, profile.maxHp());
      this.hp = Math.max(0L, Math.min(profile.hp(), this.maxHp));
      this.maxMp = Math.max(0, profile.maxMp());
      this.mp = Math.max(0, Math.min(profile.mp(), this.maxMp));
      this.dps = Math.max(0L, profile.dps());
      this.tierAttackPower = Math.max(0, profile.tierAttackPower());
      this.overPower = Math.max(0, profile.overPower());
      this.fatigue = Math.max(0, profile.fatigue());
      this.benefitType = Math.max(0, profile.benefitType());
      this.isOvercome = profile.isOvercome();
      if (village != null) {
        this.villageId = village;
      }
    }

    void syncFromSession(Session session) {
      if (session == null) {
        return;
      }
      this.actorSerial = session.playerSerial();
      this.villageId = session.currentStage() == null ? "" : session.currentStage();
    }

    MemberSnapshot snapshot() {
      return new MemberSnapshot(
          charId, actorSerial, name, classType, level, hp, maxHp, mp, maxMp,
          villageId, ready, inWarpGate, warpGateId, dps, overPower, fatigue,
          tierAttackPower, benefitType, isOvercome);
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
    long enterWaitingStartedAtNs;
    int parallelMazeStep;
    String benefitType = "";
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
          enterWaiting, parallelMazeStep, List.copyOf(list), benefitType);
    }
  }

  final SessionManager sessions;
  final RoomInviteLobbyService roomInvites;
  final Predicate<String> knownStage;
  final BiConsumer<Session, Packet> sink;
  final LongSupplier clockNs;
  final LongSupplier clockMs;
  final long disconnectGraceMs;
  long offlineLeaderHandoverMs;
  final Map<Integer, String> stageHashToId;
  final Map<String, Integer> stageIdToHash;
  final StageReferences.Maze maze;
  final Function<Session, MemberProfile> profileResolver;
  final PartyDungeonSync dungeonSync;
  private record CachedProfile(MemberProfile profile, long cachedAtNs) {}

  private record CachedInvitePlayerList(List<MemberSnapshot> candidates, long cachedAtNs) {}

  final Map<Integer, MutableParty> parties = new LinkedHashMap<>();
  final Map<Integer, MutableParty> byMember = new LinkedHashMap<>();
  final Map<String, InviteRecord> pendingInvites = new LinkedHashMap<>();
  final Map<String, JoinRequestRecord> pendingJoins = new LinkedHashMap<>();
  final ConcurrentHashMap<Integer, CachedProfile> profileCache = new ConcurrentHashMap<>();
  final ConcurrentHashMap<Integer, CachedInvitePlayerList> invitePlayerListCache =
      new ConcurrentHashMap<>();
  int nextPartySerial = 1;

  PartyState(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      LongSupplier clockNs) {
    this(sessions, roomInvites, knownStage, sink, clockNs, null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS, Map.of(), null, null, null);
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
      Function<String, StageGraph> stageGraphLookup,
      Function<Session, MemberProfile> profileResolver) {
    this.sessions = sessions;
    this.roomInvites = roomInvites;
    this.knownStage = knownStage;
    this.sink = sink;
    this.clockNs = clockNs == null ? System::nanoTime : clockNs;
    this.clockMs = clockMs != null ? clockMs
        : (clockNs != null ? () -> this.clockNs.getAsLong() / 1_000_000L : System::currentTimeMillis);
    this.disconnectGraceMs = disconnectGraceMs >= 0L
        ? disconnectGraceMs : PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS;
    this.offlineLeaderHandoverMs = Math.min(
        PartyRuntimeService.DEFAULT_OFFLINE_LEADER_HANDOVER_MS, this.disconnectGraceMs);
    this.stageHashToId = stageHashToId == null ? Map.of() : Map.copyOf(stageHashToId);
    Map<String, Integer> reverse = new LinkedHashMap<>();
    for (var entry : this.stageHashToId.entrySet()) {
      if (entry.getKey() != 0 && entry.getValue() != null && !entry.getValue().isBlank()) {
        reverse.putIfAbsent(entry.getValue(), entry.getKey());
      }
    }
    this.stageIdToHash = Map.copyOf(reverse);
    this.maze = maze;
    this.profileResolver = profileResolver;
    this.dungeonSync = new PartyDungeonSync(this.clockNs);
    this.dungeonSync.configureMazeContext(maze, this.stageIdToHash, stageGraphLookup, this.clockMs);
  }

  boolean hasProfileResolver() {
    return profileResolver != null;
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

  void pruneExpiredPendingLocked(long nowNs) {
    pendingJoins.values().removeIf(
        req -> isExpired(req.createdAtNs(), nowNs, PartyModels.JOIN_REQUEST_TTL_NS));
    pendingInvites.values().removeIf(
        inv -> isExpired(inv.createdAtNs(), nowNs, PartyModels.INVITE_TTL_NS));
  }

  int countPendingJoinsByCharLocked(int charId) {
    int count = 0;
    for (JoinRequestRecord req : pendingJoins.values()) {
      if (req.requesterCharId() == charId) {
        count++;
      }
    }
    return count;
  }

  int countPendingJoinsForPartyLocked(int partySerial) {
    int count = 0;
    for (JoinRequestRecord req : pendingJoins.values()) {
      if (req.partySerial() == partySerial) {
        count++;
      }
    }
    return count;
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
    invalidateCharacterCaches(charId);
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

  void invalidateProfileCache(int charId) {
    if (charId > 0) {
      profileCache.remove(charId);
    }
  }

  void invalidatePlayerListCache(int charId) {
    if (charId > 0) {
      invitePlayerListCache.remove(charId);
    }
  }

  void invalidateCharacterCaches(int charId) {
    invalidateProfileCache(charId);
    invalidatePlayerListCache(charId);
  }

  List<MemberSnapshot> cachedInvitePlayerList(int requesterCharId, long nowNs) {
    if (requesterCharId <= 0) {
      return null;
    }
    CachedInvitePlayerList cached = invitePlayerListCache.get(requesterCharId);
    if (cached == null) {
      return null;
    }
    if (isExpired(cached.cachedAtNs(), nowNs, PartyModels.PLAYER_LIST_COOLDOWN_NS)) {
      invitePlayerListCache.remove(requesterCharId, cached);
      return null;
    }
    return cached.candidates();
  }

  void cacheInvitePlayerList(int requesterCharId, List<MemberSnapshot> candidates, long nowNs) {
    if (requesterCharId <= 0) {
      return;
    }
    if (invitePlayerListCache.size() >= PartyModels.PLAYER_LIST_CACHE_MAX_ENTRIES) {
      invitePlayerListCache.entrySet().removeIf(
          e -> isExpired(e.getValue().cachedAtNs(), nowNs, PartyModels.PLAYER_LIST_COOLDOWN_NS));
      if (invitePlayerListCache.size() >= PartyModels.PLAYER_LIST_CACHE_MAX_ENTRIES) {
        invitePlayerListCache.clear();
      }
    }
    invitePlayerListCache.put(requesterCharId, new CachedInvitePlayerList(candidates, nowNs));
  }

  /** Must be called outside synchronized(state) because profileResolver may query CharacterDao. */
  MemberProfile resolveProfile(Session memberSession) {
    if (memberSession == null) {
      return null;
    }
    if (profileResolver == null) {
      return defaultProfile(memberSession);
    }
    int charId = memberSession.characterId();
    long nowNs = nowNs();
    if (charId > 0) {
      CachedProfile cached = profileCache.get(charId);
      if (cached != null && !isExpired(cached.cachedAtNs(), nowNs, PartyModels.PROFILE_CACHE_TTL_NS)) {
        return cached.profile();
      }
    }
    MemberProfile resolved = profileResolver.apply(memberSession);
    MemberProfile normalized = normalizeProfile(memberSession, resolved);
    cacheResolvedProfile(charId, normalized, nowNs);
    return normalized;
  }

  private MemberProfile normalizeProfile(Session memberSession, MemberProfile resolved) {
    if (resolved == null) {
      return defaultProfile(memberSession);
    }
    String fallback = fallbackDisplayName(memberSession);
    String name = resolved.name() == null || resolved.name().isBlank() ? fallback : resolved.name();
    long maxHp = Math.max(1L, resolved.maxHp());
    long hp = Math.max(0L, Math.min(resolved.hp(), maxHp));
    int maxMp = Math.max(0, resolved.maxMp());
    int mp = Math.max(0, Math.min(resolved.mp(), maxMp));
    return new MemberProfile(
        name,
        resolved.classType(),
        Math.max(1, resolved.level()),
        hp,
        maxHp,
        mp,
        maxMp,
        Math.max(0L, resolved.dps()),
        Math.max(0, resolved.tierAttackPower()),
        Math.max(0, resolved.overPower()),
        Math.max(0, resolved.fatigue()),
        Math.max(0, resolved.benefitType()),
        resolved.isOvercome());
  }

  private void cacheResolvedProfile(int charId, MemberProfile profile, long nowNs) {
    if (charId <= 0) {
      return;
    }
    if (profileCache.size() >= PartyModels.PROFILE_CACHE_MAX_ENTRIES) {
      profileCache.entrySet().removeIf(
          e -> isExpired(e.getValue().cachedAtNs(), nowNs, PartyModels.PROFILE_CACHE_TTL_NS));
      if (profileCache.size() >= PartyModels.PROFILE_CACHE_MAX_ENTRIES) {
        profileCache.clear();
      }
    }
    profileCache.put(charId, new CachedProfile(profile, nowNs));
  }

  static MemberProfile defaultProfile(Session memberSession) {
    return new MemberProfile(
        fallbackDisplayName(memberSession), 1, 1, 1000L, 1000L, 500, 500, 0L, 0, 0, 0, 0, false);
  }

  MutableMember memberFromSession(Session memberSession) {
    return memberFromProfile(memberSession, resolveProfile(memberSession));
  }

  MutableMember memberFromProfile(Session memberSession, MemberProfile profile) {
    MemberProfile effective = profile == null ? defaultProfile(memberSession) : profile;
    String stage = memberSession.currentStage() == null ? "" : memberSession.currentStage();
    MutableMember member =
        new MutableMember(
            memberSession.characterId(),
            memberSession.playerSerial(),
            effective.name(),
            effective.classType(),
            effective.level(),
            stage);
    member.applyProfile(effective, stage);
    return member;
  }

  /** Must be called outside synchronized(state) when a custom profileResolver is configured. */
  String displayName(Session memberSession) {
    if (profileResolver == null) {
      return fallbackDisplayName(memberSession);
    }
    return resolveProfile(memberSession).name();
  }

  static String fallbackDisplayName(Session memberSession) {
    String acc = memberSession.account() == null ? "" : memberSession.account();
    return acc.isEmpty() ? "Player" + memberSession.characterId() : acc;
  }

  record LeaderReconcile(
      PartySnapshot after,
      List<MemberSnapshot> pruned,
      boolean leaderChanged,
      PartyDungeonSync.RunTermination abortedRun) {
    static final LeaderReconcile NONE = new LeaderReconcile(null, List.of(), false, null);

    LeaderReconcile(PartySnapshot after, List<MemberSnapshot> pruned, boolean leaderChanged) {
      this(after, pruned, leaderChanged, null);
    }

    boolean hasChanges() {
      return !pruned.isEmpty() || leaderChanged || abortedRun != null;
    }
  }

  void broadcastLeaderReconcile(LeaderReconcile reconcile) {
    if (reconcile == null) {
      return;
    }
    dungeonSync.notifyRunTermination(reconcile.abortedRun());
    if (reconcile.after() == null) {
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

  Session findOtherActiveSessionForChar(Session excluded, int charId) {
    if (charId <= 0) {
      return null;
    }
    for (Session other : sessions.byStage(Stage.GAME)) {
      if (other != excluded && other.characterId() == charId && isActiveGameSession(other)) {
        return other;
      }
    }
    return null;
  }

  boolean hasOtherActiveSessionForChar(Session excluded, int charId) {
    return findOtherActiveSessionForChar(excluded, charId) != null;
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
    return purgeExpiredDisconnectedLocked(p, nowMs, -1);
  }

  LeaderReconcile purgeExpiredDisconnectedLocked(
      MutableParty p, long nowMs, int skipAutoReconcileCharId) {
    if (p == null || p.disconnectedMembers.isEmpty()) {
      return LeaderReconcile.NONE;
    }
    boolean runEnded = !dungeonSync.hasActiveRun(p.serial);
    List<MemberSnapshot> expired = List.of();
    var it = p.disconnectedMembers.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      int charId = entry.getKey();
      Session active = findSessionByCharId(charId);
      if (charId != skipAutoReconcileCharId && active != null) {
        it.remove();
        invalidateCharacterCaches(charId);
        dungeonSync.markMemberReconnected(p.serial, charId);
        MutableMember member = p.members.get(charId);
        if (member != null) {
          member.actorSerial = active.playerSerial();
          if (active.currentStage() != null && !active.currentStage().isBlank()) {
            member.villageId = active.currentStage();
          }
        }
        continue;
      }
      if (active != null || (!runEnded && nowMs < entry.getValue())) {
        continue;
      }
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
      PartyDungeonSync.RunTermination aborted =
          dungeonSync.abortRunLocked(p.serial, "ALL_MEMBERS_DISCONNECTED");
      return new LeaderReconcile(null, expired, false, aborted);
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
    int firstConnected = -1;
    for (int charId : p.members.keySet()) {
      if (p.disconnectedMembers.containsKey(charId)) {
        continue;
      }
      if (findSessionByCharId(charId) != null) {
        return charId;
      }
      if (firstConnected < 0) {
        firstConnected = charId;
      }
    }
    if (firstConnected >= 0) {
      return firstConnected;
    }
    return p.members.keySet().iterator().next();
  }

  static LeaderReconcile mergeReconcile(LeaderReconcile first, LeaderReconcile second) {
    if (first == null
        || (first.after() == null && first.pruned().isEmpty() && first.abortedRun() == null)) {
      return second == null ? LeaderReconcile.NONE : second;
    }
    if (second == null
        || (second.after() == null && second.pruned().isEmpty() && second.abortedRun() == null)) {
      return first;
    }
    List<MemberSnapshot> pruned = new ArrayList<>(first.pruned().size() + second.pruned().size());
    pruned.addAll(first.pruned());
    pruned.addAll(second.pruned());
    PartyDungeonSync.RunTermination aborted =
        second.abortedRun() != null ? second.abortedRun() : first.abortedRun();
    return new LeaderReconcile(
        second.after(), pruned, first.leaderChanged() || second.leaderChanged(), aborted);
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

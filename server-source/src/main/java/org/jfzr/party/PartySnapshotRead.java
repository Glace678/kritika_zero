// 【职责】为队伍号或角色号读取当前队伍及队员资料。
// 【输入输出】从存活会话和角色资料生成公开的 PartySnapshot。
// 【不变量】资料查询不占队伍锁；只写回同一队伍、同一成员和同一会话。
// 【复核】角色解散并重建队伍时，旧查询不可覆盖新队伍状态。

package org.jfzr.party;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.party.PartyModels.MemberProfile;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyState.LeaderReconcile;
import org.jfzr.party.PartyState.MutableMember;
import org.jfzr.party.PartyState.MutableParty;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

final class PartySnapshotRead {
  private record Target(MutableMember member, Session session) {}
  private record Update(Target target, MemberProfile profile) {}

  private PartySnapshotRead() {}

  static PartySnapshot read(PartyState state, Map<Integer, MutableParty> index, int key) {
    MutableParty original = null;
    List<Target> targets = List.of();
    if (state.hasProfileResolver()) {
      synchronized (state) {
        original = index.get(key);
        if (original == null) {
          return null;
        }
        targets = orderedTargets(state, original);
      }
    }
    List<Update> updates = resolve(state, targets);
    PartySnapshot snapshot = null;
    LeaderReconcile expired = LeaderReconcile.NONE;
    synchronized (state) {
      MutableParty current = index.get(key);
      if (current != null) {
        expired = state.purgeExpiredDisconnectedLocked(current, state.nowMs());
        current = index.get(key);
        if (current != null) {
          if (current == original && !updates.isEmpty()) {
            applyCurrent(state, current, updates);
          }
          snapshot = current.snapshot();
        }
      }
    }
    state.broadcastLeaderReconcile(expired);
    return snapshot;
  }

  private static List<Update> resolve(PartyState state, List<Target> targets) {
    if (targets.isEmpty()) {
      return List.of();
    }
    List<Update> updates = new ArrayList<>(targets.size());
    for (Target target : targets) {
      MemberProfile profile = state.resolveProfile(target.session());
      if (profile != null) {
        updates.add(new Update(target, profile));
      }
    }
    return updates;
  }

  private static void applyCurrent(PartyState state, MutableParty party, List<Update> updates) {
    Map<Integer, Session> current = activeByMember(state, party);
    for (Update update : updates) {
      Target target = update.target();
      MutableMember member = target.member();
      // The same character can leave and join again while its profile is being read.
      if (party.members.get(member.charId) == member && current.get(member.charId) == target.session()) {
        member.applyProfile(update.profile(), target.session().currentStage());
      }
    }
  }

  static List<Session> memberSessions(PartyState state, MutableParty party) {
    List<Target> targets = orderedTargets(state, party);
    List<Session> sessions = new ArrayList<>(targets.size());
    for (Target target : targets) {
      sessions.add(target.session());
    }
    return sessions;
  }

  private static List<Target> orderedTargets(PartyState state, MutableParty party) {
    Map<Integer, Session> active = activeByMember(state, party);
    List<Target> targets = new ArrayList<>(active.size());
    for (MutableMember member : party.members.values()) {
      Session session = active.get(member.charId);
      if (session != null) {
        targets.add(new Target(member, session));
      }
    }
    return targets;
  }

  private static Map<Integer, Session> activeByMember(PartyState state, MutableParty party) {
    Map<Integer, Session> active = new HashMap<>(party.members.size());
    for (Session session : state.sessions.byStage(Stage.GAME)) {
      int id = session.characterId();
      if (id > 0 && party.members.containsKey(id) && PartyState.isActiveGameSession(session)) {
        active.putIfAbsent(id, session);
      }
    }
    return active;
  }
}

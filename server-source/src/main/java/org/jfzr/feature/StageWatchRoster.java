// 【模块职责】维护自有观战房间与观战角色的双向索引，不使用数据库或发送网络消息。
// 【上下游】房间持久化成功后由 StageWatchRooms 登记；切房、断线、关房从同一处注销。
// 【线程模型】两个索引只在同一把短锁下变更；检查通道状态在锁外，僵旧检查不能注销后到的新会话。
// 【修改提示】房间失效只移除属于该房的登记。离线观战可没有 Session，查成员可见其 ID，查活动会话时回收它。
package org.jfzr.feature;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.session.Session;

final class StageWatchRoster {
  private record Member(int id, long room, Session session) {}

  private final Map<Integer, Member> byCharacter = new HashMap<>();
  private final Map<Long, Set<Integer>> byRoom = new HashMap<>();

  synchronized void join(long room, int id, Session session) {
    leave(id);
    byCharacter.put(id, new Member(id, room, session));
    byRoom.computeIfAbsent(room, ignored -> ConcurrentHashMap.newKeySet()).add(id);
  }

  synchronized void leave(int id) {
    Member previous = byCharacter.remove(id);
    if (previous == null) {
      return;
    }
    Set<Integer> ids = byRoom.get(previous.room());
    ids.remove(id);
    if (ids.isEmpty()) {
      byRoom.remove(previous.room());
    }
  }

  synchronized void leaveSession(Session session) {
    Member member = byCharacter.get(session.characterId());
    if (member != null && member.session() == session) {
      leave(member.id());
    }
  }

  synchronized List<Session> close(long room) {
    Set<Integer> removed = byRoom.remove(room);
    if (removed == null) {
      return List.of();
    }
    List<Session> viewers = new ArrayList<>();
    for (int id : removed) {
      Session viewer = byCharacter.remove(id).session();
      if (viewer != null) {
        viewers.add(viewer);
      }
    }
    return viewers;
  }

  synchronized Set<Integer> ids(long room) {
    Set<Integer> members = byRoom.get(room);
    return members == null ? Set.of() : Set.copyOf(members);
  }

  private synchronized List<Member> snapshot(long room) {
    Set<Integer> ids = byRoom.get(room);
    if (ids == null) {
      return List.of();
    }
    List<Member> rows = new ArrayList<>(ids.size());
    for (int id : ids) {
      rows.add(byCharacter.get(id));
    }
    return rows;
  }

  private synchronized void leaveIfCurrent(Member previous) {
    if (byCharacter.get(previous.id()) == previous) {
      leave(previous.id());
    }
  }

  List<Session> sessions(long room) {
    List<Session> result = new ArrayList<>();
    for (Member member : snapshot(room)) {
      Session session = member.session();
      if (session == null || session.isRevoked() || (session.channel() != null && !session.channel().isActive())) {
        leaveIfCurrent(member);
      } else {
        result.add(session);
      }
    }
    return List.copyOf(result);
  }
}

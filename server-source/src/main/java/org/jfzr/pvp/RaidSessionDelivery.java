// 【模块职责】保存在线角色与会话的对应关系，负责断线和队友投递。
// 【上游与下游】角色通过原路由登记；连接退出时更新数据库，通知走自己的事件循环。
// 【线程与不变量】投递前核实仍是同一在线会话，不向已更换的连接写包。
// 【修改指南】改断连或广播要同时复测旧连接退出、交接与队伍成员表。
package org.jfzr.pvp;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class RaidSessionDelivery {
  private RaidSessionDelivery() {}

  private static final ConcurrentHashMap<Integer, Session> ACTIVE_SESSIONS = new ConcurrentHashMap<>();

  private record DisconnectEvent(
      int raidSerial, String leavingAccount, long newLeaderAccountId, boolean isDelay,
      long logoutTime, RaidInstanceStore.RaidSnapshot snapshot) {}

  static boolean hasActiveSession(int characterId) {
    return characterId > 0 && ACTIVE_SESSIONS.containsKey(characterId);
  }

  static void registerActiveSession(int characterId, Session session) {
    if (session == null || characterId <= 0) {
      return;
    }
    Channel channel = session.channel();
    if (channel == null || !channel.isActive() || session.isRevoked()
        || session.characterId() != characterId) {
      ACTIVE_SESSIONS.remove(characterId, session);
      return;
    }
    ACTIVE_SESSIONS.put(characterId, session);
  }

  private static boolean isDeliverableSession(int targetCharId, Session session) {
    if (session == null) {
      return false;
    }
    Channel channel = session.channel();
    if (channel == null || !channel.isActive() || session.isRevoked()
        || session.characterId() != targetCharId) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
      return false;
    }
    return true;
  }

  static void deliverToMemberAsync(int targetCharId, Packet packet) {
    if (targetCharId <= 0 || packet == null) {
      return;
    }
    Session session = ACTIVE_SESSIONS.get(targetCharId);
    if (!isDeliverableSession(targetCharId, session)) {
      return;
    }
    Channel channel = session.channel();
    EventLoop loop = channel.eventLoop();
    if (loop == null) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
      return;
    }
    int opcode = packet.opcode();
    byte[] bodyCopy = packet.body() == null ? new byte[0] : packet.body().clone();
    Runnable sendTask = () -> sendOnEventLoop(targetCharId, session, opcode, bodyCopy);
    if (loop.inEventLoop()) {
      sendTask.run();
      return;
    }
    try {
      loop.execute(sendTask);
    } catch (RejectedExecutionException rejected) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
      RaidInstanceService.log.debug("[raid] eventLoop rejected broadcast char={} op=0x{}",
          targetCharId, Integer.toHexString(opcode));
    } catch (RuntimeException failure) {
      RaidInstanceService.log.warn("[raid] broadcast schedule failed char={} op=0x{} err={}",
          targetCharId, Integer.toHexString(opcode), failure.getMessage());
    }
  }

  private static void sendOnEventLoop(
      int targetCharId, Session session, int opcode, byte[] bodyCopy) {
    if (!isDeliverableSession(targetCharId, session)) {
      return;
    }
    try {
      if (session.gate() != null && session.gate().intercept(opcode, bodyCopy)) {
        return;
      }
      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, bodyCopy);
      if (session.cryptEnabled()) {
        session.enc().encodeInPlace(
            frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
      }
      session.countTx(frame.length);
      session.countTxFrame();
      WriteBatchScope.write(session.channel(), frame);
    } catch (RuntimeException failure) {
      RaidInstanceService.log.warn("[raid] broadcast write failed char={} op=0x{} err={}",
          targetCharId, Integer.toHexString(opcode), failure.getMessage());
    }
  }

  static void broadcastToMembers(
      List<Integer> memberIds, int excludeCharId, Packet... packets) {
    if (memberIds == null || memberIds.isEmpty() || packets == null || packets.length == 0) {
      return;
    }
    for (int memberId : memberIds) {
      if (memberId <= 0 || memberId == excludeCharId) {
        continue;
      }
      for (Packet pkt : packets) {
        if (pkt != null) {
          deliverToMemberAsync(memberId, pkt);
        }
      }
    }
  }

  static void onDisconnect(P12WaveStateDao dao, int characterId) {
    if (characterId > 0) {
      ACTIVE_SESSIONS.remove(characterId);
    }
    if (dao == null || characterId <= 0) {
      return;
    }
    List<DisconnectEvent> events = dao.runAtomic(true, conn -> onDisconnectAtomic(conn, characterId));
    for (DisconnectEvent ev : events) {
      Packet leavePkt = RaidNotifications.encodeLeaveRaid(
          ev.raidSerial(), characterId, ev.leavingAccount(),
          ev.newLeaderAccountId(), ev.isDelay(), ev.logoutTime());
      String state = ev.snapshot().state();
      if (!"DISBANDED".equals(state) && !"FAILED".equals(state)) {
        broadcastToMembers(ev.snapshot().memberIds(), characterId, leavePkt, RaidNotifications.encodeSetRaidInfo(ev.snapshot()));
      } else {
        broadcastToMembers(ev.snapshot().memberIds(), characterId, leavePkt);
      }
    }
  }

  private static List<DisconnectEvent> onDisconnectAtomic(Connection conn, int characterId)
      throws SQLException {
    if (!RaidDirectory.hasRaidTable(conn)) {
      return List.of();
    }
    if (PvpMatchService.hasTable(conn, "raid_join_requester")) {
      RaidApplicationStore.deleteJoinRequester(conn, characterId);
    }
    RaidApplicationStore.deleteAllInvitesForCharacter(conn, characterId);
    if (!PvpMatchService.hasTable(conn, "raid_member")) {
      return List.of();
    }
    List<Integer> activeRaids = RaidInstanceStore.findActiveRaids(conn, characterId);
    if (activeRaids.isEmpty()) {
      return List.of();
    }
    long now = System.currentTimeMillis();
    List<DisconnectEvent> events = new ArrayList<>(activeRaids.size());
    for (int raidSerial : activeRaids) {
      DisconnectEvent ev = onDisconnectRaidAtomic(conn, raidSerial, characterId, now);
      if (ev != null) {
        events.add(ev);
      }
    }
    return events;
  }

  private static DisconnectEvent onDisconnectRaidAtomic(
      Connection conn, int raidSerial, int characterId, long now) throws SQLException {
    RaidLeadershipStore.RaidStateInfo info = RaidLeadershipStore.loadRaidStateInfo(conn, raidSerial);
    if (info == null) {
      return null;
    }
    boolean recruitOrFailed = "RECRUITING".equals(info.state()) || "FAILED".equals(info.state());
    boolean inProgress = "IN_PROGRESS".equals(info.state());
    if (!recruitOrFailed && !inProgress) {
      return null;
    }
    RaidRosterStore.MemberProfile leaving =
        RaidRosterStore.loadMemberProfile(conn, raidSerial, characterId);
    String leavingAccount = leaving != null && leaving.playerName() != null ? leaving.playerName() : "";
    if (inProgress) {
      RaidRosterStore.MemberDetail member =
          RaidRosterStore.loadMemberDetail(conn, raidSerial, characterId);
      if (member == null || member.isDelayed()) {
        return null;
      }
      if (!RaidLeadershipStore.markMemberDelayed(conn, raidSerial, characterId, now)) {
        return null;
      }
      RaidInstanceStore.RaidSnapshot snap = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
      if (snap == null || snap.memberIds().isEmpty()) {
        return null;
      }
      return new DisconnectEvent(raidSerial, leavingAccount, 0L, true, RaidInstanceService.toDotNetTicks(now), snap);
    }
    RaidRosterStore.removeMember(conn, raidSerial, characterId);
    RaidVoteStore.pruneKickVoteOnMemberExit(conn, raidSerial, characterId);
    RaidLeadershipStore.NextLeader next = RaidLeadershipStore.findNextOnlineMember(conn, raidSerial);
    long newLeaderAccountId = 0L;
    if (next == null) {
      RaidLeadershipStore.disbandRaid(conn, raidSerial, now);
    } else if (info.leaderId() == characterId) {
      RaidLeadershipStore.transferLeader(conn, raidSerial, next, now);
      newLeaderAccountId = next.accountId();
    }
    RaidInstanceStore.RaidSnapshot snap = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
    if (snap == null || snap.memberIds().isEmpty()) {
      return null;
    }
    return new DisconnectEvent(raidSerial, leavingAccount, newLeaderAccountId, false, 0L, snap);
  }
}

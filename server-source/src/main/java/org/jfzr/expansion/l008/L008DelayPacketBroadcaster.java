// 【模块职责】维护 L008 活跃会话注册表，负责 0xFA8B 延迟通知与 0x0432 团本信息编码及事件循环异步广播。
// 【上游入口与下游输出】仅由 L008DisconnectDelayManager 调用；通过 P12BinaryWireCodec 编码并经 Netty EventLoop 发送。
// 【线程模型与不变量】ConcurrentHashMap 维护会话；所有帧写入均投递至目标 Channel 所属 EventLoop，严禁在事务内同步写网。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改帧编码或派发策略后运行 L008DisconnectDelayRejoinTest 验证。
package org.jfzr.expansion.l008;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class L008DelayPacketBroadcaster {
  private static final Logger log = LoggerFactory.getLogger(L008DelayPacketBroadcaster.class);
  private static final ConcurrentHashMap<Integer, Session> ACTIVE_SESSIONS =
      new ConcurrentHashMap<>();

  private L008DelayPacketBroadcaster() {}

  static void registerSession(int characterId, Session session) {
    if (characterId <= 0 || session == null) {
      return;
    }
    if (!isUsableSession(characterId, session)) {
      ACTIVE_SESSIONS.remove(characterId, session);
      return;
    }
    ACTIVE_SESSIONS.put(characterId, session);
  }

  static void unregisterSession(int characterId) {
    if (characterId > 0) {
      ACTIVE_SESSIONS.remove(characterId);
    }
  }

  static void unregisterSession(int characterId, Session session) {
    if (characterId > 0 && session != null) {
      ACTIVE_SESSIONS.remove(characterId, session);
    }
  }

  static void clearSessions() {
    ACTIVE_SESSIONS.clear();
  }

  static Packet encodeNotifyDelayMember(
      int raidSerial, long accountId, int characterId,
      long logoutTimeMs, String channelId, String playerName) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("RaidSerial", raidSerial);
    fields.put("OidAccount", accountId);
    fields.put("OidPlayer", (long) characterId);
    fields.put("LogoutTime", logoutTimeMs);
    fields.put("ChannelId", channelId == null ? "" : channelId);
    fields.put("PlayerId", playerName == null ? "" : playerName);
    return P12BinaryWireCodec.encodeS2c(
        L008DisconnectDelayManager.S2C_NOTIFY_DELAY_RAID_MEMBER_INFO, fields);
  }

  static Packet encodeSetRaidInfo(
      int raidSerial, long leaderAccountId, String title, String state,
      String regionId, boolean isRecruit, int currentPhase, int progressPoint) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Serial", raidSerial);
    fields.put("LeaderOidAccount", leaderAccountId);
    fields.put("Title", title == null ? "" : title);
    fields.put("RaidState", raidStateCode(state));
    fields.put("RegionId", regionId == null ? "" : regionId);
    fields.put("WaitingVillageId", "");
    fields.put("IsRecruit", isRecruit);
    fields.put("StepNumber", currentPhase);
    fields.put("ClearLimitTime", 0L);
    fields.put("ProgressPoint", progressPoint);
    return P12BinaryWireCodec.encodeS2c(RaidInstanceService.S2C_SET_RAID_INFO, fields);
  }

  static void broadcastToMembers(List<Integer> memberIds, int excludeCharId, Packet packet) {
    if (memberIds == null || memberIds.isEmpty() || packet == null) {
      return;
    }
    for (int memberId : memberIds) {
      if (memberId > 0 && memberId != excludeCharId) {
        deliverAsync(memberId, packet);
      }
    }
  }

  private static int raidStateCode(String state) {
    if (state == null) {
      return 0;
    }
    return switch (state) {
      case "IN_PROGRESS" -> 1;
      case "CLEARED" -> 2;
      case "FAILED" -> 3;
      case "DISBANDED" -> 4;
      default -> 0;
    };
  }

  private static boolean isUsableSession(int targetCharId, Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    Channel channel = session.channel();
    if (channel == null || !channel.isActive()) {
      return false;
    }
    int boundCharId = session.characterId();
    return boundCharId <= 0 || boundCharId == targetCharId;
  }

  private static void deliverAsync(int targetCharId, Packet packet) {
    Session session = ACTIVE_SESSIONS.get(targetCharId);
    if (!isUsableSession(targetCharId, session)) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
      return;
    }
    EventLoop loop = session.channel().eventLoop();
    if (loop == null) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
      return;
    }
    int opcode = packet.opcode();
    byte[] bodyCopy = packet.body() == null ? new byte[0] : packet.body().clone();
    Runnable task = () -> writeFrameOnEventLoop(targetCharId, session, opcode, bodyCopy);
    if (loop.inEventLoop()) {
      task.run();
      return;
    }
    try {
      loop.execute(task);
    } catch (RejectedExecutionException rejected) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
      log.debug("[l008] eventLoop rejected send char={} op=0x{}",
          targetCharId, Integer.toHexString(opcode));
    } catch (RuntimeException failure) {
      log.warn("[l008] async send schedule failed char={} op=0x{} err={}",
          targetCharId, Integer.toHexString(opcode), failure.getMessage());
    }
  }

  private static void writeFrameOnEventLoop(
      int targetCharId, Session session, int opcode, byte[] bodyCopy) {
    if (!isUsableSession(targetCharId, session)) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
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
      log.warn("[l008] frame write failed char={} op=0x{} err={}",
          targetCharId, Integer.toHexString(opcode), failure.getMessage());
    }
  }
}

// 【模块职责】维护团本在线会话映射并向全团异步广播 0x0432/0xCD99/0x3105/0x0474 S2C 推送。
// 【上游入口与下游输出】启动期由 init(dao) 显式初始化，运行期由 L008AntiKickPolicyEngine/L008KickWireAdapter 与 RaidInstanceService 事件回调调用；经 Netty EventLoop 写入客户端通道。
// 【线程模型与不变量】ConcurrentHashMap 线程安全；严禁在 SQLite 事务内调用广播，所有发送均校验通道活跃且会话未吊销。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 S2C 字段或事件映射后运行 L008KickOpcodeAndBroadcastTest 与 PhaseEPvpRaidRegression。
package org.jfzr.expansion.l008;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008RaidStateReader.RaidFullSnapshot;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidEvent;
import org.jfzr.pvp.RaidInstanceService.RaidEventListener;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L008RaidS2cBroadcaster {
  public static final int S2C_SET_RAID_INFO = 0x0432;
  public static final int S2C_RAID_STAGE_CLEAR = 0x0474;
  public static final int S2C_UPDATE_RAID_STAGE_STATE = 0x3105;
  public static final int S2C_RAID_SYSTEM_MESSAGE = 0xCD99;

  private static final Logger log = LoggerFactory.getLogger(L008RaidS2cBroadcaster.class);
  private static final ConcurrentHashMap<Integer, Session> ACTIVE_SESSIONS =
      new ConcurrentHashMap<>();
  private static volatile P12WaveStateDao boundDao;
  private static volatile RaidEventListener previousListener;
  private static volatile RaidEventListener installedListener;

  private L008RaidS2cBroadcaster() {}

  public static synchronized void init(P12WaveStateDao dao) {
    bindDao(dao);
    attachListener();
  }

  public static void bindDao(P12WaveStateDao dao) {
    boundDao = dao;
  }

  public static void registerSession(Session session) {
    if (session == null) {
      return;
    }
    registerSession(session.characterId(), session);
  }

  public static void registerSession(int characterId, Session session) {
    if (characterId <= 0 || session == null) {
      return;
    }
    if (!isDeliverable(characterId, session)) {
      ACTIVE_SESSIONS.remove(characterId, session);
      return;
    }
    ACTIVE_SESSIONS.put(characterId, session);
  }

  public static void unregisterSession(int characterId) {
    if (characterId > 0) {
      ACTIVE_SESSIONS.remove(characterId);
    }
  }

  public static void clearSessions() {
    ACTIVE_SESSIONS.clear();
  }

  public static boolean hasActiveSession(int characterId) {
    Session session = ACTIVE_SESSIONS.get(characterId);
    return characterId > 0 && isDeliverable(characterId, session);
  }

  public static synchronized void attachListener() {
    if (installedListener != null && RaidInstanceService.eventListener() == installedListener) {
      return;
    }
    RaidEventListener existing = RaidInstanceService.eventListener();
    previousListener = existing;
    RaidEventListener listener = event -> {
      try {
        handleRaidEvent(event);
      } finally {
        if (existing != null) {
          existing.onEvent(event);
        }
      }
    };
    installedListener = listener;
    RaidInstanceService.setEventListener(listener);
  }

  public static synchronized void detachListener() {
    if (installedListener != null && RaidInstanceService.eventListener() == installedListener) {
      RaidInstanceService.setEventListener(previousListener);
    }
    installedListener = null;
    previousListener = null;
  }

  public static Packet encodeSetRaidInfo(RaidFullSnapshot snap) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Serial", snap.raidSerial());
    fields.put("LeaderOidAccount", snap.leaderAccountId());
    fields.put("Members", L008RaidStateReader.encodeMembers(snap.members()));
    fields.put("Title", snap.title());
    fields.put("RaidState", L008RaidStateReader.raidStateCode(snap.state()));
    fields.put("RegionId", snap.regionId());
    fields.put("WaitingVillageId", "");
    fields.put("IsRecruit", snap.isRecruit());
    fields.put("StepNumber", snap.currentPhase());
    fields.put("ClearLimitTime", 0L);
    fields.put("StageInfos", L008RaidStateReader.encodeStageInfos(snap));
    fields.put("ProgressPoint", snap.progressPoint());
    return P12BinaryWireCodec.encodeS2c(S2C_SET_RAID_INFO, fields);
  }

  public static Packet encodeRaidSystemMessage(int result, String message) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", result);
    fields.put("Message", message == null ? "" : message);
    return P12BinaryWireCodec.encodeS2c(S2C_RAID_SYSTEM_MESSAGE, fields);
  }

  public static Packet encodeUpdateRaidStageState(
      String stageId, int changeStageState, long stageStateStartTimeMs) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("StageId", stageId == null ? "" : stageId);
    fields.put("ChangeStageState", changeStageState);
    fields.put("StageStateStartTime", stageStateStartTimeMs);
    return P12BinaryWireCodec.encodeS2c(S2C_UPDATE_RAID_STAGE_STATE, fields);
  }

  public static Packet encodeRaidStageClear(
      String stageId,
      int clearCount,
      int stageState,
      int progressPoint,
      int raidState,
      int stepNumber,
      long nowMs) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("StageId", stageId == null ? "" : stageId);
    fields.put("ClearCount", Math.max(0, clearCount));
    fields.put("StageState", stageState);
    fields.put("ProgressPoint", Math.max(0, progressPoint));
    fields.put("NewClearLimitTime", 0L);
    fields.put("StageStateStartTime", nowMs);
    fields.put("RaidState", raidState);
    fields.put("StepNumber", Math.max(0, stepNumber));
    fields.put("ClearParty", 0);
    fields.put("ClearPlayerId", "");
    return P12BinaryWireCodec.encodeS2c(S2C_RAID_STAGE_CLEAR, fields);
  }

  public static void broadcastRaidInfo(RaidFullSnapshot snap, int excludeCharId) {
    if (snap == null || snap.members().isEmpty()) {
      return;
    }
    broadcastToMembers(snap.memberIds(), excludeCharId, encodeSetRaidInfo(snap));
  }

  public static void broadcastSystemMessage(
      List<Integer> memberIds, int excludeCharId, int result, String message) {
    if (memberIds == null || memberIds.isEmpty()) {
      return;
    }
    broadcastToMembers(memberIds, excludeCharId, encodeRaidSystemMessage(result, message));
  }

  public static void sendSystemMessageTo(int characterId, int result, String message) {
    deliverToMemberAsync(characterId, encodeRaidSystemMessage(result, message));
  }

  public static void broadcastToMembers(
      List<Integer> memberIds, int excludeCharId, Packet... packets) {
    if (memberIds == null || memberIds.isEmpty() || packets == null || packets.length == 0) {
      return;
    }
    for (int memberId : memberIds) {
      if (memberId <= 0 || memberId == excludeCharId) {
        continue;
      }
      for (Packet packet : packets) {
        if (packet != null) {
          deliverToMemberAsync(memberId, packet);
        }
      }
    }
  }

  public static void deliverToMemberAsync(int targetCharId, Packet packet) {
    if (targetCharId <= 0 || packet == null) {
      return;
    }
    Session session = ACTIVE_SESSIONS.get(targetCharId);
    if (!isDeliverable(targetCharId, session)) {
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
    Runnable sendTask = () -> sendOnEventLoop(targetCharId, session, opcode, bodyCopy);
    if (loop.inEventLoop()) {
      sendTask.run();
      return;
    }
    try {
      loop.execute(sendTask);
    } catch (RejectedExecutionException rejected) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
      log.debug("[l008-raid] eventLoop rejected char={} op=0x{}",
          targetCharId, Integer.toHexString(opcode));
    } catch (RuntimeException failure) {
      log.warn("[l008-raid] schedule broadcast failed char={} op=0x{} err={}",
          targetCharId, Integer.toHexString(opcode), failure.getMessage());
    }
  }

  private static void handleRaidEvent(RaidEvent event) {
    if (event == null || boundDao == null) {
      return;
    }
    if (event.type() != RaidEventType.STAGE_ADVANCED && event.type() != RaidEventType.CLEARED) {
      return;
    }
    RaidFullSnapshot snap =
        L008RaidStateReader.loadSnapshotReadOnly(boundDao, event.raidSerial());
    if (snap == null || snap.members().isEmpty()) {
      return;
    }
    long now = event.timestampMs() > 0L ? event.timestampMs() : System.currentTimeMillis();
    String stageId = event.detail() == null ? "" : event.detail();
    Packet infoPkt = encodeSetRaidInfo(snap);
    if (event.type() == RaidEventType.STAGE_ADVANCED) {
      Packet stagePkt = encodeUpdateRaidStageState(stageId, 2, now);
      broadcastToMembers(snap.memberIds(), 0, stagePkt, infoPkt);
      return;
    }
    Packet clearPkt = encodeRaidStageClear(
        stageId, 1, 2, snap.progressPoint(),
        L008RaidStateReader.raidStateCode(snap.state()), snap.currentPhase(), now);
    broadcastToMembers(snap.memberIds(), 0, clearPkt, infoPkt);
  }

  private static boolean isDeliverable(int targetCharId, Session session) {
    if (session == null) {
      return false;
    }
    Channel channel = session.channel();
    return channel != null
        && channel.isActive()
        && !session.isRevoked()
        && session.characterId() == targetCharId;
  }

  private static void sendOnEventLoop(
      int targetCharId, Session session, int opcode, byte[] bodyCopy) {
    if (!isDeliverable(targetCharId, session)) {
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
      log.warn("[l008-raid] broadcast write failed char={} op=0x{} err={}",
          targetCharId, Integer.toHexString(opcode), failure.getMessage());
    }
  }
}

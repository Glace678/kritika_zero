// 【模块职责】维护组队小游戏房间会话索引，向同房在线成员安全广播状态帧与 5 条原版 S2C 主动推送。
// 【上游入口与下游输出】PartyMiniGameService 在 SQLite 事务提交后调用；默认经 Netty 通道组帧发包，测试可注入收集器。
// 【线程模型与不变量】基于 ConcurrentHashMap 线程安全；严禁在事务锁内调用，单会话异常隔离且不向发起者发重复主回包。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更推送字段或会话清理后运行 PhaseEPvpRaidRegression 与 DisconnectCleanupLifecycleRegression。
package org.jfzr.pvp;

import io.netty.channel.Channel;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PartyMiniGameBroadcaster {
  private static final Logger log = LoggerFactory.getLogger(PartyMiniGameBroadcaster.class);

  public static final int S2C_SELECT_MODE = 16942;
  public static final int S2C_END_EVENT_STAGE = 19732;
  public static final int S2C_END = 21176;
  public static final int S2C_KICK = 25149;
  public static final int S2C_TILE_REWARD = 30382;
  public static final int S2C_CHANGED_EVENT_POINT = 39165;
  public static final int S2C_READY = 47970;
  public static final int S2C_LEAVE = 55158;
  public static final int S2C_ACTION = 55283;
  public static final int S2C_GOAL_EVENT_STAGE = 62024;
  public static final int S2C_START = 64391;

  public static final int END_TYPE_NORMAL = 0;
  public static final int END_TYPE_EARLY_CLOSE = 1;

  private static final ConcurrentHashMap<Long, ConcurrentHashMap<Integer, Session>> ROOM_SESSIONS =
      new ConcurrentHashMap<>();
  private static volatile BiConsumer<Session, Packet> packetSender =
      PartyMiniGameBroadcaster::sendToSessionChannel;

  private PartyMiniGameBroadcaster() {}

  public static void setPacketSender(BiConsumer<Session, Packet> sender) {
    packetSender = sender != null ? sender : PartyMiniGameBroadcaster::sendToSessionChannel;
  }

  public static void resetPacketSender() {
    packetSender = PartyMiniGameBroadcaster::sendToSessionChannel;
  }

  public static void register(long matchId, int characterId, Session session) {
    if (matchId <= 0L || characterId <= 0 || session == null) {
      return;
    }
    ROOM_SESSIONS
        .computeIfAbsent(matchId, ignored -> new ConcurrentHashMap<>())
        .put(characterId, session);
  }

  public static Session unregister(long matchId, int characterId) {
    if (matchId <= 0L || characterId <= 0) {
      return null;
    }
    Session[] removed = new Session[1];
    ROOM_SESSIONS.computeIfPresent(
        matchId,
        (key, members) -> {
          removed[0] = members.remove(characterId);
          return members.isEmpty() ? null : members;
        });
    return removed[0];
  }

  public static Map<Integer, Session> clearRoom(long matchId) {
    if (matchId <= 0L) {
      return Map.of();
    }
    ConcurrentHashMap<Integer, Session> removed = ROOM_SESSIONS.remove(matchId);
    return removed == null ? Map.of() : Map.copyOf(removed);
  }

  public static int roomSessionCount(long matchId) {
    ConcurrentHashMap<Integer, Session> members = ROOM_SESSIONS.get(matchId);
    return members == null ? 0 : members.size();
  }

  public static boolean hasRoom(long matchId) {
    return ROOM_SESSIONS.containsKey(matchId);
  }

  public static int resolveSerial(long matchId, int characterId) {
    if (characterId <= 0) {
      return 0;
    }
    ConcurrentHashMap<Integer, Session> members = ROOM_SESSIONS.get(matchId);
    if (members == null) {
      return characterId;
    }
    return resolveSerialFromSession(members.get(characterId), characterId);
  }

  public static int resolveSerialFromSession(Session session, int fallbackCharacterId) {
    if (session != null && session.playerSerial() > 0) {
      return session.playerSerial();
    }
    return fallbackCharacterId;
  }

  public static void broadcastReplyToOthers(
      long matchId, int excludeCharacterId, int s2cOpcode, Map<String, Object> overrides) {
    if (matchId <= 0L || s2cOpcode <= 0) {
      return;
    }
    ConcurrentHashMap<Integer, Session> members = ROOM_SESSIONS.get(matchId);
    if (members == null || members.isEmpty()) {
      return;
    }
    Packet packet = P12BinaryWireCodec.encodeS2c(s2cOpcode, overrides);
    deliverToMap(members, excludeCharacterId, packet);
  }

  public static void broadcastToAll(long matchId, Packet packet) {
    if (matchId <= 0L || packet == null) {
      return;
    }
    ConcurrentHashMap<Integer, Session> members = ROOM_SESSIONS.get(matchId);
    if (members == null || members.isEmpty()) {
      return;
    }
    deliverToMap(members, 0, packet);
  }

  public static void broadcastToOthers(long matchId, int excludeCharacterId, Packet packet) {
    if (matchId <= 0L || packet == null) {
      return;
    }
    ConcurrentHashMap<Integer, Session> members = ROOM_SESSIONS.get(matchId);
    if (members == null || members.isEmpty()) {
      return;
    }
    deliverToMap(members, excludeCharacterId, packet);
  }

  public static void deliverToMap(
      Map<Integer, Session> members, int excludeCharacterId, Packet packet) {
    if (members == null || members.isEmpty() || packet == null) {
      return;
    }
    for (Map.Entry<Integer, Session> entry : members.entrySet()) {
      if (excludeCharacterId > 0 && entry.getKey() == excludeCharacterId) {
        continue;
      }
      sendSafe(entry.getValue(), packet);
    }
  }

  public static void sendSafe(Session session, Packet packet) {
    if (session == null || packet == null) {
      return;
    }
    try {
      packetSender.accept(session, packet);
    } catch (RuntimeException failure) {
      log.warn(
          "[minigame-broadcast] failed to deliver s2c op=0x{} to session={}: {}",
          Integer.toHexString(packet.opcode()).toUpperCase(),
          session.id(),
          failure.getMessage());
    }
  }

  public static Packet encodeLeave(String playerId, int actorSerial, int nextActorSerial) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("PlayerId", playerId == null ? "" : playerId);
    fields.put("ActorSerial", actorSerial);
    fields.put("NextActorSerial", nextActorSerial);
    return P12BinaryWireCodec.encodeS2c(S2C_LEAVE, fields);
  }

  public static Packet encodeEnd(int endType) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("EndType", endType);
    return P12BinaryWireCodec.encodeS2c(S2C_END, fields);
  }

  public static Packet encodeKick() {
    return P12BinaryWireCodec.encodeS2c(S2C_KICK, Map.of());
  }

  public static Packet encodeAction(
      int actorSerial, int totalTurnCount, int diceNumber, int newPosition,
      int timeOverCount, int nextActorSerial) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", 0);
    fields.put("ActorSerial", actorSerial);
    fields.put("TotalTurnCount", Math.max(0L, (long) totalTurnCount));
    fields.put("DiceNumber", Math.max(0L, (long) diceNumber));
    fields.put("NewPosition", Math.max(0L, (long) newPosition));
    fields.put("TimeOverCount", Math.max(0L, (long) timeOverCount));
    fields.put("NextActorSerial", nextActorSerial);
    return P12BinaryWireCodec.encodeS2c(S2C_ACTION, fields);
  }

  public static Packet encodeTileReward(
      int actorSerial, String itemId, long count, long tilePosition) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("ActorSerial", actorSerial);
    fields.put("ItemId", itemId == null ? "" : itemId);
    fields.put("Count", Math.max(0L, count));
    fields.put("TilePosition", Math.max(0L, tilePosition));
    return P12BinaryWireCodec.encodeS2c(S2C_TILE_REWARD, fields);
  }

  public static Packet encodeChangedEventPoint(long matchId, Map<Integer, Integer> scoresByCharId) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>();
    if (scoresByCharId != null) {
      for (Map.Entry<Integer, Integer> entry : scoresByCharId.entrySet()) {
        int actorSerial = resolveSerial(matchId, entry.getKey());
        byte[] key = new PacketWriter().u32(actorSerial).toByteArray();
        byte[] value = new PacketWriter().u32(Math.max(0, entry.getValue())).toByteArray();
        entries.add(Map.entry(key, value));
      }
    }
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("EventPoints", ContainerPayload.mapOf(entries));
    return P12BinaryWireCodec.encodeS2c(S2C_CHANGED_EVENT_POINT, fields);
  }

  private static void sendToSessionChannel(Session session, Packet packet) {
    if (session == null || packet == null) {
      return;
    }
    Channel channel = session.channel();
    if (channel == null || !channel.isActive()) {
      return;
    }
    if (channel.eventLoop() != null && !channel.eventLoop().inEventLoop()) {
      byte[] rawBody = packet.body();
      Packet copy = new Packet(packet.opcode(), rawBody == null ? null : rawBody.clone());
      enqueueOnEventLoop(channel, session, copy);
      return;
    }
    writeFrameOnLoop(channel, session, packet);
  }

  private static void enqueueOnEventLoop(Channel channel, Session session, Packet copy) {
    try {
      channel
          .eventLoop()
          .execute(
              () -> {
                if (channel.isActive()) {
                  writeFrameOnLoop(channel, session, copy);
                }
              });
    } catch (RejectedExecutionException rejected) {
      log.warn(
          "[minigame-broadcast] event loop rejected s2c op=0x{} for session={}",
          Integer.toHexString(copy.opcode()).toUpperCase(),
          session.id());
    }
  }

  private static void writeFrameOnLoop(Channel channel, Session session, Packet packet) {
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
    if (session.cryptEnabled()) {
      session
          .enc()
          .encodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
    }
    session.countTx(frame.length);
    session.countTxFrame();
    WriteBatchScope.write(channel, frame);
  }
}

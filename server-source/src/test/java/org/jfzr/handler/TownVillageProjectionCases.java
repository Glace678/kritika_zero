// 【模块职责】用已有PhaseB隔离会话验证普通村庄负载时的可见角色、原生位置包及真实返回点。
/* 【上下游】沿GameHandler正常加载消息，合成角色全新SQLite；不得用于原客户端或实际玩家。
 * 【不变量】只发布同场景可见且已有姿态的另一角色，保持角色先于位置；不触碰原账号和保护逻辑。
 * 【复核】与原PhaseB普通模式同JDK；两种AOI布局分别实测。 */
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class TownVillageProjectionCases {
  private static final int LOAD = 0xFE97;
  private static final int OTHER = 24299;
  private static final int POSITIONS = 3872;

  private TownVillageProjectionCases() {}

  public static void run(GameContext context, GameHandler handler, Session viewer,
      EmbeddedChannel channel, Database database) throws Exception {
    seedPeers(database);
    viewer.currentStage("Ep01Village01");
    viewer.combatSector("Sector01");
    viewer.villageEntry(true);
    viewer.villageASent(false);
    context.sessions().add(viewer);
    List<Session> peers = new ArrayList<>();
    try {
      handler.onPacket(viewer, new Packet(LOAD, new byte[0]));
      drain(channel);
      require(viewer.sceneIdentity() != null && viewer.scenePosition() != null,
          "ordinary first village load must establish the viewer scene");
      peers.add(peer(context, handler, viewer, 2, true, true));
      peers.add(peer(context, handler, viewer, 3, false, true));
      peers.add(peer(context, handler, viewer, 4, true, false));
      viewer.villageASent(false);
      handler.onPacket(viewer, new Packet(LOAD, new byte[0]));
      verifyNeighbors(drain(channel), peers.getFirst().playerSerial());
      context.sessions().remove(peers.getFirst());
      if (handler.aoi != null) {
        handler.aoi.forget(peers.getFirst());
      }
      viewer.villageASent(false);
      handler.onPacket(viewer, new Packet(LOAD, new byte[0]));
      require(drain(channel).stream().noneMatch(packet -> packet.opcode() == OTHER
          || packet.opcode() == POSITIONS), "no eligible peer must emit no peer or position frame");
      verifyReturn(context, handler, viewer);
      System.out.println("PASS ordinary village neighbors, wire order, empty next load and return fallback");
    } finally {
      for (Session peer : peers) {
        closePeer(context, handler, peer);
      }
      context.sessions().remove(viewer);
    }
  }

  private static void closePeer(GameContext context, GameHandler handler, Session peer) {
    if (handler.aoi != null) {
      handler.aoi.forget(peer);
    }
    if (context.sessions().get(peer.id()) != null) {
      context.sessions().remove(peer);
    }
    ((EmbeddedChannel) peer.channel()).finishAndReleaseAll();
  }

  private static void verifyReturn(GameContext context, GameHandler handler, Session viewer) {
    var character = context.characters().findById((long) viewer.characterId());
    require(context.stageInfos().setting("default_village").equals(
        TownServiceRouter.returnVillageFor(handler, null)), "default return village");
    context.progress().recordVillageEnter(character.id(), "OwnedLastVillage");
    require("OwnedLastVillage".equals(TownServiceRouter.returnVillageFor(handler, character)),
        "persisted progress is used without a departure");
    context.stageLicenses().recordEntry(character.id(), "Ep01Stage01", "NORMAL", "OwnedOriginVillage");
    require("OwnedOriginVillage".equals(TownServiceRouter.returnVillageFor(handler, character)),
        "most recent ordinary departure takes precedence over last progress");
  }

  private static void seedPeers(Database database) throws Exception {
    try (var connection = database.open();
        var account = connection.prepareStatement(
            "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(?,?,?,0,0)");
        var role = connection.prepareStatement(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
            + " VALUES(?,?,0,?,1,1,0,0)")) {
      for (int id = 2; id <= 4; id++) {
        account.setInt(1, id);
        account.setString(2, "owned-town-" + id);
        account.setString(3, "synthetic-unused");
        require(account.executeUpdate() == 1, "owned fixture account");
        role.setInt(1, id);
        role.setInt(2, id);
        role.setString(3, "OwnedTownPeer" + id);
        require(role.executeUpdate() == 1, "owned fixture role");
      }
    }
  }

  private static Session peer(GameContext context, GameHandler handler, Session viewer,
      int id, boolean sameSector, boolean identity) {
    var actor = new Session("owned-town-peer-" + id, new EmbeddedChannel(), Stage.GAME);
    actor.account("owned-town-" + id);
    actor.accountId((long) id);
    actor.playerSerial(1000 + id);
    actor.selectCharacter(context.characters().findById(id));
    actor.currentStage(viewer.currentStage());
    actor.combatSector(sameSector ? viewer.combatSector() : "OtherOwnedSector");
    actor.villageEntry(true);
    actor.identityFrameSent(identity);
    actor.villageASent(true);
    float[] point = viewer.scenePosition();
    actor.sceneIdentity(new RoleBusinessFrames.Scene(1000 + id, 1, 1, "town",
        point[0] + 1f, point[1], point[2], 0f, 0f, 1f, 1f, 1f, 1f, id, false, true));
    actor.scenePosition(new float[] {point[0] + 1f, point[1], point[2]});
    actor.sceneDirection(new float[] {0f, 0f, 1f});
    context.sessions().add(actor);
    if (handler.aoi != null) {
      handler.aoi.update(actor);
    }
    return actor;
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Packet> output = new ArrayList<>();
    for (Object message = channel.readOutbound(); message != null; message = channel.readOutbound()) {
      consumeFrame(message, output);
    }
    return output;
  }

  private static void consumeFrame(Object message, List<Packet> output) {
    if (!(message instanceof ByteBuf buffer)) {
      return;
    }
    try {
      frames(buffer, output);
    } finally {
      buffer.release();
    }
  }

  private static void frames(ByteBuf buffer, List<Packet> output) {
    byte[] bytes = new byte[buffer.readableBytes()];
    buffer.readBytes(bytes);
    for (int offset = 0; offset + 6 <= bytes.length; ) {
      int size = u16(bytes, offset);
      require(size >= 6 && offset + size <= bytes.length, "normal encoded frame bounds");
      output.add(new Packet(u16(bytes, offset + 4), Arrays.copyOfRange(bytes, offset + 6, offset + size)));
      offset += size;
    }
  }

  private static int u16(byte[] bytes, int offset) {
    return (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
  }

  private static void verifyNeighbors(List<Packet> frames, int serial) {
    List<Packet> peers = frames.stream().filter(packet -> packet.opcode() == OTHER).toList();
    List<Packet> positions = frames.stream().filter(packet -> packet.opcode() == POSITIONS).toList();
    require(peers.size() == 1 && positions.size() == 1, "exactly one eligible neighbor and position frame");
    require(frames.indexOf(peers.getFirst()) < frames.indexOf(positions.getFirst()), "peer precedes its position");
    Map<String, Object> other = RoleOtherPlayerNativeCodec.decode(peers.getFirst().body()).values();
    require(Arrays.equals(RoleOtherPlayerNativeCodec.encode(other), peers.getFirst().body()),
        "other player native roundtrip");
    var player = (Map<?, ?>) other.get("Player");
    require(((Number) player.get("Serial")).intValue() == serial, "unexpected visible neighbor");
    Map<String, Object> decoded =
        StageLifecycleNativeCodec.decode(POSITIONS, positions.getFirst().body()).values();
    require(Arrays.equals(StageLifecycleNativeCodec.encode(POSITIONS, decoded), positions.getFirst().body()),
        "position native roundtrip");
    var rows = (List<?>) decoded.get("Positions");
    require(rows.size() == 1, "exactly one position");
    var value = (Map<?, ?>) ((Map<?, ?>) rows.getFirst()).get("Value");
    require(((Number) value.get("Serial")).intValue() == serial, "position serial must match player");
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}

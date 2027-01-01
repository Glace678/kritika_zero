// 【模块职责】组合 P9 请求结果与本地只读状态，生成回复正文。
// 【上游入口与下游输出】Phase9GameplayRouter 调用；角色选择等数据读 p9_selection，并交复合序列化器。
// 【线程模型与不变量】状态按同一角色读取；输出不是服务执行或已记账证明。
// 【安全修改指南（供人类与轻量 AI 阅读）】检查过期时间、空列表和失败码，勿用默认回复掩盖业务缺口。

package org.jfzr.feature;

import static org.jfzr.feature.Phase9Payloads.*;
import static org.jfzr.protocol.Phase9Wire.wide;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import org.jfzr.expansion.l014.L014PetStorageService;
import org.jfzr.protocol.*;

/** Binary branch descriptors cross-checked with the supplied offline client reference. */
final class Phase9Replies {
  private Phase9Replies() {}

  private static void selectionReply(
      Phase9Endgame phase9Endgame, PacketWriter packetWriter, int op, int actor) throws Exception {
    int kind = 0, active = 0;
    String id = "";
    long exp = 0;
    try (var currentConnection = phase9Endgame.db.open();
        var findP =
            currentConnection.prepareStatement(
                "SELECT kind,active,id,expires FROM p9_selection WHERE owner=?")) {
      findP.setLong(1, phase9Endgame.who);
      try (var rs = findP.executeQuery()) {
        if (rs.next()) {
          kind = rs.getInt(1);
          active = rs.getInt(2);
          id = rs.getString(3);
          long seconds = rs.getLong(4);
          if (seconds != Long.MAX_VALUE) {
            exp =
                LoginProtocolCodec.appleMicroseconds(
                    java.time.LocalDateTime.ofEpochSecond(seconds, 0, java.time.ZoneOffset.UTC));
          }
        }
      }
    }
    packetWriter.u32(kind);
    if (op == 0xE292) {
      packetWriter.u8(active).u32(actor);
    }

    wide(packetWriter, id);
    if (op == 0xE292 || op == 0x31E4) {
      time(packetWriter, "ExpireTime", exp);
    }

    if (op != 0x9631) {
      time(packetWriter, "CoolDownEndTime", 0);
    }
  }

  private static void cardReply(
      Phase9Endgame phase9Endgame,
      Phase9Wire.Request request,
      PacketWriter packetWriter,
      int op,
      int status)
      throws Exception {
    if (op == 0x1CDC) {
      packetWriter.u32(request.i(0));
    }

    if (op == 0x9077) {
      packetWriter.u64(request.oid(0));
    }

    cards(phase9Endgame, packetWriter, status == 0);
    if (op == 0x7151 || op == 0x135B || op == 0x4FBB) {
      redrawn(phase9Endgame, packetWriter, "RedrawCardCollectionCards", status == 0);
    }

    if (op == 0x9510 || op == 0xF3B8 || op == 0x7151 || op == 0x135B) {
      long points =
          phase9Endgame.read(
              connection ->
                  Phase9Endgame.one(
                      connection,
                      "SELECT coalesce(sum(v),0) FROM p9_traits" + " WHERE owner=? AND k='points'",
                      phase9Endgame.who));
      packetWriter.u32(points).u32(0).u32(0);
    }
  }

  static List<Packet> encodeAll(
      Phase9Endgame phase9Endgame,
      Phase9Wire.Request request,
      int actor,
      int status,
      int value,
      Phase9ResponseData data)
      throws Exception {
    Phase9Endgame.require(request != null && request.shape() != null && data != null && status >= 0);
    if (request.shape().response() == 0) {
      return List.of();
    }
    if (request.shape().opcode() == 0x54C1 && status == 0 && data.petSlots().size() > 1) {
      var packets = new ArrayList<Packet>(data.petSlots().size());
      for (Phase9ResponseData.Pet slotState : data.petSlots()) {
        PacketWriter packetWriter = new PacketWriter();
        explore(packetWriter, 0x54C1, 0, slotState);
        Phase9Endgame.require(packetWriter.size() < 65520);
        packets.add(new Packet(request.shape().response(), packetWriter.toByteArray()));
      }
      return List.copyOf(packets);
    }
    return List.of(encode(phase9Endgame, request, actor, status, value, data));
  }

  private static void startFishingReply(PacketWriter packetWriter, int status, int value) {
    float waitingSeconds = 0.0f;
    if (status == 0) {
      waitingSeconds =
          value > 0 ? (float) value : Phase9HomesteadActivities.DEFAULT_FISHING_WAITING_SECONDS;
    }
    packetWriter
        .u32(Float.floatToIntBits(waitingSeconds))
        .u32(Float.floatToIntBits(0.0f));
    wide(packetWriter, "");
    packetWriter
        .u32(Float.floatToIntBits(0.0f))
        .u32(Float.floatToIntBits(0.0f))
        .u32(0)
        .u32(0)
        .u8(0);
  }

  private static int petitionRemainSeconds(Phase9Endgame phase9Endgame, int status)
      throws Exception {
    if (status == 0) {
      return 60;
    }
    long now = phase9Endgame.now();
    long lastCreated =
        phase9Endgame.read(
            connection ->
                Phase9Endgame.one(
                    connection,
                    "SELECT coalesce(max(created), 0) FROM p9_tickets WHERE owner=? AND created>?",
                    phase9Endgame.who,
                    now - 60));
    if (lastCreated <= 0) {
      return 0;
    }
    return (int) Math.max(0L, Math.min(60L, 60L - (now - lastCreated)));
  }

  static Packet encode(
      Phase9Endgame phase9Endgame,
      Phase9Wire.Request request,
      int actor,
      int status,
      int value,
      Phase9ResponseData data)
      throws Exception {
    Phase9Endgame.require(request != null && request.shape() != null && data != null && status >= 0);
    int op = request.shape().opcode();
    PacketWriter packetWriter = new PacketWriter();
    if (op != 0x70F6 && op != 0x38E8 && op != 0xCCEF && op != 0x54C1 && op != 0xB1CA) {
      packetWriter.u32(status);
    }

    switch (op) {
      case 0x3C1B -> startFishingReply(packetWriter, status, value);
      case 0xFCA0 -> packetWriter.u32(request.i(0));
      case 0xB4D4 -> packetWriter.u8(0).u8(0);
      case 0xF077, 0x9E6C -> {}
      case 0xDF8A -> packetWriter.u8(request.i(1)).u64(request.oid(0));
      case 0xC50F -> packetWriter.u32(petitionRemainSeconds(phase9Endgame, status));
      case 0x70F6 -> packetWriter.u8(value > 0 ? 1 : 0);
      case 0x38E8 -> wide(packetWriter, request.text(1)).u32(status);
      case 0x544F, 0x1CDC, 0x9077, 0x9510, 0xF3B8, 0x7151, 0x135B, 0x4FBB -> {
        cardReply(phase9Endgame, request, packetWriter, op, status);
      }
      case 0x70E6 -> wide(packetWriter, request.text(0));
      case 0x2267 -> wide(packetWriter, request.text(1)).u32(value);
      case 0xAA10 -> {
        group(
            wide(packetWriter, request.text(0)).u32(value).u32(value),
            "DetailGrowthRate",
            false,
            value);
        for (int i = 0; i < value; i++) {
          packetWriter.u32(1);
        }
      }
      case 0xB5E2 -> redrawn(phase9Endgame, packetWriter, "Cards", status == 0);
      case 0xE292, 0xE9F1, 0x31E4, 0x9631 -> {
        selectionReply(phase9Endgame, packetWriter, op, actor);
      }
      case 0x5B01, 0xB7E4 -> wide(packetWriter, data.crest);
      case 0x24FC, 0x3913, 0x4496, 0x632F, 0x0BA8, 0x4C4B, 0x9D6A -> souls(packetWriter, op, data);
      case 0xD652 -> {
        // CLEAN_ROOM_XML：成功回包必须携带已校验槽位与非空 Infos；失败回包归零选中槽位，不回显越界入参。
        if (status == 0) {
          Phase9Endgame.require(
              value >= 0 && value < Phase9ForceCatalog.MAX_CUBE_COUNT && !data.cubes.isEmpty());
          cubes(packetWriter, value, data);
        } else {
          cubes(packetWriter, 0, data);
        }
      }
      case 0x1192 -> {
        Phase9Endgame.require(request.fields().size() == 2);
        int forceId = request.i(0);
        if (status == 0) {
          Phase9Endgame.require(forceId != 0);
        }
        change(packetWriter, status == 0 ? forceId : 0, data);
      }
      case 0xCCEF, 0x54C1 -> explore(packetWriter, op, status, data);
      case 0x3356, 0x7373, 0xB1CA, 0x5D37, 0x3894, 0x4498 ->
          Phase9MarketPayloads.write(
              packetWriter, request, status, data.market, phase9Endgame.now());
      default -> throw new IllegalArgumentException("no P9 response schema");
    }
    Phase9Endgame.require(packetWriter.size() < 65520);
    return new Packet(request.shape().response(), packetWriter.toByteArray());
  }

  static Packet plantAccountSync(Phase9Endgame phase9Endgame) throws Exception {
    Phase9Plants.AccountPlantSync sync = Phase9Plants.loadAccountSync(phase9Endgame);
    List<Map<String, Object>> harvested = new ArrayList<>(sync.harvestedPlants().size());
    for (var entry : sync.harvestedPlants().entrySet()) {
      harvested.add(Map.of("Key", entry.getKey(), "Value", entry.getValue()));
    }
    List<Map<String, Object>> rewarded = new ArrayList<>(sync.rewardedCollectionIndices().size());
    for (int index : sync.rewardedCollectionIndices()) {
      rewarded.add(Map.of("Value", index));
    }
    Map<String, Object> state = new LinkedHashMap<>();
    state.put("HarvestedPlants", harvested);
    state.put("RewardedPlantCollectionIndices", rewarded);
    return new Packet(0xC911, NativeStructuredCodec.encode(0xC911, state));
  }

  static Packet petStorageUpdate(Connection connection, long owner) throws SQLException {
    return L014PetStorageService.encodeUpdatePetStorage0x9912(
        L014PetStorageService.listStorageEntries(connection, owner));
  }
}

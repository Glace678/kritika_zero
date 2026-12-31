// 【模块职责】解析全部 17 条 PartySystem 上行二进制帧并分派至 PartyRuntimeService。
// 【上游入口与下游输出】PartyRuntimeService.handle 调用 dispatch；读取载荷后转调对应组队生命周期方法。
// 【线程模型与不变量】无共享可变状态；每帧独立 PacketReader，仅读取已校验的协议字段顺序。
// 【安全修改指南（供人类与轻量 AI 阅读）】增改字段须核对 p12_wire_schemas.tsv，勿绕过服务层权限与锁检查。

package org.jfzr.party;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.BiConsumer;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class PartyWireDispatcher {
  private static final Logger LOG = LoggerFactory.getLogger(PartyWireDispatcher.class);

  private PartyWireDispatcher() {}

  static void dispatch(
      PartyRuntimeService service,
      Session sender,
      int opcode,
      PacketReader r,
      BiConsumer<Session, Packet> sink) {
    switch (opcode) {
      case PartyModels.OP_C2S_REQUEST_CREATE_PARTY -> onCreate(service, sender, r, sink);
      case PartyModels.OP_C2S_CHANGE_ENTER_WAITING_STATE ->
          service.setReady(sender, r.remaining() > 0 && r.u8() != 0);
      case PartyModels.OP_C2S_INVITE -> service.invite(sender, readOptStr(r));
      case PartyModels.OP_C2S_REQUEST_MY_PARTY_INFO -> onMyParty(service, sender, sink);
      case PartyModels.OP_C2S_START_ENTER_WAITING -> service.startEnterWaiting(sender, readOptI32(r));
      case PartyModels.OP_C2S_ACCEPT -> service.respondInvite(sender, readOptI32(r));
      case PartyModels.OP_C2S_REQUEST_CHANGE_PARTY_INFO -> onChangeInfo(service, sender, r, sink);
      case PartyModels.OP_C2S_REQUEST_JOIN_PARTY -> onJoin(service, sender, r, sink);
      case PartyModels.OP_C2S_ACCEPT_JOIN_PARTY -> onAcceptJoin(service, sender, r, sink);
      case PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE -> onPlayerList(service, sender, sink);
      case PartyModels.OP_C2S_KICK -> service.kick(sender, readOptStr(r));
      case PartyModels.OP_C2S_CHANGE_LEADER -> service.transferLeader(sender, readOptStr(r));
      case PartyModels.OP_C2S_CANCEL_ENTER_WAITING -> service.cancelEnterWaiting(sender);
      case PartyModels.OP_C2S_REQUEST_PARTY_INFO_LIST -> onPartyList(service, sender, r, sink);
      case PartyModels.OP_C2S_REQUEST_PARTY_INFO -> onPartyInfo(service, sender, r, sink);
      case PartyModels.OP_C2S_STEP_IN_WARP_GATE -> onStepWarp(service, sender, r);
      case PartyModels.OP_C2S_LEAVE -> service.leave(sender);
      default -> { }
    }
  }

  private static String tryReadWString(PacketReader r) {
    if (r.remaining() < 2) {
      return null;
    }
    int count = r.u16();
    if (count == 0 || count > PartyModels.MAX_WSTRING_CHARS + 1 || r.remaining() < count * 2) {
      return null;
    }
    byte[] raw = r.bytes(count * 2);
    if (raw[raw.length - 2] != 0 || raw[raw.length - 1] != 0) {
      return null;
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static String readOptStr(PacketReader r) {
    String text = tryReadWString(r);
    return text == null ? "" : text;
  }

  private static int readOptI32(PacketReader r) {
    return r.remaining() >= 4 ? (int) r.u32() : 0;
  }

  private static void onCreate(
      PartyRuntimeService service, Session sender, PacketReader r, BiConsumer<Session, Packet> sink) {
    String title = tryReadWString(r);
    String region = title == null ? null : tryReadWString(r);
    if (region == null || r.remaining() < 12) {
      rejectMalformedBlock(sender, PartyModels.OP_C2S_REQUEST_CREATE_PARTY,
          PartyModels.OP_S2C_CREATE_PARTY_RESULT, sink);
      return;
    }
    int stageHash = (int) r.u32();
    int difficulty = (int) r.u32();
    int maxMembers = (int) r.u32();
    String password = tryReadWString(r);
    if (password == null || r.remaining() < 1) {
      rejectMalformedBlock(sender, PartyModels.OP_C2S_REQUEST_CREATE_PARTY,
          PartyModels.OP_S2C_CREATE_PARTY_RESULT, sink);
      return;
    }
    boolean autoAccept = r.u8() != 0;
    service.createParty(sender, title, region, stageHash, sender.currentStage(),
        difficulty, maxMembers, password, autoAccept);
  }

  private static void onChangeInfo(
      PartyRuntimeService service, Session sender, PacketReader r, BiConsumer<Session, Packet> sink) {
    if (r.remaining() < 4) {
      rejectMalformedBlock(sender, PartyModels.OP_C2S_REQUEST_CHANGE_PARTY_INFO,
          PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, sink);
      return;
    }
    int partySerial = (int) r.u32();
    String title = tryReadWString(r);
    String region = title == null ? null : tryReadWString(r);
    if (region == null || r.remaining() < 12) {
      rejectMalformedBlock(sender, PartyModels.OP_C2S_REQUEST_CHANGE_PARTY_INFO,
          PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, sink);
      return;
    }
    int stageHash = (int) r.u32();
    int difficulty = (int) r.u32();
    int maxMembers = (int) r.u32();
    String password = tryReadWString(r);
    if (password == null || r.remaining() < 1) {
      rejectMalformedBlock(sender, PartyModels.OP_C2S_REQUEST_CHANGE_PARTY_INFO,
          PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, sink);
      return;
    }
    boolean autoAccept = r.u8() != 0;
    service.changePartyInfo(sender, partySerial, title, region, stageHash, difficulty,
        maxMembers, password, autoAccept);
  }

  private static void onJoin(
      PartyRuntimeService service, Session sender, PacketReader r, BiConsumer<Session, Packet> sink) {
    String playerId = tryReadWString(r);
    if (playerId == null) {
      rejectMalformedInt(sender, PartyModels.OP_C2S_REQUEST_JOIN_PARTY,
          PartyModels.OP_S2C_JOIN_PARTY_RESULT, sink);
      return;
    }
    String password = "";
    if (r.remaining() > 0) {
      password = tryReadWString(r);
      if (password == null) {
        rejectMalformedInt(sender, PartyModels.OP_C2S_REQUEST_JOIN_PARTY,
            PartyModels.OP_S2C_JOIN_PARTY_RESULT, sink);
        return;
      }
    }
    service.requestJoinParty(sender, playerId, password);
  }

  private static void onAcceptJoin(
      PartyRuntimeService service, Session sender, PacketReader r, BiConsumer<Session, Packet> sink) {
    if (r.remaining() < 4) {
      rejectMalformedInt(sender, PartyModels.OP_C2S_ACCEPT_JOIN_PARTY,
          PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT, sink);
      return;
    }
    int result = (int) r.u32();
    String playerId = tryReadWString(r);
    if (playerId == null) {
      rejectMalformedInt(sender, PartyModels.OP_C2S_ACCEPT_JOIN_PARTY,
          PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT, sink);
      return;
    }
    service.acceptJoinParty(sender, playerId, result == 0);
  }

  private static void rejectMalformedBlock(
      Session sender, int reqOpcode, int replyOpcode, BiConsumer<Session, Packet> sink) {
    LOG.warn("[party-wire] malformed packet op=0x{} charId={}",
        Integer.toHexString(reqOpcode), sender.characterId());
    sink.accept(sender, PartyModels.encodePartyResultWithBlock(replyOpcode, 1, "MALFORMED_PACKET", 0L));
  }

  private static void rejectMalformedInt(
      Session sender, int reqOpcode, int replyOpcode, BiConsumer<Session, Packet> sink) {
    LOG.warn("[party-wire] malformed packet op=0x{} charId={}",
        Integer.toHexString(reqOpcode), sender.characterId());
    sink.accept(sender, PartyModels.encodeIntResult(replyOpcode, 1));
  }

  private static void onPartyList(
      PartyRuntimeService service, Session sender, PacketReader r, BiConsumer<Session, Packet> sink) {
    int rawPerPage = r.remaining() >= 4 ? (int) r.u32() : 10;
    int perPage = PartyModels.clampListPerPage(rawPerPage);
    int pageIdx = r.remaining() >= 4 ? Math.max(0, (int) r.u32()) : 0;
    boolean onlyUnlocked = r.remaining() >= 1 && r.u8() != 0;
    String keyword = readOptStr(r);
    int difficulty = readOptI32(r);
    String region = readOptStr(r);
    int stageHash = readOptI32(r);
    List<PartySnapshot> found =
        service.listParties(region, stageHash, onlyUnlocked, keyword, difficulty, pageIdx, perPage);
    int total = service.countParties(region, stageHash, onlyUnlocked, keyword, difficulty);
    sink.accept(sender, PartyModels.encodePartyInfoListResult(found, total, sender.characterId()));
  }

  private static void onPartyInfo(
      PartyRuntimeService service, Session sender, PacketReader r, BiConsumer<Session, Packet> sink) {
    int serial = readOptI32(r);
    PartySnapshot info = service.getPartyInfo(serial);
    boolean mine = info != null && info.members().stream()
        .anyMatch(member -> member.characterId() == sender.characterId());
    sink.accept(sender, PartyModels.encodePartyInfoResult(info, mine));
  }

  private static void onMyParty(
      PartyRuntimeService service, Session sender, BiConsumer<Session, Packet> sink) {
    PartySnapshot mine = service.getMyPartyInfo(sender.characterId());
    sink.accept(sender, PartyModels.encodePartyInfoResult(mine, mine != null));
  }

  private static void onPlayerList(
      PartyRuntimeService service, Session sender, BiConsumer<Session, Packet> sink) {
    var players = service.listPlayersForInvite(sender.characterId());
    sink.accept(sender, PartyModels.encodePlayerListForInviteResult(players));
  }

  private static void onStepWarp(PartyRuntimeService service, Session sender, PacketReader r) {
    boolean stepIn = r.remaining() > 0 && r.u8() != 0;
    String warpGateId = readOptStr(r);
    service.stepInWarpGate(sender, stepIn, warpGateId);
  }
}

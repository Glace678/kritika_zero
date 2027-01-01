// 【模块职责】向全队在线成员或单人会话跨 EventLoop 广播原版 S2C 密室暗门开启（0x7BCD+0x43D1）与宝箱地面掉落（0x75A0）帧。
// 【上游入口与下游输出】由 L016SecretRoomCoordinator 在状态跃迁后调用；通过 L016ProtocolCodec 编码并经 SessionManager 与 GameContext.sendPacket 派发。
// 【线程模型与不变量】为每名接收者独立拷贝 Packet 字节载荷，不共享可变数组，不直接触碰对端 StageRoom 私有字段。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅允许广播 p12_s2c_catalog.tsv 收录的原版协议，变更后须同步运行 L016PartyConcurrentLootTest。

package org.jfzr.expansion.l016;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** Cross-EventLoop native S2C broadcaster for L016 secret-door unlock and chest drops. */
public final class L016PartyRoomBroadcaster {
  private final SessionManager sessions;
  private final BiConsumer<Session, Packet> sender;

  public L016PartyRoomBroadcaster(GameContext ctx) {
    this(ctx == null ? null : ctx.sessions(), ctx == null ? null : ctx::sendPacket);
  }

  public L016PartyRoomBroadcaster(SessionManager sessions, BiConsumer<Session, Packet> sender) {
    this.sessions = sessions;
    this.sender = sender;
  }

  public int broadcastDoorUnlocked(
      PartyRuntimeService partyService,
      L016SharedRunKeyResolver.ResolvedRunKey runKey,
      Session actor,
      String sectorId) {
    if (runKey == null || actor == null) {
      return 0;
    }
    List<Packet> frames =
        List.of(
            L016ProtocolCodec.encodeLocationConditionResult(0, sectorId),
            L016ProtocolCodec.encodeEnableWarpGateSuccess());
    return dispatchToAudience(partyService, runKey.partyMode(), actor, frames);
  }

  public int broadcastChestClaimed(
      PartyRuntimeService partyService,
      L016SharedRunKeyResolver.ResolvedRunKey runKey,
      Session opener,
      L016SharedRoomState.ChestClaimRecord claim) {
    if (runKey == null || opener == null || claim == null) {
      return 0;
    }
    List<Session> recipients = collectRecipients(partyService, runKey.partyMode(), opener);
    int ownerSerial = resolveOwnerSerial(recipients, opener, claim.dropOwnerCharId());
    float[] pos = opener.scenePosition();
    float x = pos != null && pos.length >= 3 ? pos[0] : 0.0F;
    float y = pos != null && pos.length >= 3 ? pos[1] : 0.0F;
    float z = pos != null && pos.length >= 3 ? pos[2] : 0.0F;
    int groundSerial = Math.max(1, ItemHash.of(claim.dropId()) & 0x7FFFFFFF);
    L016ProtocolCodec.GroundDropSpec spec =
        new L016ProtocolCodec.GroundDropSpec(
            groundSerial,
            claim.itemId(),
            Math.max(1, claim.quantity()),
            0L,
            "COMMON",
            0,
            0,
            100.0F,
            x,
            y,
            z,
            Map.of());
    Packet dropFrame = L016ProtocolCodec.encodeGroundDrops(ownerSerial, List.of(spec));
    return dispatchFrames(recipients, List.of(dropFrame));
  }

  private int dispatchToAudience(
      PartyRuntimeService partyService, boolean partyMode, Session actor, List<Packet> frames) {
    if (sender == null || actor == null || frames.isEmpty()) {
      return 0;
    }
    List<Session> recipients = collectRecipients(partyService, partyMode, actor);
    return dispatchFrames(recipients, frames);
  }

  private int dispatchFrames(List<Session> recipients, List<Packet> frames) {
    if (sender == null || recipients.isEmpty() || frames.isEmpty()) {
      return 0;
    }
    int sent = 0;
    for (Session peer : recipients) {
      for (Packet frame : frames) {
        byte[] payload = frame.body();
        Packet detachedCopy = new Packet(frame.opcode(), Arrays.copyOf(payload, payload.length));
        sender.accept(peer, detachedCopy);
      }
      sent++;
    }
    return sent;
  }

  private static int resolveOwnerSerial(
      List<Session> recipients, Session opener, int dropOwnerCharId) {
    for (Session peer : recipients) {
      if (peer.characterId() == dropOwnerCharId && peer.playerSerial() > 0) {
        return peer.playerSerial();
      }
    }
    if (opener.playerSerial() > 0) {
      return opener.playerSerial();
    }
    return Math.max(0, dropOwnerCharId);
  }

  private List<Session> collectRecipients(
      PartyRuntimeService partyService, boolean partyMode, Session actor) {
    if (!partyMode || partyService == null || sessions == null) {
      return actor.isRevoked() ? List.of() : List.of(actor);
    }
    Set<Integer> memberIds = partyService.memberIdsOf(actor.characterId());
    if (memberIds.isEmpty()) {
      return actor.isRevoked() ? List.of() : List.of(actor);
    }
    List<Session> onlineMembers = new ArrayList<>(memberIds.size());
    boolean actorIncluded = false;
    for (Session candidate : sessions.byStage(Stage.GAME)) {
      if (candidate == null || candidate.isRevoked()) {
        continue;
      }
      if (memberIds.contains(candidate.characterId())) {
        onlineMembers.add(candidate);
        if (candidate == actor) {
          actorIncluded = true;
        }
      }
    }
    if (!actorIncluded && !actor.isRevoked()) {
      onlineMembers.add(actor);
    }
    return onlineMembers;
  }
}

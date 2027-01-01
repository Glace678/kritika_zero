// 【模块职责】向全队在线成员或单人会话跨 EventLoop 广播密室暗门开启与宝箱归属状态帧。
// 【上游入口与下游输出】由 L016SecretRoomCoordinator 在状态跃迁后调用；通过 SessionManager 与 GameContext.sendPacket 派发。
// 【线程模型与不变量】为每名接收者独立拷贝 Packet 字节载荷，不共享可变数组，不直接触碰对端 StageRoom 私有字段。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更载荷编码须同步更新 L016PartyConcurrentLootTest 解码校验。

package org.jfzr.expansion.l016;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/**
 * Cross-EventLoop broadcaster for L016 secret-door unlock and chest claim state notifications.
 *
 * @deprecated Uses non-native prototype opcodes {@code 0xF973}/{@code 0xF974} and UTF-8 framing.
 *     Use {@link L016ExpansionModule} and {@link L016ProtocolCodec} instead.
 */
@Deprecated(forRemoval = true)
public final class L016PartyRoomBroadcaster {
  public static final int OP_S2C_SECRET_DOOR_UNLOCKED = 0xF973;
  public static final int OP_S2C_SECRET_CHEST_STATE = 0xF974;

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
    byte[] payload = encodeDoorUnlocked(runKey.sharedRunKey(), sectorId, actor.characterId());
    return dispatchToAudience(
        partyService, runKey.partyMode(), actor, OP_S2C_SECRET_DOOR_UNLOCKED, payload);
  }

  public int broadcastChestClaimed(
      PartyRuntimeService partyService,
      L016SharedRunKeyResolver.ResolvedRunKey runKey,
      Session opener,
      L016SharedRoomState.ChestClaimRecord claim) {
    byte[] payload = encodeChestClaimed(runKey.sharedRunKey(), claim);
    return dispatchToAudience(
        partyService, runKey.partyMode(), opener, OP_S2C_SECRET_CHEST_STATE, payload);
  }

  public static byte[] encodeDoorUnlocked(
      String sharedRunKey, String sectorId, int triggerCharId) {
    return new PacketWriter()
        .lenPrefixedUtf8(sharedRunKey)
        .lenPrefixedUtf8(sectorId)
        .u32(triggerCharId)
        .u8(L016SharedRoomState.DoorState.UNLOCKED.ordinal())
        .toByteArray();
  }

  public static byte[] encodeChestClaimed(
      String sharedRunKey, L016SharedRoomState.ChestClaimRecord claim) {
    return new PacketWriter()
        .lenPrefixedUtf8(sharedRunKey)
        .lenPrefixedUtf8(claim.sectorId())
        .lenPrefixedUtf8(claim.chestId())
        .u8(L016SharedRoomState.ChestState.CLAIMED.ordinal())
        .u32(claim.openerCharId())
        .u32(claim.dropOwnerCharId())
        .lenPrefixedUtf8(claim.dropId())
        .lenPrefixedUtf8(claim.itemId())
        .u32(claim.quantity())
        .toByteArray();
  }

  private int dispatchToAudience(
      PartyRuntimeService partyService,
      boolean partyMode,
      Session actor,
      int opcode,
      byte[] payload) {
    if (sender == null || actor == null) {
      return 0;
    }
    List<Session> recipients = collectRecipients(partyService, partyMode, actor);
    int sent = 0;
    for (Session peer : recipients) {
      Packet detachedCopy = new Packet(opcode, Arrays.copyOf(payload, payload.length));
      sender.accept(peer, detachedCopy);
      sent++;
    }
    return sent;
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

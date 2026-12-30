// 【模块职责】将已选角色的称号交互转入本地持久状态并刷新输出。
// 【上游入口与下游输出】P4FeatureRouter 分发，校验原生结构后调用 TitleSelection。
// 【线程模型与不变量】显示刷新的前置是合法角色及选择回执，不以槽位 ID 推断领取。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后核验空槽、错误角色与持有称号切换。

package org.jfzr.feature;

import java.time.Instant;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Local title interaction, only after authenticating the selected role and validating the wire
 * payload.
 */
final class TitleSelectionSync {
  private TitleSelectionSync() {}

  static boolean handle(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() != 0x746b && packet.opcode() != 0x0641) {
      return false;
    }

    if (!gameContext.database().solo().enabled()) {
      return false;
    }

    if (!WearSync.selected(gameContext, clientSession)) {
      return true;
    }

    long nowEpochSec = Instant.now().getEpochSecond();
    if (packet.opcode() == 0x0641) {
      NativeRequestEnvelope.payload(packet, 0, 0);
      TitleSelection.pruneExpiredAt(
          gameContext.database(), clientSession.characterId(), nowEpochSec);
      for (var title :
          RoleSnapshotProjector.activeOwnedTitleViews(
              gameContext.database(), clientSession.characterId(), nowEpochSec)) {
        gameContext.sendPacket(
            clientSession, new Packet(0x23b5, RoleSnapshotProjector.activeTitlePayload(title)));
      }
    } else {
      var reader = new PacketReader(NativeRequestEnvelope.payload(packet, 8, 332));
      String title = QuestCodec.readString(reader);
      long slot = reader.u32();
      if (slot >= TitleSelection.SLOT_COUNT || reader.remaining() != 0) {
        throw new IllegalArgumentException("Invalid title slot");
      }

      var character = gameContext.characters().findById(clientSession.characterId());
      TitleSelection.setAt(
          gameContext.database(), character.id(), (int) slot, title, nowEpochSec);
      gameContext.sendPacket(
          clientSession,
          new Packet(
              0x1500,
              new PacketWriter()
                  .bytes(RoleListBuilder.wstr(character.name()))
                  .u32(0)
                  .u32(slot)
                  .bytes(RoleListBuilder.wstr(title))
                  .u32(0)
                  .toByteArray()));
    }
    publishSelectedAndStatus(gameContext, clientSession, nowEpochSec);
    return true;
  }

  static void publishSelectedAndStatus(
      GameContext gameContext, Session clientSession, long nowEpochSec) {
    var character = gameContext.characters().findById(clientSession.characterId());
    if (character == null) {
      return;
    }
    byte[] body =
        RolePartialNativeCodec.encode(
            8002,
            RoleProtocolDefaults.map(
                "AccountId",
                clientSession.account(),
                "PlayerId",
                character.name(),
                "SelectedTitles",
                RoleSnapshotProjector.selectedTitleValuesAt(
                    gameContext.database(), character.id(), nowEpochSec)));
    gameContext.sendPacket(clientSession, new Packet(8002, body));
    ActorEquipmentStatusSync.publish(gameContext, clientSession);
  }
}

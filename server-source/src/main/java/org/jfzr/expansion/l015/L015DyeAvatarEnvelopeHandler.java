// 【模块职责】接收 0xB566 染色上行请求，校验会话未撤销/存活态与 3 字节原生 CRC-16 尾帧后提交扣点并同步本人与 AOI 邻居外观。
// 【上游入口与下游输出】供路由替换 DyePointService::apply 接入；调用 NativeRequestEnvelope、PlayerEquipInfoBuilder、DyePointService、DyePointCodec、WearSync 与 L015AppearanceBroadcastCoordinator_PR1028。
// 【线程模型与不变量】无状态静态入口，先完成撤销/存活态、会话归属与 CRC-16 验签再写库；失败统一回执 0xE237 Result=1 且不扣点，广播异常不回滚提交亦不阻断 Result=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改验签、守卫、尾帧边界或广播顺序后须以默认及 -Djfzr.test.legacyUplinks=true 模式运行 L015DyeAvatarEnvelopeTest。

package org.jfzr.expansion.l015;

import java.util.Arrays;
import java.util.List;
import org.jfzr.feature.AvatarDyes;
import org.jfzr.feature.DyePointService;
import org.jfzr.feature.WearSync;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerEquipInfoBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L015DyeAvatarEnvelopeHandler {
  private static final Logger LOG = LoggerFactory.getLogger(L015DyeAvatarEnvelopeHandler.class);
  public static final int OP_DYE_AVATAR = 0xB566;
  public static final int OP_DYE_AVATAR_RESULT = 0xE237;
  public static final int MIN_PAYLOAD_BYTES = 16;
  public static final int MAX_PAYLOAD_BYTES = 2048;
  private static final int LEGACY_TRAILER_BYTES = 3;
  private static final byte LEGACY_MAGIC_HI = (byte) 0xAA;
  private static final byte LEGACY_MAGIC_LO = (byte) 0x55;

  private L015DyeAvatarEnvelopeHandler() {}

  public static void apply(GameContext ctx, Session clientSession, Packet packet) {
    apply(ctx, null, clientSession, packet);
  }

  public static void apply(
      GameContext ctx,
      SpatialAoiGrid.Scenes aoiScenes,
      Session clientSession,
      Packet packet) {
    if (ctx == null || clientSession == null) {
      return;
    }
    DyePointService.DyeReceipt receipt;
    try {
      List<AvatarDyes.Change> changes = decodeAndValidate(ctx, clientSession, packet);
      receipt = DyePointService.applyChanges(ctx.database(), clientSession.characterId(), changes);
    } catch (IllegalArgumentException rejected) {
      reply(ctx, clientSession, 1);
      return;
    } catch (IllegalStateException failure) {
      LOG.error("Could not commit dye change for role {}", clientSession.characterId(), failure);
      reply(ctx, clientSession, 1);
      return;
    }
    publishAfterCommit(ctx, aoiScenes, clientSession, receipt);
    reply(ctx, clientSession, 0);
  }

  private static List<AvatarDyes.Change> decodeAndValidate(
      GameContext ctx, Session clientSession, Packet packet) {
    if (packet == null || packet.opcode() != OP_DYE_AVATAR) {
      throw new IllegalArgumentException("Wrong dye avatar opcode");
    }
    if (clientSession.isRevoked()) {
      throw new IllegalArgumentException("Session has been revoked");
    }
    if (!isLivingHp(clientSession.combatPlayerHp())) {
      throw new IllegalArgumentException("Character is not alive");
    }
    if (!WearSync.selected(ctx, clientSession)) {
      throw new IllegalArgumentException("No selected role");
    }
    byte[] payload = NativeRequestEnvelope.payload(packet, MIN_PAYLOAD_BYTES, MAX_PAYLOAD_BYTES);
    byte[] decodable = shieldLegacySentinel(payload);
    return PlayerEquipInfoBuilder.dyes(decodable);
  }

  private static boolean isLivingHp(double hp) {
    return Double.isFinite(hp) && (hp > 0.0 || hp == -1.0);
  }

  /**
   * PlayerEquipInfoBuilder.dyes internally strips 3 trailing bytes when the last two bytes equal
   * 0xAA 0x55. Shield genuine payloads that happen to end with 0xAA 0x55 so no payload bytes are
   * truncated, and fail closed if shielding would exceed the 2048-byte decoder cap.
   */
  static byte[] shieldLegacySentinel(byte[] payload) {
    if (!endsWithLegacyMagic(payload)) {
      return payload;
    }
    if (payload.length + LEGACY_TRAILER_BYTES > MAX_PAYLOAD_BYTES) {
      throw new IllegalArgumentException(
          "Stripped dye payload collides with legacy 0xAA55 sentinel at max size");
    }
    LOG.debug("Shielding 0xB566 payload ending with 0xAA55 sentinel (len={})", payload.length);
    byte[] shielded = Arrays.copyOf(payload, payload.length + LEGACY_TRAILER_BYTES);
    shielded[payload.length] = 0;
    shielded[payload.length + 1] = LEGACY_MAGIC_HI;
    shielded[payload.length + 2] = LEGACY_MAGIC_LO;
    return shielded;
  }

  static boolean endsWithLegacyMagic(byte[] payload) {
    return payload != null
        && payload.length >= LEGACY_TRAILER_BYTES
        && payload[payload.length - 2] == LEGACY_MAGIC_HI
        && payload[payload.length - 1] == LEGACY_MAGIC_LO;
  }

  private static void publishAfterCommit(
      GameContext ctx,
      SpatialAoiGrid.Scenes aoiScenes,
      Session clientSession,
      DyePointService.DyeReceipt receipt) {
    try {
      if (receipt.cost() > 0) {
        ctx.sendRaw(
            clientSession,
            DyePointCodec.changed(
                clientSession.account(), receipt.afterPoints(), receipt.beforePoints()));
      }
      WearSync.publish(ctx, clientSession);
    } catch (RuntimeException unavailable) {
      LOG.warn("Dye committed; selection will restore the saved appearance", unavailable);
    }
    if (aoiScenes != null) {
      try {
        L015AppearanceBroadcastCoordinator_PR1028.broadcastEquipment(
            ctx, aoiScenes, clientSession);
      } catch (RuntimeException broadcastFailure) {
        LOG.warn(
            "Dye committed; failed to broadcast 0xA68F to AOI neighbors for role {}",
            clientSession.characterId(),
            broadcastFailure);
      }
    }
  }

  private static void reply(GameContext ctx, Session clientSession, int result) {
    ctx.sendRaw(
        clientSession,
        new Packet(OP_DYE_AVATAR_RESULT, new PacketWriter().u32(result).toByteArray()));
  }
}

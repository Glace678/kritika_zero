// 【模块职责】衔接原生强化请求、服务回执和装备背包通知。
// 【上游入口与下游输出】GameHandler 路由请求，EnhanceService 处理强化，0x18AE 发布强化结果。
// 【线程模型与不变量】按当前角色及装备目标处理；装备通知从结算后行读取，不据提示重算。
// 【安全修改指南（供人类与轻量 AI 阅读）】改协议前核对强化前置、失败保留原等级及背包读回。

package org.jfzr.game;

import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.balance.EnhanceService;
import org.jfzr.feature.*;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

public final class EnhanceSync {
  public static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    if (packet.opcode() != 0xE61E) {
      return false;
    }

    if (!ctx.database().solo().enabled()
        || !clientSession.villageEntry()
        || clientSession.characterId() <= 0
        || clientSession.combatPlayerHp() == 0) {
      return true;
    }

    byte[] body = packet.body();
    if (body.length < 34 || body.length > 260) {
      return true;
    }

    int tab, slot, stone;
    String material;
    try {
      var packetReader = new PacketReader(body);
      tab = (int) packetReader.u32();
      slot = (int) packetReader.u32();
      int runeTag = packetReader.u16(), runeKind = packetReader.u16();
      // JFZR.exe (0x0143c590) serializes RuneIndexes as std::map<uint32,int32>
      // (associative_array=52878);
      // accept 14652 (array) only for backward compatibility with older unit fixtures.
      if (runeTag != OpcodeHash.hash16("RuneIndexes")
          || (runeKind != 52878 && runeKind != 14652)
          || packetReader.u32() != 0) {
        return true;
      }
      // supported path uses no paid rune
      stone = (int) packetReader.u32();
      packetReader.u32();
      packetReader.u32();
      if (packetReader.u8() != 0) {
        return true;
      }

      material = QuestCodec.readString(packetReader);
      if (packetReader.u8() != 0
          || packetReader.remaining() != 0 && packetReader.remaining() != 3) {
        return true;
      }

    } catch (IndexOutOfBoundsException | IllegalArgumentException ex) {
      return true;
    }
    try {
      int owner = clientSession.characterId();
      var attempt =
          new EnhanceService(ctx.database(), ThreadLocalRandom.current(), QuestGradeOrder.forContext(ctx))
              .apply(owner, tab, slot, stone, material);
      var inv = new FeatureDb(ctx.database()).inventory(owner);
      publishTarget(ctx, clientSession, attempt, inv);
      publishMaterialAndResult(ctx, clientSession, attempt, inv);
      new QuestSync(ctx).publishCommittedQuestChanges(clientSession, owner, attempt.changedQuests());
    } catch (IllegalArgumentException ex) {
      ctx.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("强化条件不满足，请检查装备、金币和强化石。")));
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Local enhancement transaction failed", sqlFailure);
    }
    return true;
  }

  private static void publishMaterialAndResult(
      GameContext ctx,
      Session clientSession,
      EnhanceService.Attempt attempt,
      java.util.List<FeatureDb.InvRow> inv) {
    var materialStack =
        inv.stream()
            .filter(
                row ->
                    row.tab() == attempt.materialTab()
                        && row.slot() == attempt.materialSlot()
                        && !row.equipped())
            .findFirst()
            .orElse(null);
    ctx.sendPacket(
        clientSession,
        new Packet(
            60812,
            materialStack == null
                ? BackpackSender.buildEmpty(attempt.materialTab(), attempt.materialSlot())
                : BackpackSender.buildDefinition(materialStack, materialStack.count())));
    GoldSender.send(ctx, clientSession, attempt.gold());
    // Dated client enum registration: SUCCESS=0, FAILED=1, DESTROYED=2. Never send DESTROYED.
    var packetWriter =
        new PacketWriter()
            .u32(attempt.improved() ? 0 : 1)
            .fieldTag("RewardItems")
            .u16(14652)
            .u32(0)
            .fieldTag("BlockExpiration")
            .u16(30425)
            .u64(0)
            .u32(attempt.losses())
            .u32(attempt.level());
    ctx.sendPacket(clientSession, new Packet(0x18AE, packetWriter.toByteArray()));
    if (!attempt.improved()) {
      ctx.sendPacket(
          clientSession,
          new Packet(3695, RoleListBuilder.wstr(failureNotice(attempt))));
    }
  }

  private static String percent(int basisPoints) {
    return String.format(java.util.Locale.ROOT, "%d.%02d%%", basisPoints / 100, basisPoints % 100);
  }

  /** 保留原有结果包字节布局；只有使用统一账本的未升级回执才有下一次的精确预报。 */
  public static String failureNotice(EnhanceService.Attempt attempt) {
    if (attempt.improved()) {
      throw new IllegalArgumentException("No miss notice for a success");
    }
    String prefix = "强化未升级，装备和原等级保留。祝福次数：" + attempt.losses();
    var pity = attempt.forecast();
    if (pity == null) {
      return prefix;
    }
    if (pity.guaranteed()) {
      return prefix + "。匠神充能：" + percent(pity.chargeBps()) + "，下一次必定成功。";
    }
    return prefix + "。匠神充能：" + percent(pity.chargeBps()) + "，下次成功率：" + percent(pity.chanceBps()) + "。";
  }

  // Only the caller owning the authenticated session can publish this committed mutation.
  public static void publishTarget(
      GameContext ctx,
      Session clientSession,
      EnhanceService.Attempt attempt,
      java.util.List<FeatureDb.InvRow> bag) {
    if (attempt.wornSlot() == null) {
      var row =
          bag.stream()
              .filter(invRow -> invRow.id() == attempt.item() && !invRow.equipped())
              .findFirst()
              .orElseThrow();
      ctx.sendPacket(
          clientSession, new Packet(60812, BackpackSender.buildDefinition(row, row.count())));
      return;
    }
    var snap = ctx.equipment().snapshot(clientSession.characterId());
    var entry = snap.item(attempt.wornSlot());
    if (entry == null || entry.inventoryId() != attempt.item()) {
      throw new IllegalStateException("Equipped item changed before publication");
    }

    var role = ctx.characters().findById(clientSession.characterId());
    if (role == null) {
      throw new IllegalStateException("Unknown equipment owner");
    }

    clientSession.equipmentSnapshot(snap);
    // The ordinary SetEquipmentSlots publication also recalculates player status and town combat
    // power.
    ctx.sendPacket(
        clientSession,
        EquipmentSync.delta(
            snap, role.name(), clientSession.playerSerial(), attempt.wornSlot(), true));
    clientSession.equipmentPublishedRevision(snap.revision());
  }

  private EnhanceSync() {}
}

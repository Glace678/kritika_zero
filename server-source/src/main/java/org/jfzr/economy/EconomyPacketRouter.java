package org.jfzr.economy;

import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Routes binary-verified native local economy, disassembly, reidentify, repair, mail and bank
 * packets.
 */
public final class EconomyPacketRouter {
  private static final int CRAFT = 0xE4E4, REPAIR = 0xD1E1, CLAIM = 0x3096, DELETE = 0x28F6;

  private static void end(PacketReader packetReader) {
    if (packetReader.remaining() == 0) {
      return;
    }

    if (packetReader.remaining() == 3) {
      packetReader.u8();
      if (packetReader.u16() == 0x55aa) {
        return;
      }
    }
    throw new IllegalArgumentException("Unexpected trailer");
  }

  private static final String REJECT = "本地交易未执行，请检查物品、条件及背包空间。";

  public static boolean tryHandle(GameContext ctx, Session clientSession, Packet packet) {
    if (MailSync.handle(ctx, clientSession, packet)) {
      return true;
    }

    if (BankSync.handle(ctx, clientSession, packet)) {
      return true;
    }

    if (!ctx.database().solo().enabled()) {
      return false;
    }

    int op = packet.opcode();
    if (op == 0xD20F || op == 0x67EE) {
      RebuyWire.clear(clientSession);
    }

    if (op != CRAFT
        && op != REPAIR
        && op != CLAIM
        && op != DELETE
        && op != 0xBF00
        && op != 0x6F6B
        && op != 0x2845
        && op != 0xCA0C
        && op != 0xDAFF
        && op != 0x39CA
        && op != 0x328C) {
      return false;
    }

    if (packet.bodyLength() > 4096) {
      return true;
    }

    try {
      int owner = EconomySession.owner(ctx, clientSession, op != CLAIM && op != DELETE);
      var packetReader =
          new PacketReader(
              op == CLAIM || op == DELETE
                  ? NativeRequestEnvelope.payload(packet, 9, 9)
                  : packet.body());
      dispatch(ctx, clientSession, op, owner, packet, packetReader);
    } catch (IndexOutOfBoundsException
        | IllegalArgumentException
        | ArithmeticException
        | RewardInventory.Full invalid) {
      if (clientSession.characterId() > 0) {
        if (op == 0x6F6B) {
          ctx.sendPacket(
              clientSession,
              Phase8EconomyCodec.disassemblyResult(
                  1, java.util.List.of(), java.util.List.of(), 0, java.util.List.of()));
        } else if (op == 0xCA0C) {
          ctx.sendPacket(clientSession, Phase8EconomyCodec.reassignOptionResult(1));
        } else if (op == 0xDAFF) {
          ctx.sendPacket(clientSession, Phase8EconomyCodec.reidentifyResult(1, 0, null, 0));
        } else {
          ctx.sendPacket(clientSession, new Packet(3695, RoleListBuilder.wstr(REJECT)));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Local town transaction failed", failure);
    }
    return true;
  }

  private static void dispatch(
      GameContext ctx,
      Session clientSession,
      int op,
      int owner,
      Packet packet,
      PacketReader packetReader)
      throws Exception {
    switch (op) {
      case CLAIM, DELETE -> handleMailMutation(ctx, clientSession, op, owner, packetReader);
      case CRAFT -> handleCraft(ctx, clientSession, packetReader);
      case 0x2845 -> handleIdentify(ctx, clientSession, owner, packetReader);
      case 0x6F6B -> {
        var req = Phase8EconomyCodec.readDisassembly(packet);
        DisassembleSync.applyNative(ctx, clientSession, req);
      }
      case 0xCA0C -> handleReassign(ctx, clientSession, owner, packet);
      case 0xDAFF -> handleReidentify(ctx, clientSession, owner, packet);
      case 0x39CA, 0x328C -> {
        Phase8EconomyCodec.readConfirmFlag(packet);
      }
      case 0xBF00 -> {
        long index = packetReader.u32(), result = packetReader.u32();
        end(packetReader);
        RebuyWire.restore(ctx, clientSession, index, result);
      }
      case REPAIR -> handleRepair(ctx, clientSession, packetReader);
      default -> throw new IllegalArgumentException("Unverified transaction variant");
    }
  }

  private static void handleMailMutation(
      GameContext ctx, Session clientSession, int op, int owner, PacketReader packetReader)
      throws Exception {
    long id = packetReader.u64();
    int first = packetReader.u8();
    end(packetReader);
    if (id <= 0 || first > 1) {
      throw new IllegalArgumentException("Invalid mail selector");
    }

    if (op == CLAIM) {
      MailSync.claimOwned(ctx, clientSession, id);
    } else {
      new MailService(ctx.database()).remove(owner, id);
    }

    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(
          clientSession,
          new Packet(
              op == CLAIM ? 0x074C : 0xE0D1,
              new PacketWriter()
                  .u32(0)
                  .u64(id)
                  .fieldTag("BlockExpiration")
                  .u16(30425)
                  .u64(0)
                  .toByteArray()));
    }
  }

  private static void handleCraft(GameContext ctx, Session clientSession, PacketReader packetReader)
      throws Exception {
    String npc = QuestCodec.readString(packetReader), key = QuestCodec.readString(packetReader);
    long count = packetReader.u32();
    end(packetReader);
    if (!key.matches("[1-9][0-9]{0,8}") || count <= 0 || count > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid craft selection");
    }

    CraftingSync.apply(ctx, clientSession, npc, Integer.parseInt(key), (int) count);
  }

  private static void handleIdentify(
      GameContext ctx, Session clientSession, int owner, PacketReader packetReader)
      throws Exception {
    long tab = packetReader.u32();
    int slot = packetReader.u16(), old = packetReader.u8();
    end(packetReader);
    if (tab > Integer.MAX_VALUE || old > 1) {
      throw new IllegalArgumentException("Invalid identification request");
    }

    CraftingSync.identifyBag(ctx, clientSession, (int) tab, slot);
    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(
          clientSession,
          new Packet(
              0x9B5E,
              new PacketWriter()
                  .u32(0)
                  .fieldTag("BlockExpiration")
                  .u16(30425)
                  .u64(0)
                  .toByteArray()));
    }
  }

  private static void handleReassign(
      GameContext ctx, Session clientSession, int owner, Packet packet) throws Exception {
    var req = Phase8EconomyCodec.readReassignOption(packet);
    CraftingSync.reidentifyBag(
        ctx, clientSession, 0, req.targetItemSlotIndex(), req.useItemSlotIndex(), null);
    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(clientSession, Phase8EconomyCodec.reassignOptionResult(0));
    }
  }

  private static void handleReidentify(
      GameContext ctx, Session clientSession, int owner, Packet packet) throws Exception {
    var req = Phase8EconomyCodec.readReidentify(packet);
    var updated =
        CraftingSync.reidentifyBag(
            ctx,
            clientSession,
            req.inventoryTabIndex(),
            req.inventorySlotIndex(),
            null,
            req.reidentifyItemId());
    if (EconomySession.same(clientSession, owner)) {
      var itemMap = InventoryItemBusiness.inventory(updated, updated.count());
      ctx.sendPacket(clientSession, Phase8EconomyCodec.reidentifyResult(0, 0, itemMap, 0));
    }
  }

  private static void handleRepair(
      GameContext ctx, Session clientSession, PacketReader packetReader) throws Exception {
    int worn = packetReader.u8();
    end(packetReader);
    if (worn > 1) {
      throw new IllegalArgumentException("Invalid IsEquipmentRepair boolean");
    }

    if (worn == 1) {
      CraftingSync.repair(ctx, clientSession, null);
    } else {
      CraftingSync.repairAll(ctx, clientSession);
    }

    ctx.sendPacket(clientSession, new Packet(0x176E, new PacketWriter().u32(0).toByteArray()));
  }

  private EconomyPacketRouter() {}
}

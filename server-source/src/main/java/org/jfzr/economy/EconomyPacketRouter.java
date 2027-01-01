// 【模块职责】集中声明经济、邮件、仓库入口，交易正文仍按原授权校验。
// 【上游入口与下游输出】启动阶段登记单一目标；换图单独调用 beforeStage 清理回购会话。
// 【线程模型与不变量】注册后不可变；不跨会话复用库存和事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增交易必须登记编号并验证失败回滚、满包和重复请求。
package org.jfzr.economy;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.GoldSender;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.RequestGroup;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Routes binary-verified native local economy, disassembly, reidentify, repair, mail and bank
 * packets.
 */
public final class EconomyPacketRouter {
  private static final Logger log = LoggerFactory.getLogger(EconomyPacketRouter.class);
  private static final int CRAFT = 0xE4E4, REPAIR = 0xD1E1, CLAIM = 0x3096, DELETE = 0x28F6;
  private static final int ENCHANT = 0x9F50, ENCHANT_RESULT = 0x48DF;

  private static PacketReader envelopeReader(Packet packet, int min, int max) {
    return new PacketReader(NativeRequestEnvelope.payload(packet, min, max));
  }

  private static final String REJECT = "本地交易未执行，请检查物品、条件及背包空间。";
  private static final String TRANSIENT_FAILURE = "本地交易暂时失败，请稍后重试。";
  private static final String REIDENTIFY_CANCEL_REJECT =
      "当前版本无待确认的重鉴定暂存记录，无法取消或回滚原属性。";
  private static final String REIDENTIFY_STALE_CLEARED =
      "原装备已不在背包或属性已变更，已自动清除失效的重鉴定暂存记录。";
  private static final Map<GameContext, RepairAndOptionService> OPTION_SERVICES =
      new WeakHashMap<>();

  private static synchronized RepairAndOptionService optionService(GameContext ctx)
      throws Exception {
    var service = OPTION_SERVICES.get(ctx);
    if (service == null) {
      service = new RepairAndOptionService(
          ctx.database(), Path.of(ctx.config().effectiveResourceRoot()));
      OPTION_SERVICES.put(ctx, service);
    }
    return service;
  }

  private static final class Local {
    private static final RequestGroup.Compatibility INDEX = new RequestGroup.Compatibility();

    static {
      register(INDEX);
    }
  }

  public static void register(RequestGroup.Registrar target) {
    target.bind("character.mail", Scope.ALL, MailSync::handle, 0xf150, 0x9ccc, 0x59d4);
    target.bind("character.mail", Scope.ALL, EconomyPacketRouter::transaction, CLAIM, DELETE);
    target.bind("character.bank", Scope.SOLO, BankSync::handle,
        0xe8df, 0xa1f5, 0xbd4d, 0x8d61, 0x6258, 0x61e5, 0xc9d5, 0xe2a8, 0xe060, 0x1996);
    target.bind("economy.order", Scope.ALL, EconomyPacketRouter::transaction, ENCHANT);
    target.bind("economy.order", Scope.SOLO, EconomyPacketRouter::transaction,
        CRAFT, REPAIR, 0xbf00, 0x6f6b, 0x2845, 0xca0c, 0xdaff, 0xd73c, 0x9f4c, 0x328c);
  }

  public static void beforeStage(Session session) {
    RebuyWire.clear(session);
  }

  public static boolean tryHandle(GameContext ctx, Session clientSession, Packet packet) {
    int op = packet.opcode();
    if ((op == 0xd20f || op == 0x67ee) && ctx.database().solo().enabled()) {
      beforeStage(clientSession);
    }
    return Local.INDEX.run(ctx, clientSession, packet);
  }

  private static boolean transaction(GameContext ctx, Session clientSession, Packet packet) {
    int op = packet.opcode();
    if (packet.bodyLength() > 4096) {
      return true;
    }

    boolean mailOp = op == CLAIM || op == DELETE;
    boolean requireSolo = !mailOp && op != ENCHANT;
    try {
      int owner = EconomySession.owner(ctx, clientSession, !mailOp, requireSolo);
      dispatch(ctx, clientSession, op, owner, packet);
    } catch (IndexOutOfBoundsException
        | IllegalArgumentException
        | ArithmeticException
        | RewardInventory.Full invalid) {
      if (clientSession != null && clientSession.characterId() > 0) {
        sendFailureReply(ctx, clientSession, op, packet, REJECT);
      }
    } catch (SQLException failure) {
      logSqlFailure(op, clientSession != null ? clientSession.characterId() : 0L, failure, failure);
      if (clientSession != null && clientSession.characterId() > 0) {
        sendFailureReply(ctx, clientSession, op, packet, TRANSIENT_FAILURE);
      }
    } catch (Exception failure) {
      SQLException sqlCause = findSqlCause(failure);
      if (sqlCause != null) {
        logSqlFailure(op, clientSession != null ? clientSession.characterId() : 0L, sqlCause, failure);
      } else {
        log.error(
            "[Economy] local town transaction failed op=0x{} session={} char={}",
            Integer.toHexString(op).toUpperCase(),
            clientSession != null ? clientSession.id() : "null",
            clientSession != null ? clientSession.characterId() : 0,
            failure);
      }
      if (clientSession != null && clientSession.characterId() > 0) {
        sendFailureReply(ctx, clientSession, op, packet, TRANSIENT_FAILURE);
      }
    }
    return true;
  }

  private static void sendFailureReply(
      GameContext ctx, Session clientSession, int op, Packet packet, String fallbackMessage) {
    if (op == 0x6F6B) {
      ctx.sendPacket(
          clientSession,
          Phase8EconomyCodec.disassemblyResult(
              1, java.util.List.of(), java.util.List.of(), 0, java.util.List.of()));
    } else if (op == 0xCA0C) {
      ctx.sendPacket(clientSession, Phase8EconomyCodec.reassignOptionResult(1));
    } else if (op == 0xDAFF) {
      ctx.sendPacket(clientSession, Phase8EconomyCodec.reidentifyResult(1, 0, null, 0));
    } else if (op == 0xD73C) {
      ctx.sendPacket(clientSession, reidentifyAllInOneReply(1, null));
    } else if (op == 0x2845) {
      ctx.sendPacket(clientSession, identifyResultPacket(1));
      ctx.sendPacket(clientSession, new Packet(3695, RoleListBuilder.wstr(fallbackMessage)));
    } else if (op == REPAIR) {
      ctx.sendPacket(clientSession, new Packet(0x176E, new PacketWriter().u32(1).toByteArray()));
      ctx.sendPacket(clientSession, new Packet(3695, RoleListBuilder.wstr(fallbackMessage)));
    } else if (op == 0xBF00) {
      ctx.sendPacket(
          clientSession,
          new Packet(
              0xBF00, new PacketWriter().u32(extractRebuyIndex(packet)).u32(1).toByteArray()));
      ctx.sendPacket(clientSession, new Packet(3695, RoleListBuilder.wstr(fallbackMessage)));
    } else if (op == ENCHANT) {
      ctx.sendPacket(
          clientSession, new Packet(ENCHANT_RESULT, new PacketWriter().u32(1).toByteArray()));
    } else {
      ctx.sendPacket(clientSession, new Packet(3695, RoleListBuilder.wstr(fallbackMessage)));
    }
  }

  private static Packet identifyResultPacket(int result) {
    return new Packet(
        0x9B5E,
        new PacketWriter()
            .u32(result)
            .fieldTag("BlockExpiration")
            .u16(30425)
            .u64(0)
            .toByteArray());
  }

  private static long extractRebuyIndex(Packet packet) {
    if (packet == null || packet.bodyLength() < 4) {
      return 0L;
    }
    return new PacketReader(packet.body()).u32();
  }


  private static void logSqlFailure(int op, long characterId, SQLException rootCause, Throwable failure) {
    log.error(
        "Local town transaction database error: opcode=0x{} characterId={} rootCause={}",
        Integer.toHexString(op),
        characterId,
        rootCause.getMessage(),
        failure);
  }

  private static SQLException findSqlCause(Throwable failure) {
    Throwable current = failure;
    for (int depth = 0; current != null && depth < 16; depth++) {
      if (current instanceof SQLException sql) {
        return sql;
      }
      current = current.getCause();
    }
    return null;
  }

  private static void dispatch(
      GameContext ctx,
      Session clientSession,
      int op,
      int owner,
      Packet packet)
      throws Exception {
    switch (op) {
      case CLAIM, DELETE ->
          handleMailMutation(ctx, clientSession, op, owner, envelopeReader(packet, 9, 9));
      case CRAFT -> handleCraft(ctx, clientSession, envelopeReader(packet, 12, 4093));
      case 0x2845 -> handleIdentify(ctx, clientSession, owner, envelopeReader(packet, 7, 7));
      case 0x6F6B -> handleDisassembly(ctx, clientSession, owner, packet);
      case 0xCA0C -> handleReassign(ctx, clientSession, owner, packet);
      case 0xDAFF, 0xD73C -> handleReidentify(ctx, clientSession, owner, packet);
      case 0x9F4C, 0x328C -> handleReidentifyConfirm(ctx, clientSession, owner, packet);
      case 0xBF00 -> {
        var packetReader = envelopeReader(packet, 8, 8);
        long index = packetReader.u32(), result = packetReader.u32();
        if (packetReader.remaining() != 0) {
          throw new IllegalArgumentException("Unexpected trailing bytes");
        }
        RebuyWire.restore(ctx, clientSession, index, result);
      }
      case REPAIR -> handleRepair(ctx, clientSession, owner, envelopeReader(packet, 1, 1));
      case ENCHANT -> handleEnchant(ctx, clientSession, owner, packet);
      default -> throw new IllegalArgumentException("Unverified transaction variant");
    }
  }

  private static void handleMailMutation(
      GameContext ctx, Session clientSession, int op, int owner, PacketReader packetReader)
      throws Exception {
    long id = packetReader.u64();
    int first = packetReader.u8();
    if (packetReader.remaining() != 0) {
      throw new IllegalArgumentException("Unexpected trailing bytes");
    }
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
    if (packetReader.remaining() != 0) {
      throw new IllegalArgumentException("Unexpected trailing bytes");
    }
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
    if (packetReader.remaining() != 0) {
      throw new IllegalArgumentException("Unexpected trailing bytes");
    }
    if (tab > Integer.MAX_VALUE || old != 0) {
      throw new IllegalArgumentException("Invalid identification request");
    }

    CraftingSync.identifyBag(ctx, clientSession, (int) tab, slot);
    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(clientSession, identifyResultPacket(0));
    }
  }

  private static void handleDisassembly(
      GameContext ctx, Session clientSession, int owner, Packet packet) throws Exception {
    var req = Phase8EconomyCodec.readDisassembly(packet);
    var targetIds = collectDisassemblyInstanceIds(ctx, owner, req);
    DisassembleSync.applyNative(ctx, clientSession, req);
    if (!targetIds.isEmpty()) {
      RepairAndOptionService.clearPendingIfExists(ctx.database(), owner, targetIds);
    }
  }

  private static List<Long> collectDisassemblyInstanceIds(
      GameContext ctx, int owner, Phase8EconomyCodec.DisassemblyRequest req) {
    var inventory = new FeatureDb(ctx.database()).inventory(owner);
    var ids = new ArrayList<Long>(req.items().size());
    for (var entry : req.items()) {
      inventory.stream()
          .filter(
              row ->
                  !row.equipped()
                      && row.tab() == entry.tabCategory()
                      && row.slot() == entry.slotIndex())
          .findFirst()
          .ifPresent(row -> ids.add(row.id()));
    }
    return ids;
  }

  private static void handleReassign(
      GameContext ctx, Session clientSession, int owner, Packet packet) throws Exception {
    var req = Phase8EconomyCodec.readReassignOption(packet);
    CraftingSync.reassignNative(ctx, clientSession, req.targetItemSlotIndex(), req.useItemSlotIndex());
    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(clientSession, Phase8EconomyCodec.reassignOptionResult(0));
    }
  }

  private static void handleReidentify(
      GameContext ctx, Session clientSession, int owner, Packet packet) throws Exception {
    var req = packet.opcode() == 0xD73C
        ? readReidentifyAllInOne(packet)
        : Phase8EconomyCodec.readReidentify(packet);
    boolean hasModifiers =
        !req.protectorItemId().isBlank()
            || !req.evaluationItemId().isBlank()
            || !req.changeOptions().isEmpty();
    if (!hasModifiers) {
      var result =
          optionService(ctx)
              .reidentifyBag(
                  owner,
                  req.inventoryTabIndex(),
                  req.inventorySlotIndex(),
                  req.reidentifyItemId(),
                  ThreadLocalRandom.current().nextLong());
      if (EconomySession.same(clientSession, owner)) {
        publishReidentifyResult(
            ctx, clientSession, owner, result.instance(), result.wallet(), result.consumed());
      }
      return;
    }
    var modifiers =
        new RepairAndOptionService.ReidentifyModifiers(
            req.protectorItemId(), req.evaluationItemId(), req.changeOptions());
    var staged =
        optionService(ctx)
            .reidentifyWithModifiers(
                owner, req.inventoryTabIndex(), req.inventorySlotIndex(),
                req.reidentifyItemId(), modifiers, ThreadLocalRandom.current().nextLong(),
                packet.opcode());
    if (EconomySession.same(clientSession, owner)) {
      if (staged.pending()) {
        publishConsumedRows(ctx, clientSession, staged.consumed());
        GoldSender.send(ctx, clientSession, staged.wallet());
        var itemMap = previewCandidateItem(ctx, owner, staged.instance(), staged.candidateOptions());
        Packet reply =
            packet.opcode() == 0xD73C
                ? reidentifyAllInOneReply(0, itemMap)
                : Phase8EconomyCodec.reidentifyResult(0, 0, itemMap, 0);
        ctx.sendPacket(clientSession, reply);
      } else {
        publishAppliedReidentify(
            ctx,
            clientSession,
            owner,
            staged.instance(),
            staged.wallet(),
            staged.consumed(),
            packet.opcode());
      }
    }
  }

  private static Packet reidentifyAllInOneReply(int result, Map<String, Object> itemMap) {
    var itemData =
        itemMap == null
            ? P12ItemWireHelper.ItemData.empty()
            : P12ItemWireHelper.readItemBody(new PacketReader(NativeItemCodec.encode(itemMap)));
    return P12ConditionalS2cCodec.encodeItemResult(
        P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE,
        new P12ConditionalS2cCodec.ItemResultData(result, itemData, 0L, 0));
  }

  private static void publishReidentifyResult(
      GameContext ctx,
      Session clientSession,
      int owner,
      long instanceId,
      long wallet,
      List<RewardInventory.Removed> consumed)
      throws Exception {
    publishAppliedReidentify(ctx, clientSession, owner, instanceId, wallet, consumed, 0xDAFF);
  }

  private static void publishAppliedReidentify(
      GameContext ctx,
      Session clientSession,
      int owner,
      long instanceId,
      long wallet,
      List<RewardInventory.Removed> consumed,
      int replyOpcode)
      throws Exception {
    publishConsumedRows(ctx, clientSession, consumed);
    var updated =
        new FeatureDb(ctx.database())
            .inventory(owner).stream()
            .filter(row -> row.id() == instanceId && !row.equipped())
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Updated equipment not found in bag"));
    ctx.sendPacket(
        clientSession,
        new Packet(60812, BackpackSender.buildDefinition(updated, updated.count())));
    GoldSender.send(ctx, clientSession, wallet);
    var itemMap = InventoryItemBusiness.inventory(updated, updated.count());
    Packet reply =
        replyOpcode == 0xD73C
            ? reidentifyAllInOneReply(0, itemMap)
            : Phase8EconomyCodec.reidentifyResult(0, 0, itemMap, 0);
    ctx.sendPacket(clientSession, reply);
  }

  private static Phase8EconomyCodec.ReidentifyRequest readReidentifyAllInOne(Packet packet) {
    var pr = new PacketReader(NativeRequestEnvelope.payload(packet, 18, 4096));
    String itemId = QuestCodec.readString(pr);
    String protectorId = QuestCodec.readString(pr);
    int tab = (int) pr.u32();
    int slot = pr.u16();
    String evalId = QuestCodec.readString(pr);
    if (itemId.isBlank() || tab < 0) {
      throw new IllegalArgumentException("Invalid ReidentifyAllInOne item or tab");
    }
    if (pr.u16() != OpcodeHash.hash16("ChangeOptions") || pr.u16() != Phase8EconomyCodec.MAP_TAG) {
      throw new IllegalArgumentException("Invalid ChangeOptions map header");
    }
    long count = pr.u32();
    if (count > 32) {
      throw new IllegalArgumentException("Too many ChangeOptions");
    }
    var opts = new LinkedHashMap<Integer, String>();
    for (int i = 0; i < count; i++) {
      int key = (int) pr.u32();
      String val = QuestCodec.readString(pr);
      if (key < 0 || val.isBlank() || opts.putIfAbsent(key, val) != null) {
        throw new IllegalArgumentException("Invalid ChangeOptions entry");
      }
    }
    if (pr.remaining() != 0) {
      throw new IllegalArgumentException("Trailing ReidentifyAllInOne payload");
    }
    return new Phase8EconomyCodec.ReidentifyRequest(
        itemId, protectorId, tab, slot, evalId, Map.copyOf(opts));
  }

  private static void handleReidentifyConfirm(
      GameContext ctx, Session clientSession, int owner, Packet packet) throws Exception {
    boolean confirm = Phase8EconomyCodec.readConfirmFlag(packet);
    var result = optionService(ctx).confirmPendingReidentify(owner, null, confirm);
    if (result == null) {
      if (!confirm && EconomySession.same(clientSession, owner)) {
        ctx.sendPacket(
            clientSession, new Packet(3695, RoleListBuilder.wstr(REIDENTIFY_CANCEL_REJECT)));
        return;
      }
      throw new IllegalArgumentException("No pending reidentify record");
    }
    if (result.status() == RepairAndOptionService.PendingConfirmStatus.STALE_CLEARED) {
      if (EconomySession.same(clientSession, owner)) {
        ctx.sendPacket(
            clientSession, new Packet(3695, RoleListBuilder.wstr(REIDENTIFY_STALE_CLEARED)));
      }
      return;
    }
    if (EconomySession.same(clientSession, owner)) {
      publishEquipmentChange(ctx, clientSession, owner, result.instance(), result.worn());
    }
  }

  private static void publishConsumedRows(
      GameContext ctx, Session clientSession, List<RewardInventory.Removed> rows) {
    for (var removed : rows) {
      byte[] payload =
          removed.after() == null
              ? BackpackSender.buildEmpty(removed.before().tab(), removed.before().slot())
              : BackpackSender.buildDefinition(removed.after(), removed.after().count());
      ctx.sendPacket(clientSession, new Packet(60812, payload));
    }
  }

  private static Map<String, Object> previewCandidateItem(
      GameContext ctx, int owner, long instanceId, Map<String, Double> candidateOptions)
      throws Exception {
    var row =
        new FeatureDb(ctx.database()).inventory(owner).stream()
            .filter(invRow -> invRow.id() == instanceId)
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Staged equipment not found"));
    var itemMap = new LinkedHashMap<>(InventoryItemBusiness.inventory(row, row.count()));
    var mergedStatus = readStatusMap(itemMap.get("Status"));
    try (var connection = ctx.database().open()) {
      for (String oldKey :
          EquipmentIdentificationValues.readIdentifiedOptions(connection, instanceId).keySet()) {
        mergedStatus.remove(oldKey);
      }
    }
    if (candidateOptions != null) {
      for (var entry : candidateOptions.entrySet()) {
        String key = entry.getKey();
        Double value = entry.getValue();
        if (key != null
            && value != null
            && Double.isFinite(value)
            && Float.isFinite(value.floatValue())) {
          mergedStatus.put(key, value.floatValue());
        }
      }
    }
    var statusEntries = new ArrayList<Map<String, Object>>(mergedStatus.size());
    for (var entry : mergedStatus.entrySet()) {
      statusEntries.add(Map.of("Key", entry.getKey(), "Value", entry.getValue()));
    }
    itemMap.put("Status", statusEntries);
    return itemMap;
  }

  private static TreeMap<String, Float> readStatusMap(Object rawStatus) {
    var merged = new TreeMap<String, Float>();
    if (!(rawStatus instanceof List<?> entries)) {
      return merged;
    }
    for (Object rawEntry : entries) {
      if (!(rawEntry instanceof Map<?, ?> entry)) {
        continue;
      }
      if (!(entry.get("Key") instanceof String key)
          || !(entry.get("Value") instanceof Number value)) {
        continue;
      }
      float floatValue = value.floatValue();
      if (Float.isFinite(floatValue)) {
        merged.put(key, floatValue);
      }
    }
    return merged;
  }

  private static void publishEquipmentChange(
      GameContext ctx, Session clientSession, int owner, long instanceId, String worn)
      throws Exception {
    if (worn == null) {
      var row =
          new FeatureDb(ctx.database()).inventory(owner).stream()
              .filter(invRow -> invRow.id() == instanceId && !invRow.equipped())
              .findFirst();
      if (row.isPresent()) {
        ctx.sendPacket(
            clientSession,
            new Packet(60812, BackpackSender.buildDefinition(row.get(), row.get().count())));
      }
      return;
    }
    var snap = ctx.equipment().snapshot(owner);
    var current = snap.item(worn);
    var role = ctx.characters().findById(owner);
    if (role == null || current == null || current.inventoryId() != instanceId) {
      return;
    }
    clientSession.equipmentSnapshot(snap);
    ctx.sendPacket(
        clientSession,
        EquipmentSync.delta(snap, role.name(), clientSession.playerSerial(), worn, true));
    clientSession.equipmentPublishedRevision(snap.revision());
    ActorEquipmentStatusSync.publish(ctx, clientSession);
  }

  private static void handleRepair(
      GameContext ctx, Session clientSession, int owner, PacketReader packetReader) throws Exception {
    int worn = packetReader.u8();
    if (packetReader.remaining() != 0) {
      throw new IllegalArgumentException("Unexpected trailing bytes");
    }
    if (worn > 1) {
      throw new IllegalArgumentException("Invalid IsEquipmentRepair boolean");
    }
    int activeOwner = EconomySession.owner(ctx, clientSession, true);
    if (activeOwner != owner || !EconomySession.same(clientSession, owner)) {
      throw new IllegalArgumentException("Session character ownership mismatch");
    }

    if (worn == 1) {
      CraftingSync.repair(ctx, clientSession, null);
    } else {
      CraftingSync.repairAll(ctx, clientSession);
    }

    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(clientSession, new Packet(0x176E, new PacketWriter().u32(0).toByteArray()));
    }
  }

  private static void handleEnchant(
      GameContext ctx, Session clientSession, int owner, Packet packet) throws Exception {
    var reader = new PacketReader(NativeRequestEnvelope.payload(packet, 13, 14));
    long targetTab = reader.u32();
    int targetSlot = reader.u16();
    int wornFlag = reader.u8();
    long scrollTab = reader.u32();
    int scrollSlot = reader.u16();
    int enchantSlot = reader.remaining() == 1 ? reader.u8() : 0;
    if (reader.remaining() != 0
        || targetTab > Integer.MAX_VALUE
        || scrollTab > Integer.MAX_VALUE
        || wornFlag > 1
        || enchantSlot != 0) {
      throw new IllegalArgumentException("Invalid enchant request payload");
    }
    var result =
        enchantService(ctx)
            .applyEnchantAtSlot(
                owner,
                (int) targetTab,
                targetSlot,
                wornFlag == 1,
                (int) scrollTab,
                scrollSlot,
                enchantSlot);
    if (EconomySession.same(clientSession, owner)) {
      publishEnchantUpdates(ctx, clientSession, owner, (int) targetTab, targetSlot, result);
      ctx.sendPacket(
          clientSession, new Packet(ENCHANT_RESULT, new PacketWriter().u32(0).toByteArray()));
    }
  }

  private static EnchantService enchantService(GameContext ctx) {
    String root = ctx.config() != null ? ctx.config().effectiveResourceRoot() : null;
    if (root == null || root.isBlank()) {
      return new EnchantService(ctx.database());
    }
    return new EnchantService(ctx.database(), Path.of(root));
  }

  private static void publishEnchantUpdates(
      GameContext ctx,
      Session clientSession,
      int owner,
      int targetTab,
      int targetSlot,
      EnchantService.SlotApplyResult result) {
    int remaining = result.applyResult().remainingScrolls();
    List<FeatureDb.InvRow> inv =
        remaining > 0 || result.wornSlot() == null
            ? new FeatureDb(ctx.database()).inventory(owner)
            : List.of();
    publishEnchantScroll(ctx, clientSession, inv, result);
    publishEnchantTarget(ctx, clientSession, owner, targetTab, targetSlot, inv, result);
  }

  private static void publishEnchantScroll(
      GameContext ctx,
      Session clientSession,
      List<FeatureDb.InvRow> inv,
      EnchantService.SlotApplyResult result) {
    if (result.applyResult().remainingScrolls() == 0) {
      ctx.sendPacket(
          clientSession,
          new Packet(60812, BackpackSender.buildEmpty(result.scrollTab(), result.scrollSlot())));
      return;
    }
    long scrollId = result.applyResult().scrollInventoryId();
    inv.stream()
        .filter(row -> row.id() == scrollId && !row.equipped())
        .findFirst()
        .ifPresent(
            row ->
                ctx.sendPacket(
                    clientSession,
                    new Packet(60812, BackpackSender.buildDefinition(row, row.count()))));
  }

  private static void publishEnchantTarget(
      GameContext ctx,
      Session clientSession,
      int owner,
      int targetTab,
      int targetSlot,
      List<FeatureDb.InvRow> inv,
      EnchantService.SlotApplyResult result) {
    if (result.wornSlot() == null) {
      inv.stream()
          .filter(row -> row.id() == result.targetInventoryId() && !row.equipped())
          .findFirst()
          .ifPresent(
              row ->
                  ctx.sendPacket(
                      clientSession,
                      new Packet(60812, BackpackSender.buildDefinition(row, row.count()))));
      return;
    }
    var snap = ctx.equipment().snapshot(owner);
    var current = snap.item(result.wornSlot());
    var role = ctx.characters().findById(owner);
    if (role == null || current == null || current.inventoryId() != result.targetInventoryId()) {
      return;
    }
    clientSession.equipmentSnapshot(snap);
    Packet delta =
        snap.slotIndices().containsKey(result.wornSlot())
            ? EquipmentSync.delta(
                snap, role.name(), clientSession.playerSerial(), result.wornSlot(), true)
            : buildWornSlotDelta(
                role.name(), clientSession.playerSerial(), targetTab, targetSlot, current);
    ctx.sendPacket(clientSession, delta);
    clientSession.equipmentPublishedRevision(snap.revision());
  }

  private static Packet buildWornSlotDelta(
      String playerName,
      int playerSerial,
      int targetTab,
      int targetSlot,
      org.jfzr.data.dao.EquipmentSnapshot.Item item) {
    Map<String, Object> entry =
        Map.of(
            "Key",
            Map.of(
                "Tab", Integer.toUnsignedLong(targetTab),
                "Slot", Integer.toUnsignedLong(targetSlot)),
            "Value",
            InventoryItemBusiness.equipped(item));
    return new Packet(
        19427,
        ActorInventoryNativeCodec.encode(
            19427,
            Map.of(
                "PlayerId", playerName,
                "Serial", Integer.toUnsignedLong(playerSerial),
                "EquipmentChangeType", "EQUIP",
                "EquipInfo", List.of(entry),
                "OldSubAvatarSlots", List.of(),
                "NewSubAvatarSlots", List.of(),
                "AvatarSetVisualEffectInfos", List.of())));
  }

  private EconomyPacketRouter() {}
}

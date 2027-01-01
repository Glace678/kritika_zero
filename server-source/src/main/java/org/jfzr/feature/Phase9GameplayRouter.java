// 【模块职责】处理已知的 P9 本地原生报文并选择业务及回复。
// 【上游入口与下游输出】GameHandler 接入，Phase9Wire 解包，Phase9Endgame 执行并经 Phase9Replies 编码。
// 【线程模型与不变量】功能受本地开关限制，必须先解析完整包再进入事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】未知嵌套结构不补造；改入口核对不完整包、负例及合法回执。

package org.jfzr.feature;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Opt-in local service. Parse and validate the entire typed C2S message before beginning any
 * mutation.
 */
public final class Phase9GameplayRouter {
  private static final Set<Integer> SUPPORTED =
      Set.of(
          0x12A6, 0xE990, 0x1259, 0xE6AA, 0x389B, 0x5A69, 0x1893, 0x402B, 0xCB98, 0x848B, 0x4C03,
          0xC84E);
  private static final boolean[] TOWN_ONLY_OPCODES = buildTownOnlyTable();
  private static final Set<Integer> STATUS_SYNC_OPCODES =
      Set.of(0x5B01, 0xE990, 0x1259, 0xD652, 0x1192, 0xE6AA, 0x389B, 0x0BA8, 0x4C4B, 0x9D6A);
  private static final boolean SAMPLE = Boolean.getBoolean("jfzr.p9.dispatchTiming");
  private static final org.slf4j.Logger LOG =
      org.slf4j.LoggerFactory.getLogger(Phase9GameplayRouter.class);
  private static final Map<Session, SessionOfflineState> SESSION_SETTLEMENT = new WeakHashMap<>();

  private record SessionOfflineState(
      long owner, Phase9Offline.SessionActiveSummary summary, boolean settledOrSkipped) {}

  private record DispatchOutcome(List<Packet> replies, boolean succeeded) {
    Packet reply() {
      return replies.isEmpty() ? null : replies.getFirst();
    }
  }

  private Phase9GameplayRouter() {}

  public static Phase9Offline.SessionActiveSummary sessionActiveSummary(
      Session clientSession, long owner) {
    if (clientSession == null || owner <= 0) {
      return null;
    }
    synchronized (SESSION_SETTLEMENT) {
      SessionOfflineState state = SESSION_SETTLEMENT.get(clientSession);
      return state != null && state.owner() == owner ? state.summary() : null;
    }
  }

  public static boolean isEnabled() {
    String raw = System.getProperty("jfzr.p9.endgame");
    return raw == null || raw.isBlank() || Boolean.parseBoolean(raw.trim());
  }

  public static Set<Integer> registeredOpcodes() {
    return Phase9Wire.shapes().stream()
        .map(Phase9Wire.Shape::opcode)
        .collect(Collectors.toUnmodifiableSet());
  }

  public static void onSessionActivated(GameContext ctx, Session clientSession) {
    onSessionActivated(ctx, clientSession, null, Clock.systemUTC());
  }

  public static void onSessionActivated(
      GameContext ctx, Session clientSession, org.jfzr.admin.SqliteWriteBatchEngine lane) {
    onSessionActivated(ctx, clientSession, lane, Clock.systemUTC());
  }

  public static void onSessionActivated(
      GameContext ctx,
      Session clientSession,
      org.jfzr.admin.SqliteWriteBatchEngine lane,
      Clock clock) {
    if (ctx == null
        || clientSession == null
        || !isEnabled()
        || !ctx.database().solo().enabled()
        || !WearSync.selected(ctx, clientSession)) {
      return;
    }
    var game = newEndgame(ctx, clientSession, lane, clock);
    settleSessionIfNeeded(ctx, clientSession, game);
  }

  public static boolean handle(GameContext ctx, Session clientSession, Packet inputPacket) {
    return handle(ctx, clientSession, inputPacket, null, Clock.systemUTC());
  }

  public static boolean handle(
      GameContext ctx,
      Session clientSession,
      Packet inputPacket,
      org.jfzr.admin.SqliteWriteBatchEngine lane) {
    return handle(ctx, clientSession, inputPacket, lane, Clock.systemUTC());
  }

  static boolean handle(
      GameContext ctx,
      Session clientSession,
      Packet inputPacket,
      org.jfzr.admin.SqliteWriteBatchEngine lane,
      Clock clock) {
    if (ctx == null
        || clientSession == null
        || inputPacket == null
        || clientSession.isRevoked()
        || !ctx.sessions().isActiveAccountOwner(clientSession)
        || (clientSession.gate() != null && clientSession.gate().isOpen())
        || clientSession.characterId() <= 0
        || !isEnabled()
        || !Phase9Wire.supports(inputPacket.opcode())
        || !ctx.database().solo().enabled()) {
      return false;
    }

    if (!WearSync.selected(ctx, clientSession)) {
      return true;
    }
    if (isTownOnlyOpcode(inputPacket.opcode()) && !clientSession.villageEntry()) {
      LOG.warn(
          "[Phase9] blocked wrong-scene opcode=0x{} inTown=false char={}",
          Integer.toHexString(inputPacket.opcode()).toUpperCase(),
          clientSession.characterId());
      return true;
    }

    try {
      var game = newEndgame(ctx, clientSession, lane, clock);
      settleSessionIfNeeded(ctx, clientSession, game);
      var world =
          clientSession.stageRoom() == null ? null : clientSession.stageRoom().combat().physics();
      long started = System.nanoTime();
      DispatchOutcome outcome =
          dispatchOutcome(game, inputPacket, world, clientSession.playerSerial(), started);
      // Disabled by default. Measure decode + business + commit + encode, no identifiers or packet
      // bytes.
      if (SAMPLE) {
        LOG.info("P9_DISPATCH op={} nanos={}", inputPacket.opcode(), System.nanoTime() - started);
      }

      for (Packet out : outcome.replies()) {
        ctx.sendPacket(clientSession, out);
      }
      if (clientSession.characterId() == game.who) {
        if (inputPacket.opcode() == 0x5B01 && outcome.succeeded()) {
          sendCrestSlot(ctx, clientSession, inputPacket, game.who);
        }
        publishStatusIfNeeded(ctx, clientSession, inputPacket.opcode(), outcome.succeeded());
      }

    } catch (IllegalArgumentException
        | IndexOutOfBoundsException
        | ArithmeticException
        | P12WaveStateDao.BusinessRejectionException malformed) {
      LOG.debug("Rejected P9 opcode 0x{}: {}", Integer.toHexString(inputPacket.opcode()), malformed.getMessage());
    } catch (Exception internal) {
      throw new IllegalStateException(
          "Phase 9 gameplay operation failed op=0x" + Integer.toHexString(inputPacket.opcode()),
          internal);
    }
    return true;
  }

  private static boolean[] buildTownOnlyTable() {
    boolean[] table = new boolean[1 << 16];
    for (Phase9Wire.Shape shape : Phase9Wire.shapes()) {
      if (isTownOnlySystem(shape.system())) {
        table[shape.opcode()] = true;
      }
    }
    return table;
  }

  private static boolean isTownOnlySystem(String system) {
    return switch (system) {
      case "Market", "Fishing", "Plant", "Collection", "Force" -> true;
      default -> false;
    };
  }

  private static boolean isTownOnlyOpcode(int opcode) {
    return opcode >= 0 && opcode < TOWN_ONLY_OPCODES.length && TOWN_ONLY_OPCODES[opcode];
  }

  private static Phase9Endgame newEndgame(
      GameContext ctx,
      Session clientSession,
      org.jfzr.admin.SqliteWriteBatchEngine lane,
      Clock clock) {
    return new Phase9Endgame(
        ctx.database(),
        clientSession.characterId(),
        ctx.config().resourceRoot(),
        clock == null ? Clock.systemUTC() : clock,
        lane,
        PlantViewSession.forSession(clientSession, clientSession.characterId()));
  }

  private static void settleSessionIfNeeded(
      GameContext ctx, Session clientSession, Phase9Endgame game) {
    synchronized (SESSION_SETTLEMENT) {
      SessionOfflineState existing = SESSION_SETTLEMENT.get(clientSession);
      if (existing != null && existing.owner() == game.who && existing.settledOrSkipped()) {
        return;
      }
    }
    Phase9Offline.OnlineSessionSettlement result;
    try {
      result = Phase9Offline.touchAndSettleForOnlineSession(game);
      synchronized (SESSION_SETTLEMENT) {
        SESSION_SETTLEMENT.put(
            clientSession, new SessionOfflineState(game.who, result.summary(), true));
      }
    } catch (IllegalArgumentException | ArithmeticException rejected) {
      synchronized (SESSION_SETTLEMENT) {
        SESSION_SETTLEMENT.put(clientSession, new SessionOfflineState(game.who, null, true));
      }
      LOG.debug(
          "Skipped P9 session offline settlement for owner={}: {}",
          game.who,
          rejected.getMessage());
      return;
    } catch (Exception internal) {
      LOG.error("P9 session offline settlement failed for owner={}", game.who, internal);
      return;
    }
    pushOfflineSettlementSync(ctx, clientSession, game.who, result);
  }

  private static void pushOfflineSettlementSync(
      GameContext ctx,
      Session clientSession,
      long owner,
      Phase9Offline.OnlineSessionSettlement result) {
    if (ctx == null
        || clientSession == null
        || clientSession.characterId() != owner
        || !WearSync.selected(ctx, clientSession)) {
      return;
    }
    try {
      if (result.summary().settlement().goldGranted() > 0L) {
        GoldSender.send(ctx, clientSession, result.goldAfter());
      }
      for (FeatureDb.InventoryChange change : result.inventoryChanges()) {
        ctx.sendInventoryDefinition(clientSession, BackpackSender.buildAcquired(change));
      }
    } catch (RuntimeException syncFailure) {
      LOG.warn(
          "P9 session offline settlement sync failed for owner={}: {}",
          owner,
          syncFailure.getMessage());
    }
  }

  private static boolean isSuccessReply(Packet reply) {
    return reply == null || (reply.bodyLength() > 0 && reply.body()[0] == 0);
  }

  private static void sendCrestSlot(GameContext ctx, Session session, Packet input, long owner)
      throws java.sql.SQLException {
    if (!WearSync.selected(ctx, session)) {
      return;
    }
    int slot = Phase9Wire.decode(input).i(0);
    ctx.sendPacket(session, CrestRegistration.currentSlot(ctx.database(), owner, slot));
  }

  static void publishStatusIfNeeded(
      GameContext ctx, Session session, int opcode, boolean succeeded) {
    if (!succeeded || !STATUS_SYNC_OPCODES.contains(opcode)) {
      return;
    }
    if (ctx == null || session == null || !WearSync.selected(ctx, session)) {
      return;
    }
    ActorEquipmentStatusSync.publish(ctx, session);
  }

  private static Packet result(int op, long... values) {
    PacketWriter packetWriter = new PacketWriter();
    for (long v : values) {
      packetWriter.u32(v);
    }

    return new Packet(op, packetWriter.toByteArray());
  }

  static List<Packet> dispatchFrames(
      Phase9Endgame game, Packet inputPacket, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    return dispatchOutcome(game, inputPacket, world, actor, nanos).replies();
  }

  public static Packet dispatch(
      Phase9Endgame game, Packet inputPacket, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    return dispatchOutcome(game, inputPacket, world, actor, nanos).reply();
  }

  public static List<Packet> dispatchAll(
      Phase9Endgame game, Packet inputPacket, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    return dispatchOutcome(game, inputPacket, world, actor, nanos).replies();
  }

  private static DispatchOutcome dispatchOutcome(
      Phase9Endgame game, Packet inputPacket, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    if (game == null || inputPacket == null) {
      throw new IllegalArgumentException("Missing P9 dispatch context");
    }
    var request = Phase9Wire.decode(inputPacket);
    if (SUPPORTED.contains(inputPacket.opcode())) {
      Packet reply;
      try {
        reply = original(game, inputPacket, world, actor, nanos);
      } catch (IllegalArgumentException | ArithmeticException | P12WaveStateDao.BusinessRejectionException rejected) {
        Phase9Expansion.observe(game, inputPacket.opcode(), false);
        if (inputPacket.opcode() == 0xE6AA) {
          return new DispatchOutcome(List.of(), false);
        }
        // No response exists, including on a refused save.
        throw rejected;
      }
      boolean accepted = isSuccessReply(reply);
      Phase9Expansion.observe(game, inputPacket.opcode(), accepted);
      List<Packet> frames = reply == null ? List.of() : List.of(reply);
      int op = inputPacket.opcode();
      if (accepted && (op == 0x4C03 || op == 0xFCA0) && !frames.isEmpty()) {
        var combined = new ArrayList<Packet>(frames.size() + 1);
        combined.addAll(frames);
        combined.add(Phase9Replies.plantAccountSync(game));
        frames = List.copyOf(combined);
      }
      return new DispatchOutcome(frames, accepted);
    }
    int op = inputPacket.opcode();
    long storageBefore = op == 0x54C1 ? petStorageStateToken(game) : -1L;
    int status = 0, value = 0;
    var handler = new Phase9Expansion(game);
    try {
      value = handler.execute(request, world, actor, nanos);
    } catch (IllegalArgumentException | ArithmeticException | P12WaveStateDao.BusinessRejectionException rejected) {
      status = 1;
    } catch (IllegalStateException rejected) {
      if ("Market".equals(request.shape().system())
          && !Phase9Auction.isEnabled()
          && rejected.getCause() == null) {
        status = 1;
      } else {
        throw rejected;
      }
    }
    Phase9Expansion.observe(game, op, status == 0);
    List<Packet> frames =
        Phase9Replies.encodeAll(
            game, request, actor, status, value, status == 0 ? handler.data : new Phase9ResponseData());
    if (status == 0 && !frames.isEmpty()) {
      frames = appendFollowupSyncFrames(game, op, frames, storageBefore);
    }
    return new DispatchOutcome(frames, status == 0);
  }

  private static List<Packet> appendFollowupSyncFrames(
      Phase9Endgame game, int op, List<Packet> frames, long storageBefore) throws Exception {
    if (op == 0x4C03 || op == 0xFCA0) {
      return appendFrame(frames, Phase9Replies.plantAccountSync(game));
    }
    if (op == 0xDF8A || (op == 0x54C1 && petStorageStateToken(game) != storageBefore)) {
      Packet storagePush =
          game.read(connection -> Phase9Replies.petStorageUpdate(connection, game.who));
      return appendFrame(frames, storagePush);
    }
    return frames;
  }

  private static List<Packet> appendFrame(List<Packet> frames, Packet extra) {
    var combined = new ArrayList<Packet>(frames.size() + 1);
    combined.addAll(frames);
    combined.add(extra);
    return List.copyOf(combined);
  }

  private static long petStorageStateToken(Phase9Endgame game) throws Exception {
    return game.read(
        connection -> {
          if (!Phase9PetExpeditionLedger.tableExists(connection, "p9_pet_storage")) {
            return -1L;
          }
          long count =
              Phase9Endgame.one(
                  connection, "SELECT count(*) FROM p9_pet_storage WHERE owner=?", game.who);
          long maxOid =
              Phase9Endgame.one(
                  connection,
                  "SELECT coalesce(max(oid), 0) FROM p9_pet_storage WHERE owner=?",
                  game.who);
          return (count << 32) ^ (maxOid & 0xFFFFFFFFL);
        });
  }

  private static Packet original(
      Phase9Endgame game, Packet inputPacket, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    PacketReader packetReader =
        new PacketReader(NativeRequestEnvelope.payload(inputPacket, 0, 4200));
    switch (inputPacket.opcode()) {
      case 0x12A6:
        {
          String name = QuestCodec.readString(packetReader);
          int enabled = packetReader.u8();
          Phase9Endgame.require(packetReader.remaining() == 0 && enabled <= 1);
          try {
            game.bookmark(name, enabled != 0);
            return bookmark(0, enabled, name);
          } catch (IllegalArgumentException
              | ArithmeticException
              | P12WaveStateDao.BusinessRejectionException rejected) {
            return bookmark(1, enabled, name);
          }
        }
      case 0xE990:
        {
          String name = QuestCodec.readString(packetReader);
          QuestCodec.readString(packetReader);
          QuestCodec.readString(packetReader);
          QuestCodec.readString(packetReader);
          int tab = (int) packetReader.u32(), slot = (int) packetReader.u32();
          Phase9Endgame.require(packetReader.remaining() == 0);
          // Validate the complete collection and verify the requested (tab, slot) holds an
          // eligible target item without consuming inventory items.
          try {
            Phase9Endgame.require(tab >= 0 && slot >= 0);
            boolean registered = game.collect(name, tab, slot);
            return result(0x39E2, registered ? 0 : 1, 0, collectionIdHash(name));
          } catch (IllegalArgumentException
              | ArithmeticException
              | P12WaveStateDao.BusinessRejectionException rejected) {
            return result(0x39E2, 1, 0, collectionIdHash(name));
          }
        }
      case 0x1259:
      case 0xE6AA:
      case 0x389B:
      case 0x4C03:
      case 0xC84E:
        {
          int param = (int) packetReader.u32();
          Phase9Endgame.require(packetReader.remaining() == 0);
          return number(game, inputPacket.opcode(), param);
        }
      case 0x848B:
        {
          String name = QuestCodec.readString(packetReader);
          Phase9Endgame.require(packetReader.remaining() == 0);
          try {
            int npcSerial = PlantPresentation.summonOrSow(game, name);
            return result(0x9EDB, 0, npcSerial);
          } catch (IllegalArgumentException
              | ArithmeticException
              | P12WaveStateDao.BusinessRejectionException rejected) {
            return result(0x9EDB, 1, 0);
          }
        }
      default:
        {
          Phase9Endgame.require(packetReader.remaining() == 0);
          return fish(game, inputPacket.opcode(), world, actor, nanos);
        }
    }
  }

  private static long collectionIdHash(String id) {
    if (id == null || id.isEmpty()) {
      return 0L;
    }
    return Integer.toUnsignedLong(ItemHash.of(id));
  }

  private static Packet bookmark(int status, int enabled, String id) {
    return new Packet(
        0x16D2,
        new PacketWriter().u32(status).u8(enabled).u32(collectionIdHash(id)).toByteArray());
  }

  private static Packet number(Phase9Endgame game, int opcode, int v) throws Exception {
    try {
      switch (opcode) {
        case 0x1259:
          game.unlock(v);
          return result(0xA342, 0, v);
        case 0xE6AA:
          game.save(v);
          return null;
        case 0x389B:
          Phase9ForceActivities.EnhanceOutcome enhanced = game.enhanceDetail(v);
          return result(0xAE3A, enhanced.upgraded() ? 0 : 2, v, enhanced.level());
        case 0x4C03:
          boolean isFirst = game.harvestReturningFirst(v);
          return harvest(0, isFirst, v);
        case 0xC84E:
          game.uproot(v);
          return result(0x4D7B, 0, v);
        default:
          throw new IllegalArgumentException();
      }
    } catch (IllegalArgumentException
        | ArithmeticException
        | P12WaveStateDao.BusinessRejectionException rejected) {
      return switch (opcode) {
        case 0x1259 -> result(0xA342, 1, v);
        case 0x389B -> result(0xAE3A, 1, v, 0);
        case 0x4C03 -> harvest(1, false, v);
        case 0xC84E -> result(0x4D7B, 1, v);
        default -> throw rejected;
      };
    }
  }

  private static Packet harvest(int status, boolean isFirst, int slot) {
    return new Packet(
        0x044B, new PacketWriter().u32(status).u8(isFirst ? 1 : 0).u32(slot).toByteArray());
  }

  private static Packet fish(
      Phase9Endgame game, int op, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    if (op == 0x402B || op == 0xCB98) {
      int replyOp = op == 0x402B ? 0x4F35 : 0x5D21;
      try {
        if (op == 0x402B) {
          game.cancel();
        } else {
          Phase9HomesteadActivities.cancelPrepare(game);
        }
        return result(replyOp, 0);
      } catch (IllegalArgumentException
          | ArithmeticException
          | P12WaveStateDao.BusinessRejectionException invalid) {
        return result(replyOp, 1);
      }
    }
    if (op == 0x5A69) {
      try {
        game.prepareWithAutoBait(world, actor, nanos);
        return result(0x99D6, 0, 3);
      } catch (IllegalArgumentException
          | ArithmeticException
          | P12WaveStateDao.BusinessRejectionException invalid) {
        return result(0x99D6, 1, 0);
      }
    }
    Phase9HomesteadActivities.FishCatchSessionResult outcome =
        Phase9HomesteadActivities.catchFishForSession(game, world, actor, nanos);
    if (!outcome.success()) {
      LOG.debug("Fishing catch rejected: inventoryFull={}", outcome.inventoryFull());
    }
    PacketWriter writer = new PacketWriter();
    writer.u32(outcome.success() ? 0 : 1).u32(outcome.feverPoint());
    Phase9Wire.wide(writer, outcome.rewardItemId());
    writer
        .u8(outcome.inventoryFull() ? 1 : 0)
        .u32(Float.floatToIntBits(outcome.waitingSeconds()));
    return new Packet(0x92AD, writer.toByteArray());
  }
}

// 【模块职责】承接 0x259A 与 0xA970 双 Opcode 转职券请求，校验后转发业务层并回发 0x2724/0x3768 确定性结果。
// 【上游入口与下游输出】次日由 GameHandler 以 ROUTE_NAME ("town.classChange") 挂载并通过函数式回调注入 AOI；下游调用 L003ClassChangeCodec 与 L003ClassChangeService。
// 【线程模型与不变量】无会话可变缓存；任何解码失败、context==null、未挂载服务、未提交事务或异常必回非零错误码，绝不伪造 Result=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改错误码映射、路由名或分派逻辑后必须运行 L003ProtocolCodecTest 与 L003WiringContractTest。

package org.jfzr.expansion.l003;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dual-opcode route adapter for {@code RequestUseClassChangeItem}.
 *
 * <ul>
 *   <li>Formula opcode {@code 0x259A} (9626) replies with {@code 0x2724} (10020).
 *   <li>Client binary opcode {@code 0xA970} (43376) replies with {@code 0x3768} (14184).
 * </ul>
 *
 * <p>Fail-closed invariant: no code path may emit {@code Result=0} unless
 * {@link L003ClassChangeService} explicitly returns a committed success result.
 */
public final class L003ClassChangeEndpoint {
  /** Authoritative route name aligned with {@code SceneOwnership} {@code town.} prefix (TOWN_ONLY). */
  public static final String ROUTE_NAME = "town.classChange";

  private static final Logger log = LoggerFactory.getLogger(L003ClassChangeEndpoint.class);

  private static final AtomicReference<L003ClassChangeService> DEFAULT_SERVICE =
      new AtomicReference<>();
  private static final AtomicReference<L003ClassChangeCodec.WireSchemaVersion> DEFAULT_VERSION =
      new AtomicReference<>(L003ClassChangeCodec.WireSchemaVersion.V1_TAB_SLOT_TARGET_CLASS);
  private static final AtomicReference<Supplier<SpatialAoiGrid.Scenes>> AOI_SUPPLIER =
      new AtomicReference<>();
  private static final AtomicReference<Supplier<VillagePositionStream>> VILLAGE_POSITIONS_SUPPLIER =
      new AtomicReference<>();

  private final L003ClassChangeService service;
  private final L003ClassChangeCodec.WireSchemaVersion schemaVersion;

  public L003ClassChangeEndpoint(
      L003ClassChangeService service, L003ClassChangeCodec.WireSchemaVersion schemaVersion) {
    this.service = service;
    this.schemaVersion = Objects.requireNonNull(schemaVersion, "schemaVersion");
  }

  public static L003ClassChangeEndpoint withService(L003ClassChangeService service) {
    return new L003ClassChangeEndpoint(
        service, L003ClassChangeCodec.WireSchemaVersion.V1_TAB_SLOT_TARGET_CLASS);
  }

  public static void bindDefaultService(L003ClassChangeService service) {
    DEFAULT_SERVICE.set(service);
  }

  public static void setDefaultSchemaVersion(L003ClassChangeCodec.WireSchemaVersion version) {
    DEFAULT_VERSION.set(Objects.requireNonNull(version, "version"));
  }

  /**
   * Binds read-only AOI and village-position suppliers from {@code org.jfzr.handler.GameHandler}
   * without widening package-private {@code GameHandler.aoi} / {@code GameHandler.villagePositions}.
   */
  public static void bindAoiHooks(
      Supplier<SpatialAoiGrid.Scenes> aoiSupplier,
      Supplier<VillagePositionStream> villagePositionsSupplier) {
    AOI_SUPPLIER.set(aoiSupplier);
    VILLAGE_POSITIONS_SUPPLIER.set(villagePositionsSupplier);
  }

  public static Supplier<SpatialAoiGrid.Scenes> aoiSupplier() {
    return AOI_SUPPLIER.get();
  }

  public static Supplier<VillagePositionStream> villagePositionsSupplier() {
    return VILLAGE_POSITIONS_SUPPLIER.get();
  }

  public static SpatialAoiGrid.Scenes resolveAoi() {
    Supplier<SpatialAoiGrid.Scenes> supplier = AOI_SUPPLIER.get();
    return supplier == null ? null : supplier.get();
  }

  public static VillagePositionStream resolveVillagePositions() {
    Supplier<VillagePositionStream> supplier = VILLAGE_POSITIONS_SUPPLIER.get();
    return supplier == null ? null : supplier.get();
  }

  public static boolean handles(int opcode) {
    return L003ClassChangeCodec.isSupportedRequestOpcode(opcode);
  }

  /** Static entry point for {@code GameHandler.buildRoutes()} wiring. */
  public static void handle(GameContext context, Session session, Packet packet) {
    if (context == null || packet == null || !handles(packet.opcode())) {
      return;
    }
    L003ClassChangeEndpoint endpoint =
        new L003ClassChangeEndpoint(DEFAULT_SERVICE.get(), DEFAULT_VERSION.get());
    endpoint.dispatch(
        context, session, packet, reply -> sendReplySafely(context, session, reply));
  }

  /**
   * Legacy wave-router entry point.
   *
   * @deprecated Production takeover of {@code 0xA970} has migrated to
   *     {@code P12WaveRouter.DIRECT_OWNED_OVERLAP} plus {@code GameHandler.buildRoutes()} under
   *     {@link #ROUTE_NAME}. Always fails closed when {@code context == null} to prevent passing
   *     a null {@link GameContext} into {@link L003ClassChangeService#execute}.
   */
  @Deprecated
  public static boolean tryHandleFromWaveRouter(
      GameContext context, Session session, Packet packet, Consumer<Packet> replySink) {
    if (packet == null || !handles(packet.opcode())) {
      return false;
    }
    if (context == null) {
      log.warn(
          "[L003] rejected wave-router class-change call with null GameContext op={}",
          packet.opcodeHex());
      if (replySink != null) {
        replySink.accept(
            L003ClassChangeCodec.encodeResultForRequest(
                packet.opcode(), L003ClassChangeCodec.ERR_SERVICE_UNAVAILABLE));
      }
      return true;
    }
    L003ClassChangeEndpoint endpoint =
        new L003ClassChangeEndpoint(DEFAULT_SERVICE.get(), DEFAULT_VERSION.get());
    Consumer<Packet> targetSink =
        replySink != null ? replySink : reply -> sendReplySafely(context, session, reply);
    return endpoint.dispatch(context, session, packet, targetSink);
  }

  /** Processes a request packet and emits the 4-byte LE S2C reply to {@code replySink}. */
  public boolean dispatch(
      GameContext context, Session session, Packet packet, Consumer<Packet> replySink) {
    if (packet == null || !handles(packet.opcode())) {
      return false;
    }
    Packet reply = handlePacket(context, session, packet);
    if (replySink != null) {
      replySink.accept(reply);
    }
    return true;
  }

  /** Decodes, validates, invokes service, and always produces a deterministic 4-byte LE S2C packet. */
  public Packet handlePacket(GameContext context, Session session, Packet packet) {
    if (packet == null || !handles(packet.opcode())) {
      throw new IllegalArgumentException("Unsupported packet for L003ClassChangeEndpoint");
    }
    int requestOpcode = packet.opcode();
    if (!isValidSession(session)) {
      return L003ClassChangeCodec.encodeResultForRequest(
          requestOpcode, L003ClassChangeCodec.ERR_INVALID_SESSION);
    }
    L003ClassChangeCodec.DecodeResult decoded =
        L003ClassChangeCodec.decodeC2s(packet, this.schemaVersion);
    if (!decoded.isValid()) {
      log.warn(
          "[L003] rejected malformed class-change packet op={} charId={} code={} reason={}",
          packet.opcodeHex(),
          session.characterId(),
          decoded.errorCode(),
          decoded.errorReason());
      return L003ClassChangeCodec.encodeResultForRequest(requestOpcode, decoded.errorCode());
    }
    int resultCode = invokeServiceFailClosed(context, session, decoded.request());
    return L003ClassChangeCodec.encodeResultForRequest(requestOpcode, resultCode);
  }

  private static boolean isValidSession(Session session) {
    return session != null && !session.isRevoked() && session.characterId() > 0;
  }

  private int invokeServiceFailClosed(
      GameContext context, Session session, L003ClassChangeCodec.DecodedRequest request) {
    if (this.service == null) {
      log.warn(
          "[L003] class-change service not wired op=0x{} charId={}",
          Integer.toHexString(request.requestOpcode()).toUpperCase(),
          session.characterId());
      return L003ClassChangeCodec.ERR_SERVICE_UNAVAILABLE;
    }
    try {
      L003ClassChangeService.ExecutionResult outcome =
          this.service.execute(context, session, request);
      return resolveOutcomeCode(outcome, session, request);
    } catch (Exception failure) {
      log.error(
          "[L003] class-change execution failed op=0x{} charId={} targetClass={}",
          Integer.toHexString(request.requestOpcode()).toUpperCase(),
          session.characterId(),
          request.targetClassId(),
          failure);
      return L003ClassChangeCodec.ERR_INTERNAL_ERROR;
    }
  }

  private static int resolveOutcomeCode(
      L003ClassChangeService.ExecutionResult outcome,
      Session session,
      L003ClassChangeCodec.DecodedRequest request) {
    if (outcome == null) {
      log.error(
          "[L003] class-change service returned null outcome op=0x{} charId={}",
          Integer.toHexString(request.requestOpcode()).toUpperCase(),
          session.characterId());
      return L003ClassChangeCodec.ERR_INTERNAL_ERROR;
    }
    if (outcome.resultCode() != L003ClassChangeCodec.RESULT_OK) {
      return outcome.resultCode();
    }
    if (!outcome.transactionCommitted()) {
      log.error(
          "[L003] blocked uncommitted Result=0 op=0x{} charId={} detail={}",
          Integer.toHexString(request.requestOpcode()).toUpperCase(),
          session.characterId(),
          outcome.detail());
      return L003ClassChangeCodec.ERR_UNCOMMITTED_TRANSACTION;
    }
    return L003ClassChangeCodec.RESULT_OK;
  }

  private static void sendReplySafely(GameContext context, Session session, Packet reply) {
    if (context != null && session != null && reply != null) {
      context.sendPacket(session, reply);
    }
  }
}

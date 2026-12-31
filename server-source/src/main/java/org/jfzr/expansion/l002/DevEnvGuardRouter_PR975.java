// 【模块职责】统一收口 DevEnvSystem 三条高危上行协议，执行零信任前置鉴权、FairPlay 斩杀与受控 GM 回执。
// 【上游入口与下游输出】推荐经 UnifiedOpcodeDispatcher.Builder 直绑（保留 RequestGroup.Registrar 仅作 FeatureCommandRouter 适配器，禁经 Compatibility.run 调用）；下游调用 L002GmRoleLookup_PR975、L002FairPlayBridge_PR975 与 L002DevEnvCodec。
// 【线程模型与不变量】无会话可变字段；先鉴权后解码，默认生产关闭，绝不下发 0x3BCE 或任何经济/战斗改写效果。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持默认关闭与先鉴权后解码顺序，改后运行 L002DevEnvCheatGuardTest。

package org.jfzr.expansion.l002;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.RequestGroup;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Exclusive zero-trust router for high-risk {@code DevEnvSystem} uplinks: {@code Cheat (0x0C98)},
 * {@code CheatOptionList (0x88D2)}, and {@code CheatCommandList (0xB0DA)}.
 */
public final class DevEnvGuardRouter_PR975 {
  public static final String ROUTE_NAME = "security.devEnvGuard";
  public static final String DEBUG_ENABLE_PROP = "jfzr.l002.devEnvDebugEnabled";
  public static final List<String> READONLY_COMMANDS = List.of("help", "status", "version");

  private static final Logger log = LoggerFactory.getLogger(DevEnvGuardRouter_PR975.class);
  private static final int[] GUARDED_OPCODES = {
    L002DevEnvCodec.OP_C2S_CHEAT,
    L002DevEnvCodec.OP_C2S_CHEAT_OPTION_LIST,
    L002DevEnvCodec.OP_C2S_CHEAT_COMMAND_LIST
  };

  public record GuardOutcome(
      boolean handled,
      boolean authorized,
      boolean replySent,
      String reason,
      L002FairPlayBridge_PR975.EnforcementOutcome enforcement) {}

  private DevEnvGuardRouter_PR975() {}

  public static int[] opcodes() {
    return GUARDED_OPCODES.clone();
  }

  public static boolean isGuardedOpcode(int opcode) {
    return opcode == L002DevEnvCodec.OP_C2S_CHEAT
        || opcode == L002DevEnvCodec.OP_C2S_CHEAT_OPTION_LIST
        || opcode == L002DevEnvCodec.OP_C2S_CHEAT_COMMAND_LIST;
  }

  public static boolean isDebugEnabled() {
    return Boolean.parseBoolean(System.getProperty(DEBUG_ENABLE_PROP, "false").trim());
  }

  /**
   * Primary recommended registration entry point: binds the three guarded opcodes directly onto a
   * {@link UnifiedOpcodeDispatcher.Builder}.
   */
  public static <T> void register(
      UnifiedOpcodeDispatcher.Builder<T> index, Function<T, GameContext> contextExtractor) {
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(contextExtractor, "contextExtractor");
    index.register(
        Scope.ALL,
        ROUTE_NAME,
        Preparation.IMMEDIATE,
        (host, session, packet) -> handle(contextExtractor.apply(host), session, packet),
        GUARDED_OPCODES);
  }

  /**
   * Adapter-only overload for {@code FeatureCommandRouter} wiring via {@link
   * RequestGroup.Registrar}.
   *
   * <p>Do <strong>not</strong> invoke via {@link RequestGroup.Compatibility#run}: {@link
   * #ROUTE_NAME} is outside {@code RequestGroup.DOMAIN_POLICIES} and always hits {@code
   * ScenePolicy.DENY_ALL}. Prefer {@link #register(UnifiedOpcodeDispatcher.Builder, Function)}.
   */
  public static void register(RequestGroup.Registrar target) {
    Objects.requireNonNull(target, "target");
    target.bind(ROUTE_NAME, Scope.ALL, DevEnvGuardRouter_PR975::handle, GUARDED_OPCODES);
  }

  public static boolean handle(GameContext ctx, Session session, Packet packet) {
    Database db = ctx == null ? null : ctx.database();
    SessionManager sessions = ctx == null ? null : ctx.sessions();
    Consumer<Packet> sender = ctx == null ? null : reply -> ctx.sendPacket(session, reply);
    return handleDirect(db, sessions, sender, session, packet).handled();
  }

  public static GuardOutcome handleDirect(
      Database db,
      SessionManager sessions,
      Consumer<Packet> sender,
      Session session,
      Packet packet) {
    if (packet == null || !isGuardedOpcode(packet.opcode())) {
      return new GuardOutcome(false, false, false, "unmatched_opcode", null);
    }
    int opcode = packet.opcode();
    L002GmRoleLookup_PR975.AuthDecision auth = L002GmRoleLookup_PR975.authorize(db, session);
    if (!auth.allowed()) {
      return rejectUnauthorized(db, sessions, session, opcode, auth);
    }
    if (!isDebugEnabled()) {
      log.info(
          "[L002] Denied GM DevEnv packet (debug disabled) op=0x{} account={} role={}",
          Integer.toHexString(opcode).toUpperCase(),
          L002GmRoleLookup_PR975.normalizeAccount(session.account()),
          auth.role());
      return new GuardOutcome(true, true, false, "debug_disabled", null);
    }
    return replyReadOnlyForGm(sender, session, packet, auth.role());
  }

  private static GuardOutcome rejectUnauthorized(
      Database db,
      SessionManager sessions,
      Session session,
      int opcode,
      L002GmRoleLookup_PR975.AuthDecision auth) {
    String account = session == null ? "" : L002GmRoleLookup_PR975.normalizeAccount(session.account());
    long charId = session == null ? -1L : session.characterId();
    log.warn(
        "[L002] Blocked unauthorized DevEnv packet op=0x{} account={} charId={} reason={}",
        Integer.toHexString(opcode).toUpperCase(),
        account,
        charId,
        auth.reason());
    if (shouldCloseWithoutFairPlayBan(auth.reason())) {
      L002FairPlayBridge_PR975.revokeAndClose(session);
      return new GuardOutcome(
          true, false, false, auth.reason(), L002FairPlayBridge_PR975.EnforcementOutcome.disconnectedOnly());
    }
    L002FairPlayBridge_PR975.EnforcementOutcome enforcement =
        L002FairPlayBridge_PR975.reportAndEnforce(db, sessions, session, opcode);
    return new GuardOutcome(true, false, false, auth.reason(), enforcement);
  }

  private static boolean shouldCloseWithoutFairPlayBan(String reason) {
    return "revoked_session".equals(reason) || "banned".equals(reason);
  }

  private static GuardOutcome replyReadOnlyForGm(
      Consumer<Packet> sender, Session session, Packet packet, L002GmRoleLookup_PR975.GmRole role) {
    int opcode = packet.opcode();
    Packet reply = buildReadOnlyReply(opcode, packet.body());
    boolean sent = false;
    if (sender != null && reply != null) {
      sender.accept(reply);
      sent = true;
    }
    log.info(
        "[L002] Served read-only GM DevEnv reply op=0x{} reply=0x{} account={} role={}",
        Integer.toHexString(opcode).toUpperCase(),
        reply == null ? "NONE" : Integer.toHexString(reply.opcode()).toUpperCase(),
        L002GmRoleLookup_PR975.normalizeAccount(session.account()),
        role);
    return new GuardOutcome(true, true, sent, "gm_debug_readonly", null);
  }

  private static Packet buildReadOnlyReply(int opcode, byte[] c2sBody) {
    if (opcode == L002DevEnvCodec.OP_C2S_CHEAT_COMMAND_LIST) {
      return L002DevEnvCodec.encodeCheatCommandList(READONLY_COMMANDS);
    }
    String requested = L002DevEnvCodec.extractOptionalCommandName(c2sBody);
    String command = requested.isEmpty() ? "status" : requested;
    if (opcode == L002DevEnvCodec.OP_C2S_CHEAT_OPTION_LIST) {
      List<String> options = READONLY_COMMANDS.contains(command) ? List.of("readonly") : List.of();
      return L002DevEnvCodec.encodeCheatOptionList(command, true, options);
    }
    return L002DevEnvCodec.encodeCheatResult(command, "READONLY_GUARD_ONLY");
  }
}

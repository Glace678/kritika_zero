// 【模块职责】声明可同时供主分派表和旧入口调用的请求组，并在兼容入口强制执行统一安全闸门与异常隔离。
// 【上游入口与下游输出】特性、邮件和商城注册处理器 → 主游戏表或兼容请求入口（含 domain/场景归属审计）。
// 【线程模型与不变量】只在类初始化构建；处理器不能捕获具体会话、绕过安全闸门或把未知协议当成功。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改业务所属或闸门策略后执行 L047RequestGroupCompatTest 与 ZenithDispatchRegression。
package org.jfzr.gateway;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RequestGroup {
  private static final Logger LOG = LoggerFactory.getLogger(RequestGroup.class);
  private static final int SPACE = 1 << 16;
  private static final int OP_ACCOUNT_OPTION_QUERY = 0x80EA;

  private static final Map<String, ScenePolicy> DOMAIN_POLICIES =
      Map.ofEntries(
          Map.entry("character.mail", ScenePolicy.ANY),
          Map.entry("character.bank", ScenePolicy.TOWN_ONLY),
          Map.entry("economy.order", ScenePolicy.TOWN_ONLY),
          Map.entry("gateway.settings", ScenePolicy.ANY),
          Map.entry("character.visibility", ScenePolicy.ANY),
          Map.entry("progression.daily", ScenePolicy.ANY),
          Map.entry("progression.title", ScenePolicy.ANY),
          Map.entry("progression.pvpMissionHistory", ScenePolicy.ANY),
          Map.entry("progression.gameplay", ScenePolicy.ANY),
          Map.entry("social.queries", ScenePolicy.ANY));

  private RequestGroup() {}

  public enum ScenePolicy {
    ANY,
    TOWN_ONLY,
    DUNGEON_ONLY,
    DENY_ALL;

    public boolean allows(Session session) {
      if (session == null) {
        return false;
      }
      return switch (this) {
        case ANY -> true;
        case TOWN_ONLY -> isTownScene(session);
        case DUNGEON_ONLY -> isDungeonScene(session);
        case DENY_ALL -> false;
      };
    }

    private static boolean isTownScene(Session session) {
      String runId = session.dungeonRunId();
      return session.villageEntry() && (runId == null || runId.isBlank());
    }

    private static boolean isDungeonScene(Session session) {
      String account = session.account();
      if (account == null || account.isBlank() || session.characterId() <= 0) {
        return false;
      }
      String runId = session.dungeonRunId();
      if (runId != null && !runId.isBlank()) {
        return true;
      }
      String stage = session.currentStage();
      return !session.villageEntry() && stage != null && !stage.isBlank();
    }
  }

  public static ScenePolicy policyFor(String domain) {
    if (domain == null || domain.isBlank()) {
      return ScenePolicy.DENY_ALL;
    }
    return DOMAIN_POLICIES.getOrDefault(domain.trim(), ScenePolicy.DENY_ALL);
  }

  public static ScenePolicy policyFor(String domain, int opcode) {
    if (domain == null || domain.isBlank()) {
      return ScenePolicy.DENY_ALL;
    }
    String normalized = domain.trim();
    if ("character.mail".equals(normalized)) {
      return switch (opcode) {
        case 0x3096, 0x28F6, 0x59D4 -> ScenePolicy.TOWN_ONLY;
        case 0xF150, 0x9CCC -> ScenePolicy.ANY;
        default -> policyFor(normalized);
      };
    }
    if ("progression.gameplay".equals(normalized)) {
      return switch (opcode) {
        case 0x4DF6 -> ScenePolicy.DUNGEON_ONLY;
        case 0x1089, 0x2D1E, 0xD823, 0xDE4F, 0x1C9A -> ScenePolicy.TOWN_ONLY;
        default -> policyFor(normalized);
      };
    }
    return policyFor(normalized);
  }

  @FunctionalInterface
  public interface Request {
    boolean handle(GameContext context, Session session, Packet packet);
  }

  @FunctionalInterface
  public interface Registrar {
    void bind(String domain, UnifiedOpcodeDispatcher.Scope scope, Request action, int... codes);
  }

  private record Binding(String domain, Request action, ScenePolicy policy) {}

  public static final class Compatibility implements Registrar {
    private final Binding[] standard = new Binding[SPACE];
    private final Binding[] solo = new Binding[SPACE];
    private final AtomicLong unregisteredHits = new AtomicLong();
    private final AtomicLong restrictedHits = new AtomicLong();
    private final AtomicLong deniedHits = new AtomicLong();
    private final AtomicLong executionFailureHits = new AtomicLong();

    @Override
    public void bind(String domain, UnifiedOpcodeDispatcher.Scope scope, Request action, int... codes) {
      if (domain == null || domain.isBlank()) {
        throw new IllegalArgumentException("missing domain");
      }
      if (scope != UnifiedOpcodeDispatcher.Scope.ALL && scope != UnifiedOpcodeDispatcher.Scope.SOLO) {
        throw new IllegalArgumentException("unexpected group scope");
      }
      if (action == null) {
        throw new IllegalArgumentException("missing action");
      }
      if (codes == null || codes.length == 0) {
        throw new IllegalArgumentException("missing opcodes");
      }
      validateCodes(codes);
      String normalizedDomain = domain.trim();
      for (int code : codes) {
        Binding binding = new Binding(normalizedDomain, action, policyFor(normalizedDomain, code));
        solo[code] = binding;
        if (scope == UnifiedOpcodeDispatcher.Scope.ALL) {
          standard[code] = binding;
        }
      }
    }

    public boolean run(GameContext context, Session session, Packet packet) {
      if (context == null || session == null || packet == null) {
        long hits = deniedHits.incrementAndGet();
        LOG.warn(
            "[RequestGroup] rejected invalid compat invocation contextNull={} sessionNull={} packetNull={} hits={}",
            context == null,
            session == null,
            packet == null,
            hits);
        return false;
      }
      int op = packet.opcode();
      if (op < 0 || op >= SPACE) {
        long hits = deniedHits.incrementAndGet();
        LOG.warn(
            "[RequestGroup] rejected out-of-range opcode op={} opcodeHex={} session={} hits={}",
            op,
            packet.opcodeHex(),
            session.id(),
            hits);
        return false;
      }
      Binding binding = resolveBinding(context, session, packet, op);
      if (binding == null) {
        return false;
      }
      if (!passesSecurityGates(context, binding, session, packet, op)) {
        return false;
      }
      return executeIsolated(binding, context, session, packet);
    }

    public String domainOf(int opcode, boolean soloEnabled) {
      Binding binding = lookupSlot(opcode, soloEnabled);
      if (binding == null) {
        return null;
      }
      return binding.domain();
    }

    public ScenePolicy policyOf(int opcode, boolean soloEnabled) {
      Binding binding = lookupSlot(opcode, soloEnabled);
      if (binding == null) {
        return ScenePolicy.DENY_ALL;
      }
      return binding.policy();
    }

    public long unregisteredHits() {
      return unregisteredHits.get();
    }

    public long restrictedHits() {
      return restrictedHits.get();
    }

    public long deniedHits() {
      return deniedHits.get();
    }

    public long executionFailureHits() {
      return executionFailureHits.get();
    }

    private Binding lookupSlot(int opcode, boolean soloEnabled) {
      if (opcode < 0 || opcode >= SPACE) {
        return null;
      }
      Binding binding = standard[opcode];
      if (binding == null && soloEnabled) {
        binding = solo[opcode];
      }
      return binding;
    }

    private void validateCodes(int[] codes) {
      Set<Integer> seen = new HashSet<>(codes.length);
      for (int code : codes) {
        if (code < 0 || code >= SPACE) {
          throw new IllegalArgumentException("invalid opcode: " + code);
        }
        if (solo[code] != null || !seen.add(code)) {
          throw new IllegalStateException("duplicate request: " + code);
        }
      }
    }

    private Binding resolveBinding(GameContext context, Session session, Packet packet, int op) {
      Binding binding = standard[op];
      if (binding != null) {
        return binding;
      }
      Binding soloBinding = solo[op];
      if (soloBinding == null) {
        long hits = unregisteredHits.incrementAndGet();
        LOG.warn(
            "[RequestGroup] rejected unregistered opcode op={} session={} hits={}",
            packet.opcodeHex(),
            session.id(),
            hits);
        return null;
      }
      if (!isSoloEnabled(context)) {
        long hits = restrictedHits.incrementAndGet();
        LOG.warn(
            "[RequestGroup] rejected solo-disabled opcode domain={} op={} session={} hits={}",
            soloBinding.domain(),
            packet.opcodeHex(),
            session.id(),
            hits);
        return null;
      }
      return soloBinding;
    }

    private boolean passesSecurityGates(
        GameContext context, Binding binding, Session session, Packet packet, int op) {
      if (session.isRevoked()) {
        auditDenied("session_revoked", binding, session, packet);
        return false;
      }
      if (session.shutdownRequested()) {
        auditDenied("session_shutdown", binding, session, packet);
        return false;
      }
      String account = session.account();
      if (account == null || account.isBlank()) {
        auditDenied("account_required", binding, session, packet);
        return false;
      }
      if (context.sessions() == null || !context.sessions().isActiveAccountOwner(session)) {
        auditDenied("not_active_account_owner", binding, session, packet);
        return false;
      }
      if (!isPreCharacterAllowed(binding.domain(), op) && session.characterId() <= 0) {
        auditDenied("character_required", binding, session, packet);
        return false;
      }
      var gate = session.gate();
      if (gate != null) {
        if (gate.expired() || gate.overflowed()) {
          auditDenied("loading_gate_abnormal", binding, session, packet);
          return false;
        }
        if (gate.isOpen() && !isAllowedDuringLoading(op)) {
          auditDenied("loading_gate_open", binding, session, packet);
          return false;
        }
      }
      if (!binding.policy().allows(session)) {
        auditDenied("scene_policy_denied", binding, session, packet);
        return false;
      }
      return true;
    }

    private void auditDenied(String reason, Binding binding, Session session, Packet packet) {
      long hits = deniedHits.incrementAndGet();
      LOG.warn(
          "[RequestGroup] blocked compat packet reason={} domain={} policy={} op={} session={} village={} hits={}",
          reason,
          binding.domain(),
          binding.policy(),
          packet.opcodeHex(),
          session.id(),
          session.villageEntry(),
          hits);
    }

    private boolean executeIsolated(
        Binding binding, GameContext context, Session session, Packet packet) {
      try {
        return binding.action().handle(context, session, packet);
      } catch (Exception failure) {
        long hits = executionFailureHits.incrementAndGet();
        LOG.error(
            "[RequestGroup] isolated handler failure domain={} op={} session={} failureType={} hits={}",
            binding.domain(),
            packet.opcodeHex(),
            session.id(),
            failure.getClass().getSimpleName(),
            hits);
        return false;
      }
    }

    private static boolean isSoloEnabled(GameContext context) {
      var db = context.database();
      if (db == null) {
        return false;
      }
      var soloBalance = db.solo();
      return soloBalance != null && soloBalance.enabled();
    }

    private static boolean isPreCharacterAllowed(String domain, int opcode) {
      return opcode == OP_ACCOUNT_OPTION_QUERY && "gateway.settings".equals(domain);
    }

    private static boolean isAllowedDuringLoading(int opcode) {
      return SceneTransitionGate.isLoadingAllowedOpcode(opcode);
    }
  }
}

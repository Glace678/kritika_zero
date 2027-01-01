// 【模块职责】16 位游戏上行分派表：启动时拒绝冲突，运行时按编号直接查目标。
// 【上游入口与下游输出】游戏入口先校验会话 → 按开关选定一条处理路径；未知和受限编号明确分开。
// 【线程模型与不变量】仅启动阶段写入。结果表不可变、处理器无会话状态，查询无装箱和临时分配。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增功能必须指定作用域和前置步骤；运行 ZenithDispatchRegression 枚举每个模式和编号。
package org.jfzr.gateway;

import java.util.Objects;
import java.util.function.IntPredicate;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class UnifiedOpcodeDispatcher<T> {
  public enum Scope { ALL, VANILLA, SOLO, ENDGAME }
  public enum Preparation { IMMEDIATE, POSITION, SESSION, ISOLATED, UNREGISTERED }

  @FunctionalInterface
  public interface Action<T> {
    void run(T host, Session session, Packet packet) throws Exception;
  }

  public record Target<T>(
      String name,
      Preparation preparation,
      Action<T> action,
      boolean requiresCharacter,
      boolean allowDuringLoading,
      SceneOwnership.ScenePolicy scenePolicy) {
    public Target(String name, Preparation preparation, Action<T> action) {
      this(name, preparation, action, true, false);
    }

    public Target(
        String name, Preparation preparation, Action<T> action, boolean requiresCharacter) {
      this(name, preparation, action, requiresCharacter, false);
    }

    public Target(
        String name,
        Preparation preparation,
        Action<T> action,
        boolean requiresCharacter,
        boolean allowDuringLoading) {
      this(
          name,
          preparation,
          action,
          requiresCharacter,
          allowDuringLoading,
          resolveTargetPolicy(name, preparation, requiresCharacter, allowDuringLoading, null));
    }

    public Target {
      if (name == null || name.isBlank()) {
        throw new IllegalArgumentException("missing owner");
      }
      Objects.requireNonNull(preparation);
      if ((preparation == Preparation.ISOLATED) != (action == null)) {
        throw new IllegalArgumentException("isolated targets must have no executable behavior");
      }
      scenePolicy =
          resolveTargetPolicy(name, preparation, requiresCharacter, allowDuringLoading, scenePolicy);
    }

    private static SceneOwnership.ScenePolicy resolveTargetPolicy(
        String name,
        Preparation preparation,
        boolean requiresCharacter,
        boolean allowDuringLoading,
        SceneOwnership.ScenePolicy explicitPolicy) {
      if (preparation == Preparation.ISOLATED || preparation == Preparation.UNREGISTERED) {
        return SceneOwnership.ScenePolicy.DENY_ALL;
      }
      if (explicitPolicy != null) {
        return explicitPolicy;
      }
      return SceneOwnership.defaultPolicyForDomain(name, requiresCharacter, allowDuringLoading);
    }

    Target<T> withGate(boolean required, boolean allowLoading) {
      if (this.requiresCharacter == required && this.allowDuringLoading == allowLoading) {
        return this;
      }
      SceneOwnership.ScenePolicy nextPolicy = this.scenePolicy;
      if (this.preparation == Preparation.ISOLATED
          || this.preparation == Preparation.UNREGISTERED) {
        nextPolicy = SceneOwnership.ScenePolicy.DENY_ALL;
      } else if (this.scenePolicy
          == SceneOwnership.defaultPolicyForDomain(
              this.name, this.requiresCharacter, this.allowDuringLoading)) {
        nextPolicy = SceneOwnership.defaultPolicyForDomain(this.name, required, allowLoading);
      }
      return new Target<>(name, preparation, action, required, allowLoading, nextPolicy);
    }

    Target<T> withGate(int opcode, boolean required, boolean allowLoading) {
      SceneOwnership.ScenePolicy nextPolicy = this.scenePolicy;
      if (this.preparation == Preparation.ISOLATED
          || this.preparation == Preparation.UNREGISTERED) {
        nextPolicy = SceneOwnership.ScenePolicy.DENY_ALL;
      } else if (this.scenePolicy
          == SceneOwnership.defaultPolicyForDomain(
              this.name, this.requiresCharacter, this.allowDuringLoading)) {
        nextPolicy = SceneOwnership.defaultPolicyForOpcode(opcode, this.name, required, allowLoading);
      }
      if (this.requiresCharacter == required
          && this.allowDuringLoading == allowLoading
          && this.scenePolicy == nextPolicy) {
        return this;
      }
      return new Target<>(name, preparation, action, required, allowLoading, nextPolicy);
    }
  }

  private record Slot<T>(Target<T> vanilla, Target<T> solo, Target<T> endgame) {
    Target<T> select(boolean isSolo, boolean expansion) {
      if (!isSolo) {
        return vanilla;
      }
      if (expansion) {
        return endgame;
      }
      return solo;
    }
  }

  private final Slot<T>[] slots;

  private UnifiedOpcodeDispatcher(Slot<T>[] slots) {
    this.slots = slots;
  }

  public Target<T> resolve(int opcode, boolean solo, boolean expansion) {
    if (opcode < 0 || opcode >= slots.length) {
      return null;
    }
    return slots[opcode].select(solo, expansion);
  }

  public static final class Builder<T> {
    private static final int SPACE = 1 << 16;
    private final IntPredicate isolation;
    private final Target<T>[] vanilla = table();
    private final Target<T>[] solo = table();
    private final Target<T>[] endgame = table();

    public Builder(IntPredicate isolation) {
      this.isolation = Objects.requireNonNull(isolation);
    }

    @SuppressWarnings("unchecked")
    private static <T> Target<T>[] table() {
      return (Target<T>[]) new Target<?>[SPACE];
    }

    public void register(Scope scope, String name, Preparation prepare, Action<T> action, int... ops) {
      Objects.requireNonNull(scope);
      Target<T> value = new Target<>(name, prepare, Objects.requireNonNull(action));
      bindAll(scope, value, ops);
    }

    public void register(
        Scope scope,
        String name,
        Preparation prepare,
        Action<T> action,
        SceneOwnership.ScenePolicy scenePolicy,
        int... ops) {
      Objects.requireNonNull(scope);
      Objects.requireNonNull(scenePolicy);
      Target<T> value =
          new Target<>(name, prepare, Objects.requireNonNull(action), true, false, scenePolicy);
      bindAll(scope, value, ops);
    }

    private void bindAll(Scope scope, Target<T> value, int... ops) {
      for (int op : ops) {
        if (op < 0 || op >= SPACE || isolation.test(op)) {
          throw new IllegalArgumentException("invalid or isolated opcode: " + op);
        }
        bind(scope, op, value);
      }
    }

    private void bind(Scope scope, int op, Target<T> value) {
      boolean standard = scope == Scope.ALL || scope == Scope.VANILLA;
      boolean local = scope == Scope.ALL || scope == Scope.SOLO;
      boolean late = local || scope == Scope.ENDGAME;
      if ((standard && vanilla[op] != null) || (local && solo[op] != null)
          || (late && endgame[op] != null)) {
        throw new IllegalStateException("duplicate owner " + op + ": " + value.name());
      }
      if (standard) {
        vanilla[op] = value;
      }
      if (local) {
        solo[op] = value;
      }
      if (late) {
        endgame[op] = value;
      }
    }

    public void game(String name, Action<T> action, int... ops) {
      register(Scope.ALL, name, Preparation.SESSION, action, ops);
    }

    public void positioned(String name, Action<T> action, int... ops) {
      register(Scope.ALL, name, Preparation.POSITION, action, ops);
    }

    public UnifiedOpcodeDispatcher<T> freeze(IntPredicate binary, Target<T> wire, Target<T> unknown) {
      return freeze(binary, op -> false, op -> false, wire, unknown);
    }

    public UnifiedOpcodeDispatcher<T> freeze(
        IntPredicate binary, IntPredicate preCharacterAllowed, Target<T> wire, Target<T> unknown) {
      return freeze(binary, preCharacterAllowed, op -> false, wire, unknown);
    }

    @SuppressWarnings("unchecked")
    public UnifiedOpcodeDispatcher<T> freeze(
        IntPredicate binary,
        IntPredicate preCharacterAllowed,
        IntPredicate loadingAllowed,
        Target<T> wire,
        Target<T> unknown) {
      Objects.requireNonNull(binary);
      Objects.requireNonNull(preCharacterAllowed);
      Objects.requireNonNull(loadingAllowed);
      Objects.requireNonNull(wire);
      Objects.requireNonNull(unknown);
      var isolated = new Target<T>("isolated", Preparation.ISOLATED, null);
      var wireGated = wire.withGate(true, false);
      var unknownGated = unknown.withGate(true, false);
      Slot<T> quarantine = new Slot<>(isolated, isolated, isolated);
      Slot<T> vacant = new Slot<>(unknownGated, unknownGated, unknownGated);
      Slot<T> schema = new Slot<>(wireGated, wireGated, wireGated);
      Slot<T>[] frozen = (Slot<T>[]) new Slot<?>[SPACE];
      for (int op = 0; op < SPACE; op++) {
        if (isolation.test(op)) {
          frozen[op] = quarantine;
          continue;
        }
        Slot<T> fallback = binary.test(op) ? schema : vacant;
        boolean requiresCharacter = !preCharacterAllowed.test(op);
        boolean allowDuringLoading = loadingAllowed.test(op);
        frozen[op] = finalizeSlot(op, fallback, vacant, requiresCharacter, allowDuringLoading);
      }
      return new UnifiedOpcodeDispatcher<>(frozen);
    }

    private Slot<T> finalizeSlot(
        int op,
        Slot<T> fallback,
        Slot<T> vacant,
        boolean requiresCharacter,
        boolean allowDuringLoading) {
      boolean scoped = vanilla[op] != null || solo[op] != null || endgame[op] != null;
      if (!scoped && requiresCharacter && !allowDuringLoading) {
        Target<T> defaultTarget = fallback.vanilla();
        if (defaultTarget.preparation() == Preparation.UNREGISTERED
            || defaultTarget.scenePolicy()
                == SceneOwnership.defaultPolicyForOpcode(
                    op, defaultTarget.name(), true, false)) {
          return fallback;
        }
      }
      Slot<T> emptySlot = scoped ? vacant : fallback;
      return new Slot<>(
          applyGate(
              op,
              Objects.requireNonNullElse(vanilla[op], emptySlot.vanilla()),
              requiresCharacter,
              allowDuringLoading),
          applyGate(
              op,
              Objects.requireNonNullElse(solo[op], emptySlot.solo()),
              requiresCharacter,
              allowDuringLoading),
          applyGate(
              op,
              Objects.requireNonNullElse(endgame[op], emptySlot.endgame()),
              requiresCharacter,
              allowDuringLoading));
    }

    private Target<T> applyGate(
        int op, Target<T> target, boolean requiresCharacter, boolean allowDuringLoading) {
      if (target.preparation() == Preparation.ISOLATED) {
        return target.withGate(true, false);
      }
      return target.withGate(op, requiresCharacter, allowDuringLoading);
    }
  }
}

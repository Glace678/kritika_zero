// 【模块职责】验证 UnifiedOpcodeDispatcher 对 UNREGISTERED 门控锁定与显式 ScenePolicy 保留的不变量。
// 【上游入口与下游输出】直接构造 UnifiedOpcodeDispatcher.Builder 与 Target；校验冻结后门控标志与策略解析结果。
// 【线程模型与不变量】单线程纯内存测试，不依赖数据库、网络或文件系统状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 UnifiedOpcodeDispatcher.Target 或 Builder.applyGate 后运行本测试与 L047SceneSmugglingMatrixTest。
package org.jfzr.gateway;

import org.jfzr.gateway.SceneOwnership.ScenePolicy;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Action;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Builder;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;

public final class UnifiedOpcodeDispatcherGatePolicyTest {
  private static final Action<Object> NOOP = (host, session, packet) -> {};
  private static int checks;

  private UnifiedOpcodeDispatcherGatePolicyTest() {}

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) {
    testUnregisteredAndCrossModeFallbackLockGate();
    testExplicitScenePolicySurvivesFreeze();
    testDefaultDerivedPolicyRecomputesOnFreeze();
    testSixArgTargetCompatibilityAndBlockedPreparations();
    System.out.println("UnifiedOpcodeDispatcherGatePolicyTest OK checks=" + checks);
  }

  private static void testUnregisteredAndCrossModeFallbackLockGate() {
    int soloOnlyOp = 0x2001;
    int completelyUnregisteredOp = 0x2002;
    int isolatedOp = 0x2003;

    var builder = new Builder<Object>(op -> op == isolatedOp);
    builder.register(Scope.SOLO, "gateway.settings", Preparation.SESSION, NOOP, soloOnlyOp);

    var wire = new Target<Object>("binary", Preparation.SESSION, NOOP);
    var unknown = new Target<Object>("unregistered", Preparation.UNREGISTERED, NOOP, false, true);

    var dispatcher =
        builder.freeze(
            op -> false,
            op -> op == soloOnlyOp || op == completelyUnregisteredOp || op == isolatedOp,
            op -> op == soloOnlyOp || op == completelyUnregisteredOp || op == isolatedOp,
            wire,
            unknown);

    Target<Object> vanillaFallback = dispatcher.resolve(soloOnlyOp, false, false);
    assertLockedDenied(vanillaFallback, Preparation.UNREGISTERED, "SOLO->vanilla fallback");

    Target<Object> soloRegistered = dispatcher.resolve(soloOnlyOp, true, false);
    check(soloRegistered.preparation() == Preparation.SESSION, "SOLO slot must stay SESSION");
    check(!soloRegistered.requiresCharacter(), "SOLO slot should inherit preCharacterAllowed");
    check(soloRegistered.allowDuringLoading(), "SOLO slot should inherit loadingAllowed");

    Target<Object> unregisteredVanilla = dispatcher.resolve(completelyUnregisteredOp, false, false);
    Target<Object> unregisteredSolo = dispatcher.resolve(completelyUnregisteredOp, true, false);
    Target<Object> unregisteredEndgame = dispatcher.resolve(completelyUnregisteredOp, true, true);
    assertLockedDenied(unregisteredVanilla, Preparation.UNREGISTERED, "unregistered vanilla");
    assertLockedDenied(unregisteredSolo, Preparation.UNREGISTERED, "unregistered solo");
    assertLockedDenied(unregisteredEndgame, Preparation.UNREGISTERED, "unregistered endgame");

    Target<Object> isolated = dispatcher.resolve(isolatedOp, false, false);
    assertLockedDenied(isolated, Preparation.ISOLATED, "isolated");
  }

  private static void testExplicitScenePolicySurvivesFreeze() {
    int settingsOp = 0x80EA;
    var builder = new Builder<Object>(op -> false);
    builder.register(
        Scope.ALL,
        "gateway.settings",
        Preparation.SESSION,
        NOOP,
        ScenePolicy.IN_GAME_ANY,
        settingsOp);

    var wire = new Target<Object>("binary", Preparation.SESSION, NOOP);
    var unknown = new Target<Object>("unregistered", Preparation.UNREGISTERED, NOOP);

    var dispatcher =
        builder.freeze(
            op -> false,
            op -> op == settingsOp,
            op -> op == settingsOp,
            wire,
            unknown);

    Target<Object> resolved = dispatcher.resolve(settingsOp, false, false);
    check(!resolved.requiresCharacter(), "preCharacterAllowed should set requiresCharacter=false");
    check(resolved.allowDuringLoading(), "loadingAllowed should set allowDuringLoading=true");
    check(
        resolved.scenePolicy() == ScenePolicy.IN_GAME_ANY,
        "explicit IN_GAME_ANY must not be overwritten, got " + resolved.scenePolicy());
    check(resolved.explicitScenePolicy(), "explicitScenePolicy flag must remain true after freeze");
  }

  private static void testDefaultDerivedPolicyRecomputesOnFreeze() {
    int settingsOp = 0x80EB;
    int stageLoadOp = 0x80EC;
    var builder = new Builder<Object>(op -> false);
    builder.register(Scope.ALL, "gateway.settings", Preparation.SESSION, NOOP, settingsOp);
    builder.register(Scope.ALL, "stage.load", Preparation.SESSION, NOOP, stageLoadOp);

    var wire = new Target<Object>("binary", Preparation.SESSION, NOOP);
    var unknown = new Target<Object>("unregistered", Preparation.UNREGISTERED, NOOP);

    var dispatcher =
        builder.freeze(
            op -> false,
            op -> op == settingsOp,
            op -> op == stageLoadOp,
            wire,
            unknown);

    Target<Object> settings = dispatcher.resolve(settingsOp, false, false);
    check(!settings.explicitScenePolicy(), "default settings target must have explicitScenePolicy=false");
    check(
        settings.scenePolicy() == ScenePolicy.ANY_AUTHENTICATED,
        "default gateway.settings with requiresCharacter=false must derive ANY_AUTHENTICATED, got "
            + settings.scenePolicy());

    Target<Object> stageLoad = dispatcher.resolve(stageLoadOp, false, false);
    check(!stageLoad.explicitScenePolicy(), "default stage.load target must have explicitScenePolicy=false");
    check(
        stageLoad.scenePolicy() == ScenePolicy.LOADING_ALLOWED,
        "default stage.load with allowDuringLoading=true must derive LOADING_ALLOWED, got "
            + stageLoad.scenePolicy());
  }

  private static void testSixArgTargetCompatibilityAndBlockedPreparations() {
    var explicitSixArg =
        new Target<Object>(
            "gateway.settings", Preparation.SESSION, NOOP, true, false, ScenePolicy.IN_GAME_ANY);
    check(explicitSixArg.explicitScenePolicy(), "6-arg non-null policy must set explicitScenePolicy=true");
    Target<Object> gatedExplicit = explicitSixArg.withGate(false, true);
    check(
        gatedExplicit.scenePolicy() == ScenePolicy.IN_GAME_ANY,
        "6-arg explicit policy must survive withGate");
    check(gatedExplicit.explicitScenePolicy(), "6-arg explicit flag must propagate through withGate");

    var nullPolicySixArg =
        new Target<Object>("gateway.settings", Preparation.SESSION, NOOP, true, false, null);
    check(!nullPolicySixArg.explicitScenePolicy(), "6-arg null policy must set explicitScenePolicy=false");
    check(
        nullPolicySixArg.scenePolicy() == ScenePolicy.IN_GAME_ANY,
        "6-arg null policy must resolve default IN_GAME_ANY");
    Target<Object> gatedDefault = nullPolicySixArg.withGate(false, false);
    check(
        gatedDefault.scenePolicy() == ScenePolicy.ANY_AUTHENTICATED,
        "6-arg null policy must recompute default policy on withGate");

    var unregistered =
        new Target<Object>(
            "unregistered", Preparation.UNREGISTERED, NOOP, true, false, ScenePolicy.IN_GAME_ANY);
    check(unregistered.scenePolicy() == ScenePolicy.DENY_ALL, "UNREGISTERED must force DENY_ALL");
    check(
        unregistered.withGate(false, true).scenePolicy() == ScenePolicy.DENY_ALL,
        "UNREGISTERED must stay DENY_ALL after withGate");

    var isolated =
        new Target<Object>(
            "isolated", Preparation.ISOLATED, null, true, false, ScenePolicy.ANY_AUTHENTICATED);
    check(isolated.scenePolicy() == ScenePolicy.DENY_ALL, "ISOLATED must force DENY_ALL");
    check(
        isolated.withGate(false, true).scenePolicy() == ScenePolicy.DENY_ALL,
        "ISOLATED must stay DENY_ALL after withGate");
  }

  private static void assertLockedDenied(
      Target<Object> target, Preparation expectedPreparation, String label) {
    check(target != null, label + " target must not be null");
    check(
        target.preparation() == expectedPreparation,
        label + " expected " + expectedPreparation + " got " + target.preparation());
    check(target.requiresCharacter(), label + " must lock requiresCharacter=true");
    check(!target.allowDuringLoading(), label + " must lock allowDuringLoading=false");
    check(
        target.scenePolicy() == ScenePolicy.DENY_ALL,
        label + " must lock scenePolicy=DENY_ALL, got " + target.scenePolicy());
  }
}

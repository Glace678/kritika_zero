// 【模块职责】只读探查 L001 五条安全遥测与三条 DevEnvSystem 红线在红线表及三重门控中的放行契约。
// 【上游入口与下游输出】供上线前自检与 L001WiringGateContractTest 调用，只读查询 P12WaveRouter、OpcodeCatalog 与 SecurityTelemetryOpcodes。
// 【线程模型与不变量】纯只读无状态校验，不修改任何全局单例或 SQLite；严禁放行 DevEnvSystem(0x0019/0x764E/0xA528)。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整门控断言或协议矩阵后运行 python3 server-source/build.py 与 L001WiringGateContractTest。

package org.jfzr.expansion.l001;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.IntPredicate;
import org.jfzr.feature.P12WaveRouter;

/**
 * Read-only contract verifier for L001 {@code SecuritySystem} lifecycle gate wiring and {@code
 * DevEnvSystem} redline isolation. Performs zero mutation on global singletons or SQLite state.
 */
public final class L001WiringContractVerifier {
  private static final String OPCODE_CATALOG_CLASS = "org.jfzr.handler.OpcodeCatalog";
  private static final int EXPECTED_SECURITY_OPCODE_COUNT = 5;
  private static final int[] DEV_ENV_OPCODES = {0x0019, 0x764E, 0xA528};

  private L001WiringContractVerifier() {}

  public enum VerificationMode {
    /** Verifies L001 exclusive whitelist & DevEnvSystem isolation before mainline wiring. */
    PRE_WIRING,
    /** Verifies all 5 SecuritySystem opcodes pass triple gates & exit redline after wiring. */
    POST_WIRING
  }

  /** Read-only probe facade for redline, triple lifecycle gates, and L001 telemetry whitelist. */
  public record GateProbe(
      IntPredicate redlinePredicate,
      IntPredicate beforeSecondPasswordGate,
      IntPredicate preCharacterGate,
      IntPredicate duringLoadingGate,
      IntPredicate telemetryWhitelist) {

    public GateProbe {
      Objects.requireNonNull(redlinePredicate, "redlinePredicate");
      Objects.requireNonNull(beforeSecondPasswordGate, "beforeSecondPasswordGate");
      Objects.requireNonNull(preCharacterGate, "preCharacterGate");
      Objects.requireNonNull(duringLoadingGate, "duringLoadingGate");
      Objects.requireNonNull(telemetryWhitelist, "telemetryWhitelist");
    }

    /** Builds a read-only probe bound to live JVM classes without mutating any state. */
    public static GateProbe liveJvm() {
      Method beforeSecondPwd = resolveCatalogGate("isAllowedBeforeSecondPassword");
      Method preCharacter = resolveCatalogGate("isPreCharacterAllowed");
      Method duringLoading = resolveCatalogGate("isAllowedDuringLoading");
      return new GateProbe(
          P12WaveRouter::isRedlineOpcode,
          op -> invokeCatalogGate(beforeSecondPwd, op),
          op -> invokeCatalogGate(preCharacter, op),
          op -> invokeCatalogGate(duringLoading, op),
          SecurityTelemetryOpcodes::supports);
    }
  }

  /** Per-opcode gate and redline status row captured by {@link WiringAuditReport}. */
  public record OpcodeGateStatus(
      int opcode,
      String opcodeHex,
      String protocolName,
      boolean securityTelemetry,
      boolean telemetrySupported,
      boolean redlineIsolated,
      boolean allowedBeforeSecondPassword,
      boolean allowedPreCharacter,
      boolean allowedDuringLoading) {

    public boolean passesAllThreeGates() {
      return allowedBeforeSecondPassword && allowedPreCharacter && allowedDuringLoading;
    }

    public boolean blockedByAllThreeGates() {
      return !allowedBeforeSecondPassword && !allowedPreCharacter && !allowedDuringLoading;
    }
  }

  /** Structured immutable report for L001 wiring contract verification. */
  public record WiringAuditReport(
      VerificationMode mode,
      boolean passed,
      List<OpcodeGateStatus> securityMatrix,
      List<OpcodeGateStatus> devEnvMatrix,
      List<String> violations) {

    public WiringAuditReport {
      Objects.requireNonNull(mode, "mode");
      securityMatrix = List.copyOf(Objects.requireNonNull(securityMatrix, "securityMatrix"));
      devEnvMatrix = List.copyOf(Objects.requireNonNull(devEnvMatrix, "devEnvMatrix"));
      violations = List.copyOf(Objects.requireNonNull(violations, "violations"));
    }

    public boolean allSecurityPassTripleGate() {
      for (OpcodeGateStatus row : securityMatrix) {
        if (!row.passesAllThreeGates() || row.redlineIsolated()) {
          return false;
        }
      }
      return securityMatrix.size() == EXPECTED_SECURITY_OPCODE_COUNT;
    }

    public boolean allDevEnvStrictlyBlocked() {
      for (OpcodeGateStatus row : devEnvMatrix) {
        if (row.telemetrySupported() || !row.redlineIsolated() || !row.blockedByAllThreeGates()) {
          return false;
        }
      }
      return devEnvMatrix.size() == DEV_ENV_OPCODES.length;
    }

    public void requirePassed() {
      if (!passed) {
        throw new IllegalStateException(
            "L001 wiring contract failed (" + mode + "): " + String.join("; ", violations));
      }
    }
  }

  /** Returns a defensive copy of the 3 strictly-blocked DevEnvSystem opcodes. */
  public static int[] devEnvOpcodes() {
    return DEV_ENV_OPCODES.clone();
  }

  public static WiringAuditReport verifyPreWiring() {
    return verify(VerificationMode.PRE_WIRING, GateProbe.liveJvm());
  }

  public static WiringAuditReport verifyPostWiring() {
    return verify(VerificationMode.POST_WIRING, GateProbe.liveJvm());
  }

  public static WiringAuditReport verify(VerificationMode mode) {
    return verify(mode, GateProbe.liveJvm());
  }

  public static WiringAuditReport verify(VerificationMode mode, GateProbe probe) {
    Objects.requireNonNull(mode, "mode");
    Objects.requireNonNull(probe, "probe");

    int[] securityOpcodes = SecurityTelemetryOpcodes.allOpcodes();
    List<OpcodeGateStatus> securityMatrix = new ArrayList<>(securityOpcodes.length);
    List<OpcodeGateStatus> devEnvMatrix = new ArrayList<>(DEV_ENV_OPCODES.length);
    List<String> violations = new ArrayList<>();

    if (securityOpcodes.length != EXPECTED_SECURITY_OPCODE_COUNT) {
      violations.add(
          "expected "
              + EXPECTED_SECURITY_OPCODE_COUNT
              + " SecuritySystem opcodes but found "
              + securityOpcodes.length);
    }

    for (int opcode : securityOpcodes) {
      OpcodeGateStatus row = probeOpcode(opcode, true, probe);
      securityMatrix.add(row);
      validateSecurityOpcode(mode, row, violations);
    }
    for (int opcode : DEV_ENV_OPCODES) {
      OpcodeGateStatus row = probeOpcode(opcode, false, probe);
      devEnvMatrix.add(row);
      validateDevEnvOpcode(row, violations);
    }

    return new WiringAuditReport(mode, violations.isEmpty(), securityMatrix, devEnvMatrix, violations);
  }

  private static OpcodeGateStatus probeOpcode(int opcode, boolean securityTelemetry, GateProbe probe) {
    String name = securityTelemetry ? SecurityTelemetryOpcodes.nameOf(opcode) : devEnvNameOf(opcode);
    return new OpcodeGateStatus(
        opcode,
        formatHex(opcode),
        name,
        securityTelemetry,
        probe.telemetryWhitelist().test(opcode),
        probe.redlinePredicate().test(opcode),
        probe.beforeSecondPasswordGate().test(opcode),
        probe.preCharacterGate().test(opcode),
        probe.duringLoadingGate().test(opcode));
  }

  private static void validateSecurityOpcode(
      VerificationMode mode, OpcodeGateStatus row, List<String> violations) {
    if (!row.telemetrySupported()) {
      violations.add(row.opcodeHex() + " missing from SecurityTelemetryOpcodes.supports");
    }
    if (mode != VerificationMode.POST_WIRING) {
      return;
    }
    if (row.redlineIsolated()) {
      violations.add(row.opcodeHex() + " still isolated in P12WaveRouter.REDLINE_LIST");
    }
    if (!row.allowedBeforeSecondPassword()) {
      violations.add(row.opcodeHex() + " blocked by OpcodeCatalog.isAllowedBeforeSecondPassword");
    }
    if (!row.allowedPreCharacter()) {
      violations.add(row.opcodeHex() + " blocked by OpcodeCatalog.isPreCharacterAllowed");
    }
    if (!row.allowedDuringLoading()) {
      violations.add(row.opcodeHex() + " blocked by OpcodeCatalog.isAllowedDuringLoading");
    }
  }

  private static void validateDevEnvOpcode(OpcodeGateStatus row, List<String> violations) {
    if (row.telemetrySupported()) {
      violations.add("DevEnvSystem " + row.opcodeHex() + " leaked into SecurityTelemetryOpcodes");
    }
    if (!row.redlineIsolated()) {
      violations.add("DevEnvSystem " + row.opcodeHex() + " missing from P12WaveRouter.REDLINE_LIST");
    }
    if (row.allowedBeforeSecondPassword()) {
      violations.add(
          "DevEnvSystem " + row.opcodeHex() + " allowed by isAllowedBeforeSecondPassword");
    }
    if (row.allowedPreCharacter()) {
      violations.add("DevEnvSystem " + row.opcodeHex() + " allowed by isPreCharacterAllowed");
    }
    if (row.allowedDuringLoading()) {
      violations.add("DevEnvSystem " + row.opcodeHex() + " allowed by isAllowedDuringLoading");
    }
  }

  private static Method resolveCatalogGate(String methodName) {
    try {
      Class<?> catalogClass = Class.forName(OPCODE_CATALOG_CLASS);
      Method method = catalogClass.getDeclaredMethod(methodName, int.class);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException(
          "Failed to resolve read-only gate " + OPCODE_CATALOG_CLASS + "#" + methodName, failure);
    }
  }

  private static boolean invokeCatalogGate(Method method, int opcode) {
    try {
      Object result = method.invoke(null, opcode);
      return Boolean.TRUE.equals(result);
    } catch (IllegalAccessException | InvocationTargetException failure) {
      throw new IllegalStateException(
          "Failed to invoke read-only gate " + method.getName() + " for " + formatHex(opcode),
          failure);
    }
  }

  private static String devEnvNameOf(int opcode) {
    return switch (opcode) {
      case 0x0019 -> "DevEnvSystem_0x0019";
      case 0x764E -> "DevEnvSystem_0x764E";
      case 0xA528 -> "DevEnvSystem_0xA528";
      default -> "DevEnvSystem_UNKNOWN";
    };
  }

  private static String formatHex(int opcode) {
    return String.format(Locale.ROOT, "0x%04X", opcode & 0xFFFF);
  }
}

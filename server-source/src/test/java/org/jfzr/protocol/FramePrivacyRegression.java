/* 【模块职责】验证 FramePrivacy 敏感操作码脱敏判定及 preview 空值/截断行为回归测试。
 * 【上游入口与下游输出】独立运行无资产协议测试，直接调用 FramePrivacy.sensitive 与 FramePrivacy.preview。
 * 【线程模型与不变量】单线程纯内存测试；修改 jfzr.diagnostics.frames 后必须在 finally 恢复原值，避免污染同 JVM 测试。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 FramePrivacy 后同步运行本测试与 Phase4TransportRegression。
 */

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.jfzr.util.Hex;

public final class FramePrivacyRegression {
  private static final String DIAGNOSTICS_PROP = "jfzr.diagnostics.frames";
  private static final int NON_SENSITIVE_OPCODE = 0x1234;

  private static final int[] ALL_SENSITIVE_OPCODES = {
    // 原有 11 个敏感操作码
    0x712B, 0x57B6, 0x706C, 0xB685, 0x80EA, 0xF969, 0x0867, 0x9CCC, 0xCB66, 0x3096, 0x28F6,
    // 二级密码操作码（创建/修改/校验/删除）
    0x22E7, 0x85BE, 0x9E2C, 0xD30B,
    // 邮件操作码（MailSend / MailList S2C / MailList C2S）
    0x59D4, 0x95D3, 0xF150,
    // 验证码签发与校验（IssueCaptcha / ValidateCaptcha C2S & S2C）
    0x8A67, 0xABA7, 0xAA4C,
    // 安全键盘请求与种子（RequestCreateSecurityKeyboard S2C & C2S）
    0x12FF, 0x841D,
    // OTP 登录与 WhoAreYou 握手密钥
    0xADFC, 0x945D,
    // 二级密码重置与取消（RequestResetSecondPassword / DeleteSecondPasswordByReset）
    0x6995, 0x3B22,
    // 邮件发送回执（MailSend S2C）
    0xE628
  };

  private FramePrivacyRegression() {}

  public static void main(String[] args) {
    verifySensitiveOpcodes();
    verifyNonSensitiveWhenEnabled();
    verifyNonSensitiveWhenDisabled();
    System.out.println("frame_privacy_regression: all checks passed");
  }

  private static void verifySensitiveOpcodes() {
    assertEquals(28, ALL_SENSITIVE_OPCODES.length, "敏感操作码总数应为 28");
    byte[] secretPayload = "SecondPwd#2026-SecretMail".getBytes(StandardCharsets.UTF_8);

    withDiagnosticsFrames(
        "true",
        () -> {
          for (int op : ALL_SENSITIVE_OPCODES) {
            assertTrue(FramePrivacy.sensitive(op), "敏感操作码应返回 true: " + hexOp(op));
            assertEquals(
                "[redacted]",
                FramePrivacy.preview(op, secretPayload),
                "开启诊断时敏感明文应脱敏: " + hexOp(op));
            assertEquals(
                "[redacted]",
                FramePrivacy.preview(op, new byte[0]),
                "开启诊断时敏感空数组负载应脱敏: " + hexOp(op));
            assertEquals(
                "[redacted]",
                FramePrivacy.preview(op, null),
                "开启诊断时敏感 null 负载应脱敏: " + hexOp(op));
          }
        });

    withDiagnosticsFrames(
        "false",
        () -> {
          for (int op : ALL_SENSITIVE_OPCODES) {
            assertEquals(
                "[redacted]",
                FramePrivacy.preview(op, secretPayload),
                "关闭诊断时敏感明文仍应返回 [redacted]: " + hexOp(op));
            assertEquals(
                "[redacted]",
                FramePrivacy.preview(op, new byte[0]),
                "关闭诊断时敏感空数组负载仍应返回 [redacted]: " + hexOp(op));
            assertEquals(
                "[redacted]",
                FramePrivacy.preview(op, null),
                "关闭诊断时敏感 null 负载仍应返回 [redacted]: " + hexOp(op));
          }
        });
  }

  private static void verifyNonSensitiveWhenEnabled() {
    assertTrue(!FramePrivacy.sensitive(NON_SENSITIVE_OPCODE), "非敏感操作码 0x1234 应返回 false");

    withDiagnosticsFrames(
        "true",
        () -> {
          assertEquals("", FramePrivacy.preview(NON_SENSITIVE_OPCODE, null), "null 包体应安全返回空串");
          assertEquals(
              "", FramePrivacy.preview(NON_SENSITIVE_OPCODE, new byte[0]), "空数组包体应安全返回空串");

          byte[] sample = new byte[] {0x01, (byte) 0xAB, (byte) 0xCD, (byte) 0xFF};
          assertEquals(
              "01abcdff",
              FramePrivacy.preview(NON_SENSITIVE_OPCODE, sample),
              "4 字节非敏感载荷应返回完整十六进制串");

          byte[] largePayload = new byte[128];
          for (int i = 0; i < largePayload.length; i++) {
            largePayload[i] = (byte) i;
          }
          String expectedTruncated = Hex.toHex(largePayload, 0, 96);
          String actualTruncated = FramePrivacy.preview(NON_SENSITIVE_OPCODE, largePayload);
          assertEquals(192, actualTruncated.length(), "128 字节载荷应截断至前 96 字节（192 个十六进制字符）");
          assertEquals(expectedTruncated, actualTruncated, "128 字节载荷预览应与前 96 字节十六进制一致");
        });
  }

  private static void verifyNonSensitiveWhenDisabled() {
    withDiagnosticsFrames(
        "false",
        () -> {
          byte[] sample = new byte[] {0x01, (byte) 0xAB, (byte) 0xCD, (byte) 0xFF};
          assertEquals(
              "[disabled]",
              FramePrivacy.preview(NON_SENSITIVE_OPCODE, sample),
              "关闭诊断时非敏感有载荷包体应返回 [disabled]");
          assertEquals(
              "[disabled]",
              FramePrivacy.preview(NON_SENSITIVE_OPCODE, new byte[0]),
              "关闭诊断时非敏感空数组包体应返回 [disabled]");
          assertEquals(
              "[disabled]",
              FramePrivacy.preview(NON_SENSITIVE_OPCODE, null),
              "关闭诊断时非敏感 null 包体应返回 [disabled]");
        });
  }

  private static void withDiagnosticsFrames(String value, Runnable action) {
    String previous = System.getProperty(DIAGNOSTICS_PROP);
    System.setProperty(DIAGNOSTICS_PROP, value);
    try {
      action.run();
    } finally {
      if (previous == null) {
        System.clearProperty(DIAGNOSTICS_PROP);
      } else {
        System.setProperty(DIAGNOSTICS_PROP, previous);
      }
    }
  }

  private static String hexOp(int op) {
    return String.format("0x%04X", op);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!Objects.equals(expected, actual)) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}

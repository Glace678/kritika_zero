/*
 * 【模块职责】在场景载入期间暂存按配置门控的出站包。
 * 【上游入口与下游输出】Session 持有实例；GameHandler 开关窗口，GameContext 的 intercept 决定是否延后发送。
 * 【线程模型与不变量】队列属于当前会话；开关、刷新、丢弃必须保持顺序，不跨角色保留。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改时序后跑 StageRoomIntegrationRegression 与 zenith_native_journey.py 的切区回读。
 */
package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LoadingGate {
  private static final Logger log = LoggerFactory.getLogger(LoadingGate.class);
  public static final LoadingGate.Mode MODE =
      parseMode(System.getProperty("jfzr.loadingGate", "suspend"));
  public static final long TIMEOUT_MS = Long.getLong("jfzr.loadingGateTimeoutMs", 20000L);
  public static final Set<Integer> GATED_OPS =
      parseOps(
          System.getProperty(
              "jfzr.loadingGateOps",
              "0xF704,0x4BE3,0x1A66,0xAB0B,0x221A,0x2465,0x9F65,0x97F7,0xDB4F,0x150D,0x6AAD,0xBB4E"));
  private boolean windowOpen;
  private long openedAt;
  private boolean flushing;
  private String reason = "";
  private final List<int[]> order = new ArrayList<>();
  private final List<byte[]> bodies = new ArrayList<>();
  private final List<Integer> ops = new ArrayList<>();

  public LoadingGate() {}

  private static LoadingGate.Mode parseMode(String modeKey) {
    if (modeKey == null) {
      return LoadingGate.Mode.SUSPEND;
    } else {
      String text = modeKey.trim().toLowerCase(Locale.ROOT);
      switch (text) {
        case "off":
        case "false":
        case "none":
        case "0":
          return LoadingGate.Mode.OFF;
        case "drop":
          return LoadingGate.Mode.DROP;
        default:
          return LoadingGate.Mode.SUSPEND;
      }
    }
  }

  private static Set<Integer> parseOps(String opsKey) {
    if (opsKey == null || opsKey.trim().isEmpty() || "none".equalsIgnoreCase(opsKey.trim())) {
      return Collections.emptySet();
    }
    LinkedHashSet<Integer> members = new LinkedHashSet<>();
    for (String text : opsKey.split("[,;\\s]+")) {
      String currentText = text.trim();
      if (currentText.isEmpty()) {
        continue;
      }
      try {
        members.add(
            currentText.toLowerCase().startsWith("0x")
                ? Integer.parseInt(currentText.substring(2), 16)
                : Integer.parseInt(currentText, 16));
      } catch (NumberFormatException numberFormatException) {
        log.warn(
            "[loading-gate] opcode \u65e0\u6cd5\u89e3\u6790\uff0c\u5df2\u5ffd\u7565: {}", text);
      }
    }

    return members;
  }

  public boolean open(String inputReason) {
    if (MODE == LoadingGate.Mode.OFF) {
      return false;
    } else if (this.isOpen()) {
      log.info(
          "[loading-gate]"
              + " \u00b7\u5df2\u5728\u7a97\u53e3\u5185\uff08{}\uff09\uff0c\u4e0d\u91cd\u7f6e\u8d77\u70b9",
          inputReason);
      return false;
    } else {
      this.windowOpen = true;
      this.openedAt = System.currentTimeMillis();
      this.reason = inputReason;
      log.info(
          "[loading-gate] \u25bc\u8fdb\u5165\u52a0\u8f7d\u7a97\u53e3\uff08{}\uff09\u7b56\u7565={}",
          inputReason,
          MODE);
      return true;
    }
  }

  public int close(Session clientSession, LoadingGate.Sender sender, String closeKey) {
    if (MODE != LoadingGate.Mode.OFF && this.isOpen()) {
      long startMillis = System.currentTimeMillis() - this.openedAt;
      int number = this.bodies.size();
      this.windowOpen = false;
      if (MODE == LoadingGate.Mode.SUSPEND
          && number > 0
          && clientSession != null
          && sender != null) {
        this.flushing = true;

        try {
          for (int index = 0; index < number; index++) {
            int currentNumber = this.ops.get(index);
            byte[] payload = this.bodies.get(index);
            sender.sendRaw(clientSession, currentNumber, payload);
            log.info(
                "[loading-gate] \u2016\u56de\u53d1 0x{} ({}B) \u2014\u2014"
                    + " \u5ba2\u6237\u7aef\u5df2\u5c31\u7eea",
                Integer.toHexString(currentNumber).toUpperCase(),
                payload == null ? 0 : payload.length);
          }
        } finally {
          this.flushing = false;
          this.ops.clear();
          this.bodies.clear();
          this.order.clear();
        }
      }

      this.ops.clear();
      this.bodies.clear();
      this.order.clear();
      log.info(
          "[loading-gate] \u25b2\u79bb\u5f00\u52a0\u8f7d\u7a97\u53e3\uff08{}\uff09\u5386\u65f6={}ms"
              + " {} {} \u5e27",
          new Object[] {
            closeKey,
            startMillis,
            MODE == LoadingGate.Mode.SUSPEND ? "\u8865\u53d1" : "\u4e22\u5f03",
            number
          });
      return MODE == LoadingGate.Mode.SUSPEND ? number : 0;
    } else {
      return 0;
    }
  }

  public void discard(String discardKey) {
    int number = this.bodies.size();
    this.windowOpen = false;
    this.flushing = false;
    this.openedAt = 0L;
    this.reason = "";
    this.ops.clear();
    this.bodies.clear();
    this.order.clear();
    log.info("[loading-gate] Discarded {} old-role packets: {}", number, discardKey);
  }

  public boolean isOpen() {
    if (!this.windowOpen) {
      return false;
    } else if (TIMEOUT_MS > 0L && System.currentTimeMillis() - this.openedAt > TIMEOUT_MS) {
      log.info("[loading-gate] ⚠ 窗口超时（>{}ms）未收到客户端就绪上报，视为结束", TIMEOUT_MS);
      this.discard("load window expired");
      return false;
    } else {
      return true;
    }
  }

  public boolean intercept(int interceptIndex, byte[] payload) {
    if (MODE == LoadingGate.Mode.OFF || GATED_OPS.isEmpty()) {
      return false;
    } else if (this.flushing) {
      return false;
    } else if (!this.isOpen()) {
      return false;
    } else if (!GATED_OPS.contains(interceptIndex)) {
      return false;
    } else if (MODE == LoadingGate.Mode.DROP) {
      log.info(
          "[loading-gate] ✘丢弃 0x{} ({}B) —— 窗口内，本机 Actor/扇区尚未就绪",
          Integer.toHexString(interceptIndex).toUpperCase(),
          payload == null ? 0 : payload.length);
      return true;
    } else {
      this.ops.add(interceptIndex);
      this.bodies.add(payload);
      log.info(
          "[loading-gate] \u2016\u6302\u8d77 0x{} ({}B) \u961f\u5217={}",
          new Object[] {
            Integer.toHexString(interceptIndex).toUpperCase(),
            payload == null ? 0 : payload.length,
            this.bodies.size()
          });
      return true;
    }
  }

  public static enum Mode {
    OFF,
    DROP,
    SUSPEND;

    private Mode() {}
  }

  public interface Sender {
    void sendRaw(Session clientSession, int sendRawIndex, byte[] payload);
  }
}

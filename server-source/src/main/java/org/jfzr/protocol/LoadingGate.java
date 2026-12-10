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
  public static final LoadingGate.Mode MODE = parseMode(System.getProperty("jfzr.loadingGate", "suspend"));
  public static final long TIMEOUT_MS = Long.getLong("jfzr.loadingGateTimeoutMs", 20000L);
  public static final Set<Integer> GATED_OPS = parseOps(
    System.getProperty("jfzr.loadingGateOps", "0xF704,0x4BE3,0x1A66,0xAB0B,0x221A,0x2465,0x9F65,0x97F7,0xDB4F,0x150D,0x6AAD,0xBB4E")
  );
  private boolean windowOpen;
  private long openedAt;
  private boolean flushing;
  private String reason = "";
  private final List<int[]> order = new ArrayList<>();
  private final List<byte[]> bodies = new ArrayList<>();
  private final List<Integer> ops = new ArrayList<>();

  public LoadingGate() {
  }

  private static LoadingGate.Mode parseMode(String var0) {
    if (var0 == null) {
      return LoadingGate.Mode.SUSPEND;
    } else {
      String var1 = var0.trim().toLowerCase(Locale.ROOT);
      switch (var1) {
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

  private static Set<Integer> parseOps(String var0) {
    LinkedHashSet var1 = new LinkedHashSet();
    if (var0 != null && !var0.trim().isEmpty() && !"none".equalsIgnoreCase(var0.trim())) {
      for (String var5 : var0.split("[,;\\s]+")) {
        String var6 = var5.trim();
        if (!var6.isEmpty()) {
          try {
            var1.add(var6.toLowerCase().startsWith("0x") ? Integer.parseInt(var6.substring(2), 16) : Integer.parseInt(var6, 16));
          } catch (NumberFormatException var8) {
            log.warn("[loading-gate] opcode \u65e0\u6cd5\u89e3\u6790\uff0c\u5df2\u5ffd\u7565: {}", var5);
          }
        }
      }

      return var1;
    } else {
      return Collections.emptySet();
    }
  }

  public boolean open(String var1) {
    if (MODE == LoadingGate.Mode.OFF) {
      return false;
    } else if (this.isOpen()) {
      log.info("[loading-gate] \u00b7\u5df2\u5728\u7a97\u53e3\u5185\uff08{}\uff09\uff0c\u4e0d\u91cd\u7f6e\u8d77\u70b9", var1);
      return false;
    } else {
      this.windowOpen = true;
      this.openedAt = System.currentTimeMillis();
      this.reason = var1;
      log.info("[loading-gate] \u25bc\u8fdb\u5165\u52a0\u8f7d\u7a97\u53e3\uff08{}\uff09\u7b56\u7565={}", var1, MODE);
      return true;
    }
  }

  public int close(Session var1, LoadingGate.Sender var2, String var3) {
    if (MODE != LoadingGate.Mode.OFF && this.isOpen()) {
      long var4 = System.currentTimeMillis() - this.openedAt;
      int var6 = this.bodies.size();
      this.windowOpen = false;
      if (MODE == LoadingGate.Mode.SUSPEND && var6 > 0 && var1 != null && var2 != null) {
        this.flushing = true;

        try {
          for (int var7 = 0; var7 < var6; var7++) {
            int var8 = this.ops.get(var7);
            byte[] var9 = this.bodies.get(var7);
            var2.sendRaw(var1, var8, var9);
            log.info(
              "[loading-gate] \u2016\u56de\u53d1 0x{} ({}B) \u2014\u2014 \u5ba2\u6237\u7aef\u5df2\u5c31\u7eea",
              Integer.toHexString(var8).toUpperCase(),
              var9 == null ? 0 : var9.length
            );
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
        "[loading-gate] \u25b2\u79bb\u5f00\u52a0\u8f7d\u7a97\u53e3\uff08{}\uff09\u5386\u65f6={}ms {} {} \u5e27",
        new Object[]{var3, var4, MODE == LoadingGate.Mode.SUSPEND ? "\u8865\u53d1" : "\u4e22\u5f03", var6}
      );
      return MODE == LoadingGate.Mode.SUSPEND ? var6 : 0;
    } else {
      return 0;
    }
  }

  public void discard(String var1) {
    int var2 = this.bodies.size();
    this.windowOpen = false;
    this.flushing = false;
    this.openedAt = 0L;
    this.reason = "";
    this.ops.clear();
    this.bodies.clear();
    this.order.clear();
    log.info("[loading-gate] Discarded {} old-role packets: {}", var2, var1);
  }

  public boolean isOpen() {
    if (!this.windowOpen) {
      return false;
    } else if (TIMEOUT_MS > 0L && System.currentTimeMillis() - this.openedAt > TIMEOUT_MS) {
      log.info(
        "[loading-gate] \u26a0 \u7a97\u53e3\u8d85\u65f6\uff08>{}ms\uff09\u672a\u6536\u5230\u5ba2\u6237\u7aef\u5c31\u7eea\u4e0a\u62a5\uff0c\u89c6\u4e3a\u7ed3\u675f",
        TIMEOUT_MS
      );
      this.discard("load window expired");
      return false;
    } else {
      return true;
    }
  }

  public boolean intercept(int var1, byte[] var2) {
    if (MODE == LoadingGate.Mode.OFF || GATED_OPS.isEmpty()) {
      return false;
    } else if (this.flushing) {
      return false;
    } else if (!this.isOpen()) {
      return false;
    } else if (!GATED_OPS.contains(var1)) {
      return false;
    } else if (MODE == LoadingGate.Mode.DROP) {
      log.info(
        "[loading-gate] \u2718\u4e22\u5f03 0x{} ({}B) \u2014\u2014 \u7a97\u53e3\u5185\uff0c\u672c\u673a Actor/\u6247\u533a\u5c1a\u672a\u5c31\u7eea",
        Integer.toHexString(var1).toUpperCase(),
        var2 == null ? 0 : var2.length
      );
      return true;
    } else {
      this.ops.add(var1);
      this.bodies.add(var2);
      log.info(
        "[loading-gate] \u2016\u6302\u8d77 0x{} ({}B) \u961f\u5217={}",
        new Object[]{Integer.toHexString(var1).toUpperCase(), var2 == null ? 0 : var2.length, this.bodies.size()}
      );
      return true;
    }
  }

  public static enum Mode {
    OFF,
    DROP,
    SUSPEND;

    private Mode() {
    }
  }

  public interface Sender {
    void sendRaw(Session var1, int var2, byte[] var3);
  }
}

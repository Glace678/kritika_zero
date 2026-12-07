package org.jfzr.net;

/** Expensive per-frame logging is opt-in; lifecycle summaries and errors remain synchronous. */
public final class WireDiagnostics {
  private static final boolean FRAMES = Boolean.getBoolean("jfzr.diagnostics.frames");
  private static final boolean METRICS = Boolean.getBoolean("jfzr.phase4.metrics");

  private WireDiagnostics() {}

  public static boolean frames() {
    return FRAMES;
  }

  public static boolean metrics() {
    return METRICS;
  }
}

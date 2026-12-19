package org.jfzr.combat;

import java.nio.file.Path;

public final class PracticeDoubleSlashWindows {
  public static void main(String[] args) throws Exception {
    Path root = Path.of(args[0]).toAbsolutePath().normalize();
    var working = Path.of(args[1]).toRealPath();
    try (var db = new org.jfzr.data.Database(working.resolve("test-only.db").toString(),
        org.jfzr.config.ServerConfig.load().soloBalance())) {
      var preflight = PracticeDoubleSlash.prepare(db, root);
      require(preflight.enabled() && preflight.result() != null, "pinned native descriptor");
      var plan = preflight.result().plan();
      verify(plan);
      System.setProperty("jfzr.p14.practiceNativeSdb", working.resolve("absent").toString());
      var changed = PracticeDoubleSlash.prepare(db, root);
      require(changed.enabled() && changed.result() == null, "fresh configuration must not inherit prior plan");
      verify(plan);
    }
    System.out.println("PASS [216,416),[733,833)ms 75/125; immutable old plan and fresh config refusal");
  }

  private static void verify(PracticeDoubleSlash.Plan plan) {
    require(plan.rates().equals(java.util.List.of(75d, 125d)), "authored order");
    require(plan.eligible(0, 215_999_999L) == -1, "not before first");
    require(plan.eligible(0, 216_000_000L) == 0, "first opens inclusively");
    require(plan.eligible(0, 415_999_999L) == 0, "first remains until final nanos");
    require(plan.eligible(0, 416_000_000L) == -1, "first close is exclusive");
    require(plan.eligible(1, 415_999_999L) == -1, "consumed first cannot recur");
    require(plan.eligible(0, 732_999_999L) == -1, "no contact during gap");
    require(plan.eligible(0, 733_000_000L) == 1, "skip expired first and open second");
    require(plan.eligible(1, 832_999_999L) == 1, "second remains until final nanos");
    require(plan.eligible(1, 833_000_000L) == -1, "second close is exclusive");
    require(plan.eligible(2, 800_000_000L) == -1, "consumed second cannot recur");
  }

  private static void require(boolean valid, String detail) {
    if (!valid) {
      throw new AssertionError(detail);
    }
  }
}

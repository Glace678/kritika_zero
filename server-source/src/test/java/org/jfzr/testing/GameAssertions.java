package org.jfzr.testing;

/** Ordinary game regressions enforce their conditions even when JVM assertions are disabled. */
public final class GameAssertions {
  private GameAssertions() {}

  public static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}

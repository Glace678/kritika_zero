package org.jfzr.fairplay;

/** Numeric observations only: no packet extracts, identities, or free-form client strings. */
public record Signal(Kind kind, int weight, double observed, double allowed, boolean hard) {
  public enum Kind {
    OK,
    SPEED,
    DISCONTINUITY,
    FLIGHT,
    GEOMETRY,
    CLOCK,
    DAMAGE,
    COOLDOWN,
    RANGE,
    HP,
    RESOURCE,
    DUPLICATE_OID,
    CURRENCY,
    PHASE,
    SEQUENCE,
    RATE
  }

  public static final Signal OK = new Signal(Kind.OK, 0, 0, 0, false);

  public Signal {
    if (kind == null || weight < 0 || !Double.isFinite(observed) || !Double.isFinite(allowed)) {
      throw new IllegalArgumentException("invalid event");
    }
  }

  public boolean allowedEvent() {
    return kind == Kind.OK;
  }

  static Signal issue(Kind inputKind, int n, double x, double cap) {
    return new Signal(inputKind, n, x, cap, false);
  }

  static Signal critical(Kind inputKind, double x, double cap) {
    return new Signal(inputKind, 100, x, cap, true);
  }
}

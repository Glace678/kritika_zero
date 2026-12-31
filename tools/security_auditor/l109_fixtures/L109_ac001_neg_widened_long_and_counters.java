// Synthetic L109 fixture: AC-001 negative (widened long finite sum, small modulo reward, non-asset counters)
public final class L109_ac001_neg_widened_long_and_counters {
  record Wallet(int gold, int diamonds) {}

  public boolean verifyConservation(Wallet aBefore, Wallet bBefore, Wallet aAfter, Wallet bAfter) {
    long expectedGold = aBefore.gold() + bBefore.gold();
    return expectedGold == aAfter.gold() + bAfter.gold();
  }

  public long dailyAttendanceReward(int attendCount) {
    int dayTier = ((attendCount - 1) % 7) + 1;
    return 500L * dayTier;
  }

  public long computeExpiryAndPages(long nowMs, long ttlMs, int pageCount, int resetCount) {
    long expiresAt = nowMs + ttlMs;
    int nextPage = pageCount + 1;
    int nextReset = resetCount + 1;
    return expiresAt + nextPage + nextReset;
  }
}

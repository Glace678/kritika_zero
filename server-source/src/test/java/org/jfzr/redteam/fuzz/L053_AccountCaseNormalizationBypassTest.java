// 【模块职责】只读实弹回归测试，验证主干 AccountRegistry/SessionManager 原生大小写归一化不变量及防线胶囊边界。
// 【上游入口与下游输出】独立 main 入口在进程内构造真实 AccountRegistry 与 SessionManager；全部断言通过后退出码为 0。
// 【线程模型与不变量】单线程确定性时钟执行，不触碰真实数据库与网络端口；Locale 测试结束后在 finally 中恢复默认区域设置。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持主干原生不变量与防线胶囊双段对称断言，禁止放宽 perAccount=1 或旧会话失权判据。
package org.jfzr.redteam.fuzz;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jfzr.redteam.guards.L053_AccountCaseNormalizationGuard;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L053_AccountCaseNormalizationBypassTest {
  private static final String CHANNEL_ID = "ch1";
  private static final int TEST_POOL_BOUND = 16;
  private static final String[] ALICE_VARIANTS = {
    "alice", "ALICE", "Alice", "aLiCe",
    "ALice", "alICE", "AliCe", "aLicE",
    "ALiCe", "alICe", "AlicE", "aLICe",
    "ALicE", "alIcE", "AlICE", "aLICE"
  };

  private static int assertions;

  private L053_AccountCaseNormalizationBypassTest() {}

  public static void main(String[] args) {
    verifyNativeTicketPoolNormalized();
    verifyNativeDualSessionEviction();
    verifyGuardedTicketPoolBounded();
    verifyGuardedCrossCaseClaim();
    verifyGuardedSingleSessionEviction();
    verifyGuardEdgeCasesAndLocaleRoot();
    System.out.println(
        "L053_AccountCaseNormalizationBypassTest PASS: " + assertions + " assertions verified.");
  }

  private static void verifyNativeTicketPoolNormalized() {
    AccountRegistry registry = new AccountRegistry(Duration.ofMinutes(2), TEST_POOL_BOUND, () -> 1_000L);
    List<String> issuedTokens = new ArrayList<>();
    for (String variant : ALICE_VARIANTS) {
      String token = registry.issue(CHANNEL_ID, variant);
      check(token != null && token.length() == 36, "native issue succeeded for variant " + variant);
      issuedTokens.add(token);
    }

    // Mainline AccountRegistry enforces Locale.ROOT normalization + perAccount=1, so 16 variants occupy 1 slot.
    for (int i = 1; i < TEST_POOL_BOUND; i++) {
      String otherToken = registry.issue(CHANNEL_ID, "victim_player_" + i);
      check(otherToken != null && otherToken.length() == 36, "other account fits in slot " + (i + 1));
    }

    boolean exhaustedOn17thDistinct = false;
    try {
      registry.issue(CHANNEL_ID, "overflow_distinct_player");
    } catch (IllegalStateException expected) {
      exhaustedOn17thDistinct = expected.getMessage() != null
          && expected.getMessage().contains("Too many pending channel transfers");
    }
    check(exhaustedOn17thDistinct, "17th distinct account must still respect global pool bound=16");

    for (int i = 0; i < issuedTokens.size() - 1; i++) {
      check(
          !registry.claim(CHANNEL_ID, "  AlIcE  ", issuedTokens.get(i)),
          "native older alice token #" + i + " must be evicted by perAccount=1");
    }
    String latestToken = issuedTokens.get(issuedTokens.size() - 1);
    check(
        registry.claim(CHANNEL_ID, "  AlIcE  ", latestToken),
        "native cross-case claim on latest alice token must succeed");
    check(
        !registry.claim(CHANNEL_ID, "alice", latestToken),
        "native replay of consumed token must fail");
    System.out.println(
        "[NATIVE] Verified: 16 case variants of 'alice' occupy strictly 1 slot in AccountRegistry (bound="
            + TEST_POOL_BOUND + ")");
  }

  private static void verifyNativeDualSessionEviction() {
    SessionManager manager = new SessionManager();
    Session s1 = new Session("native-1", null, Stage.GAME);
    Session s2 = new Session("native-2", null, Stage.GAME);
    Session s3 = new Session("native-3", null, Stage.GAME);
    s1.account("alice");
    s2.account("ALICE");
    s3.account("  aLiCe  ");

    Session evicted1 = manager.claimAccountOwnership(s1);
    check(evicted1 == null, "native s1 initial claim should not evict anything");
    check(manager.isActiveAccountOwner(s1), "native s1 active after initial claim");

    Session evicted2 = manager.claimAccountOwnership(s2);
    check(evicted2 == s1, "native s2 ('ALICE') must evict s1 ('alice')");
    check(!manager.isActiveAccountOwner(s1), "native displaced s1 loses active ownership");
    check(manager.isActiveAccountOwner(s2), "native s2 becomes sole active owner");

    Session evicted3 = manager.claimAccountOwnership(s3);
    check(evicted3 == s2, "native s3 ('  aLiCe  ') must evict s2 ('ALICE')");
    check(!manager.isActiveAccountOwner(s2), "native displaced s2 loses active ownership");
    check(manager.isActiveAccountOwner(s3), "native s3 becomes sole active owner");
    check(manager.activeAccountOwner("AlIcE") == s3, "native activeAccountOwner normalizes case");
    System.out.println(
        "[NATIVE] Verified: 'alice'/'ALICE'/'  aLiCe  ' strictly evict prior Stage.GAME session ownership");
  }

  private static void verifyGuardedTicketPoolBounded() {
    AccountRegistry registry = new AccountRegistry(Duration.ofMinutes(2), TEST_POOL_BOUND, () -> 1_000L);
    List<String> issuedTokens = new ArrayList<>();
    for (String variant : ALICE_VARIANTS) {
      String key = L053_AccountCaseNormalizationGuard.normalizeForTicketKey(variant);
      String token = registry.issue(CHANNEL_ID, key);
      check(token != null && token.length() == 36, "guarded issue succeeded for " + variant);
      issuedTokens.add(token);
    }

    // All 16 variants share 1 slot (perAccount=1), so 15 other accounts must still fit in bound=16.
    for (int i = 1; i < TEST_POOL_BOUND; i++) {
      String otherKey = L053_AccountCaseNormalizationGuard.normalizeForTicketKey("OtherUser" + i);
      String otherToken = registry.issue(CHANNEL_ID, otherKey);
      check(otherToken != null && otherToken.length() == 36, "other account fits in slot " + (i + 1));
    }

    // The first 15 alice tokens must have been evicted by perAccount=1; only the 16th remains claimable.
    String canonicalAlice = L053_AccountCaseNormalizationGuard.normalizeForTicketKey("  AlIcE  ");
    for (int i = 0; i < issuedTokens.size() - 1; i++) {
      check(
          !registry.claim(CHANNEL_ID, canonicalAlice, issuedTokens.get(i)),
          "older alice token #" + i + " must be evicted");
    }
    String latestToken = issuedTokens.get(issuedTokens.size() - 1);
    check(
        registry.claim(CHANNEL_ID, canonicalAlice, latestToken),
        "latest alice token must remain claimable");
    check(
        !registry.claim(CHANNEL_ID, canonicalAlice, latestToken),
        "re-claiming consumed token must fail");
    System.out.println(
        "[GUARDED] Verified: 16 case variants occupy strictly 1 ticket slot and never exhaust pool");
  }

  private static void verifyGuardedCrossCaseClaim() {
    AccountRegistry registry = new AccountRegistry(Duration.ofMinutes(2), TEST_POOL_BOUND, () -> 2_000L);
    String issueKey = L053_AccountCaseNormalizationGuard.normalizeForTicketKey("Alice");
    String claimKey = L053_AccountCaseNormalizationGuard.normalizeForTicketKey("aLiCe");
    String wrongKey = L053_AccountCaseNormalizationGuard.normalizeForTicketKey("bob");

    String token = registry.issue(CHANNEL_ID, issueKey);
    check(!registry.claim(CHANNEL_ID, wrongKey, token), "different account must not claim ticket");
    check(registry.claim(CHANNEL_ID, claimKey, token), "cross-case claim must succeed after normalization");
    System.out.println("[GUARDED] Verified: cross-case issue/claim ('Alice' -> 'aLiCe') succeeds");
  }

  private static void verifyGuardedSingleSessionEviction() {
    SessionManager manager = new SessionManager();
    Session s1 = new Session("guard-1", null, Stage.GAME);
    Session s2 = new Session("guard-2", null, Stage.GAME);
    Session s3 = new Session("guard-3", null, Stage.GAME);
    s1.account(L053_AccountCaseNormalizationGuard.normalizeForSessionKey("alice"));
    s2.account(L053_AccountCaseNormalizationGuard.normalizeForSessionKey("ALICE"));
    s3.account(L053_AccountCaseNormalizationGuard.normalizeForSessionKey("  aLiCe  "));

    check(manager.claimAccountOwnership(s1) == null, "guarded s1 initial claim");
    check(manager.isActiveAccountOwner(s1), "guarded s1 active after initial claim");

    Session displaced1 = manager.claimAccountOwnership(s2);
    check(displaced1 == s1, "guarded s2 ('ALICE') must displace s1 ('alice')");
    check(!manager.isActiveAccountOwner(s1), "displaced s1 must lose active ownership");
    check(manager.isActiveAccountOwner(s2), "guarded s2 must become active owner");

    Session displaced2 = manager.claimAccountOwnership(s3);
    check(displaced2 == s2, "guarded s3 ('  aLiCe  ') must displace s2");
    check(!manager.isActiveAccountOwner(s2), "displaced s2 must lose active ownership");
    check(manager.isActiveAccountOwner(s3), "guarded s3 must become active owner");
    check(
        manager.activeAccountOwner(L053_AccountCaseNormalizationGuard.normalizeForSessionKey("AlIcE"))
            == s3,
        "canonical lookup must resolve to latest active session");
    System.out.println(
        "[GUARDED] Verified: case variants strictly evict prior Stage.GAME session ownership");
  }

  private static void verifyGuardEdgeCasesAndLocaleRoot() {
    check(L053_AccountCaseNormalizationGuard.canonicalAccountKey(null).isEmpty(), "null -> empty");
    check(L053_AccountCaseNormalizationGuard.canonicalAccountKey("").isEmpty(), "empty -> empty");
    check(
        L053_AccountCaseNormalizationGuard.canonicalAccountKey("   \t\r\n  ").isEmpty(),
        "blank -> empty");
    check(
        "alice".equals(L053_AccountCaseNormalizationGuard.canonicalAccountKey("  AlIcE \t")),
        "trim + lowercase");

    check(L053_AccountCaseNormalizationGuard.sameAccount("alice", "ALICE"), "sameAccount variants");
    check(!L053_AccountCaseNormalizationGuard.sameAccount("alice", "bob"), "sameAccount distinct");
    check(!L053_AccountCaseNormalizationGuard.sameAccount("", ""), "sameAccount empty pair false");
    check(!L053_AccountCaseNormalizationGuard.sameAccount(null, "   "), "sameAccount null/blank false");

    check(
        "db_user"
            .equals(L053_AccountCaseNormalizationGuard.resolveCanonicalLogin("DB_User", "raw_user")),
        "resolveCanonicalLogin prefers dbLogin");
    check(
        "raw_user"
            .equals(L053_AccountCaseNormalizationGuard.resolveCanonicalLogin("   ", " Raw_User ")),
        "resolveCanonicalLogin falls back to rawInput");
    check(
        L053_AccountCaseNormalizationGuard.resolveCanonicalLogin(null, " ").isEmpty(),
        "resolveCanonicalLogin both blank -> empty");

    Locale previous = Locale.getDefault();
    try {
      Locale.setDefault(Locale.forLanguageTag("tr-TR"));
      check(
          "alice".equals(L053_AccountCaseNormalizationGuard.canonicalAccountKey("ALICE")),
          "Locale.ROOT prevents Turkish dotless-i on ALICE");
      check(
          "i_user".equals(L053_AccountCaseNormalizationGuard.canonicalAccountKey("I_USER")),
          "Locale.ROOT prevents Turkish dotless-i on I_USER");
    } finally {
      Locale.setDefault(previous);
    }
    System.out.println("[GUARDED] Verified: blank/null handling, resolveCanonicalLogin, and Locale.ROOT");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L053 check failed: " + label);
    }
  }
}

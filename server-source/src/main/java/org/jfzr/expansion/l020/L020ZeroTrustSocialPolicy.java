/* 【模块职责】执行好友/挚友/师徒推帧零信任校验：双向现存好友、双向账号级黑名单、隐身态检查与审计计数。
 * 【上游入口与下游输出】L020FriendMentorPushModule 与消抖器尾部重检调入，委托 L020SocialRelationQueries 只读查询。
 * 【线程模型与不变量】无写副作用；审计计数与内存隐身集合线程安全；任意校验失败默认拒绝（fail-closed）。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整黑名单或隐身校验逻辑后运行 L020FriendPrivacyAndStormTest。
 */

package org.jfzr.expansion.l020;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.jfzr.data.Database;
import org.jfzr.expansion.l020.L020SocialRelationQueries.IdentityRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L020ZeroTrustSocialPolicy {
  private static final Logger log = LoggerFactory.getLogger(L020ZeroTrustSocialPolicy.class);

  public enum Decision {
    ALLOW,
    BLOCKED_BLACKLIST,
    BLOCKED_NON_MUTUAL_FRIEND,
    BLOCKED_INVISIBLE,
    BLOCKED_INVALID_IDENTITY
  }

  public record AuditSnapshot(
      long delivered,
      long blockedByBlacklist,
      long blockedByNonMutualFriend,
      long blockedByInvisible,
      long suppressedByDebounce,
      long blockedByInvalidIdentity) {}

  private final Database db;
  private final Set<Integer> invisibleCharacters = ConcurrentHashMap.newKeySet();
  private final Set<Long> invisibleAccounts = ConcurrentHashMap.newKeySet();
  private final AtomicLong deliveredCount = new AtomicLong();
  private final AtomicLong blacklistBlockedCount = new AtomicLong();
  private final AtomicLong nonMutualBlockedCount = new AtomicLong();
  private final AtomicLong invisibleBlockedCount = new AtomicLong();
  private final AtomicLong debounceSuppressedCount = new AtomicLong();
  private final AtomicLong invalidIdentityBlockedCount = new AtomicLong();

  public L020ZeroTrustSocialPolicy(Database db) {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    this.db = db;
  }

  public static void ensureSocialBlockTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_social_block (
            blocker_account_id INTEGER NOT NULL,
            blocked_account_id INTEGER NOT NULL,
            created_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (blocker_account_id, blocked_account_id)
          )
          """);
    }
  }

  public void setCharacterInvisible(int characterId, boolean invisible) {
    if (characterId <= 0) {
      return;
    }
    if (invisible) {
      invisibleCharacters.add(characterId);
    } else {
      invisibleCharacters.remove(characterId);
    }
  }

  public void setAccountInvisible(long accountId, boolean invisible) {
    if (accountId <= 0L) {
      return;
    }
    if (invisible) {
      invisibleAccounts.add(accountId);
    } else {
      invisibleAccounts.remove(accountId);
    }
  }

  public void recordDelivered() {
    deliveredCount.incrementAndGet();
  }

  public void recordDebounceSuppressed() {
    debounceSuppressedCount.incrementAndGet();
  }

  public AuditSnapshot auditSnapshot() {
    return new AuditSnapshot(
        deliveredCount.get(),
        blacklistBlockedCount.get(),
        nonMutualBlockedCount.get(),
        invisibleBlockedCount.get(),
        debounceSuppressedCount.get(),
        invalidIdentityBlockedCount.get());
  }

  public boolean isCharacterInvisible(int characterId) {
    if (characterId <= 0) {
      return true;
    }
    if (invisibleCharacters.contains(characterId)) {
      return true;
    }
    try (Connection conn = db.open()) {
      Optional<IdentityRow> actor = L020SocialRelationQueries.findCharacterById(conn, characterId);
      if (actor.isEmpty()) {
        return true;
      }
      if (invisibleAccounts.contains(actor.get().accountId())) {
        return true;
      }
      return L020SocialRelationQueries.isCharacterInvisibleInDb(
          conn, characterId, actor.get().accountId());
    } catch (SQLException failure) {
      log.warn("[l020] stealth check failed char={}: {}", characterId, failure.getMessage());
      return true;
    }
  }

  public boolean isAccountInvisible(long accountId) {
    if (accountId <= 0L) {
      return true;
    }
    if (invisibleAccounts.contains(accountId)) {
      return true;
    }
    try (Connection conn = db.open()) {
      if (!L020SocialRelationQueries.accountExists(conn, accountId)) {
        return true;
      }
      return L020SocialRelationQueries.isAccountInvisibleInDb(conn, accountId);
    } catch (SQLException failure) {
      log.warn("[l020] stealth check failed acct={}: {}", accountId, failure.getMessage());
      return true;
    }
  }

  public Decision authorizeFriendCharacterPush(
      String actorCharacterName, int targetCharacterId, boolean checkStealth) {
    if (actorCharacterName == null || actorCharacterName.isBlank() || targetCharacterId <= 0) {
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
    try (Connection conn = db.open()) {
      Optional<IdentityRow> actor =
          L020SocialRelationQueries.findCharacterByName(conn, actorCharacterName);
      Optional<IdentityRow> target =
          L020SocialRelationQueries.findCharacterById(conn, targetCharacterId);
      if (actor.isEmpty() || target.isEmpty()) {
        return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
      }
      return evaluateCharacterPair(conn, actor.get(), target.get(), checkStealth);
    } catch (SQLException failure) {
      log.warn("[l020] friend push auth failed target={}: {}", targetCharacterId, failure.getMessage());
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
  }

  public Decision authorizeBestFriendAccountPush(
      String actorLogin, long targetAccountId, boolean checkStealth) {
    if (actorLogin == null || actorLogin.isBlank() || targetAccountId <= 0L) {
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
    try (Connection conn = db.open()) {
      long actorAccountId = L020SocialRelationQueries.findAccountIdByLogin(conn, actorLogin);
      if (actorAccountId <= 0L || !L020SocialRelationQueries.accountExists(conn, targetAccountId)) {
        return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
      }
      if (L020SocialRelationQueries.isMutuallyBlockedAccount(conn, actorAccountId, targetAccountId)) {
        return recordDecision(Decision.BLOCKED_BLACKLIST);
      }
      if (!L020SocialRelationQueries.isMutualBestFriend(conn, actorAccountId, targetAccountId)) {
        return recordDecision(Decision.BLOCKED_NON_MUTUAL_FRIEND);
      }
      if (checkStealth && (invisibleAccounts.contains(actorAccountId)
          || L020SocialRelationQueries.isAccountInvisibleInDb(conn, actorAccountId))) {
        return recordDecision(Decision.BLOCKED_INVISIBLE);
      }
      return Decision.ALLOW;
    } catch (SQLException failure) {
      log.warn("[l020] best-friend auth failed targetAcct={}: {}", targetAccountId, failure.getMessage());
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
  }

  public Decision authorizeNotBlockedByName(String actorCharacterName, int targetCharacterId) {
    if (actorCharacterName == null || actorCharacterName.isBlank() || targetCharacterId <= 0) {
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
    try (Connection conn = db.open()) {
      Optional<IdentityRow> actor =
          L020SocialRelationQueries.findCharacterByName(conn, actorCharacterName);
      Optional<IdentityRow> target =
          L020SocialRelationQueries.findCharacterById(conn, targetCharacterId);
      if (actor.isEmpty() || target.isEmpty()) {
        return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
      }
      if (L020SocialRelationQueries.isMutuallyBlockedAccount(
          conn, actor.get().accountId(), target.get().accountId())) {
        return recordDecision(Decision.BLOCKED_BLACKLIST);
      }
      return Decision.ALLOW;
    } catch (SQLException failure) {
      log.warn("[l020] block check failed target={}: {}", targetCharacterId, failure.getMessage());
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
  }

  public Decision authorizeBestFriendAccountNotBlocked(String actorLogin, long targetAccountId) {
    if (actorLogin == null || actorLogin.isBlank() || targetAccountId <= 0L) {
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
    try (Connection conn = db.open()) {
      long actorAccountId = L020SocialRelationQueries.findAccountIdByLogin(conn, actorLogin);
      if (actorAccountId <= 0L || !L020SocialRelationQueries.accountExists(conn, targetAccountId)) {
        return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
      }
      if (L020SocialRelationQueries.isMutuallyBlockedAccount(conn, actorAccountId, targetAccountId)) {
        return recordDecision(Decision.BLOCKED_BLACKLIST);
      }
      return Decision.ALLOW;
    } catch (SQLException failure) {
      log.warn("[l020] best-friend block check failed targetAcct={}: {}", targetAccountId, failure.getMessage());
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
  }

  public Decision authorizeFriendDeletePush(String actorCharacterName, int targetCharacterId) {
    return authorizeFriendDeletePush(actorCharacterName, targetCharacterId, null);
  }

  public Decision authorizeFriendDeletePush(
      String actorCharacterName, int targetCharacterId, BooleanSupplier preCommitFriendSnapshot) {
    if (actorCharacterName == null || actorCharacterName.isBlank() || targetCharacterId <= 0) {
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
    try (Connection conn = db.open()) {
      Optional<IdentityRow> actor =
          L020SocialRelationQueries.findCharacterByName(conn, actorCharacterName);
      Optional<IdentityRow> target =
          L020SocialRelationQueries.findCharacterById(conn, targetCharacterId);
      if (actor.isEmpty() || target.isEmpty()) {
        return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
      }
      if (L020SocialRelationQueries.isMutuallyBlockedAccount(
          conn, actor.get().accountId(), target.get().accountId())) {
        return recordDecision(Decision.BLOCKED_BLACKLIST);
      }
      if (preCommitFriendSnapshot != null && !preCommitFriendSnapshot.getAsBoolean()) {
        return recordDecision(Decision.BLOCKED_NON_MUTUAL_FRIEND);
      }
      return Decision.ALLOW;
    } catch (SQLException failure) {
      log.warn("[l020] friend delete push auth failed target={}: {}", targetCharacterId, failure.getMessage());
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
  }

  public Decision authorizeNotBlockedByCharId(long actorCharacterId, long targetCharacterId) {
    if (actorCharacterId <= 0L
        || targetCharacterId <= 0L
        || actorCharacterId > Integer.MAX_VALUE
        || targetCharacterId > Integer.MAX_VALUE) {
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
    try (Connection conn = db.open()) {
      Optional<IdentityRow> actor =
          L020SocialRelationQueries.findCharacterById(conn, (int) actorCharacterId);
      Optional<IdentityRow> target =
          L020SocialRelationQueries.findCharacterById(conn, (int) targetCharacterId);
      if (actor.isEmpty() || target.isEmpty()) {
        return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
      }
      if (L020SocialRelationQueries.isMutuallyBlockedAccount(
          conn, actor.get().accountId(), target.get().accountId())) {
        return recordDecision(Decision.BLOCKED_BLACKLIST);
      }
      return Decision.ALLOW;
    } catch (SQLException failure) {
      log.warn("[l020] mentor block check failed target={}: {}", targetCharacterId, failure.getMessage());
      return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
    }
  }

  long findAccountIdForCharacter(int characterId) {
    if (characterId <= 0) {
      return -1L;
    }
    try (Connection conn = db.open()) {
      return L020SocialRelationQueries.findCharacterById(conn, characterId)
          .map(IdentityRow::accountId)
          .orElse(-1L);
    } catch (SQLException failure) {
      log.warn("[l020] character account lookup failed char={}: {}", characterId, failure.getMessage());
      return -1L;
    }
  }

  long findAccountIdByLogin(String login) {
    if (login == null || login.isBlank()) {
      return -1L;
    }
    try (Connection conn = db.open()) {
      return L020SocialRelationQueries.findAccountIdByLogin(conn, login);
    } catch (SQLException failure) {
      log.warn("[l020] account lookup failed login={}: {}", login, failure.getMessage());
      return -1L;
    }
  }

  Decision recordInvalidIdentity() {
    return recordDecision(Decision.BLOCKED_INVALID_IDENTITY);
  }

  private Decision evaluateCharacterPair(
      Connection conn, IdentityRow actor, IdentityRow target, boolean checkStealth)
      throws SQLException {
    if (L020SocialRelationQueries.isMutuallyBlockedAccount(
        conn, actor.accountId(), target.accountId())) {
      return recordDecision(Decision.BLOCKED_BLACKLIST);
    }
    if (!L020SocialRelationQueries.isMutualFriend(conn, actor, target)) {
      return recordDecision(Decision.BLOCKED_NON_MUTUAL_FRIEND);
    }
    if (checkStealth && isActorStealth(conn, actor)) {
      return recordDecision(Decision.BLOCKED_INVISIBLE);
    }
    return Decision.ALLOW;
  }

  private boolean isActorStealth(Connection conn, IdentityRow actor) throws SQLException {
    if (invisibleCharacters.contains(actor.characterId())
        || invisibleAccounts.contains(actor.accountId())) {
      return true;
    }
    return L020SocialRelationQueries.isCharacterInvisibleInDb(
        conn, actor.characterId(), actor.accountId());
  }

  private Decision recordDecision(Decision decision) {
    switch (decision) {
      case BLOCKED_BLACKLIST -> blacklistBlockedCount.incrementAndGet();
      case BLOCKED_NON_MUTUAL_FRIEND -> nonMutualBlockedCount.incrementAndGet();
      case BLOCKED_INVISIBLE -> invisibleBlockedCount.incrementAndGet();
      case BLOCKED_INVALID_IDENTITY -> invalidIdentityBlockedCount.incrementAndGet();
      case ALLOW -> {}
    }
    return decision;
  }
}

/* 【模块职责】提供世界领主残血并发击杀的进程内 CAS 尾刀仲裁、条件守卫落库与全服荣耀播报单次触发。
 * 【上游入口与下游输出】接收并发记伤与尾刀争抢请求；写入 wb_instances/wb_damage_log/l017_wb_finisher_claims 并回调播报钩子。
 * 【线程模型与不变量】ConcurrentHashMap<Long, AtomicLong> CAS + WriteTxn.withFiveSecondWait + instance_id 主键三层互斥，播报仅在提交后触发一次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】勿在事务持锁期间触发外部播报；修改后运行 L017ConcurrencyAndIdempotencyTest。
 */

package org.jfzr.expansion.l017;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017AtomicFinisherArbiter {
  @FunctionalInterface
  public interface GloryBroadcastHook {
    void onFinisherCrowned(FinisherClaim claim);
  }

  public record FinisherClaim(
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long killedAtEpoch) {}

  public record FinisherArbitrationResult(
      boolean won,
      String reason,
      Optional<FinisherClaim> claim) {}

  public record CombatArbitrationResult(
      boolean applied,
      boolean killedNow,
      boolean finisherWon,
      String reason,
      long appliedDamage,
      long remainingHp,
      String status,
      Optional<FinisherClaim> finisherClaim) {}

  private static final GloryBroadcastHook NO_OP_HOOK = claim -> {};

  private final ConcurrentHashMap<Long, AtomicLong> finisherLocks = new ConcurrentHashMap<>();
  private final GloryBroadcastHook gloryBroadcastHook;

  public L017AtomicFinisherArbiter() {
    this(NO_OP_HOOK);
  }

  public L017AtomicFinisherArbiter(GloryBroadcastHook gloryBroadcastHook) {
    this.gloryBroadcastHook = Objects.requireNonNull(gloryBroadcastHook, "gloryBroadcastHook");
  }

  /**
   * Records damage inside a 5-second busy-wait write transaction with SQL conditional guards.
   * When HP reaches zero, arbitrates the unique finisher via in-memory CAS and primary-key insert,
   * firing {@link GloryBroadcastHook} strictly once after commit.
   */
  public CombatArbitrationResult recordDamageAndArbitrate(
      Database db,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      Instant now)
      throws SQLException {
    if (characterId <= 0L || rawDamage <= 0L || now == null) {
      return rejectedResult("invalid_damage", 0L, "REJECTED");
    }
    String safeName = playerName == null ? "" : playerName;
    AtomicLong[] acquiredLock = new AtomicLong[1];
    CombatArbitrationResult result;
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      try {
        result = arbitrateInTxn(
            conn, instanceId, characterId, safeName, guildId, classType, rawDamage, now,
            acquiredLock);
        if (shouldCommitCombatResult(result)) {
          tx.commit();
        }
      } catch (SQLException | RuntimeException failure) {
        if (acquiredLock[0] != null) {
          acquiredLock[0].compareAndSet(characterId, 0L);
        }
        throw failure;
      }
    }
    if (result.finisherWon() && result.finisherClaim().isPresent()) {
      gloryBroadcastHook.onFinisherCrowned(result.finisherClaim().get());
    }
    return result;
  }

  private CombatArbitrationResult arbitrateInTxn(
      Connection conn,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      Instant now,
      AtomicLong[] acquiredLock)
      throws SQLException {
    Optional<WorldBossService.BossInstance> opt = WorldBossService.findById(conn, instanceId);
    if (opt.isEmpty()) {
      return rejectedResult("not_found", 0L, "MISSING");
    }
    WorldBossService.BossInstance inst = opt.get();
    CombatArbitrationResult rejected = validateActiveWindow(conn, inst, now);
    if (rejected != null) {
      return rejected;
    }
    long applied = Math.min(rawDamage, inst.currentHp());
    long remaining = inst.currentHp() - applied;
    if (remaining > 0L) {
      return applyNonFatalHit(
          conn, inst, remaining, applied, characterId, playerName, guildId, classType, now);
    }
    AtomicLong lock = finisherLocks.computeIfAbsent(instanceId, unused -> new AtomicLong(0L));
    if (!lock.compareAndSet(0L, characterId)) {
      return rejectedResult("already_finished", 0L, "KILLED");
    }
    acquiredLock[0] = lock;
    CombatArbitrationResult fatal =
        applyFatalHit(conn, inst, applied, characterId, playerName, guildId, classType, now);
    if (!fatal.finisherWon()) {
      syncCasAfterLoss(conn, lock, instanceId, characterId);
    }
    return fatal;
  }

  private static boolean shouldCommitCombatResult(CombatArbitrationResult result) {
    return result.applied()
        || ("outside_window".equals(result.reason()) && "EXPIRED".equals(result.status()));
  }

  private static CombatArbitrationResult rejectedResult(
      String reason, long remainingHp, String status) {
    return new CombatArbitrationResult(
        false, false, false, reason, 0L, remainingHp, status, Optional.empty());
  }

  /**
   * Directly arbitrates unique finisher ownership for an instance via CAS + DB primary key,
   * invoking {@link GloryBroadcastHook} strictly once after commit.
   */
  public FinisherArbitrationResult tryClaimFinisher(
      Database db,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      Instant killedAt)
      throws SQLException {
    if (instanceId <= 0L || characterId <= 0L || killedAt == null) {
      return new FinisherArbitrationResult(false, "invalid_finisher", Optional.empty());
    }
    AtomicLong lock = finisherLocks.computeIfAbsent(instanceId, unused -> new AtomicLong(0L));
    if (!lock.compareAndSet(0L, characterId)) {
      return new FinisherArbitrationResult(false, "already_claimed_cas", Optional.empty());
    }
    FinisherClaim claim = new FinisherClaim(
        instanceId, characterId, playerName == null ? "" : playerName,
        guildId, classType, killedAt.getEpochSecond());
    FinisherArbitrationResult outcome;
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      try {
        outcome = claimFinisherInTxn(conn, lock, claim);
        if (outcome.won()) {
          tx.commit();
        }
      } catch (SQLException | RuntimeException failure) {
        lock.compareAndSet(characterId, 0L);
        throw failure;
      }
    }
    if (outcome.won() && outcome.claim().isPresent()) {
      gloryBroadcastHook.onFinisherCrowned(outcome.claim().get());
    }
    return outcome;
  }

  private static FinisherArbitrationResult claimFinisherInTxn(
      Connection conn, AtomicLong lock, FinisherClaim claim) throws SQLException {
    long instanceId = claim.instanceId();
    long characterId = claim.characterId();
    Optional<WorldBossService.BossInstance> opt = WorldBossService.findById(conn, instanceId);
    if (opt.isEmpty()) {
      lock.compareAndSet(characterId, 0L);
      return new FinisherArbitrationResult(false, "not_found", Optional.empty());
    }
    WorldBossService.BossInstance inst = opt.get();
    if (!"KILLED".equals(inst.status())) {
      lock.compareAndSet(characterId, 0L);
      return new FinisherArbitrationResult(false, "not_killed", Optional.empty());
    }
    if (inst.finishCharacterId() != characterId) {
      syncCasAfterLoss(conn, lock, instanceId, characterId);
      return new FinisherArbitrationResult(false, "not_finisher", Optional.empty());
    }
    L017Schema.ensureFinisherTable(conn);
    if (!insertFinisherClaim(conn, claim)) {
      syncCasAfterLoss(conn, lock, instanceId, characterId);
      return new FinisherArbitrationResult(false, "already_claimed_db", Optional.empty());
    }
    return new FinisherArbitrationResult(true, "finisher_crowned", Optional.of(claim));
  }

  public static Optional<FinisherClaim> findFinisher(Database db, long instanceId)
      throws SQLException {
    try (Connection conn = db.open()) {
      return findFinisher(conn, instanceId);
    }
  }

  public static Optional<FinisherClaim> findFinisher(Connection conn, long instanceId)
      throws SQLException {
    if (instanceId <= 0L || !L017Schema.tableExists(conn, L017Schema.TABLE_FINISHER_CLAIMS)) {
      return Optional.empty();
    }
    String sql =
        "SELECT instance_id, character_id, player_name, guild_id, class_type, killed_at"
            + " FROM " + L017Schema.TABLE_FINISHER_CLAIMS + " WHERE instance_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        return Optional.of(new FinisherClaim(
            rs.getLong(1), rs.getLong(2), rs.getString(3),
            rs.getLong(4), rs.getInt(5), rs.getLong(6)));
      }
    }
  }

  public long cachedFinisherCharacterId(long instanceId) {
    AtomicLong lock = finisherLocks.get(instanceId);
    return lock == null ? 0L : lock.get();
  }

  private CombatArbitrationResult validateActiveWindow(
      Connection conn, WorldBossService.BossInstance inst, Instant now) throws SQLException {
    if (!"ACTIVE".equals(inst.status()) || inst.currentHp() <= 0L) {
      return new CombatArbitrationResult(
          false, false, false, "not_active", 0L, inst.currentHp(), inst.status(), Optional.empty());
    }
    long sec = now.getEpochSecond();
    if (sec < inst.windowStartEpoch()) {
      return new CombatArbitrationResult(
          false, false, false, "outside_window", 0L, inst.currentHp(),
          inst.status(), Optional.empty());
    }
    if (sec >= inst.windowEndEpoch()) {
      expireGuarded(conn, inst.instanceId(), sec);
      return new CombatArbitrationResult(
          false, false, false, "outside_window", 0L, inst.currentHp(), "EXPIRED", Optional.empty());
    }
    return null;
  }

  private CombatArbitrationResult applyNonFatalHit(
      Connection conn,
      WorldBossService.BossInstance inst,
      long remaining,
      long applied,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      Instant now)
      throws SQLException {
    String sql =
        "UPDATE wb_instances SET current_hp=? WHERE instance_id=? AND status='ACTIVE' AND current_hp=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, remaining);
      ps.setLong(2, inst.instanceId());
      ps.setLong(3, inst.currentHp());
      if (ps.executeUpdate() != 1) {
        return new CombatArbitrationResult(
            false, false, false, "state_changed", 0L, inst.currentHp(),
            inst.status(), Optional.empty());
      }
    }
    upsertDamage(conn, inst.instanceId(), characterId, playerName, guildId, classType,
        applied, now.toEpochMilli());
    return new CombatArbitrationResult(
        true, false, false, "applied", applied, remaining, "ACTIVE", Optional.empty());
  }

  private CombatArbitrationResult applyFatalHit(
      Connection conn,
      WorldBossService.BossInstance inst,
      long applied,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      Instant now)
      throws SQLException {
    long sec = now.getEpochSecond();
    String sql =
        "UPDATE wb_instances SET current_hp=0, status='KILLED', finish_character_id=?,"
            + " finish_player_name=?, finish_guild_id=?, finish_class_type=?, killed_at=?"
            + " WHERE instance_id=? AND status='ACTIVE' AND current_hp > 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, playerName);
      ps.setLong(3, guildId);
      ps.setInt(4, classType);
      ps.setLong(5, sec);
      ps.setLong(6, inst.instanceId());
      if (ps.executeUpdate() != 1) {
        return new CombatArbitrationResult(
            false, false, false, "already_finished", 0L, 0L, "KILLED", Optional.empty());
      }
    }
    L017Schema.ensureFinisherTable(conn);
    FinisherClaim claim = new FinisherClaim(
        inst.instanceId(), characterId, playerName, guildId, classType, sec);
    if (!insertFinisherClaim(conn, claim)) {
      return new CombatArbitrationResult(
          false, false, false, "already_claimed_db", 0L, inst.currentHp(),
          inst.status(), Optional.empty());
    }
    upsertDamage(conn, inst.instanceId(), characterId, playerName, guildId, classType,
        applied, now.toEpochMilli());
    return new CombatArbitrationResult(
        true, true, true, "killed", applied, 0L, "KILLED", Optional.of(claim));
  }

  private static boolean insertFinisherClaim(Connection conn, FinisherClaim claim)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO " + L017Schema.TABLE_FINISHER_CLAIMS
            + "(instance_id, character_id, player_name, guild_id, class_type, killed_at)"
            + " VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, claim.instanceId());
      ps.setLong(2, claim.characterId());
      ps.setString(3, claim.playerName());
      ps.setLong(4, claim.guildId());
      ps.setInt(5, claim.classType());
      ps.setLong(6, claim.killedAtEpoch());
      return ps.executeUpdate() == 1;
    }
  }

  private static void syncCasAfterLoss(
      Connection conn, AtomicLong lock, long instanceId, long attemptedCharacterId)
      throws SQLException {
    Optional<FinisherClaim> existing = findFinisher(conn, instanceId);
    if (existing.isPresent()) {
      lock.set(existing.get().characterId());
    } else {
      lock.compareAndSet(attemptedCharacterId, 0L);
    }
  }

  private static void expireGuarded(Connection conn, long instanceId, long epochSec)
      throws SQLException {
    String sql =
        "UPDATE wb_instances SET status='EXPIRED'"
            + " WHERE instance_id=? AND status='ACTIVE' AND window_end<=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, epochSec);
      ps.executeUpdate();
    }
  }

  private static void upsertDamage(
      Connection conn,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long applied,
      long millis)
      throws SQLException {
    String sql =
        "INSERT INTO wb_damage_log"
            + "(instance_id,character_id,player_name,guild_id,class_type,total_damage,hit_count,updated_at)"
            + " VALUES(?,?,?,?,?,?,1,?) ON CONFLICT(instance_id,character_id) DO UPDATE SET"
            + " player_name=excluded.player_name,guild_id=excluded.guild_id,"
            + " class_type=excluded.class_type,total_damage=total_damage+excluded.total_damage,"
            + " hit_count=hit_count+1,updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      ps.setString(3, playerName);
      ps.setLong(4, guildId);
      ps.setInt(5, classType);
      ps.setLong(6, applied);
      ps.setLong(7, millis);
      ps.executeUpdate();
    }
  }
}

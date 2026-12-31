// 【模块职责】提供按角色串行发布锁、单调版本栅栏、装备快照原子发布与技能实例单事务批量解析。
// 【上游入口与下游输出】供 EquipmentActions、ClassPromotionSync、SkillActions、SkillResetSync 接线调用，复用 SkillInstanceDao。
// 【线程模型与不变量】固定条带 ReentrantLock 保证同角色提交后发布严格串行且跨角色并发；版本栅栏拒绝旧快照覆盖。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L089_ClassChangeSkillResetRaceTest 与 server-source/test.py --skip-probes。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L089_CharacterStatePublishGuard {
  private static final Logger log = LoggerFactory.getLogger(L089_CharacterStatePublishGuard.class);
  public static final int DEFAULT_STRIPE_COUNT = 256;
  private static final int MAX_STRIPE_COUNT = 1 << 16;
  private static final int MAX_BUSY_RETRIES = 5;
  private static final int SQLITE_BUSY_CODE = 5;
  private static final int SQLITE_LOCKED_CODE = 6;
  private static final L089_CharacterStatePublishGuard SHARED =
      new L089_CharacterStatePublishGuard(DEFAULT_STRIPE_COUNT);

  private final ReentrantLock[] stripes;
  private final int stripeMask;
  private final ConcurrentHashMap<Long, PublishFence> fences = new ConcurrentHashMap<>();
  private final LongAdder batchWriteTxnCount = new LongAdder();

  public record EquipmentPublishState(
      EquipmentSnapshot snapshot, String publishedRevision, long publishedVersion) {}

  private static final class PublishFence {
    private final AtomicLong sequence = new AtomicLong(0L);
    private long lastPublishedVersion;
    private long lastEquipmentVersion;

    long allocateNext() {
      return sequence.incrementAndGet();
    }

    long lastPublishedVersion() {
      return lastPublishedVersion;
    }

    long lastEquipmentVersion() {
      return lastEquipmentVersion;
    }

    void advancePublished(long version) {
      if (version > lastPublishedVersion) {
        lastPublishedVersion = version;
      }
    }

    void advanceEquipment(long version) {
      if (version > lastEquipmentVersion) {
        lastEquipmentVersion = version;
      }
      advancePublished(version);
    }
  }

  public L089_CharacterStatePublishGuard() {
    this(DEFAULT_STRIPE_COUNT);
  }

  public L089_CharacterStatePublishGuard(int stripeCount) {
    int normalized = normalizeStripeCount(stripeCount);
    this.stripes = new ReentrantLock[normalized];
    for (int i = 0; i < normalized; i++) {
      this.stripes[i] = new ReentrantLock();
    }
    this.stripeMask = normalized - 1;
  }

  public static L089_CharacterStatePublishGuard shared() {
    return SHARED;
  }

  public int stripeCount() {
    return stripes.length;
  }

  public long batchWriteTxnCount() {
    return batchWriteTxnCount.sum();
  }

  public void runSerialized(long characterId, Runnable publishAction) {
    Objects.requireNonNull(publishAction, "publishAction");
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      publishAction.run();
    } finally {
      lock.unlock();
    }
  }

  public <T> T callSerialized(long characterId, Supplier<T> action) {
    Objects.requireNonNull(action, "action");
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }

  public long publishSerialized(long characterId, LongConsumer versionedPublishAction) {
    Objects.requireNonNull(versionedPublishAction, "versionedPublishAction");
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      PublishFence fence = fenceFor(characterId);
      long version = fence.allocateNext();
      versionedPublishAction.accept(version);
      fence.advancePublished(version);
      return version;
    } finally {
      lock.unlock();
    }
  }

  public <T> T callSerializedVersioned(long characterId, LongFunction<T> versionedAction) {
    Objects.requireNonNull(versionedAction, "versionedAction");
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      PublishFence fence = fenceFor(characterId);
      long version = fence.allocateNext();
      T result = versionedAction.apply(version);
      fence.advancePublished(version);
      return result;
    } finally {
      lock.unlock();
    }
  }

  public long nextVersion(long characterId) {
    validateCharacterId(characterId);
    return fenceFor(characterId).allocateNext();
  }

  public long currentPublishedVersion(long characterId) {
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      PublishFence fence = fences.get(characterId);
      return fence == null ? 0L : fence.lastPublishedVersion();
    } finally {
      lock.unlock();
    }
  }

  public boolean publishIfNewer(long characterId, long version, Runnable publishAction) {
    validateVersion(version);
    Objects.requireNonNull(publishAction, "publishAction");
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      PublishFence fence = fenceFor(characterId);
      if (version <= fence.lastPublishedVersion()) {
        return false;
      }
      publishAction.run();
      fence.advancePublished(version);
      return true;
    } finally {
      lock.unlock();
    }
  }

  public <T> Optional<T> callIfNewer(long characterId, long version, Supplier<T> action) {
    validateVersion(version);
    Objects.requireNonNull(action, "action");
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      PublishFence fence = fenceFor(characterId);
      if (version <= fence.lastPublishedVersion()) {
        return Optional.empty();
      }
      T value = action.get();
      fence.advancePublished(version);
      return Optional.ofNullable(value);
    } finally {
      lock.unlock();
    }
  }

  public boolean publishEquipmentSnapshot(
      Session session,
      long characterId,
      long version,
      EquipmentSnapshot snapshot,
      Runnable packetEmitter) {
    Objects.requireNonNull(session, "session");
    Objects.requireNonNull(snapshot, "snapshot");
    validateVersion(version);
    validateSnapshotOwner(characterId, snapshot);
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      PublishFence fence = fenceFor(characterId);
      if (version <= fence.lastEquipmentVersion()) {
        return false;
      }
      applyEquipmentSnapshotLocked(session, snapshot, packetEmitter, fence, version);
      return true;
    } finally {
      lock.unlock();
    }
  }

  public EquipmentSnapshot publishEquipmentSnapshot(
      Session session,
      long characterId,
      Supplier<EquipmentSnapshot> snapshotLoader,
      Consumer<EquipmentSnapshot> packetEmitter) {
    Objects.requireNonNull(session, "session");
    Objects.requireNonNull(snapshotLoader, "snapshotLoader");
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      EquipmentSnapshot snapshot = Objects.requireNonNull(snapshotLoader.get(), "equipmentSnapshot");
      validateSnapshotOwner(characterId, snapshot);
      PublishFence fence = fenceFor(characterId);
      long version = fence.allocateNext();
      Runnable emit = packetEmitter == null ? null : () -> packetEmitter.accept(snapshot);
      applyEquipmentSnapshotLocked(session, snapshot, emit, fence, version);
      return snapshot;
    } finally {
      lock.unlock();
    }
  }

  public EquipmentPublishState readEquipmentState(Session session, long characterId) {
    Objects.requireNonNull(session, "session");
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      PublishFence fence = fences.get(characterId);
      long version = fence == null ? 0L : fence.lastEquipmentVersion();
      return new EquipmentPublishState(
          session.equipmentSnapshot(), session.equipmentPublishedRevision(), version);
    } finally {
      lock.unlock();
    }
  }

  public void clearCharacter(long characterId) {
    ReentrantLock lock = lockFor(characterId);
    lock.lock();
    try {
      fences.remove(characterId);
    } finally {
      lock.unlock();
    }
  }

  public Map<String, Map<String, Object>> resolveSkillInstancesBatch(
      Database db, long characterId, Map<String, Integer> skillLevels) {
    return resolveSkillInstancesBatch(db, characterId, skillLevels, false);
  }

  public Map<String, Map<String, Object>> resolveSkillInstancesBatch(
      Database db,
      long characterId,
      Map<String, Integer> skillLevels,
      boolean skipUnknownZeroLevel) {
    Objects.requireNonNull(db, "database");
    validateCharacterId(characterId);
    if (skillLevels == null || skillLevels.isEmpty()) {
      return Map.of();
    }
    return executeBatchWithBusyRetry(db, characterId, skillLevels, skipUnknownZeroLevel);
  }

  private Map<String, Map<String, Object>> executeBatchWithBusyRetry(
      Database db,
      long characterId,
      Map<String, Integer> skillLevels,
      boolean skipUnknownZeroLevel) {
    for (int attempt = 1; attempt <= MAX_BUSY_RETRIES; attempt++) {
      try {
        return runBatchWriteTxn(db, characterId, skillLevels, skipUnknownZeroLevel);
      } catch (SQLException sqlEx) {
        if (!isSqliteBusy(sqlEx) || attempt == MAX_BUSY_RETRIES) {
          throw new IllegalStateException("Batch skill instance resolution failed", sqlEx);
        }
        log.debug(
            "[l089-guard] SQLITE_BUSY on batch resolve char={} attempt={}/{}",
            characterId,
            attempt,
            MAX_BUSY_RETRIES);
        pauseBeforeRetry(attempt);
      } catch (RuntimeException runtimeEx) {
        throw runtimeEx;
      } catch (Exception failure) {
        throw new IllegalStateException("Batch skill instance resolution failed", failure);
      }
    }
    throw new IllegalStateException("Batch skill instance resolution exhausted retries");
  }

  private Map<String, Map<String, Object>> runBatchWriteTxn(
      Database db,
      long characterId,
      Map<String, Integer> skillLevels,
      boolean skipUnknownZeroLevel)
      throws Exception {
    var resolved = new LinkedHashMap<String, Map<String, Object>>(skillLevels.size());
    try (Connection connection = db.open();
        var tx = new WriteTxn(connection)) {
      batchWriteTxnCount.increment();
      for (Map.Entry<String, Integer> entry : skillLevels.entrySet()) {
        String skillId = Objects.requireNonNull(entry.getKey(), "skillId");
        int level = Objects.requireNonNull(entry.getValue(), "skillLevel");
        resolveSingleSkillInTxn(
            connection, characterId, skillId, level, skipUnknownZeroLevel, resolved);
      }
      tx.commit();
    }
    return Collections.unmodifiableMap(resolved);
  }

  private static void resolveSingleSkillInTxn(
      Connection connection,
      long characterId,
      String skillId,
      int level,
      boolean skipUnknownZeroLevel,
      Map<String, Map<String, Object>> resolved)
      throws Exception {
    try {
      resolved.put(skillId, SkillInstanceDao.value(connection, characterId, skillId, level));
    } catch (IllegalArgumentException missingSkill) {
      if (skipUnknownZeroLevel && level <= 0) {
        return;
      }
      throw missingSkill;
    }
  }

  private static void applyEquipmentSnapshotLocked(
      Session session,
      EquipmentSnapshot snapshot,
      Runnable packetEmitter,
      PublishFence fence,
      long version) {
    EquipmentSnapshot previousSnapshot = session.equipmentSnapshot();
    String previousRevision = session.equipmentPublishedRevision();
    try {
      session.equipmentSnapshot(snapshot);
      if (packetEmitter != null) {
        packetEmitter.run();
      }
      session.equipmentPublishedRevision(snapshot.revision());
      fence.advanceEquipment(version);
    } catch (RuntimeException failure) {
      session.equipmentSnapshot(previousSnapshot);
      session.equipmentPublishedRevision(previousRevision);
      throw failure;
    }
  }

  private ReentrantLock lockFor(long characterId) {
    validateCharacterId(characterId);
    long mixed = characterId ^ (characterId >>> 32);
    int hash = (int) (mixed ^ (mixed >>> 16));
    return stripes[hash & stripeMask];
  }

  private PublishFence fenceFor(long characterId) {
    return fences.computeIfAbsent(characterId, unused -> new PublishFence());
  }

  private static void validateCharacterId(long characterId) {
    if (characterId <= 0L) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }

  private static void validateVersion(long version) {
    if (version <= 0L) {
      throw new IllegalArgumentException("publish version must be positive: " + version);
    }
  }

  private static void validateSnapshotOwner(long characterId, EquipmentSnapshot snapshot) {
    if (snapshot.characterId() > 0L && snapshot.characterId() != characterId) {
      throw new IllegalArgumentException(
          "EquipmentSnapshot owner mismatch: expected "
              + characterId
              + " but got "
              + snapshot.characterId());
    }
  }

  private static int normalizeStripeCount(int requested) {
    if (requested < 1 || requested > MAX_STRIPE_COUNT) {
      throw new IllegalArgumentException(
          "stripeCount must be in [1, " + MAX_STRIPE_COUNT + "]: " + requested);
    }
    int highestBit = Integer.highestOneBit(requested);
    return highestBit == requested ? requested : highestBit << 1;
  }

  private static boolean isSqliteBusy(SQLException ex) {
    int code = ex.getErrorCode();
    if (code == SQLITE_BUSY_CODE || code == SQLITE_LOCKED_CODE) {
      return true;
    }
    String message = ex.getMessage();
    return message != null
        && (message.contains("SQLITE_BUSY") || message.contains("database is locked"));
  }

  private static void pauseBeforeRetry(int attempt) {
    try {
      Thread.sleep(5L * attempt);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while retrying batch skill resolution", interrupted);
    }
  }
}

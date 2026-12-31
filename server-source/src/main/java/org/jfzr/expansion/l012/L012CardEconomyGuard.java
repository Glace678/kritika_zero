// 【模块职责】强制卡牌重抽同品级隔离（0xB5E2）、按品级三轨校验制卡（0x7151/0x135B）与分解入账（0x9510/0xF3B8）。
// 【上下游】依赖 L012AccountPointLedger 与 L012CardCatalog；供后续挂载替代旧无过滤路径。
// 【线程模型与不变量】每次经济变更均在单一 WriteTxn 内原子扣分并写卡，任何品级/余额/参数校验失败立即回滚。
// 【修改后的验证入口】运行 python3 server-source/build.py 与 org.jfzr.expansion.L012EconomyAndLedgerTest。
package org.jfzr.expansion.l012;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.expansion.l012.L012AccountPointLedger.PointBalance;
import org.jfzr.expansion.l012.L012AccountPointLedger.PointTrack;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;

/**
 * Economy guard enforcing same-grade redraw isolation and grade-matched three-track point costs for
 * card collection crafting, redrawing, and disassembling.
 */
public final class L012CardEconomyGuard {
  public static final int MAX_REDRAW_COUNT = 5;
  public static final int MAX_MAKE_COUNT = 50;
  public static final int MAX_DISASSEMBLE_COUNT = 999;

  private static final String[] GRADE_BY_INDEX = {
    "LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH"
  };

  public record GradeRule(
      String grade,
      PointTrack track,
      int disassembleYield,
      int redrawCost,
      int makeCost,
      int makeRandomCost) {}

  public record RedrawResult(
      long oidCard,
      String previousCardId,
      String newCardId,
      String grade,
      PointTrack track,
      int cost,
      int redrawCount,
      PointBalance balance) {}

  public record MakeCardResult(
      String cardId,
      String grade,
      int count,
      PointTrack track,
      int totalCost,
      PointBalance balance) {}

  public record DisassembleResult(
      String target,
      String grade,
      int count,
      PointTrack track,
      int pointsGained,
      PointBalance balance) {}

  private final Map<String, GradeRule> rules;

  public L012CardEconomyGuard(Map<String, GradeRule> rules) {
    this.rules = Collections.unmodifiableMap(new LinkedHashMap<>(rules));
  }

  public static L012CardEconomyGuard defaultGuard() {
    return new L012CardEconomyGuard(L012CardCatalog.defaultRules());
  }

  public static L012CardEconomyGuard fromResourceRoot(Path resourceRoot) {
    return new L012CardEconomyGuard(L012CardCatalog.loadRules(resourceRoot));
  }

  public GradeRule ruleForGrade(String grade) {
    if (grade == null || grade.isBlank()) {
      throw new IllegalArgumentException("Card grade must not be blank");
    }
    GradeRule rule = rules.get(grade.trim().toUpperCase(Locale.ROOT));
    if (rule == null) {
      throw new IllegalArgumentException("Unsupported card grade: " + grade);
    }
    return rule;
  }

  public RedrawResult redrawCard(Database db, long accountId, long oidCard) throws SQLException {
    return redrawCard(db, accountId, oidCard, ThreadLocalRandom.current());
  }

  public RedrawResult redrawCard(Database db, long accountId, long oidCard, Random rng)
      throws SQLException {
    return redrawCard(db, accountId, oidCard, rng, Clock.systemUTC());
  }

  public RedrawResult redrawCard(
      Database db, long accountId, long oidCard, RandomGenerator rng, Clock clock)
      throws SQLException {
    requireDbAndAccount(db, accountId);
    if (oidCard <= 0 || rng == null) {
      throw new IllegalArgumentException("Invalid redraw arguments");
    }
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      RedrawResult result = redrawCardInTxn(connection, accountId, oidCard, rng, clock);
      tx.commit();
      return result;
    }
  }

  public RedrawResult redrawCardInTxn(
      Connection connection, long accountId, long oidCard, Random rng) throws SQLException {
    return redrawCardInTxn(connection, accountId, oidCard, rng, Clock.systemUTC());
  }

  public RedrawResult redrawCardInTxn(
      Connection connection, long accountId, long oidCard, RandomGenerator rng, Clock clock)
      throws SQLException {
    Instant now = (clock == null ? Clock.systemUTC() : clock).instant();
    L012CardCatalog.PendingCard pending =
        L012CardCatalog.loadPendingCard(connection, accountId, oidCard, now);
    if (pending.redrawCount() >= MAX_REDRAW_COUNT) {
      throw new IllegalStateException("Redraw limit reached for oid_card=" + oidCard);
    }
    Map<String, String> cardGrades = L012CardCatalog.loadRandomCardGrades(connection);
    String previousCardId = L012CardCatalog.resolveCardIdByHash(cardGrades, pending.cardHash());
    String grade = cardGrades.get(previousCardId);
    GradeRule rule = ruleForGrade(grade);
    String replacement =
        L012CardCatalog.pickSameGradeCard(cardGrades, grade, previousCardId, rng, true);
    PointBalance balance =
        L012AccountPointLedger.adjustInTxn(connection, accountId, rule.track(), -rule.redrawCost());
    int updated =
        L012CardCatalog.updateRedrawRow(
            connection, accountId, oidCard, OpcodeHash.hash(replacement), MAX_REDRAW_COUNT, now);
    if (updated != 1) {
      throw new IllegalStateException("Failed to update redraw card row: " + oidCard);
    }
    return new RedrawResult(
        oidCard,
        previousCardId,
        replacement,
        grade,
        rule.track(),
        rule.redrawCost(),
        pending.redrawCount() + 1,
        balance);
  }

  public MakeCardResult makeCard(Database db, long accountId, String cardId, int count)
      throws SQLException {
    requireDbAndAccount(db, accountId);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      MakeCardResult result = makeCardInTxn(connection, accountId, cardId, count);
      tx.commit();
      return result;
    }
  }

  public MakeCardResult makeCardInTxn(
      Connection connection, long accountId, String cardId, int count) throws SQLException {
    if (cardId == null || cardId.isBlank() || count <= 0 || count > MAX_MAKE_COUNT) {
      throw new IllegalArgumentException("Invalid makeCard parameters");
    }
    String grade = L012CardCatalog.findCardGrade(connection, cardId);
    GradeRule rule = ruleForGrade(grade);
    int totalCost = Math.multiplyExact(rule.makeCost(), count);
    PointBalance balance =
        L012AccountPointLedger.adjustInTxn(connection, accountId, rule.track(), -totalCost);
    L012CardCatalog.mintCardInTxn(connection, accountId, cardId, count);
    return new MakeCardResult(cardId, grade, count, rule.track(), totalCost, balance);
  }

  public MakeCardResult makeRandomCard(
      Database db, long accountId, String grade, int count, Random rng) throws SQLException {
    requireDbAndAccount(db, accountId);
    if (count <= 0 || count > MAX_MAKE_COUNT || rng == null) {
      throw new IllegalArgumentException("Invalid makeRandomCard parameters");
    }
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      MakeCardResult result = makeRandomCardInTxn(connection, accountId, grade, count, rng);
      tx.commit();
      return result;
    }
  }

  public MakeCardResult makeRandomCardInTxn(
      Connection connection, long accountId, String grade, int count, Random rng)
      throws SQLException {
    return makeRandomCardInTxn(connection, accountId, grade, count, rng, Clock.systemUTC());
  }

  public MakeCardResult makeRandomCardInTxn(
      Connection connection,
      long accountId,
      String grade,
      int count,
      RandomGenerator rng,
      Clock clock)
      throws SQLException {
    L012CardDrawStateMachine.DrawOutcome outcome =
        L012CardDrawStateMachine.makeRandomCardInTxn(
            connection, accountId, grade, count, clock, rng, null);
    return new MakeCardResult(
        outcome.firstCardId(),
        outcome.rule().grade(),
        count,
        outcome.rule().track(),
        outcome.totalCost(),
        outcome.balance());
  }

  public DisassembleResult disassembleCard(Database db, long accountId, String cardId, int count)
      throws SQLException {
    requireDbAndAccount(db, accountId);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      DisassembleResult result = disassembleCardInTxn(connection, accountId, cardId, count);
      tx.commit();
      return result;
    }
  }

  public DisassembleResult disassembleCardInTxn(
      Connection connection, long accountId, String cardId, int count) throws SQLException {
    if (cardId == null || cardId.isBlank() || count <= 0 || count > MAX_DISASSEMBLE_COUNT) {
      throw new IllegalArgumentException("Invalid disassembleCard parameters");
    }
    String grade = L012CardCatalog.findCardGrade(connection, cardId);
    GradeRule rule = ruleForGrade(grade);
    L012CardCatalog.decrementOwnedCard(connection, accountId, cardId, count);
    int yield = Math.multiplyExact(rule.disassembleYield(), count);
    PointBalance balance =
        L012AccountPointLedger.adjustInTxn(connection, accountId, rule.track(), yield);
    return new DisassembleResult(cardId, grade, count, rule.track(), yield, balance);
  }

  public DisassembleResult disassembleAllByGrade(Database db, long accountId, int gradeIndex)
      throws SQLException {
    requireDbAndAccount(db, accountId);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      DisassembleResult result = disassembleAllByGradeInTxn(connection, accountId, gradeIndex);
      tx.commit();
      return result;
    }
  }

  public DisassembleResult disassembleAllByGradeInTxn(
      Connection connection, long accountId, int gradeIndex) throws SQLException {
    if (gradeIndex < 0 || gradeIndex >= GRADE_BY_INDEX.length) {
      throw new IllegalArgumentException("Invalid gradeIndex: " + gradeIndex);
    }
    String grade = GRADE_BY_INDEX[gradeIndex];
    GradeRule rule = ruleForGrade(grade);
    int duplicates = L012CardCatalog.countDuplicateCardsByGrade(connection, accountId, grade);
    if (duplicates <= 0) {
      throw new IllegalStateException("No duplicate cards available for grade " + grade);
    }
    L012CardCatalog.trimDuplicateCardsByGrade(connection, accountId, grade);
    int yield = Math.multiplyExact(rule.disassembleYield(), duplicates);
    PointBalance balance =
        L012AccountPointLedger.adjustInTxn(connection, accountId, rule.track(), yield);
    return new DisassembleResult(grade, grade, duplicates, rule.track(), yield, balance);
  }

  /**
   * Executes a Phase9 card economy wire request atomically and encodes the response packet using
   * real account-level three-track points. Returns {@code status=0} on commit or {@code status=1}
   * on business rejection with full transaction rollback.
   */
  public Packet dispatchWire(Database db, long characterId, Phase9Wire.Request request)
      throws SQLException {
    return dispatchWire(db, characterId, request, Clock.systemUTC());
  }

  public Packet dispatchWire(
      Database db, long characterId, Phase9Wire.Request request, Clock clock)
      throws SQLException {
    if (db == null || characterId <= 0 || request == null || request.shape() == null) {
      throw new IllegalArgumentException("Invalid dispatchWire arguments");
    }
    int opcode = request.shape().opcode();
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;
    try (Connection connection = db.open()) {
      long accountId = L012AccountPointLedger.resolveAccountId(connection, characterId);
      int status = executeWireInTxn(connection, accountId, opcode, request, effectiveClock);
      return L012AccountPointLedger.encodeCardPointReply(
          connection, accountId, opcode, status, effectiveClock);
    }
  }

  private int executeWireInTxn(
      Connection connection,
      long accountId,
      int opcode,
      Phase9Wire.Request request,
      Clock clock)
      throws SQLException {
    try (WriteTxn tx = new WriteTxn(connection)) {
      switch (opcode) {
        case L012AccountPointLedger.OPCODE_REDRAW_CARD ->
            redrawCardInTxn(
                connection, accountId, request.oid(0), ThreadLocalRandom.current(), clock);
        case L012AccountPointLedger.OPCODE_MAKE_CARD ->
            makeCardInTxn(connection, accountId, request.text(0), request.i(1));
        case L012AccountPointLedger.OPCODE_MAKE_RANDOM_CARD ->
            makeRandomCardInTxn(
                connection,
                accountId,
                request.text(0),
                request.i(1),
                ThreadLocalRandom.current(),
                clock);
        case L012AccountPointLedger.OPCODE_DISASSEMBLE_CARD ->
            disassembleCardInTxn(connection, accountId, request.text(0), request.i(1));
        case L012AccountPointLedger.OPCODE_DISASSEMBLE_ALL_CARD ->
            disassembleAllByGradeInTxn(connection, accountId, request.i(0));
        default -> throw new IllegalArgumentException("Unsupported card opcode: " + opcode);
      }
      tx.commit();
      return 0;
    } catch (IllegalArgumentException | IllegalStateException rejected) {
      return 1;
    }
  }

  private static void requireDbAndAccount(Database db, long accountId) {
    if (db == null || accountId <= 0) {
      throw new IllegalArgumentException("Invalid db or accountId: " + accountId);
    }
  }
}

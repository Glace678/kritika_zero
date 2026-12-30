/* 【模块职责】验证 PracticeContacts 的不可变防御拷贝、浮点有限非负、时间因果与空值校验契约。
 * 【上游入口与下游输出】直接构造合成 Window/Hit/Journal 样本，验证合法输出与非法 IOException 拒绝。
 * 【线程模型与不变量】覆盖单线程边界与多线程时间戳轻微交错；非法输入均以受检 IOException 拒绝，不抛裸 NPE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】须与 PracticeContactsRegression 联合回归，不依赖外部数据库或网络。
 */

package org.jfzr.practice.zenith;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.combat.SkillCast.Contact;
import org.jfzr.practice.zenith.PracticeContacts.Hit;
import org.jfzr.practice.zenith.PracticeContacts.Journal;
import org.jfzr.practice.zenith.PracticeContacts.Window;

public final class L033PracticeContactsValidationTest {
  private static int checks;

  private L033PracticeContactsValidationTest() {}

  private static Contact contact(double rate, int segment) {
    return new Contact(rate, "el", "phys", "skill", 100L, segment);
  }

  private static Contact validContact() {
    return contact(1.25, 0);
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("assertion failed (" + checks + "): " + label);
    }
    checks++;
  }

  private static String encode(Journal journal) throws IOException {
    var writer = new StringWriter();
    journal.encode(writer);
    return writer.toString();
  }

  private static void expectRejected(Journal journal, String label) {
    try {
      encode(journal);
    } catch (IOException expected) {
      checks++;
      return;
    }
    throw new AssertionError("expected IOException for: " + label);
  }

  private static void testValidBoundaries() throws IOException {
    Contact part = contact(0.0, 0);
    Journal journal = new Journal(3);
    journal.append(new Window(0, 0, 0, 0, 0.0, 0.0, 0.0, false, List.of(part)));
    journal.append(new Hit(0, part, 0.0, 0.0));
    journal.append(new Hit(0, null, 0.0, 0.0));
    String out = encode(journal);
    check(out.contains("C\t0\t0\t0\t0\t0.0\t0.0\t0.0\tfalse\t0.0\n"), "zero-boundary C row");
    check(out.contains("H\t0\t0\t0\t0.0\t0.0\t0.0\n"), "zero-boundary H row");
    check(out.contains("B\t0\t0.0\t0.0\n"), "zero-boundary B row");
    check(out.endsWith("complete\t3\n"), "complete trailer");
  }

  private static void testNonFiniteAndNegativeDoubles() {
    double[] badValues = {
        Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.001, -1.0
    };
    for (double bad : badValues) {
      Journal badBefore = new Journal(1);
      badBefore.append(new Window(10, 20, 5, 1, bad, 1, 1, true, List.of(validContact())));
      expectRejected(badBefore, "window.before=" + bad);

      Journal badCost = new Journal(1);
      badCost.append(new Window(10, 20, 5, 1, 5, bad, 1, true, List.of(validContact())));
      expectRejected(badCost, "window.cost=" + bad);

      Journal badAfter = new Journal(1);
      badAfter.append(new Window(10, 20, 5, 1, 5, 1, bad, true, List.of(validContact())));
      expectRejected(badAfter, "window.after=" + bad);

      Journal badRate = new Journal(1);
      badRate.append(new Window(10, 20, 5, 1, 5, 1, 4, true, List.of(contact(bad, 0))));
      expectRejected(badRate, "contact.rate=" + bad);

      Contact partA = validContact();
      Journal badAmount = new Journal(2);
      badAmount.append(new Window(10, 20, 5, 1, 5, 1, 4, true, List.of(partA)));
      badAmount.append(new Hit(12, partA, bad, 10));
      expectRejected(badAmount, "hit.amount=" + bad);

      Contact partB = validContact();
      Journal badRemaining = new Journal(2);
      badRemaining.append(new Window(10, 20, 5, 1, 5, 1, 4, true, List.of(partB)));
      badRemaining.append(new Hit(12, partB, 10, bad));
      expectRejected(badRemaining, "hit.remaining=" + bad);

      Journal badBasicAmount = new Journal(1);
      badBasicAmount.append(new Hit(12, null, bad, 10));
      expectRejected(badBasicAmount, "basic.amount=" + bad);

      Journal badBasicRemaining = new Journal(1);
      badBasicRemaining.append(new Hit(12, null, 10, bad));
      expectRejected(badBasicRemaining, "basic.remaining=" + bad);
    }
  }

  private static void testTemporalAndIntegralConstraints() throws IOException {
    Journal negNow = new Journal(1);
    negNow.append(new Window(-1, 10, 5, 1, 5, 1, 4, true, List.of(validContact())));
    expectRejected(negNow, "window.now < 0");

    Journal untilBeforeNow = new Journal(1);
    untilBeforeNow.append(new Window(20, 19, 5, 1, 5, 1, 4, true, List.of(validContact())));
    expectRejected(untilBeforeNow, "window.until < window.now");

    Journal negCooldown = new Journal(1);
    negCooldown.append(new Window(10, 20, -1, 1, 5, 1, 4, true, List.of(validContact())));
    expectRejected(negCooldown, "window.cooldown < 0");

    Journal negLevel = new Journal(1);
    negLevel.append(new Window(10, 20, 5, -1, 5, 1, 4, true, List.of(validContact())));
    expectRejected(negLevel, "window.level < 0");

    Contact part = validContact();
    Journal hitBeforeWindow = new Journal(2);
    hitBeforeWindow.append(new Window(100, 200, 5, 1, 5, 1, 4, true, List.of(part)));
    hitBeforeWindow.append(new Hit(99, part, 10, 5));
    expectRejected(hitBeforeWindow, "hit.now < window.now");

    Journal negBasicHitNow = new Journal(1);
    negBasicHitNow.append(new Hit(-1, null, 10, 5));
    expectRejected(negBasicHitNow, "basic hit.now < 0");

    // Cross-thread timestamp interleaving must be allowed when each contact satisfies hit.now >= origin.openedAt.
    Contact first = validContact();
    Contact second = validContact();
    Journal interleaved = new Journal(4);
    interleaved.append(new Window(100, 200, 5, 1, 5, 1, 4, true, List.of(first)));
    interleaved.append(new Window(95, 195, 5, 1, 5, 1, 4, true, List.of(second)));
    interleaved.append(new Hit(96, second, 12, 8));
    interleaved.append(new Hit(101, first, 15, 3));
    String out = encode(interleaved);
    check(out.endsWith("complete\t4\n"), "interleaved causal hits accepted");
  }

  private static void testImmutableDefensiveCopy() throws IOException {
    Contact original = validContact();
    ArrayList<Contact> mutable = new ArrayList<>();
    mutable.add(original);

    Window window = new Window(10, 20, 7, 1, 5, 2, 3, true, mutable);
    // Mutate caller's list after Window construction.
    mutable.clear();
    mutable.add(contact(9.99, 0));
    mutable.add(contact(8.88, 1));

    Journal journal = new Journal(2);
    journal.append(window);
    journal.append(new Hit(15, original, 20, 5));
    String out = encode(journal);
    check(out.contains("C\t10\t20\t7\t1\t5.0\t2.0\t3.0\ttrue\t1.25\n"), "snapshot preserved original contact");
    check(out.contains("H\t15\t0\t0\t1.25\t20.0\t5.0\n"), "original contact identity matched");
    check(out.endsWith("complete\t2\n"), "defensive copy complete trailer");
  }

  private static void testNullContactsAndNullElements() throws IOException {
    Journal nullList = new Journal(1);
    nullList.append(new Window(10, 20, 7, 1, 5, 2, 3, true, null));
    expectRejected(nullList, "contacts == null");

    ArrayList<Contact> withNull = new ArrayList<>();
    withNull.add(null);
    Window nullElemWindow = new Window(10, 20, 7, 1, 5, 2, 3, true, withNull);
    // Even if caller later replaces the null element in original list, Window must still reject.
    withNull.set(0, validContact());
    Journal nullElem = new Journal(1);
    nullElem.append(nullElemWindow);
    expectRejected(nullElem, "contacts contains null element");

    ArrayList<Contact> secondNull = new ArrayList<>();
    secondNull.add(contact(1.0, 0));
    secondNull.add(null);
    Journal secondNullJournal = new Journal(1);
    secondNullJournal.append(new Window(10, 20, 7, 1, 5, 2, 3, true, secondNull));
    expectRejected(secondNullJournal, "contacts second element is null");

    Path tempDir = Files.createTempDirectory("l033-practice-contacts-");
    try {
      check(!nullList.publish(tempDir), "publish returns false on invalid journal");
      check(!Files.exists(tempDir.resolve("practice-contacts.tsv")), "no final tsv published");
    } finally {
      Files.deleteIfExists(tempDir.resolve("practice-contacts.pending"));
      Files.deleteIfExists(tempDir.resolve("practice-contacts.tsv"));
      Files.deleteIfExists(tempDir);
    }
  }

  public static void main(String[] args) throws Exception {
    PracticeContacts.opened(null, null, -1, -1, -2, -1, Double.NaN, -1, Double.POSITIVE_INFINITY, false);
    PracticeContacts.delivered(null, true, null, -1, Double.NaN, -1);
    testValidBoundaries();
    testNonFiniteAndNegativeDoubles();
    testTemporalAndIntegralConstraints();
    testImmutableDefensiveCopy();
    testNullContactsAndNullElements();
    System.out.println("L033PracticeContactsValidationTest: " + checks + " checks passed");
  }
}

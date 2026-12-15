/*
 * 【模块职责】验证只读 QA 联系表的对象身份、并发、有界、拒绝与关机写失败隔离。
 * 【上游入口与下游输出】使用本次合成测试自己的数值接触样本，无联网、账号或角色存档。
 * 【线程模型与不变量】每个生产者先发布施法，再引用相同对象；失配不得按相等值替代。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不得把此组件测试当作真实技能动作或伤害结论。
 */
package org.jfzr.practice.zenith;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.jfzr.combat.SkillCast.Contact;
import org.jfzr.practice.zenith.PracticeContacts.Hit;
import org.jfzr.practice.zenith.PracticeContacts.Journal;
import org.jfzr.practice.zenith.PracticeContacts.Window;

public final class PracticeContactsRegression {
  private static int checks;

  private PracticeContactsRegression() {}

  private static Contact part() {
    return new Contact(1.25, "test-element", "test-kind", "test-skill", 93177L, 0);
  }

  private static Window open(Contact contact) {
    return new Window(10, 20, 7, 1, 5, 2, 3, true, List.of(contact));
  }

  private static void check(boolean ok) {
    if (!ok) {
      throw new AssertionError("observation assertion " + checks);
    }
    checks++;
  }

  private static String text(Journal journal) throws IOException {
    var output = new StringWriter();
    journal.encode(output);
    return output.toString();
  }

  private static void rejected(Journal journal) {
    try {
      text(journal);
    } catch (IOException expected) {
      checks++;
      return;
    }
    throw new AssertionError("invalid trace accepted");
  }

  private static void identity() throws IOException {
    Contact first = part();
    Contact second = part();
    check(first != second && first.equals(second));
    Journal records = new Journal(5);
    records.append(open(first));
    records.append(open(second));
    records.append(new Hit(13, second, 15, 7));
    records.append(new Hit(14, first, 11, 3));
    records.append(new Hit(24, null, 9, 2));
    String lines = text(records);
    check(lines.contains("H\t13\t1\t0\t1.25\t15.0\t7.0\n"));
    check(lines.contains("H\t14\t0\t0\t1.25\t11.0\t3.0\n"));
    check(lines.contains("B\t24\t9.0\t2.0\n"));
    check(!lines.contains("test-") && !lines.contains("93177"));
    check(lines.endsWith("complete\t5\n"));
    Journal unbound = new Journal(2);
    unbound.append(open(first));
    unbound.append(new Hit(12, second, 1, 0));
    rejected(unbound);
    Journal duplicate = new Journal(3);
    duplicate.append(open(first));
    duplicate.append(new Hit(11, first, 1, 0));
    duplicate.append(new Hit(12, first, 1, 0));
    rejected(duplicate);
  }

  private static void capacity() throws IOException {
    Journal overflow = new Journal(1);
    overflow.append(open(part()));
    overflow.append(open(part()));
    overflow.append(open(part()));
    rejected(overflow);
    Journal missing = new Journal(2);
    missing.append(null);
    rejected(missing);
    Journal invalid = new Journal(2);
    invalid.append(open(new Contact(1, "", "", "", 0, 3)));
    rejected(invalid);
    Journal duplicate = new Journal(2);
    Contact same = part();
    duplicate.append(open(same));
    duplicate.append(open(same));
    rejected(duplicate);
    Journal exact = new Journal(1);
    exact.append(open(part()));
    check(text(exact).endsWith("complete\t1\n"));
    // A path strictly below this test's compiled class file cannot be opened as a directory.
    Path blocked = Path.of("PracticeContactsRegression.class", "never-created");
    check(!exact.publish(blocked));
    check(text(exact).endsWith("complete\t1\n"));
  }

  private static void concurrent() throws Exception {
    Journal rows = new Journal(2048);
    CountDownLatch go = new CountDownLatch(1);
    Thread[] writers = new Thread[8];
    for (int i = 0; i < writers.length; i++) {
      writers[i] = Thread.ofPlatform().start(() -> produce(rows, go));
    }
    go.countDown();
    for (Thread thread : writers) {
      thread.join();
    }
    String result = text(rows);
    check(result.lines().count() == 2050);
    check(result.lines().filter(line -> line.startsWith("H\t")).count() == 1024);
    check(result.endsWith("complete\t2048\n"));
    rows.append(open(part()));
    rejected(rows);
  }

  private static void produce(Journal journal, CountDownLatch go) {
    try {
      go.await();
    } catch (InterruptedException stop) {
      Thread.currentThread().interrupt();
      return;
    }
    for (int i = 0; i < 128; i++) {
      Contact part = part();
      journal.append(open(part));
      journal.append(new Hit(12, part, 12, 1));
    }
  }

  public static void main(String[] args) throws Exception {
    PracticeContacts.opened(null, List.of(), 0, 0, 0, 0, 0, 0, 0, false);
    PracticeContacts.delivered(null, true, null, 0, 0, 0);
    identity();
    capacity();
    concurrent();
    System.out.println("PracticeContactsRegression: " + checks + " checks passed");
  }
}

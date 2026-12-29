/* 【模块职责】读取并合并教程提示区段，保留包内其余原生字段。
 * 【上游入口与下游输出】GameContext 在 0x3FC6 出站合并抑制项；TutorialProgressSync 同步当前教程状态。
 * 【线程模型与不变量】只改当期回包，保留顺序并去重；不改教程完成标记。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整区段定位后跑 zenith_native_journey.py，核对教程提示和合法完成流程。
 */

package org.jfzr.protocol;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

public final class TutorialNoticeCodec {
  public static final int MAX_TUTORIAL_ID_LENGTH = 511;
  public static final int MAX_TUTORIAL_COUNT = 4096;

  private TutorialNoticeCodec() {}

  public static boolean isValidTutorialId(String tutorialId) {
    if (tutorialId == null || tutorialId.isEmpty() || tutorialId.length() > MAX_TUTORIAL_ID_LENGTH) {
      return false;
    }
    for (int index = 0; index < tutorialId.length(); index++) {
      char ch = tutorialId.charAt(index);
      if (Character.isISOControl(ch) || Character.isWhitespace(ch)) {
        return false;
      }
    }
    return true;
  }

  public static byte[] merge(byte[] payload, Collection<String> values) {
    if (values.isEmpty()) {
      return payload;
    }
    TutorialNoticeCodec.Span span = tutorials(payload);
    LinkedHashSet<String> members = new LinkedHashSet<>(span.ids());

    for (String text : values) {
      if (!isValidTutorialId(text)) {
        throw new IllegalArgumentException("Invalid tutorial notice id");
      }
      members.add(text);
    }

    if (members.size() > MAX_TUTORIAL_COUNT) {
      throw new IllegalArgumentException("Invalid tutorial count");
    }
    return writeSpan(payload, span, members);
  }

  public static Set<String> read(byte[] payload) {
    return Set.copyOf(tutorials(payload).ids());
  }

  public static byte[] synchronize(
      byte[] payload, Collection<String> values, Collection<String> inputValues) {
    TutorialNoticeCodec.Span span = tutorials(payload);
    LinkedHashSet<String> members = new LinkedHashSet<>(span.ids());
    members.removeAll(values);

    for (String text : inputValues) {
      if (!isValidTutorialId(text)) {
        throw new IllegalArgumentException("Invalid tutorial state marker");
      }
      members.add(text);
    }

    if (members.size() > MAX_TUTORIAL_COUNT) {
      throw new IllegalArgumentException("Invalid tutorial count");
    }
    return writeSpan(payload, span, members);
  }

  private static byte[] writeSpan(
      byte[] payload, TutorialNoticeCodec.Span span, Set<String> members) {
    if (members.equals(span.ids())) {
      return payload;
    }
    PacketWriter packetWriter =
        new PacketWriter()
            .bytes(Arrays.copyOfRange(payload, 0, span.countAt()))
            .u32((long) members.size());

    for (String currentText : members) {
      packetWriter.bytes(RoleListBuilder.wstr(currentText));
    }

    return packetWriter
        .bytes(Arrays.copyOfRange(payload, span.end(), payload.length))
        .toByteArray();
  }

  private static TutorialNoticeCodec.Span tutorials(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    QuestCodec.readString(packetReader);
    QuestCodec.readString(packetReader);

    for (String text :
        new String[] {
          "TitleSubGroupRewardStatus",
          "TitleSubGroupStepReward",
          "TitleSubGroupStepRewardEventOption"
        }) {
      tag(packetReader, text);
      tag(packetReader, "associative_array");
      if (packetReader.u32() != 0L) {
        throw new IllegalArgumentException("Unsupported nonempty " + text);
      }
    }

    tag(packetReader, "Tutorials");
    tag(packetReader, "array");
    int position = packetReader.position();
    long u32 = packetReader.u32();
    if (u32 > 4096L) {
      throw new IllegalArgumentException("Invalid tutorial count");
    } else {
      LinkedHashSet members = new LinkedHashSet();

      for (int index = 0; (long) index < u32; index++) {
        members.add(QuestCodec.readString(packetReader));
      }

      return new TutorialNoticeCodec.Span(position, packetReader.position(), members);
    }
  }

  private static void tag(PacketReader packetReader, String tagKey) {
    if (packetReader.u16() != OpcodeHash.hash16(tagKey)) {
      throw new IllegalArgumentException("Expected " + tagKey);
    }
  }

  private static record Span(int countAt, int end, Set<String> ids) {}
}

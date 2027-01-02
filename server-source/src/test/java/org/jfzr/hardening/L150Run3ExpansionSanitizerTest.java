// 【模块职责】对抗验证 L014/L019/L009/L020 扩展层清洗器与 6 处 UTF-16LE 解码器统一收口至 TextSanitizer 严格契约。
// 【上游入口与下游输出】直接调用扩展层静态工具与线层编解码器；输出断言计数，不触碰数据库或网络端口。
// 【线程模型与不变量】主线程同步确定性执行；确保 CSV 公式注入绕过、非字符、富文本膨胀与孤立代理字节 100% 被拦截。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更扩展层清洗或宽字符解码逻辑后运行本测试与既有 L150 套件。
package org.jfzr.hardening;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jfzr.expansion.l009.L009FriendQueryCodec;
import org.jfzr.expansion.l014.L014InputSanitizer;
import org.jfzr.expansion.l014.L014InputSanitizer_PR986;
import org.jfzr.expansion.l014.L014PetitionWireCodec;
import org.jfzr.expansion.l014.L014PetitionWireCodec.DecodeError;
import org.jfzr.expansion.l014.L014PetitionWireCodec.DecodeException;
import org.jfzr.expansion.l019.BroadcastTextSanitizer;
import org.jfzr.expansion.l020.ActiveDailyTodoCodec;
import org.jfzr.expansion.l020.L020GuildPushCodec;
import org.jfzr.expansion.l020.L020MentoringInfoChangeCodec;
import org.jfzr.expansion.l020.L020TitleCollectionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.util.TextSanitizer;

public final class L150Run3ExpansionSanitizerTest {
  private static int passed;

  private L150Run3ExpansionSanitizerTest() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
    passed++;
  }

  private static void rejects(Runnable action, Class<? extends Throwable> expected, String label) {
    try {
      action.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        passed++;
        return;
      }
      throw new AssertionError(
          "期望抛出 " + expected.getSimpleName() + " (" + label + ")，实际为: " + ex, ex);
    }
    throw new AssertionError("期望拒绝但被放行: " + label);
  }

  private static void testL014InputSanitizerCsvAndResolution() {
    // CSV 公式绕过对抗：前导零宽空格、BiDi RLO、BOM 均须剥离后再施加安全中和前缀
    String zwspFormula = L014InputSanitizer.escapeCsvCell("\u200B=SUM(1,1)");
    check(
        "\"'=SUM(1,1)\"".equals(zwspFormula) && !zwspFormula.contains("\u200B"),
        "U+200B 前导 =SUM(1,1) 必须剥离零宽字符并施加引号与单引号中和: got=" + zwspFormula);

    String rloFormula = L014InputSanitizer.escapeCsvCell("\u202E+CMD()");
    check(
        "'+CMD()".equals(rloFormula) && !rloFormula.contains("\u202E"),
        "U+202E 前导 +CMD() 必须剥离 BiDi RLO 并以中和前缀开头: got=" + rloFormula);

    String bomFormula = L014InputSanitizer.escapeCsvCell("\uFEFF@SUM(1)");
    check(
        "'@SUM(1)".equals(bomFormula) && !bomFormula.contains("\uFEFF"),
        "U+FEFF 前导 @SUM(1) 必须剥离 BOM 并以中和前缀开头: got=" + bomFormula);

    String minusFormula = L014InputSanitizer.escapeCsvCell(" \u200B\u202E-1+1");
    check("'-1+1".equals(minusFormula), "空白+不可见字符前导 -1+1 必须中和: got=" + minusFormula);

    String normalCell = L014InputSanitizer.escapeCsvCell("正常工单标题 Hello");
    check("正常工单标题 Hello".equals(normalCell), "正常文本不应被误加引号或中和前缀");

    // sanitizeText 剥离孤立代理对、BiDi 与非字符，并受 UTF-8 字节上限约束
    String cleaned = L014InputSanitizer.sanitizeText("Hi\u200B\u202E\uD800\uFFFF\uFDD0World", 64);
    check("HiWorld".equals(cleaned), "sanitizeText 必须剥离零宽、BiDi、孤立代理对与非字符");

    String emojiBounded = L014InputSanitizer.sanitizeText("\uD83D\uDE00".repeat(20), 10);
    check(
        emojiBounded.length() <= 10 && TextSanitizer.utf8Length(emojiBounded) <= 30,
        "sanitizeText 必须同时约束 UTF-16 与 UTF-8 上限且不拆断代理对");

    // validateResolutionNote 严格拒绝孤立代理对、BiDi、零宽、非字符及超长 UTF-8
    rejects(
        () -> L014InputSanitizer.validateResolutionNote("note\uD800bad", 500),
        IllegalArgumentException.class,
        "validateResolutionNote 拒绝孤立高代理");
    rejects(
        () -> L014InputSanitizer.validateResolutionNote("note\uDC00bad", 500),
        IllegalArgumentException.class,
        "validateResolutionNote 拒绝孤立低代理");
    rejects(
        () -> L014InputSanitizer.validateResolutionNote("note\uFFFFbad", 500),
        IllegalArgumentException.class,
        "validateResolutionNote 拒绝 U+FFFF 非字符");
    rejects(
        () -> L014InputSanitizer.validateResolutionNote("note\uFDD0bad", 500),
        IllegalArgumentException.class,
        "validateResolutionNote 拒绝 U+FDD0 非字符");
    rejects(
        () -> L014InputSanitizer.validateResolutionNote("note\u202Ebad", 500),
        IllegalArgumentException.class,
        "validateResolutionNote 拒绝 BiDi RLO");
    rejects(
        () -> L014InputSanitizer.validateResolutionNote("note\u200Bbad", 500),
        IllegalArgumentException.class,
        "validateResolutionNote 拒绝 U+200B");

    String validNote = L014InputSanitizer.validateResolutionNote("已核实并补偿道具 OK", 500);
    check("已核实并补偿道具 OK".equals(validNote), "validateResolutionNote 应放行合法多语言备注");
  }

  private static void testL014InputSanitizerPr986() {
    List<String> disallowedPayloads =
        List.of(
            "bad\uD800high",
            "bad\uDC00low",
            "bad\uFFFFnonchar",
            "bad\uFDD0nonchar",
            "bad\u200Bzwsp",
            "bad\uFEFFbom",
            "bad\u202Erlo",
            "bad\0nul");
    for (String bad : disallowedPayloads) {
      rejects(
          () -> L014InputSanitizer_PR986.sanitizeTitle(bad),
          IllegalArgumentException.class,
          "PR986 sanitizeTitle 拒绝非法码点: " + bad.length());
      rejects(
          () -> L014InputSanitizer_PR986.sanitizeContent(bad),
          IllegalArgumentException.class,
          "PR986 sanitizeContent 拒绝非法码点: " + bad.length());
    }
    check(
        "合法标题 Title".equals(L014InputSanitizer_PR986.sanitizeTitle("合法标题 Title")),
        "PR986 sanitizeTitle 放行合法多语言标题");
    check(
        "第一行\n第二行".equals(L014InputSanitizer_PR986.sanitizeContent("第一行\r\n第二行")),
        "PR986 sanitizeContent 放行合法多行正文");
  }

  private static void testBroadcastTextSanitizer() {
    check(BroadcastTextSanitizer.isDisallowedCodePoint(0xFFFF), "Broadcast 禁止 U+FFFF");
    check(BroadcastTextSanitizer.isDisallowedCodePoint(0xFDD0), "Broadcast 禁止 U+FDD0");
    check(BroadcastTextSanitizer.isDisallowedCodePoint(0xFDEF), "Broadcast 禁止 U+FDEF");
    check(BroadcastTextSanitizer.isDisallowedCodePoint(0x1FFFE), "Broadcast 禁止 U+1FFFE");
    check(BroadcastTextSanitizer.isDisallowedCodePoint(0x1FFFF), "Broadcast 禁止 U+1FFFF");

    rejects(
        () -> BroadcastTextSanitizer.sanitizePlayerBody("Hello\uFFFFWorld", 64),
        IllegalArgumentException.class,
        "sanitizePlayerBody 拒绝 U+FFFF 非字符");
    rejects(
        () -> BroadcastTextSanitizer.sanitizePlayerBody("Hello\uFDD0World", 64),
        IllegalArgumentException.class,
        "sanitizePlayerBody 拒绝 U+FDD0 非字符");
    rejects(
        () -> BroadcastTextSanitizer.sanitizeSystemNotice("Notice\uFFFFEnd", 120),
        IllegalArgumentException.class,
        "sanitizeSystemNotice 拒绝 U+FFFF 非字符");

    // 64 个 '[' 转义为 "&#91;" 膨胀至 320 字节 > 256 字节硬上限（64 * 4），必须被拒
    rejects(
        () -> BroadcastTextSanitizer.sanitizePlayerBody("[".repeat(64), 64),
        IllegalArgumentException.class,
        "sanitizePlayerBody 拒绝 64 个 '[' 5 倍膨胀至 320 字节超限");
    rejects(
        () -> BroadcastTextSanitizer.sanitizePlayerBody("[".repeat(120), 120),
        IllegalArgumentException.class,
        "sanitizePlayerBody 拒绝 120 个 '[' 5 倍膨胀至 600 字节超限");
    rejects(
        () -> BroadcastTextSanitizer.sanitizeSystemNotice("[".repeat(64), 64),
        IllegalArgumentException.class,
        "sanitizeSystemNotice 拒绝 64 个 '[' 膨胀超限");

    // 发送者名转义同样受 128 字节硬上限约束，且剥离非字符
    String inflatedSender = BroadcastTextSanitizer.sanitizeSenderName("[".repeat(32), 77);
    check(
        TextSanitizer.utf8Length(inflatedSender)
            <= BroadcastTextSanitizer.MAX_SENDER_NAME_UTF8_BYTES,
        "sanitizeSenderName 转义后不得超过 128 UTF-8 字节上限");
    check(
        "Hero".equals(BroadcastTextSanitizer.sanitizeSenderName("Hero\uFFFF\uFDD0", 78)),
        "sanitizeSenderName 必须剥离 U+FFFF/U+FDD0 非字符");

    // 正常中英文广播放行
    String okBody = BroadcastTextSanitizer.sanitizePlayerBody("组队刷副本 Hello!", 64);
    check("组队刷副本 Hello!".equals(okBody), "BroadcastTextSanitizer 放行正常中英文广播");
  }

  private static byte[] rawWideString(byte[] contentUtf16Le) {
    PacketWriter w = new PacketWriter();
    w.u16((contentUtf16Le.length / 2) + 1);
    w.bytes(contentUtf16Le);
    w.u16(0);
    return w.toByteArray();
  }

  private static byte[] petitionPayloadWithTitle(byte[] titleUtf16Le) {
    PacketWriter w = new PacketWriter();
    w.bytes(rawWideString(titleUtf16Le));
    w.bytes(rawWideString("ok".getBytes(StandardCharsets.UTF_16LE)));
    w.u32(1);
    return w.toByteArray();
  }

  private static byte[] mentoringPayload(byte[] valueUtf16Le) {
    PacketWriter w = new PacketWriter();
    w.u32(1);
    w.bytes(rawWideString(valueUtf16Le));
    return w.toByteArray();
  }

  private static Packet guildContributionPacket(byte[] playerIdUtf16Le) {
    PacketWriter w = new PacketWriter();
    w.bytes(rawWideString(playerIdUtf16Le));
    w.u32(10);
    return new Packet(L020GuildPushCodec.OP_NOTICE_GUILD_CONTRIBUTION, w.toByteArray());
  }

  private static byte[] titleNpcCountPayload(byte[] npcIdUtf16Le) {
    PacketWriter w = new PacketWriter();
    w.bytes(rawWideString(npcIdUtf16Le));
    w.u32(3);
    return w.toByteArray();
  }

  private static Packet activeDailyTodoPacket(byte[] playerIdUtf16Le) {
    Packet valid = ActiveDailyTodoCodec.encode("A", List.of());
    byte[] validBody = valid.body();
    // "A" wstring takes 2(len) + 2('A') + 2(NUL) = 6 bytes; keep the valid empty array tail
    byte[] tail = new byte[validBody.length - 6];
    System.arraycopy(validBody, 6, tail, 0, tail.length);
    PacketWriter w = new PacketWriter();
    w.bytes(rawWideString(playerIdUtf16Le));
    w.bytes(tail);
    return new Packet(ActiveDailyTodoCodec.OPCODE, w.toByteArray());
  }

  private static void testStrictUtf16LeDecoders() {
    String validText = "剑魔Hero_OK_\uD83D\uDE00";
    byte[] validBytes = validText.getBytes(StandardCharsets.UTF_16LE);
    byte[] isolatedHigh = new byte[] {0x00, (byte) 0xD8};
    byte[] isolatedLow = new byte[] {0x00, (byte) 0xDC};
    byte[] embeddedNul = new byte[] {'A', 0x00, 0x00, 0x00, 'B', 0x00};

    // 1. L014PetitionWireCodec
    check(
        validText.equals(
            L014PetitionWireCodec.decodePayload(
                    L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION,
                    petitionPayloadWithTitle(validBytes))
                .title()),
        "L014PetitionWireCodec 正常解码合法中英/代理对");
    try {
      L014PetitionWireCodec.decodePayload(
          L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION, petitionPayloadWithTitle(isolatedHigh));
      throw new AssertionError("L014PetitionWireCodec 必须拒绝孤立高代理");
    } catch (DecodeException ex) {
      check(ex.error() == DecodeError.MALFORMED_UTF16, "L014PetitionWireCodec 返回 MALFORMED_UTF16");
    }
    rejects(
        () ->
            L014PetitionWireCodec.decodePayload(
                L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION,
                petitionPayloadWithTitle(isolatedLow)),
        DecodeException.class,
        "L014PetitionWireCodec 拒绝孤立低代理");
    rejects(
        () ->
            L014PetitionWireCodec.decodePayload(
                L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION,
                petitionPayloadWithTitle(embeddedNul)),
        DecodeException.class,
        "L014PetitionWireCodec 拒绝内嵌 NUL");

    // 2. L009FriendQueryCodec
    check(
        validText.equals(L009FriendQueryCodec.readWideString(new PacketReader(rawWideString(validBytes)))),
        "L009FriendQueryCodec 正常解码合法中英/代理对");
    rejects(
        () -> L009FriendQueryCodec.readWideString(new PacketReader(rawWideString(isolatedHigh))),
        IllegalArgumentException.class,
        "L009FriendQueryCodec 拒绝孤立高代理");
    rejects(
        () -> L009FriendQueryCodec.readWideString(new PacketReader(rawWideString(isolatedLow))),
        IllegalArgumentException.class,
        "L009FriendQueryCodec 拒绝孤立低代理");
    rejects(
        () -> L009FriendQueryCodec.readWideString(new PacketReader(rawWideString(embeddedNul))),
        IllegalArgumentException.class,
        "L009FriendQueryCodec 拒绝内嵌 NUL");

    // 3. L020MentoringInfoChangeCodec
    check(
        validText.equals(L020MentoringInfoChangeCodec.decodePayload(mentoringPayload(validBytes)).value()),
        "L020MentoringInfoChangeCodec 正常解码合法中英/代理对");
    rejects(
        () -> L020MentoringInfoChangeCodec.decodePayload(mentoringPayload(isolatedHigh)),
        IllegalArgumentException.class,
        "L020MentoringInfoChangeCodec 拒绝孤立高代理");
    rejects(
        () -> L020MentoringInfoChangeCodec.decodePayload(mentoringPayload(isolatedLow)),
        IllegalArgumentException.class,
        "L020MentoringInfoChangeCodec 拒绝孤立低代理");
    rejects(
        () -> L020MentoringInfoChangeCodec.decodePayload(mentoringPayload(embeddedNul)),
        IllegalArgumentException.class,
        "L020MentoringInfoChangeCodec 拒绝内嵌 NUL");

    // 4. L020GuildPushCodec
    check(
        validText.equals(
            L020GuildPushCodec.decodeNoticeGuildContribution(guildContributionPacket(validBytes))
                .playerId()),
        "L020GuildPushCodec 正常解码合法中英/代理对");
    rejects(
        () -> L020GuildPushCodec.decodeNoticeGuildContribution(guildContributionPacket(isolatedHigh)),
        IllegalArgumentException.class,
        "L020GuildPushCodec 拒绝孤立高代理");
    rejects(
        () -> L020GuildPushCodec.decodeNoticeGuildContribution(guildContributionPacket(isolatedLow)),
        IllegalArgumentException.class,
        "L020GuildPushCodec 拒绝孤立低代理");
    rejects(
        () -> L020GuildPushCodec.decodeNoticeGuildContribution(guildContributionPacket(embeddedNul)),
        IllegalArgumentException.class,
        "L020GuildPushCodec 拒绝内嵌 NUL");

    // 5. L020TitleCollectionCodec
    check(
        validText.equals(
            L020TitleCollectionCodec.decodeSummonNpcCollectCountsChanged(
                    titleNpcCountPayload(validBytes))
                .npcId()),
        "L020TitleCollectionCodec 正常解码合法中英/代理对");
    rejects(
        () ->
            L020TitleCollectionCodec.decodeSummonNpcCollectCountsChanged(
                titleNpcCountPayload(isolatedHigh)),
        IllegalArgumentException.class,
        "L020TitleCollectionCodec 拒绝孤立高代理");
    rejects(
        () ->
            L020TitleCollectionCodec.decodeSummonNpcCollectCountsChanged(
                titleNpcCountPayload(isolatedLow)),
        IllegalArgumentException.class,
        "L020TitleCollectionCodec 拒绝孤立低代理");
    rejects(
        () ->
            L020TitleCollectionCodec.decodeSummonNpcCollectCountsChanged(
                titleNpcCountPayload(embeddedNul)),
        IllegalArgumentException.class,
        "L020TitleCollectionCodec 拒绝内嵌 NUL");

    // 6. ActiveDailyTodoCodec
    check(
        validText.equals(ActiveDailyTodoCodec.decode(activeDailyTodoPacket(validBytes)).playerId()),
        "ActiveDailyTodoCodec 正常解码合法中英/代理对");
    rejects(
        () -> ActiveDailyTodoCodec.decode(activeDailyTodoPacket(isolatedHigh)),
        IllegalArgumentException.class,
        "ActiveDailyTodoCodec 拒绝孤立高代理");
    rejects(
        () -> ActiveDailyTodoCodec.decode(activeDailyTodoPacket(isolatedLow)),
        IllegalArgumentException.class,
        "ActiveDailyTodoCodec 拒绝孤立低代理");
    rejects(
        () -> ActiveDailyTodoCodec.decode(activeDailyTodoPacket(embeddedNul)),
        IllegalArgumentException.class,
        "ActiveDailyTodoCodec 拒绝内嵌 NUL");
  }

  public static void main(String[] args) {
    testL014InputSanitizerCsvAndResolution();
    testL014InputSanitizerPr986();
    testBroadcastTextSanitizer();
    testStrictUtf16LeDecoders();
    System.out.println("PASS: L150Run3ExpansionSanitizerTest assertions=" + passed);
  }
}

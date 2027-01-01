/* 【模块职责】回归验证 L019 独立公告文本净化器与 0x2DBC/0x4E4A 来源隔离编解码器。
 * 【上游入口与下游输出】直接调用 BroadcastTextSanitizer 与 L019S2cFrameCodec，无外部测试框架依赖，退出码 0 表示全部断言通过。
 * 【线程模型与不变量】主线程顺序执行纯函数与编解码回读断言，不触碰数据库或网络端口。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持中文保留词、伪造前缀、控制字符、HTML/BBCode 转义与协议来源隔离五组断言全覆盖。
 */
package org.jfzr.expansion;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.economy.ChatSync;
import org.jfzr.expansion.l019.BroadcastTextSanitizer;
import org.jfzr.expansion.l019.BroadcastTextSanitizer.Origin;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate;
import org.jfzr.expansion.l019.L019S2cFrameCodec;
import org.jfzr.expansion.l019.L019S2cFrameCodec.AnnonceNoticeType;
import org.jfzr.expansion.l019.L019S2cFrameCodec.AnnonceWorldNoticeFrame;
import org.jfzr.expansion.l019.L019S2cFrameCodec.BroadcastToWorldFrame;
import org.jfzr.expansion.l019.L019S2cFrameCodec.WorldBroadcastOrigin;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

public final class L019BroadcastSanitizerTest {
  private static int passed;

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("断言失败: " + label);
    }
    passed++;
  }

  private static void checkThrowsIae(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      passed++;
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException 但未抛出: " + label);
  }

  private static boolean hasRawMarkupOrControl(String value) {
    if (value == null) {
      return true;
    }
    if (value.contains("<") || value.contains(">") || value.contains("[") || value.contains("]")) {
      return true;
    }
    return BroadcastTextSanitizer.hasDisallowedCodePoint(value);
  }

  private static void testReservedSenderTitles() {
    List<String> spoofedNames =
        List.of(
            "【系统公告】",
            "［系 统］",
            "官方",
            "管理员",
            "客服",
            "运营",
            "版主",
            "ＧＭ",
            "[Notice]",
            "[GM]Admin",
            "SYSTEM:",
            "SYS\u200BTEM",
            "\u202E系统",
            "【系·统·公·告】");
    int charId = 100;
    for (String raw : spoofedNames) {
      String sanitized = BroadcastTextSanitizer.sanitizeSenderName(raw, charId++);
      check(sanitized.startsWith("Player:"), "伪造称谓应触发 Player: 隔离: raw=" + raw + ", got=" + sanitized);
      check(!hasRawMarkupOrControl(sanitized), "净化后角色名不得含原始标签或控制字符: " + sanitized);
    }

    List<String> normalNames =
        List.of("剑圣小明", "SystemHero", "Perfect", "Roommate", "Alice", "我的系统骑士", "剑魔\uD83D\uDE00");
    for (String raw : normalNames) {
      String sanitized = BroadcastTextSanitizer.sanitizeSenderName(raw, charId++);
      check(raw.equals(sanitized), "普通角色名不应被误伤: expected=" + raw + ", got=" + sanitized);
    }
  }

  private static void testPlayerBodyForgedPrefix() {
    List<String> forgedBodies =
        List.of(
            "【系统公告】恭喜中奖",
            "[系统公告]全服发奖",
            "［公告］停服维护",
            "系统公告：请点击",
            "【官方】福利兑换码",
            "【管理员】请联系我",
            "【客服】加群领奖",
            "[SYSTEM] free gold",
            "[notice] server reboot",
            "[gm] trade me",
            "SYSTEM: click here");
    for (String forged : forgedBodies) {
      checkThrowsIae(
          () -> BroadcastTextSanitizer.sanitizePlayerBody(forged, 120),
          "玩家正文伪造系统前缀必须被拒绝: " + forged);
    }

    List<String> allowedBodies =
        List.of(
            "这把武器强化系统真好玩",
            "大家看下今天的公告栏吗",
            "官方活动几点开始呀",
            "system is really smooth today");
    for (String allowed : allowedBodies) {
      String out = BroadcastTextSanitizer.sanitizePlayerBody(allowed, 120);
      check(allowed.equals(out), "正常含关键词的非前缀聊天应放行: " + allowed);
    }

    // GM/系统公告入口允许携带【系统公告】前缀
    String gmNotice = BroadcastTextSanitizer.sanitizeSystemNotice("【系统公告】今晚 22:00 停服维护", 240);
    check("【系统公告】今晚 22:00 停服维护".equals(gmNotice), "GM 系统公告应允许正常系统头前缀");
  }

  private static void testControlCharsAndFallback() {
    List<String> badBodies =
        List.of(
            "hello\rworld",
            "hello\nworld",
            "hello\tworld",
            "line\u2028sep",
            "para\u2029sep",
            "zero\u200Bwidth",
            "\nleading",
            "trailing\r",
            "iso\uD83Dhigh");
    for (String bad : badBodies) {
      checkThrowsIae(
          () -> BroadcastTextSanitizer.sanitizePlayerBody(bad, 120),
          "玩家正文含控制/换行/零宽/代理字符必须抛错: " + bad);
      checkThrowsIae(
          () -> BroadcastTextSanitizer.sanitizeSystemNotice(bad, 240),
          "GM 公告含控制/换行/零宽/代理字符必须抛错: " + bad);
    }

    check("BadName".equals(BroadcastTextSanitizer.sanitizeSenderName("Bad\r\n\t\u200B\u2028\u2029Name", 7)),
        "角色名控制字符应被剥离");
    check("IsoName".equals(BroadcastTextSanitizer.sanitizeSenderName("Iso\uD83DName", 8)),
        "角色名孤立代理对必须被剥离");
    check("Player#42".equals(BroadcastTextSanitizer.sanitizeSenderName("\r\n\t\u200B\u202E", 42)),
        "角色名剥离后全空应回退 Player#42");
    check("Player#43".equals(BroadcastTextSanitizer.sanitizeSenderName(null, 43)),
        "null 角色名应回退 Player#43");

    String longWithEmoji = "a".repeat(31) + "\uD83D\uDE00tail";
    String expectedEmoji = "a".repeat(31) + "\uD83D\uDE00";
    check(expectedEmoji.equals(BroadcastTextSanitizer.sanitizeSenderName(longWithEmoji, 44)),
        "角色名按码点截断不得拆断合法 emoji");
  }

  private static void testRichTextEscapingAndLengthBoundary() {
    String htmlInput = "<font color=\"#ff0000\">Hi</font> a & b";
    String expectedHtml = "&lt;font color=\"#ff0000\"&gt;Hi&lt;/font&gt; a &amp; b";
    String bbcodeInput = "[color=#ff0000]假公告[/color] [url=http://evil]点我[/url]";
    String expectedBbcode =
        "&#91;color=#ff0000&#93;假公告&#91;/color&#93; &#91;url=http://evil&#93;点我&#91;/url&#93;";

    String playerHtml = BroadcastTextSanitizer.sanitizePlayerBody(htmlInput, 120);
    String gmHtml = BroadcastTextSanitizer.sanitizeSystemNotice(htmlInput, 240);
    check(expectedHtml.equals(playerHtml), "玩家路径 GFx HTML 应转义: got=" + playerHtml);
    check(expectedHtml.equals(gmHtml), "GM 路径 GFx HTML 应转义: got=" + gmHtml);
    check(!hasRawMarkupOrControl(playerHtml) && !hasRawMarkupOrControl(gmHtml), "HTML 转义后无原始标签");

    String playerBb = BroadcastTextSanitizer.sanitizePlayerBody(bbcodeInput, 120);
    String gmBb = BroadcastTextSanitizer.sanitizeSystemNotice(bbcodeInput, 240);
    check(expectedBbcode.equals(playerBb), "玩家路径 BBCode 应转义: got=" + playerBb);
    check(expectedBbcode.equals(gmBb), "GM 路径 BBCode 应转义: got=" + gmBb);
    check(!hasRawMarkupOrControl(playerBb) && !hasRawMarkupOrControl(gmBb), "BBCode 转义后无原始方括号");

    // 长度上限校验应在实体展开前执行：10 个 '<' 在 maxCodePoints=10 时应放行，11 个应拒绝
    String tenBrackets = "<".repeat(10);
    String escapedTen = BroadcastTextSanitizer.sanitizeByOrigin(Origin.PLAYER_MEGAPHONE, tenBrackets, 10);
    check("&lt;".repeat(10).equals(escapedTen), "码点上限应在转义展开前校验");
    checkThrowsIae(
        () -> BroadcastTextSanitizer.sanitizePlayerBody("<".repeat(11), 10),
        "超过原始码点上限应被拒绝");
  }

  private static void testS2cFrameCodecIsolation() {
    // 0x2DBC 玩家事件喜报：Type == 1，角色名与目标道具名均净化
    Packet playerAnnonce =
        L019S2cFrameCodec.encodePlayerEventAnnoncePush(
            "【系统公告】", 99, 70, "+15 <font>炎魔剑</font> [b]");
    check(playerAnnonce.opcode() == L019S2cFrameCodec.OP_ANNONCE_WORLD_NOTICE, "0x2DBC opcode 匹配");
    AnnonceWorldNoticeFrame decodedPlayerAnnonce =
        L019S2cFrameCodec.decodeAnnoncePush(playerAnnonce);
    check(decodedPlayerAnnonce.type() == AnnonceNoticeType.PLAYER_EVENT, "玩家事件 Type 应为 PLAYER_EVENT");
    check(decodedPlayerAnnonce.type().wireCode() == 1, "玩家事件线缆 Type 应为 1");
    check("Player:【系统公告】".equals(decodedPlayerAnnonce.playerId()), "玩家事件 PlayerID 应触发防伪前缀");
    check(decodedPlayerAnnonce.level() == 70L, "玩家事件 Level 应保留");
    check(
        "+15 &lt;font&gt;炎魔剑&lt;/font&gt; &#91;b&#93;".equals(decodedPlayerAnnonce.targetItemName()),
        "玩家事件 TargetItemName 应完成富文本转义");

    // 0x2DBC GM 系统公告：Type == 2，允许系统头但强制富文本转义
    Packet gmAnnonce =
        L019S2cFrameCodec.encodeSystemAnnoncePush(
            "GM_Op", "【系统公告】请勿使用 [color=#f00]外挂[/color] <script>");
    AnnonceWorldNoticeFrame decodedGmAnnonce = L019S2cFrameCodec.decodeAnnoncePush(gmAnnonce);
    check(decodedGmAnnonce.type() == AnnonceNoticeType.SYSTEM_GM_NOTICE, "GM 公告 Type 应为 SYSTEM_GM_NOTICE");
    check(decodedGmAnnonce.type().wireCode() == 2, "GM 公告线缆 Type 应为 2");
    check("GM_Op".equals(decodedGmAnnonce.playerId()), "GM 公告操作员标签不得误加 Player: 前缀");
    check(
        "【系统公告】请勿使用 &#91;color=#f00&#93;外挂&#91;/color&#93; &lt;script&gt;"
            .equals(decodedGmAnnonce.targetItemName()),
        "GM 公告正文应转义 HTML 与 BBCode");
    check(!hasRawMarkupOrControl(decodedGmAnnonce.targetItemName()), "GM 公告回读无原始标签");

    // 0x4E4A 玩家世界喇叭：固定 ChannelName == "WORLD" 且强制玩家净化
    Packet playerWorld =
        L019S2cFrameCodec.encodePlayerBroadcastToWorld(
            "［系 统］", 108, "[color=#ff0]收材料[/color]", "standard", 0);
    check(playerWorld.opcode() == L019S2cFrameCodec.OP_BROADCAST_TO_WORLD, "0x4E4A opcode 匹配");
    BroadcastToWorldFrame decodedPlayerWorld = L019S2cFrameCodec.decodeBroadcastToWorld(playerWorld);
    check(decodedPlayerWorld.origin() == WorldBroadcastOrigin.PLAYER_WORLD, "玩家喇叭来源应为 PLAYER_WORLD");
    check("WORLD".equals(decodedPlayerWorld.channelName()), "玩家喇叭 ChannelName 必须固定为 WORLD");
    check("Player:［系 统］".equals(decodedPlayerWorld.playerId()), "玩家喇叭 PlayerId 应触发防伪前缀");
    check(
        "&#91;color=#ff0&#93;收材料&#91;/color&#93;".equals(decodedPlayerWorld.message()),
        "玩家喇叭 Message 应完成 BBCode 转义");
    check("standard".equals(decodedPlayerWorld.premiumType()), "玩家喇叭 PremiumType 应保留");
    check(decodedPlayerWorld.senderVipStepType() == 0, "玩家喇叭 SenderVipStepType 应保留");

    // 验证 0x4E4A 线缆字节与既有 ChatSync.encodeBroadcastToWorld 完全一致
    Packet baselineWire =
        ChatSync.encodeBroadcastToWorld(
            "WORLD",
            decodedPlayerWorld.playerId(),
            decodedPlayerWorld.message(),
            decodedPlayerWorld.premiumType(),
            decodedPlayerWorld.senderVipStepType());
    check(Arrays.equals(baselineWire.body(), playerWorld.body()), "0x4E4A 线缆字节应与 ChatSync 布局完全一致");

    // 玩家喇叭伪造系统前缀正文应被编码入口拒绝
    checkThrowsIae(
        () -> L019S2cFrameCodec.encodePlayerBroadcastToWorld("Alice", 109, "【系统公告】中奖了", "", 0),
        "0x4E4A 玩家入口必须拒绝伪造系统前缀正文");

    // 0x4E4A 系统级世界广播：固定 ChannelName == "SYSTEM_NOTICE" 且 SenderVipStepType == 0
    Packet systemWorld =
        L019S2cFrameCodec.encodeSystemBroadcastToWorld(
            "SYSTEM", "【系统公告】双倍经验已开启 [b]200%[/b]");
    BroadcastToWorldFrame decodedSystemWorld = L019S2cFrameCodec.decodeBroadcastToWorld(systemWorld);
    check(decodedSystemWorld.origin() == WorldBroadcastOrigin.SYSTEM_NOTICE, "系统广播来源应为 SYSTEM_NOTICE");
    check("SYSTEM_NOTICE".equals(decodedSystemWorld.channelName()), "系统广播 ChannelName 必须固定为 SYSTEM_NOTICE");
    check("SYSTEM".equals(decodedSystemWorld.playerId()), "系统广播标签应保持 SYSTEM");
    check(
        "【系统公告】双倍经验已开启 &#91;b&#93;200%&#91;/b&#93;".equals(decodedSystemWorld.message()),
        "系统广播正文应转义 BBCode");
    check(decodedSystemWorld.senderVipStepType() == 0, "系统广播 SenderVipStepType 必须为 0");
  }

  private static void testAnnonceNoticeTypeUniqueness() {
    Set<Integer> seenCodes = new HashSet<>();
    for (AnnonceNoticeType type : AnnonceNoticeType.values()) {
      check(seenCodes.add(type.wireCode()), "0x2DBC Type 枚举 wireCode 必须全局唯一: " + type);
      check(
          AnnonceNoticeType.fromWireCode(type.wireCode()) == type,
          "fromWireCode 往返应一致: " + type);
    }
    check(
        AnnonceNoticeType.RARE_DROP.wireCode() != AnnonceNoticeType.SYSTEM_GM_NOTICE.wireCode(),
        "稀有掉落不得与 SYSTEM_GM_NOTICE(2) 冲突");
    check(
        EnhanceRareDropBroadcastGate.NOTICE_TYPE_RARE_DROP == AnnonceNoticeType.RARE_DROP.wireCode(),
        "Gate 稀有掉落常量应与 AnnonceNoticeType.RARE_DROP 一致");
    check(
        EnhanceRareDropBroadcastGate.NOTICE_TYPE_ENHANCE == AnnonceNoticeType.ENHANCE.wireCode(),
        "Gate 强化常量应与 AnnonceNoticeType.ENHANCE 一致");
    checkThrowsIae(() -> AnnonceNoticeType.fromWireCode(0), "未知 0x2DBC Type=0 必须拒绝");
    checkThrowsIae(() -> AnnonceNoticeType.fromWireCode(99), "未知 0x2DBC Type=99 必须拒绝");
  }

  private static void testEnhanceAndRareDropResultItemNamesRoundTrip() {
    Packet enhancePkt =
        L019S2cFrameCodec.encodeEnhanceAnnoncePush(
            "<color=#f00>GM</color>", 201, 15, "[b]【系统公告】[/b]", 123456L);
    AnnonceWorldNoticeFrame enhanceFrame = L019S2cFrameCodec.decodeAnnoncePush(enhancePkt);
    check(enhanceFrame.type() == AnnonceNoticeType.ENHANCE, "强化公告应解码为 ENHANCE");
    check("&lt;color=#f00&gt;GM&lt;/color&gt;".equals(enhanceFrame.playerId()), "强化公告角色名 HTML 应转义");
    check("&#91;b&#93;【系统公告】&#91;/b&#93;".equals(enhanceFrame.targetItemName()), "强化公告道具名 BBCode 应转义");
    check(enhanceFrame.linkItemRdbSerial() == 123456L, "强化公告 LinkItemRdbSerial 应往返一致");
    Map<String, Object> rawEnhance =
        P12BinaryWireCodec.decodeS2c(L019S2cFrameCodec.OP_ANNONCE_WORLD_NOTICE, enhancePkt.body());
    check(Long.valueOf(0L).equals(rawEnhance.get("ResultItemNames")), "0x2DBC ResultItemNames 应为空数组 0");

    Packet dropPkt =
        L019S2cFrameCodec.encodeRareDropAnnoncePush(
            "【系统公告】", 202, "<color=#f00>炎魔刃</color>", 654321L, 8888L);
    AnnonceWorldNoticeFrame dropFrame = L019S2cFrameCodec.decodeAnnoncePush(dropPkt);
    check(dropFrame.type() == AnnonceNoticeType.RARE_DROP, "稀有掉落公告应解码为 RARE_DROP");
    check("Player:【系统公告】".equals(dropFrame.playerId()), "稀有掉落伪造称谓应加 Player: 前缀");
    check("&lt;color=#f00&gt;炎魔刃&lt;/color&gt;".equals(dropFrame.targetItemName()), "稀有掉落道具名 HTML 应转义");
    check(dropFrame.level() == 0L && dropFrame.gold() == 8888L, "稀有掉落 Level=0 且 Gold 往返一致");
    Map<String, Object> rawDrop =
        P12BinaryWireCodec.decodeS2c(L019S2cFrameCodec.OP_ANNONCE_WORLD_NOTICE, dropPkt.body());
    check(Long.valueOf(0L).equals(rawDrop.get("ResultItemNames")), "稀有掉落 0x2DBC ResultItemNames 应为空数组 0");

    Packet dispatchedDrop =
        L019S2cFrameCodec.encodeAnnoncePush(AnnonceNoticeType.RARE_DROP, "Hero", 203, 0, "AbyssOrb");
    check(
        L019S2cFrameCodec.decodeAnnoncePush(dispatchedDrop).type() == AnnonceNoticeType.RARE_DROP,
        "encodeAnnoncePush(RARE_DROP) 往返应保持 RARE_DROP");
  }

  public static void main(String[] args) {
    testReservedSenderTitles();
    testPlayerBodyForgedPrefix();
    testControlCharsAndFallback();
    testRichTextEscapingAndLengthBoundary();
    testS2cFrameCodecIsolation();
    testAnnonceNoticeTypeUniqueness();
    testEnhanceAndRareDropResultItemNamesRoundTrip();
    System.out.println("PASS: L019BroadcastSanitizerTest assertions=" + passed);
  }
}

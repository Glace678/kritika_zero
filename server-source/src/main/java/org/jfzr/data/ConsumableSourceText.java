// 【模块职责】一次消耗品或礼包导入共用一个字符缓冲，避免大 XML 同时保留多份字符串。
// 【上游入口与下游输出】ConsumableMigration 提供原文件字节；DOM 或 SAX 在本轮完整读完返回的 Reader。
// 【线程模型与不变量】只归本次同步导入所有，下份文件才覆盖缓冲；坏字节替换和 BOM 规则与原导入一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】只有带 BOM 的 UTF-16LE 是宽编码；修改后跑真实两类缺行补导与全库账本对比。
package org.jfzr.data;

import java.io.CharArrayReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

final class ConsumableSourceText {
  private char[] characters = new char[0];
  private final CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
  private final CharsetDecoder utf16 = StandardCharsets.UTF_16LE.newDecoder()
      .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);

  Reader characters(byte[] bytes) throws IOException {
    boolean wide = bytes.length >= 2 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe;
    int prefix = 0;
    if (wide) {
      prefix = 2;
    } else if (bytes.length >= 3 && bytes[0] == (byte) 0xef
        && bytes[1] == (byte) 0xbb && bytes[2] == (byte) 0xbf) {
      prefix = 3;
    }
    int length = bytes.length - prefix;
    int capacity = wide ? (length >>> 1) + (length & 1) : length;
    if (capacity > characters.length) {
      characters = new char[capacity];
    }
    var decoder = wide ? utf16 : utf8;
    var chars = CharBuffer.wrap(characters);
    var payload = ByteBuffer.wrap(bytes, prefix, length);
    if (!decoder.reset().decode(payload, chars, true).isUnderflow() || !decoder.flush(chars).isUnderflow()) {
      throw new IOException("Consumable XML exceeds decoded character capacity");
    }
    return new CharArrayReader(characters, 0, chars.position());
  }
}

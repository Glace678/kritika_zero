// 【模块职责】从原始字节读取 UTF-8 或带 BOM 的 UTF-16 资源 XML。
// 【上下游】战斗表要求严格解码；历史图鉴继续容忍坏字节和首标签前的旧前缀。
// 【线程与不变量】四种编码描述只读，不共用有状态的字符解码器。
// 【修改指南】不要修改图鉴字段、字符替换策略或调用方各自的 DOM 配置。
package org.jfzr.data;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ResourceXmlText {
  public record Encoding(Charset charset, int prefix) {}

  private static final Encoding UTF8 = new Encoding(StandardCharsets.UTF_8, 0);
  private static final Encoding UTF8_BOM = new Encoding(StandardCharsets.UTF_8, 3);
  private static final Encoding UTF16_LE = new Encoding(StandardCharsets.UTF_16LE, 2);
  private static final Encoding UTF16_BE = new Encoding(StandardCharsets.UTF_16BE, 2);

  private ResourceXmlText() {}

  public static Encoding bomOrUtf8(byte[] raw) {
    if (raw.length >= 2 && raw[0] == (byte) 0xFF && raw[1] == (byte) 0xFE) {
      return UTF16_LE;
    }
    if (raw.length >= 2 && raw[0] == (byte) 0xFE && raw[1] == (byte) 0xFF) {
      return UTF16_BE;
    }
    if (raw.length >= 3 && raw[0] == (byte) 0xEF && raw[1] == (byte) 0xBB && raw[2] == (byte) 0xBF) {
      return UTF8_BOM;
    }
    return UTF8;
  }

  public static String decodeStrict(byte[] raw) throws CharacterCodingException {
    Encoding format = bomOrUtf8(raw);
    ByteBuffer payload = ByteBuffer.wrap(raw, format.prefix(), raw.length - format.prefix());
    return format.charset().newDecoder().decode(payload).toString();
  }

  /** BOM-aware decoding with replacement, without removing any leading text. */
  public static String decodeText(byte[] raw) {
    Encoding format = bomOrUtf8(raw);
    return new String(raw, format.prefix(), raw.length - format.prefix(), format.charset());
  }

  public static String readCatalog(Path path) throws IOException {
    String text = decodeText(Files.readAllBytes(path));
    int firstTag = text.indexOf('<');
    return firstTag > 0 ? text.substring(firstTag) : text;
  }
}

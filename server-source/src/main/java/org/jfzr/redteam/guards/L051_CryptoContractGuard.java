// 【模块职责】提供 L051 加密契约守护：fail-closed 加密器装配、只读 S-box 快照、会话非明文强断言与统一切片边界检查。
// 【上游入口与下游输出】供 CryptorFactory、GameContext、SboxCryptor 与 IdentityCryptor 接线调用；违规时拒绝降级并触发关链或抛错。
// 【线程模型与不变量】无共享可变状态，线程安全；cryptEnabled==true 时 enc/dec 必须为非 identity 的 SboxCryptor，S-box 快照与输入切片严禁越界或污染静态表。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后编译并运行 org.jfzr.redteam.fuzz.CryptoFrameFuzzTest 及 server-source/test.py 验证契约与原版 S-box 往返。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import java.util.Objects;
import java.util.function.Supplier;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L051_CryptoContractGuard {
  private static final Logger log = LoggerFactory.getLogger(L051_CryptoContractGuard.class);

  private L051_CryptoContractGuard() {}

  public static SboxCryptor requireClientUplink(int key) {
    return requireCryptor(() -> SboxCryptor.forClientUplink(key), "client-uplink");
  }

  public static SboxCryptor requireServerDownlink(int key) {
    return requireCryptor(() -> SboxCryptor.forServerDownlink(key), "server-downlink");
  }

  public static SboxCryptor requireCryptor(Supplier<SboxCryptor> supplier, String direction) {
    Objects.requireNonNull(supplier, "supplier");
    String dir = direction == null ? "unknown" : direction;
    try {
      SboxCryptor cryptor = supplier.get();
      if (cryptor == null || cryptor.isIdentity()) {
        throw new IllegalStateException(
            "L051 fail-closed: " + dir + " SboxCryptor assembly returned null or identity");
      }
      return cryptor;
    } catch (IllegalStateException failure) {
      log.error("[L051] {} 加密器装配失败，拒绝静默降级明文: {}", dir, failure.getMessage());
      throw failure;
    } catch (RuntimeException failure) {
      log.error("[L051] {} 加密器装配异常，拒绝静默降级明文: {}", dir, failure.getMessage());
      throw new IllegalStateException(
          "L051 fail-closed: " + dir + " SboxCryptor unavailable: " + failure.getMessage(),
          failure);
    }
  }

  public static void assertNonPlaintextSession(Session session) {
    Objects.requireNonNull(session, "session");
    if (!session.cryptEnabled()) {
      return;
    }
    ICryptor enc = session.enc();
    ICryptor dec = session.dec();
    if (isValidEncryptedCryptor(enc) && isValidEncryptedCryptor(dec)) {
      return;
    }
    String message =
        "L051 fail-closed: cryptEnabled=true session ["
            + session.id()
            + "] has non-Sbox or identity cryptor (enc="
            + describeCryptor(enc)
            + ", dec="
            + describeCryptor(dec)
            + ")";
    log.error("[L051] {}，立即强制关链", message);
    Channel channel = session.channel();
    if (channel != null) {
      channel.close();
    }
    throw new IllegalStateException(message);
  }

  public static byte[] safeEncodeTableCopy() {
    return safeTableSnapshot(SboxCryptor.encodeTable());
  }

  public static byte[] safeDecodeTableCopy() {
    return safeTableSnapshot(SboxCryptor.decodeTable());
  }

  public static byte[] safeTableSnapshot(byte[] table) {
    if (table == null || table.length != SboxCryptor.TABLE_SIZE) {
      int actualLength = table == null ? -1 : table.length;
      throw new IllegalStateException(
          "L051 fail-closed: S-box table invalid length "
              + actualLength
              + ", expected "
              + SboxCryptor.TABLE_SIZE);
    }
    return table.clone();
  }

  public static void requireValidSlice(byte[] payload, int offset, int length) {
    Objects.requireNonNull(payload, "payload");
    Objects.checkFromIndexSize(offset, length, payload.length);
  }

  public static byte[] safeSliceTransform(
      ICryptor cryptor, boolean encode, byte[] payload, int offset, int length) {
    Objects.requireNonNull(cryptor, "cryptor");
    requireValidSlice(payload, offset, length);
    if (encode) {
      return cryptor.encode(payload, offset, length);
    }
    return cryptor.decode(payload, offset, length);
  }

  private static boolean isValidEncryptedCryptor(ICryptor cryptor) {
    return cryptor instanceof SboxCryptor && !cryptor.isIdentity();
  }

  private static String describeCryptor(ICryptor cryptor) {
    if (cryptor == null) {
      return "null";
    }
    return cryptor.getClass().getSimpleName()
        + "("
        + cryptor.name()
        + ", identity="
        + cryptor.isIdentity()
        + ")";
  }
}

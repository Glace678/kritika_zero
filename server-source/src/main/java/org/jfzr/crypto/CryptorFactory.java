package org.jfzr.crypto;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CryptorFactory {
  private static final Logger log = LoggerFactory.getLogger(CryptorFactory.class);

  private CryptorFactory() {
  }

  public static ICryptor clientUplink(int var0) {
    try {
      return SboxCryptor.forClientUplink(var0);
    } catch (RuntimeException var2) {
      log.error("DefaultCryptor(\u4e0a\u884c\u89e3\u5bc6) \u4e0d\u53ef\u7528\uff0c\u964d\u7ea7\u660e\u6587: {}", var2.getMessage());
      return new IdentityCryptor();
    }
  }

  public static ICryptor serverDownlink(int var0) {
    try {
      return SboxCryptor.forServerDownlink(var0);
    } catch (RuntimeException var2) {
      log.error("DefaultCryptor(\u4e0b\u884c\u52a0\u5bc6) \u4e0d\u53ef\u7528\uff0c\u964d\u7ea7\u660e\u6587: {}", var2.getMessage());
      return new IdentityCryptor();
    }
  }
}

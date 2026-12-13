package org.jfzr.crypto;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CryptorFactory {
  private static final Logger log = LoggerFactory.getLogger(CryptorFactory.class);

  private CryptorFactory() {}

  public static ICryptor clientUplink(int clientUplinkIndex) {
    try {
      return SboxCryptor.forClientUplink(clientUplinkIndex);
    } catch (RuntimeException runtimeException) {
      log.error(
          "DefaultCryptor(\u4e0a\u884c\u89e3\u5bc6) \u4e0d\u53ef\u7528\uff0c\u964d\u7ea7\u660e\u6587: {}",
          runtimeException.getMessage());
      return new IdentityCryptor();
    }
  }

  public static ICryptor serverDownlink(int serverDownlinkIndex) {
    try {
      return SboxCryptor.forServerDownlink(serverDownlinkIndex);
    } catch (RuntimeException runtimeException) {
      log.error(
          "DefaultCryptor(\u4e0b\u884c\u52a0\u5bc6) \u4e0d\u53ef\u7528\uff0c\u964d\u7ea7\u660e\u6587: {}",
          runtimeException.getMessage());
      return new IdentityCryptor();
    }
  }
}

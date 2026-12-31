// 【模块职责】给自有连接提供协议方向对应的转换器。
// 【上游入口与下游输出】连接初始化调用工厂，取得上行或下行的 ICryptor 实例。
// 【线程模型与不变量】转换器归属连接生命周期，不在并行连接间混用会话状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整装配后仅运行自有合成夹具的正常往返。
package org.jfzr.crypto;

import java.util.function.IntFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CryptorFactory {
  private static final Logger log = LoggerFactory.getLogger(CryptorFactory.class);

  private CryptorFactory() {}

  public static ICryptor clientUplink(int clientUplinkIndex) {
    return clientUplink(clientUplinkIndex, SboxCryptor::forClientUplink);
  }

  public static ICryptor clientUplinkWithReplayWindow(int clientUplinkIndex) {
    return create("上行解密", clientUplinkIndex, SboxCryptor::forClientUplinkWithReplayWindow);
  }

  public static ICryptor serverDownlink(int serverDownlinkIndex) {
    return serverDownlink(serverDownlinkIndex, SboxCryptor::forServerDownlink);
  }

  static ICryptor clientUplink(int key, IntFunction<ICryptor> supplier) {
    return create("上行解密", key, supplier);
  }

  static ICryptor serverDownlink(int key, IntFunction<ICryptor> supplier) {
    return create("下行加密", key, supplier);
  }

  private static ICryptor create(String direction, int key, IntFunction<ICryptor> supplier) {
    if (supplier == null) {
      log.error("DefaultCryptor({}) 构造器为空，拒绝明文降级", direction);
      throw new IllegalStateException("DefaultCryptor(" + direction + ") 构造器为空");
    }

    ICryptor cryptor;
    try {
      cryptor = supplier.apply(key);
    } catch (RuntimeException runtimeException) {
      log.error(
          "DefaultCryptor({}) 不可用，拒绝明文降级: {}",
          direction,
          runtimeException.getMessage(),
          runtimeException);
      if (runtimeException instanceof IllegalStateException illegalState) {
        throw illegalState;
      }
      throw new IllegalStateException(
          "DefaultCryptor(" + direction + ") 不可用: " + runtimeException.getMessage(),
          runtimeException);
    }

    if (cryptor == null || cryptor.isIdentity()) {
      String detail = cryptor == null ? "返回空实例" : "返回明文转换器(" + cryptor.name() + ")";
      log.error("DefaultCryptor({}) 非法实现({})，拒绝明文降级", direction, detail);
      throw new IllegalStateException("DefaultCryptor(" + direction + ") 非法实现: " + detail);
    }

    return cryptor;
  }
}

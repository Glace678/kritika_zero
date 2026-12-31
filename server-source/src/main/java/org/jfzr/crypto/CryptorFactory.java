// 【模块职责】给自有连接提供协议方向对应的转换器。
// 【上游入口与下游输出】连接初始化调用工厂，取得上行或下行的 ICryptor 实例。
// 【线程模型与不变量】转换器归属连接生命周期，不在并行连接间混用会话状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整装配后仅运行自有合成夹具的正常往返。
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
          "DefaultCryptor(上行解密) 初始化失败，拒绝明文降级: {}",
          runtimeException.getMessage(),
          runtimeException);
      if (runtimeException instanceof IllegalStateException illegalState) {
        throw illegalState;
      }
      throw new IllegalStateException(
          "DefaultCryptor(上行解密) 初始化失败: " + runtimeException.getMessage(),
          runtimeException);
    }
  }

  public static ICryptor serverDownlink(int serverDownlinkIndex) {
    try {
      return SboxCryptor.forServerDownlink(serverDownlinkIndex);
    } catch (RuntimeException runtimeException) {
      log.error(
          "DefaultCryptor(下行加密) 初始化失败，拒绝明文降级: {}",
          runtimeException.getMessage(),
          runtimeException);
      if (runtimeException instanceof IllegalStateException illegalState) {
        throw illegalState;
      }
      throw new IllegalStateException(
          "DefaultCryptor(下行加密) 初始化失败: " + runtimeException.getMessage(),
          runtimeException);
    }
  }
}

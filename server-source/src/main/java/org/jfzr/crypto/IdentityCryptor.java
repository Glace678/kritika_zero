// 【模块职责】提供显式选择的原样字节转换实现。
// 【上游入口与下游输出】调用者通过 ICryptor 读写已有字节并可请求独立实例。
// 【线程模型与不变量】不维护转换轨迹；必须保留输入顺序和长度契约。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后只在自有合法夹具验证原样转交。
package org.jfzr.crypto;

import java.util.Arrays;

public final class IdentityCryptor implements ICryptor {
  public static final IdentityCryptor INSTANCE = new IdentityCryptor();

  public IdentityCryptor() {}

  @Override
  public String name() {
    return "identity";
  }

  @Override
  public boolean isIdentity() {
    return true;
  }

  @Override
  public byte[] encode(byte[] payload, int encodeIndex, int inputEncodeIndex) {
    return inputEncodeIndex == payload.length && encodeIndex == 0
        ? (byte[]) payload.clone()
        : Arrays.copyOfRange(payload, encodeIndex, encodeIndex + inputEncodeIndex);
  }

  @Override
  public byte[] decode(byte[] payload, int decodeIndex, int inputDecodeIndex) {
    return this.encode(payload, decodeIndex, inputDecodeIndex);
  }

  @Override
  public ICryptor fresh() {
    return new IdentityCryptor();
  }
}

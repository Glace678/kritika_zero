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

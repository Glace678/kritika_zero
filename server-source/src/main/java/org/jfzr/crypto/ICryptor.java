package org.jfzr.crypto;

public interface ICryptor {
  String name();

  default boolean isIdentity() {
    return false;
  }

  byte[] encode(byte[] var1, int var2, int var3);

  byte[] decode(byte[] var1, int var2, int var3);

  ICryptor fresh();
}

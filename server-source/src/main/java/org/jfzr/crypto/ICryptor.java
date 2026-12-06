package org.jfzr.crypto;

public interface ICryptor {
  String name();

  default boolean isIdentity() {
    return false;
  }

  byte[] encode(byte[] var1, int var2, int var3);

  byte[] decode(byte[] var1, int var2, int var3);

  default void encodeInPlace(byte[] frame, int offset, int length) {
    byte[] result = encode(frame, offset, length);
    System.arraycopy(result, 0, frame, offset, length);
  }
  default void decodeInPlace(byte[] frame, int offset, int length) {
    byte[] result = decode(frame, offset, length);
    System.arraycopy(result, 0, frame, offset, length);
  }

  ICryptor fresh();
}

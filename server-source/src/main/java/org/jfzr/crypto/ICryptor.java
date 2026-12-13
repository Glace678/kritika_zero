package org.jfzr.crypto;

public interface ICryptor {
  String name();

  default boolean isIdentity() {
    return false;
  }

  byte[] encode(byte[] payload, int encodeIndex, int inputEncodeIndex);

  byte[] decode(byte[] payload, int decodeIndex, int inputDecodeIndex);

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

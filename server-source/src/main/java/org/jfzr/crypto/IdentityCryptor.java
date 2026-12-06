package org.jfzr.crypto;

import java.util.Arrays;

public final class IdentityCryptor implements ICryptor {
  public static final IdentityCryptor INSTANCE = new IdentityCryptor();

  public IdentityCryptor() {
  }

  @Override
  public String name() {
    return "identity";
  }

  @Override
  public boolean isIdentity() {
    return true;
  }

  @Override
  public byte[] encode(byte[] var1, int var2, int var3) {
    return var3 == var1.length && var2 == 0 ? (byte[])var1.clone() : Arrays.copyOfRange(var1, var2, var2 + var3);
  }

  @Override
  public byte[] decode(byte[] var1, int var2, int var3) {
    return this.encode(var1, var2, var3);
  }

  @Override
  public ICryptor fresh() {
    return new IdentityCryptor();
  }
}

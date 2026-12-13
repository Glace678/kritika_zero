package org.jfzr.protocol;

public final class ItemHash {
  private ItemHash() {}

  public static int of(String ofKey) {
    if (ofKey != null && !ofKey.isEmpty()) {
      int number = 0;

      for (int index = 0; index < ofKey.length() && ofKey.charAt(index) != 0; index++) {
        number = number * 65599 + ofKey.charAt(index);
      }

      return number;
    } else {
      throw new IllegalArgumentException("Missing item definition id");
    }
  }
}

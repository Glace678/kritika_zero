package org.jfzr.util;

public final class SlotKey {
  private SlotKey() {}

  public static int of(int ofIndex) {
    String index = "item_" + ofIndex;
    int number = 0;

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      number = (index.charAt(currentIndex) % 31 + number * 31) % 64000000;
    }

    return number & 65535;
  }
}

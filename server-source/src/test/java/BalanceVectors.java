import org.jfzr.balance.SoloEconomy;

class BalanceVectors {
  public static void main(String[] args) {
    for (int l = 1; l <= 150; l++) {
      for (int e = 0; e <= 20; e++) {
        System.out.println(SoloEconomy.enhanceFee(l, e));
      }
    }

    for (int miss = 0; miss <= 10; miss++) {
      for (int e = 0; e <= 20; e++) {
        System.out.println(SoloEconomy.enhanceChance(e, miss));
      }
    }

    for (int l = 1; l <= 150; l++) {
      for (String grade :
          new String[] {
            "LOW",
            "MIDDLE",
            "HIGH",
            "RARE",
            "RARE1",
            "RARE2",
            "RARE3",
            "LEGENDARY",
            "MYTH",
            "HEAVEN",
            "HiGH",
            "Low"
          }) {
        for (String category :
            new String[] {
              "COMMON",
              "CONSUME",
              "MATERIAL",
              "EQUIPMENT",
              "WEAPON",
              "ARMOR",
              "ACCESSORY",
              "UNKNOWN"
            }) {
          System.out.println(SoloEconomy.sell(l, grade, category));
        }
      }
    }
  }
}

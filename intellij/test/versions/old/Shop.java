package versions;

class Shop {
  final Desk desk = new Desk();
  Payment payment;

  boolean known() { return desk != null; }

  void sell(String item) {
    desk.greet(item);
    desk.stamp(item);
    if (item.isEmpty()) {
      desk.greet("nobody");
    }
    new Ledger().write(item);
    payment.pay(1);
    if (known()) {
      desk.count("loud");
    }
    desk.close();
  }
}

interface Payment { void pay(int amount); }

class Cash implements Payment {
  public void pay(int amount) { System.out.println(amount); System.out.println(); }
}

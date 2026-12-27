package versions;

class Shop {
  final Desk desk = new Desk();
  Payment payment;

  boolean known() { return desk != null; }

  void sell(String item) {
    desk.greet(item.strip());
    if (item.isEmpty() || item == null) {
      desk.greet("nobody");
      desk.close();
    }
    synchronized (this) {
      new Archive().keep(item);
    }
    payment.pay(1);
    desk.count("quiet");
    desk.close();
  }
}

interface Payment { void pay(int amount); }

class Cash implements Payment {
  public void pay(int amount) { System.out.println(amount); System.out.println(); }
}

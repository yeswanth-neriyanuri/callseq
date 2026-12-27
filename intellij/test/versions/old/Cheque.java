package versions;

/** Is deleted later, after which there is only one kind of payment. */
class Cheque implements Payment {
  public void pay(int amount) { System.out.println(); System.out.println(amount); }
}

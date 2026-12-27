package mix;

/** The Java side. */
class Box {
  Label label;

  void open(String name) {
    new Shelf(Runnable::run, null).step(1);
    label.print(2);
    ShelfKt.shout(name);
  }
}

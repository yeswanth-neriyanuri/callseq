package runs;

/** Is run by test.sh to have real coverage and a real profile of it. */
public class Mill {
  static double sum;

  public static void main(String[] args) throws Exception {
    long end = System.nanoTime() + Long.parseLong(args[0]) * 1_000_000;
    do {
      new Mill().grind(args.length);
    } while (System.nanoTime() < end);
    var thread = new Thread(() -> later());
    thread.start();
    thread.join();
  }

  void grind(int grains) {
    if (grains > 5) {
      explode();
    }
    slow();
    fast();
    Runnable stir = () -> stir();
    stir.run();
  }

  void slow() { work(900_000); work(900_000); }
  void fast() { work(300_000); work(300_000); }
  void stir() { work(10); work(10); }
  void explode() { work(1); work(1); }
  static void later() { work(1); work(1); }

  static void work(int times) {
    for (int i = 0; i < times; i++) sum += Math.sqrt(i);
    System.identityHashCode(sum);
  }
}

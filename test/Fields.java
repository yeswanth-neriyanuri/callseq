import java.util.concurrent.atomic.AtomicInteger;

/** Ways to use the fields that methods share. */
class Fields {
  static final int LIMIT = 3;
  final AtomicInteger hits = new AtomicInteger();
  final String name = "fixed";
  volatile boolean ready;
  int count;
  Fields next;

  void entry(int by) {
    count = compute(by);
    setReady(true);
    if (count > LIMIT) {
      count++;
      next.count += by;
    }
    synchronized (this) {
      ready = name.isEmpty();
    }
    hits.incrementAndGet();
    int local = by;
    local++;
    if (hits.get() > by) return;
    leaf();
    idle();
  }

  int compute(int by) { System.out.println(); return by + LIMIT; }
  void setReady(boolean value) { ready = value; }
  boolean isReady() { return ready; }
  void leaf() { next = null; count = 0; }
  void idle() { isReady(); System.out.println(); }
}

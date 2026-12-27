import java.util.concurrent.Executor;

/** Different ways to reach Paths.goal. */
class Paths {
  final Runnable stored = () -> viaField();
  final Cleaner cleaner = new Cleaner();
  final Store store = new BigStore();
  Executor executor;
  final Object lock = new Object();

  void direct(boolean ready) {
    unrelated();
    if (ready) middle();
    unrelated();
  }
  void locked() { synchronized (lock) { middle(); } }
  void middle() { unrelated(); goal(); }
  void inTask() { executor.execute(cleaner); }
  void inLambda() { executor.execute(() -> goal()); }
  void throughField() { stored.run(); }
  void viaField() { goal(); }
  void throughInterface() { store.save(); }
  void throughOther() { new NoStore().save(); }
  void unrelated() { System.out.println(); }
  void unrelatedToo() { unrelated(); unrelated(); }

  void goal() { unrelated(); System.out.println(); }

  class Cleaner implements Runnable {
    @Override public void run() { goal(); }
  }
  interface Store { void save(); }
  class BigStore implements Store {
    @Override public void save() { goal(); }
  }
  class NoStore implements Store {
    @Override public void save() { unrelated(); unrelated(); }
  }
}

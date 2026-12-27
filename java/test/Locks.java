import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;

/** Ways to hold a lock, and to leave the thread that holds it. */
class Locks {
  final ReentrantLock lock = new ReentrantLock();
  final ConcurrentHashMap<String, String> map = new ConcurrentHashMap<>();
  Executor executor;

  void entry(String key) {
    free();
    lock.lock();
    try {
      held();
      executor.execute(new Job2());
      executor.execute(() -> inTask());
    } finally {
      lock.unlock();
    }
    free();
    if (lock.tryLock()) {
      try {
        held();
      } finally {
        lock.unlock();
      }
    } else {
      free();
    }
    synchronized (key) {
      heldKey();
    }
    map.compute(key, (k, v) -> { heldEntry(); return v; });
    guarded();
    bail();
    lock.lock();
    lock.unlock();
    free();
  }

  void bail() {
    if (!lock.tryLock()) {
      return;
    }
    held();
    if (map.isEmpty()) {
      lock.unlock();
      return;
    }
    held();
    lock.unlock();
    free();
  }

  synchronized void guarded() { heldThis(); }
  void free() { System.out.println(); }
  void held() { System.out.println(); }
  void heldKey() { System.out.println(); }
  void heldEntry() { System.out.println(); }
  void heldThis() { System.out.println(); }
  void inTask() { System.out.println(); }

  class Job2 implements Runnable {
    @Override public void run() { inTask(); lock.lock(); held(); lock.unlock(); }
  }
}

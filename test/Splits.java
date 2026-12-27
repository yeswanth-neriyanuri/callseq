import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

/** Locks with modes, locks that one method takes and another releases, and mistakes with locks. */
class Splits {
  final ReentrantReadWriteLock both = new ReentrantReadWriteLock();
  final Lock reading = both.readLock();
  final StampedLock stamped = new StampedLock();
  final ReentrantLock one = new ReentrantLock();
  final ReentrantLock two = new ReentrantLock();
  final ConcurrentHashMap<String, String> map = new ConcurrentHashMap<>();
  final CountDownLatch latch = new CountDownLatch(1);

  void modes() {
    reading.lock();
    try { work(1); } finally { reading.unlock(); }
    both.writeLock().lock();
    try { work(2); } finally { both.writeLock().unlock(); }
    long stamp = stamped.tryOptimisticRead();
    work(3);
    if (!stamped.validate(stamp)) {
      stamp = stamped.readLock();
      try { work(4); } finally { stamped.unlockRead(stamp); }
    }
    long write = stamped.tryWriteLock();
    if (write == 0L) return;
    try { work(5); } finally { stamped.unlock(write); }
    work(6);
  }

  void split() {
    acquire();
    work(1);
    release();
    work(2);
    if (tryAcquire()) {
      work(3);
      release();
    }
    boolean locked = two.tryLock();
    try {
      if (locked) work(4);
    } finally {
      if (locked) two.unlock();
    }
    work(5);
  }

  void acquire() { one.lock(); }
  void release() { one.unlock(); }
  boolean tryAcquire() { return one.tryLock(); }

  void mistakes() throws InterruptedException {
    first();
    second();
    one.lock();
    work(1);
    one.unlock();
    long outer = stamped.writeLock();
    try {
      long inner = stamped.readLock();
      try { work(2); } finally { stamped.unlockRead(inner); }
    } finally { stamped.unlockWrite(outer); }
    reading.lock();
    try {
      both.writeLock().lock();
      try { latch.await(); } finally { both.writeLock().unlock(); }
    } finally { reading.unlock(); }
    map.compute("a", (k, v) -> map.computeIfAbsent("b", other -> { work(3); return other; }));
  }

  void first() {
    synchronized (one) {
      two.lock();
      try { work(1); } finally { two.unlock(); }
    }
  }

  void second() {
    two.lock();
    try {
      synchronized (one) { work(1); }
    } finally { two.unlock(); }
  }

  void fine() {
    two.lock();
    try { first(); } finally { two.unlock(); }
  }

  void loops() {
    patient();
    work(1);
    one.unlock();
    polite();
    work(2);
    spin();
    work(3);
    two.unlock();
    work(4);
  }

  /** Is left only from within its loop, with the lock. */
  void patient() {
    boolean interrupted = false;
    try {
      for (;;) {
        try {
          if (one.tryLock(1, TimeUnit.SECONDS)) return;
          one.lock();
          return;
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  /** Is left from within its loop too, but without the lock. */
  void polite() {
    while (true) {
      one.lock();
      try {
        if (map.isEmpty()) return;
      } finally {
        one.unlock();
      }
    }
  }

  void spin() {
    while (true) {
      if (two.tryLock()) break;
    }
  }

  void work(int step) { System.out.println(); System.out.println(); }
}

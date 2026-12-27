package callseq;

import callseq.Diagram.*;
import com.intellij.psi.PsiElement;
import com.intellij.psi.SmartPointerManager;
import com.intellij.psi.SmartPsiElementPointer;
import java.util.*;

/**
 * Collects likely mistakes with locks in the code that a diagram covers. Locks are told apart by
 * the field that they are in, not by the object, so each is something to check, not a proof.
 */
final class Warnings {
  private record Order(HeldLock first, HeldLock second) {}
  private record Place(String method, String path, SmartPsiElementPointer<PsiElement> site) {}

  /** Where each lock is first taken while holding another. */
  private final Map<Order, Place> orders = new LinkedHashMap<>();
  private final List<Warning> found = new ArrayList<>();
  /** What was found in each place, as code that is called twice is read twice. */
  private final Map<PsiElement, Set<String>> known = new HashMap<>();

  void taking(HeldLock lock, List<HeldLock> held, String method, String path, PsiElement site) {
    if (!lock.isLock()) return;
    boolean again = held.stream().anyMatch(lock::isSameLock);
    for (var other : held) {
      if (!other.isLock()) continue;
      if (!other.isSameLock(lock)) {
        // Taken again, it is not waited for, so its order does not matter
        if (!again) orders.putIfAbsent(new Order(other, lock), new Place(method, path, pointer(site)));
      } else if (lock.mode() == Mode.ENTRY) {
        add(lock.name() + " is changed from within a change of the same map, which may hang or throw",
            path, site);
      } else if (lock.mode() == Mode.WRITE && other.mode() == Mode.READ
          && held.stream().noneMatch(l -> l.isSameLock(lock) && l.mode() == Mode.WRITE)) {
        add("waits forever: takes " + lock.name() + " while holding " + other.name(), path, site);
      } else if (lock.mode() == Mode.STAMPED_WRITE || (lock.mode() == Mode.STAMPED_READ
          && other.mode() == Mode.STAMPED_WRITE)) {
        add("waits forever: takes " + lock.name() + " while holding " + other.name()
            + ", as a StampedLock is not reentrant", path, site);
      }
    }
  }

  void waiting(String call, List<HeldLock> held, String path, PsiElement site) {
    var locks = held.stream().filter(HeldLock::isLock).map(HeldLock::name).distinct().toList();
    if (!locks.isEmpty()) {
      add(call + " may wait while holding " + String.join(" and ", locks), path, site);
    }
  }

  void notReleased(HeldLock lock, String path, PsiElement site) {
    add(lock.name() + " stays locked if something throws, as no finally block unlocks it", path, site);
  }

  private void add(String text, String path, PsiElement site) {
    if (known.computeIfAbsent(site, s -> new HashSet<>()).add(text)) {
      found.add(new Warning(text, path, pointer(site)));
    }
  }

  private static SmartPsiElementPointer<PsiElement> pointer(PsiElement site) {
    return SmartPointerManager.createPointer(site);
  }

  /** Everything found, with the locks that are taken in both orders. */
  List<Warning> all() {
    var warnings = new ArrayList<>(found);
    orders.forEach((order, place) -> orders.forEach((other, otherPlace) -> {
      if (order.first().key().compareTo(order.second().key()) > 0) return; // told from the other side
      if (!order.first().isSameLock(other.second()) || !order.second().isSameLock(other.first())) return;
      // Two readers do not wait for each other
      if (order.first().isRead() && other.second().isRead()
          && order.second().isRead() && other.first().isRead()) return;
      warnings.add(new Warning("may deadlock: " + place.method() + " takes " + order.second().name()
          + " while holding " + order.first().name() + ", and " + otherPlace.method()
          + " the other way around", place.path(), place.site()));
    }));
    return List.copyOf(warnings);
  }
}

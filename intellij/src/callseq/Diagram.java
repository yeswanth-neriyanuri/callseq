package callseq;

import com.intellij.psi.PsiElement;
import com.intellij.psi.SmartPsiElementPointer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** A sequence diagram: the classes across the top, and the calls between them in order. */
record Diagram(List<String> lifelines, List<Item> items, int calls,
    Set<String> unresolved, boolean truncated, List<Warning> warnings) {

  sealed interface Item {}

  /** Something to check, and the call that it is in. */
  record Warning(String text, String path, SmartPsiElementPointer<PsiElement> site) {}

  /** What is held; an optimistic read holds nothing, but is a stretch of code all the same. */
  enum Mode { LOCK, READ, WRITE, STAMPED_READ, STAMPED_WRITE, OPTIMISTIC, ENTRY, TRANSACTION }

  /** A lock that is held, or a transaction; the key tells apart locks of the same name. */
  record HeldLock(String key, String name, Mode mode) {
    boolean isTransaction() {
      return mode == Mode.TRANSACTION;
    }

    boolean isLock() {
      return mode != Mode.TRANSACTION && mode != Mode.OPTIMISTIC;
    }

    boolean isRead() {
      return mode == Mode.READ || mode == Mode.STAMPED_READ;
    }

    boolean isSameLock(HeldLock other) {
      return key.equals(other.key);
    }

    String description() {
      return switch (mode) {
        case TRANSACTION -> "in a " + name;
        case OPTIMISTIC -> "reading " + name + " optimistically";
        default -> "holding " + name;
      };
    }
  }

  /** The locks held at some point, and the task it runs in; the calling thread's is empty. */
  record Context(List<HeldLock> locks, Task task) {}

  /** Work that was handed over to run on another thread. */
  record Task(int number, String name) {}

  /**
   * An arrow from one lifeline to another, with the calls that the method goes on to make. Marks
   * tell what a framework does about the call.
   */
  record Call(int from, int to, String className, String methodName, String arguments, String note, List<String> marks,
      boolean async,
      SmartPsiElementPointer<PsiElement> target, SmartPsiElementPointer<PsiElement> site,
      List<Implementation> implementations, String path, Fold fold,
      Context context, List<Item> body)
      implements Item {
    Call withNote(String other) {
      return new Call(from, to, className, methodName, arguments, other, marks, async, target, site,
          implementations, path, fold, context, body);
    }

    Call with(int newFrom, int newTo, boolean handedOver, List<Item> newBody) {
      return new Call(newFrom, newTo, className, methodName, arguments, note, marks, handedOver, target, site,
          implementations, path, fold, context, newBody);
    }

    Call with(List<String> newMarks, String newPath, List<Item> newBody) {
      return new Call(from, to, className, methodName, arguments, note, newMarks, async, target, site,
          implementations, newPath, fold, context, newBody);
    }

    /** Detailed is whether to tell what the call passes. */
    String label(boolean detailed) {
      return methodName + (methodName.startsWith("lambda") ? ""
          : "(" + (detailed ? arguments : "") + ")")
          + (marks.isEmpty() ? "" : " [" + String.join(", ", marks) + "]")
          + (note.isEmpty() ? "" : " [" + note + "]");
    }
  }

  /** Whether a call's body is shown, hidden, or has nothing to show. */
  enum Fold { NONE, OPEN, CLOSED }

  /** A return, throw, break or continue that skips calls drawn further down. */
  record Exit(int lane, String label, String condition, boolean loopOnly, Context context)
      implements Item {
    String text() {
      return condition.isEmpty() ? label : "if " + condition + ": " + label;
    }
  }

  /** A lock being taken or released. */
  record LockChange(int lane, HeldLock lock, boolean taken, Context context) implements Item {
    String text() {
      return switch (lock.mode()) {
        case TRANSACTION -> (taken ? "begins " : "ends ") + lock.name();
        case OPTIMISTIC -> (taken ? "begins" : "checks") + " optimistic read of " + lock.name();
        default -> (taken ? "locks " : "unlocks ") + lock.name();
      };
    }
  }

  /** Uses of fields that can change, with nothing drawn in between. */
  record FieldUse(int lane, List<Access> accesses, Context context) implements Item {
    String text() {
      return accesses.stream().map(Access::text).distinct().collect(Collectors.joining(", "));
    }
  }

  /** The kind is reads, writes, or updates for both at once. */
  record Access(String kind, String field) {
    String text() {
      return kind + " " + field;
    }
  }

  /** A line of what the user noted about a call. */
  record Remark(int lane, String text, Context context) implements Item {}

  /** Adds the user's notes, which are by the path of their call, under the calls. */
  Diagram withNotes(Map<String, String> notes) {
    return notes.isEmpty() ? this
        : new Diagram(lifelines, withNotes(items, notes), calls, unresolved, truncated, warnings);
  }

  private static List<Item> withNotes(List<Item> items, Map<String, String> notes) {
    return items.stream().<Item>map(item -> switch (item) {
      case Call call -> {
        var body = new ArrayList<Item>();
        notes.getOrDefault(call.path(), "").lines()
            .forEach(line -> body.add(new Remark(call.to(), line, call.context())));
        body.addAll(withNotes(call.body(), notes));
        yield call.with(call.from(), call.to(), call.async(), body);
      }
      case Fragment fragment -> new Fragment(fragment.kind(), fragment.sections().stream()
          .map(s -> new Section(s.label(), withNotes(s.items(), notes))).toList());
      default -> item;
    }).toList();
  }

  /** A box around calls that are conditional or repeated, with a section per branch. */
  record Fragment(String kind, List<Section> sections) implements Item {}

  record Section(String label, List<Item> items) {}

  /** A class that supplies its own body for a called method. */
  record Implementation(String qualifiedName, String name) {}
}

package callseq;

import com.intellij.psi.PsiElement;
import com.intellij.psi.SmartPsiElementPointer;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** A sequence diagram: the classes across the top, and the calls between them in order. */
record Diagram(List<String> lifelines, List<Item> items, int calls,
    Set<String> unresolved, boolean truncated) {

  sealed interface Item {}

  /** A lock that is held, or a transaction; the key tells apart locks of the same name. */
  record HeldLock(String key, String name, boolean isTransaction) {
    HeldLock(String key, String name) {
      this(key, name, false);
    }

    String description() {
      return (isTransaction ? "in a " : "holding ") + name;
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
      return (lock.isTransaction() ? taken ? "begins " : "ends " : taken ? "locks " : "unlocks ")
          + lock.name();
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

  /** A box around calls that are conditional or repeated, with a section per branch. */
  record Fragment(String kind, List<Section> sections) implements Item {}

  record Section(String label, List<Item> items) {}

  /** A class that supplies its own body for a called method. */
  record Implementation(String qualifiedName, String name) {}
}

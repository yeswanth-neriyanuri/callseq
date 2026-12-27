package callseq;

import com.intellij.psi.PsiElement;
import com.intellij.psi.SmartPsiElementPointer;
import java.util.List;
import java.util.Set;

/** A sequence diagram: the classes across the top, and the calls between them in order. */
record Diagram(String title, List<String> lifelines, List<Item> items, int calls,
    Set<String> unresolved, boolean truncated) {

  sealed interface Item {}

  /** An arrow from one lifeline to another, with the calls that the method goes on to make. */
  record Call(int from, int to, String className, String methodName, String note, boolean async,
      SmartPsiElementPointer<PsiElement> target, SmartPsiElementPointer<PsiElement> site,
      List<Implementation> implementations, String path, Fold fold, List<Item> body)
      implements Item {
    String label() {
      return methodName + (methodName.startsWith("lambda") ? "" : "()")
          + (note.isEmpty() ? "" : " [" + note + "]");
    }
  }

  /** Whether a call's body is shown, hidden, or has nothing to show. */
  enum Fold { NONE, OPEN, CLOSED }

  /** A return, throw, break or continue that skips calls drawn further down. */
  record Exit(int lane, String label, String condition, boolean loopOnly) implements Item {
    String text() {
      return condition.isEmpty() ? label : "if " + condition + ": " + label;
    }
  }

  /** A box around calls that are conditional or repeated, with a section per branch. */
  record Fragment(String kind, List<Section> sections) implements Item {}

  record Section(String label, List<Item> items) {}

  /** A class that supplies its own body for a called method. */
  record Implementation(String qualifiedName, String name) {}
}

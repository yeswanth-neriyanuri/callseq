package callseq;

import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.SmartPsiElementPointer;
import java.util.List;
import java.util.Set;

/** A sequence diagram: the classes across the top, and the calls between them in order. */
record Diagram(String title, List<String> lifelines, List<Item> items, int calls,
    Set<String> unresolved, boolean truncated) {

  sealed interface Item {}

  /** An arrow from one lifeline to another, with the calls that the method goes on to make. */
  record Call(int from, int to, String className, String methodName, String note, boolean async,
      SmartPsiElementPointer<PsiMethod> target, SmartPsiElementPointer<PsiElement> site,
      List<Implementation> implementations, List<Item> body) implements Item {
    String label() {
      return methodName + "()" + (note.isEmpty() ? "" : " [" + note + "]");
    }
  }

  /** A box around calls that are conditional or repeated, with a section per branch. */
  record Fragment(String kind, List<Section> sections) implements Item {}

  record Section(String label, List<Item> items) {}

  /** A class that supplies its own body for a called method. */
  record Implementation(String qualifiedName, String name) {}
}

package callseq;

import com.intellij.openapi.application.ReadAction;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.SmartPointerManager;
import com.intellij.psi.SmartPsiElementPointer;
import java.awt.Point;
import java.util.*;

/** A diagram that a tab shows, or that it can go back to, with what the user did to it. */
final class Page {
  static final int DEFAULT_DEPTH = 4;
  static final int DEFAULT_LEVELS = 3;

  private final SmartPsiElementPointer<PsiElement> start;
  /** Whether it is of the paths to the method, instead of the calls that it makes. */
  final boolean callers;
  final String title;
  final Set<String> chosen = new LinkedHashSet<>();
  final Map<String, Boolean> folds = new HashMap<>();
  final Lanes lanes = new Lanes();
  /** What the user noted about calls, by their path. */
  final Map<String, String> notes = new HashMap<>();
  int depth;
  /** The branch, tag or commit to compare with, or null. */
  String compared;
  /** The name that it is saved by, or null. */
  String savedAs;
  /** What it was saved with as hidden, or null to leave that as it is. */
  String hide;
  /** The path of the selected call, or null. */
  String selected;
  /** Where to scroll to once it is drawn, or null to stay. */
  Point position;

  Page(PsiMethod method, boolean callers) {
    // The user's clicks do not come with the lock that this needs
    this.start = ReadAction.computeBlocking(
        () -> SmartPointerManager.createPointer(Kotlin.declaration(method)));
    this.callers = callers;
    this.depth = callers ? DEFAULT_LEVELS : DEFAULT_DEPTH;
    this.title = (callers ? "Paths to " : "")
        + ReadAction.computeBlocking(
            () -> method.isConstructor() ? "new " + method.getName() : Analyzer.ownerAndName(method));
  }

  /** The method that it starts from, or that its paths lead to; null if that no longer exists. */
  PsiMethod start() {
    return Kotlin.method(start.getElement());
  }
}

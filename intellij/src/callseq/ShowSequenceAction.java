package callseq;

import com.intellij.openapi.actionSystem.*;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.util.PsiTreeUtil;

/** Opens the diagram of the method under the caret, or else of the one around it. */
public class ShowSequenceAction extends AnAction {
  @Override public ActionUpdateThread getActionUpdateThread() {
    return ActionUpdateThread.BGT;
  }

  @Override public void update(AnActionEvent event) {
    event.getPresentation().setEnabledAndVisible(
        event.getProject() != null && findMethod(event) != null);
  }

  @Override public void actionPerformed(AnActionEvent event) {
    var method = findMethod(event);
    if (event.getProject() != null && method != null) {
      SequenceToolWindow.open(event.getProject(), method, callers());
    }
  }

  boolean callers() {
    return false;
  }

  private static PsiMethod findMethod(AnActionEvent event) {
    var method = Kotlin.method(event.getData(CommonDataKeys.PSI_ELEMENT));
    var editor = event.getData(CommonDataKeys.EDITOR);
    var file = event.getData(CommonDataKeys.PSI_FILE);
    if (method == null && editor != null && file != null) {
      var element = file.findElementAt(editor.getCaretModel().getOffset());
      method = Kotlin.is(file) ? (element == null) ? null : Kotlin.methodAround(element)
          : PsiTreeUtil.getParentOfType(element, PsiMethod.class);
    }
    // Library classes have no bodies to read, and an abstract method calls nothing
    return (method != null && method.getContainingClass() != null && Kotlin.hasBody(method))
        ? method : null;
  }
}

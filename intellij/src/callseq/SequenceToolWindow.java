package callseq;

import com.intellij.openapi.project.*;
import com.intellij.openapi.wm.*;
import com.intellij.openapi.wm.ex.ToolWindowEx;
import com.intellij.psi.PsiMethod;
import com.intellij.ui.content.ContentFactory;

/** The tool window, with a closeable tab per diagram. */
public final class SequenceToolWindow implements ToolWindowFactory, DumbAware {
  static final String ID = "Call Sequence";

  @Override public void createToolWindowContent(Project project, ToolWindow window) {
    if (window instanceof ToolWindowEx ex && ex.getEmptyText() != null) {
      ex.getEmptyText().setText("Right-click a Java method and choose Show Call Sequence");
    }
  }

  static DiagramPanel open(Project project, PsiMethod method, boolean callers) {
    var window = ToolWindowManager.getInstance(project).getToolWindow(ID);
    var title = method.isConstructor() ? "new " + method.getName() : Analyzer.ownerAndName(method);
    if (callers) title = "Paths to " + title;
    var panel = new DiagramPanel(project, method, callers, title);
    var content = ContentFactory.getInstance().createContent(panel, title, false);
    content.setCloseable(true);
    content.setDisposer(panel);
    window.getContentManager().addContent(content);
    window.getContentManager().setSelectedContent(content);
    window.activate(null);
    panel.refresh();
    return panel;
  }
}

package callseq;

import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.*;
import com.intellij.openapi.ui.MessageType;
import com.intellij.openapi.wm.*;
import com.intellij.openapi.wm.ex.ToolWindowEx;
import com.intellij.psi.PsiMethod;
import com.intellij.ui.content.ContentFactory;
import com.intellij.util.concurrency.AppExecutorUtil;
import java.util.Optional;

/** The tool window, with a closeable tab per diagram. */
public final class SequenceToolWindow implements ToolWindowFactory, DumbAware {
  static final String ID = "Call Sequence";

  @Override public void createToolWindowContent(Project project, ToolWindow window) {
    if (window instanceof ToolWindowEx ex && ex.getEmptyText() != null) {
      ex.getEmptyText().setText("Right-click a method and choose Show Call Sequence");
    }
  }

  static DiagramPanel open(Project project, PsiMethod method, boolean callers) {
    return open(project, new Page(method, callers));
  }

  /** Opens a saved diagram, once its method is found. */
  static void openSaved(Project project, String name) {
    ReadAction.nonBlocking(() -> Optional.ofNullable(SavedDiagrams.of(project).open(project, name)))
        .inSmartMode(project)
        .expireWith(SavedDiagrams.of(project))
        .finishOnUiThread(ModalityState.any(), page -> page.ifPresentOrElse(p -> open(project, p),
            () -> ToolWindowManager.getInstance(project).notifyByBalloon(ID, MessageType.WARNING,
                "The method of " + name + " no longer exists.")))
        .submit(AppExecutorUtil.getAppExecutorService());
  }

  private static DiagramPanel open(Project project, Page page) {
    var window = ToolWindowManager.getInstance(project).getToolWindow(ID);
    var content = ContentFactory.getInstance().createContent(null, "", false);
    var panel = new DiagramPanel(project, page, content::setDisplayName);
    content.setComponent(panel);
    content.setCloseable(true);
    content.setDisposer(panel);
    window.getContentManager().addContent(content);
    window.getContentManager().setSelectedContent(content);
    window.activate(null);
    panel.refresh();
    return panel;
  }
}

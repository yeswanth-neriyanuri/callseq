package callseq;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.ui.popup.JBPopupFactory;

/** Offers the saved diagrams of the project, for when none is open to do so from. */
public final class OpenSavedAction extends AnAction {
  @Override public ActionUpdateThread getActionUpdateThread() {
    return ActionUpdateThread.BGT;
  }

  @Override public void update(AnActionEvent event) {
    event.getPresentation().setEnabled(event.getProject() != null
        && !SavedDiagrams.of(event.getProject()).names().isEmpty());
  }

  @Override public void actionPerformed(AnActionEvent event) {
    var project = event.getProject();
    if (project == null) return;
    JBPopupFactory.getInstance().createPopupChooserBuilder(SavedDiagrams.of(project).names())
        .setTitle("Open Saved Call Sequence")
        .setItemChosenCallback(name -> SequenceToolWindow.openSaved(project, name))
        .createPopup().showCenteredInCurrentWindow(project);
  }
}

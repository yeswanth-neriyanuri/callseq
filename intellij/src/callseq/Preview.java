package callseq;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.WriteIntentReadAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.EditorKind;
import com.intellij.openapi.editor.ex.EditorEx;
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import java.awt.*;
import javax.swing.*;

/** Shows the code of the selected call beside the diagram. */
final class Preview extends JPanel implements Disposable {
  private final Project project;
  private Editor editor;

  Preview(Project project) {
    super(new BorderLayout());
    this.project = project;
  }

  /** Shows a file from the line of an offset, which it also marks. */
  void show(VirtualFile file, int offset) {
    // A click on the diagram does not come with the lock that an editor needs
    WriteIntentReadAction.run(() -> open(file, offset));
  }

  private void open(VirtualFile file, int offset) {
    var document = FileDocumentManager.getInstance().getDocument(file);
    if (document == null) return;
    if (editor == null || editor.getDocument() != document) {
      dispose();
      editor = EditorFactory.getInstance().createViewer(document, project, EditorKind.PREVIEW);
      ((EditorEx) editor).setHighlighter(
          EditorHighlighterFactory.getInstance().createEditorHighlighter(project, file));
      var settings = editor.getSettings();
      settings.setLineNumbersShown(true);
      settings.setCaretRowShown(true);
      settings.setLineMarkerAreaShown(false);
      add(editor.getComponent(), BorderLayout.CENTER);
      revalidate();
    }
    var shown = editor;
    shown.getCaretModel().moveToOffset(Math.min(offset, document.getTextLength()));
    // A new editor has no size to scroll within until it is laid out
    SwingUtilities.invokeLater(() -> WriteIntentReadAction.run(() -> {
      if (shown.isDisposed()) return;
      var at = shown.visualPositionToXY(shown.getCaretModel().getVisualPosition());
      shown.getScrollingModel().scrollVertically(Math.max(0, at.y - 2 * shown.getLineHeight()));
    }));
  }

  @Override public void dispose() {
    if (editor == null) return;
    remove(editor.getComponent());
    EditorFactory.getInstance().releaseEditor(editor);
    editor = null;
  }
}

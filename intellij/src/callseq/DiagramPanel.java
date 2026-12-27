package callseq;

import callseq.Diagram.*;
import com.intellij.psi.util.PsiUtilCore;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.coverage.CoverageDataManager;
import com.intellij.coverage.CoverageSuiteListener;
import com.intellij.coverage.CoverageSuitesBundle;
import com.intellij.icons.AllIcons;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CustomShortcutSet;
import com.intellij.openapi.actionSystem.IdeActions;
import com.intellij.openapi.actionSystem.KeyboardShortcut;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.EditorKind;
import com.intellij.openapi.editor.event.CaretEvent;
import com.intellij.openapi.editor.event.CaretListener;
import com.intellij.openapi.fileChooser.FileChooserFactory;
import com.intellij.openapi.fileChooser.FileSaverDescriptor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.JBPopupMenu;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.SystemInfo;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.psi.*;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.InplaceButton;
import com.intellij.ui.OnePixelSplitter;
import com.intellij.ui.components.*;
import com.intellij.util.Alarm;
import com.intellij.util.ThrowableRunnable;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.ui.ColorIcon;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.WrapLayout;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.*;
import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.event.DocumentEvent;
import org.apache.batik.dom.GenericDOMImplementation;
import org.apache.batik.svggen.SVGGraphics2D;

/** A tab with one method's diagram, and the controls for how much of it to show. */
final class DiagramPanel extends JPanel implements Disposable {
  private static final String HIDE_KEY = "callseq.hide";
  private static final String CONTEXTS_KEY = "callseq.contexts";
  private static final String MINIMAP_KEY = "callseq.minimap";
  private static final int MAX_LEGEND = 8;
  private static final double MIN_ZOOM = 0.05;
  private static final double MAX_ZOOM = 3;
  private static final double ZOOM_STEP = 1.2;

  private final Project project;
  private final Consumer<String> titled;
  private final Deque<Page> past = new ArrayDeque<>();
  private final Deque<Page> future = new ArrayDeque<>();
  private Page page;
  private final InplaceButton back =
      new InplaceButton("Back", AllIcons.Actions.Back, e -> travel(past, future));
  private final InplaceButton forward =
      new InplaceButton("Forward", AllIcons.Actions.Forward, e -> travel(future, past));
  private final JBLabel depthLabel = new JBLabel();
  private final JSpinner depth = new JSpinner(new SpinnerNumberModel(1, 1, 100, 1));
  private final JBTextField hide = new JBTextField(22);
  private final JBTextField find = new JBTextField(16);
  private final JBLabel found = new JBLabel();
  private final JBLabel status = new JBLabel();
  private final JBCheckBox contexts = new JBCheckBox("Locks and threads");
  private final JPanel legend = new JPanel(new WrapLayout(FlowLayout.LEFT, JBUI.scale(12), JBUI.scale(2)));
  private final JBScrollPane scroll = new JBScrollPane() {
    @Override protected void processMouseWheelEvent(MouseWheelEvent e) {
      if (view != null && (SystemInfo.isMac ? e.isMetaDown() : e.isControlDown())) {
        zoom(zoom * Math.pow(ZOOM_STEP, -e.getPreciseWheelRotation()),
            SwingUtilities.convertPoint(this, e.getPoint(), view));
        e.consume();
      } else {
        super.processMouseWheelEvent(e);
      }
    }
  };
  private final Minimap minimap = new Minimap(scroll);
  private final JBCheckBox showMinimap = new JBCheckBox("Minimap");
  private final JButton zoomLevel = new JButton("100%");
  private double zoom = 1;
  private final JButton reset = new JButton("Reset Columns");
  private final JButton warnings = new JButton(AllIcons.General.Warning);
  private final Preview preview;
  private final OnePixelSplitter split = new OnePixelSplitter(false, "callseq.preview", 0.65f);
  private final Alarm caretMoved = new Alarm(this);
  private DiagramView view;
  /** As analyzed, and with the lanes as the user wants them. */
  private Diagram source;
  private Diagram diagram;
  private final JButton compare = new JButton("Compare");
  /** Kept for the old code that the diagram refers to. */
  @SuppressWarnings("unused")
  private Revision compared;
  private String comparison = "";
  /** The profile that the project's diagrams show the times of. */
  private static final Key<Profile> PROFILE = Key.create("callseq.profile");
  private String ran = "";
  private int requests;
  private boolean disposed;

  /** Titled is told what the tab shows whenever that changes. */
  DiagramPanel(Project project, Page page, Consumer<String> titled) {
    super(new BorderLayout());
    this.project = project;
    this.titled = titled;
    this.page = page;
    preview = new Preview(project);
    CoverageDataManager.getInstance(project).addSuiteListener(new CoverageSuiteListener() {
      @Override public void coverageDataCalculated(CoverageSuitesBundle bundle) {
        coverageChanged();
      }
    }, this);
    Disposer.register(this, preview);
    depth.setValue(page.depth);

    hide.setText(PropertiesComponent.getInstance(project).getValue(HIDE_KEY, ""));
    hide.getEmptyText().setText("Regex on Class.method, e.g. ^Node\\.|\\.log");
    hide.addActionListener(e -> hideChanged());
    depth.addChangeListener(e -> {
      if (this.page.depth == (Integer) depth.getValue()) return; // set by going to a page
      this.page.depth = (Integer) depth.getValue();
      refresh();
    });
    contexts.setSelected(PropertiesComponent.getInstance(project).getBoolean(CONTEXTS_KEY, true));
    contexts.setToolTipText("Shade the calls made while holding a lock, and color those handed to "
        + "another thread");
    contexts.addActionListener(e -> {
      PropertiesComponent.getInstance(project).setValue(CONTEXTS_KEY, contexts.isSelected(), true);
      refresh();
    });
    var refresh = new JButton("Refresh");
    refresh.addActionListener(e -> hideChanged());

    addFind();
    var controls = new JPanel(new WrapLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(4)));
    controls.add(back);
    controls.add(forward);
    controls.add(depthLabel);
    controls.add(depth);
    controls.add(new JBLabel("Hide:"));
    controls.add(hide);
    controls.add(contexts);
    var options = new JButton("Options");
    options.addActionListener(e -> optionsMenu().show(options, 0, options.getHeight()));
    controls.add(options);
    controls.add(refresh);
    var export = new JButton("Export");
    export.addActionListener(e -> {
      if (view != null) exportMenu().show(export, 0, export.getHeight());
    });
    controls.add(export);
    var saved = new JButton("Saved");
    saved.addActionListener(e -> savedMenu().show(saved, 0, saved.getHeight()));
    controls.add(saved);
    compare.setToolTipText("Show what was added and removed since a commit");
    compare.addActionListener(e -> compareMenu().show(compare, 0, compare.getHeight()));
    controls.add(compare);
    reset.addActionListener(e -> arrange(() -> page.lanes.reset()));
    reset.setVisible(false);
    controls.add(reset);
    warnings.addActionListener(e -> warningsMenu().show(warnings, 0, warnings.getHeight()));
    controls.add(warnings);
    addZoom(controls);
    controls.add(new JBLabel("Find:"));
    controls.add(find);
    controls.add(new InplaceButton("Previous match (Shift+Enter)",
        AllIcons.Actions.PreviousOccurence, e -> step(-1)));
    controls.add(new InplaceButton("Next match (Enter)",
        AllIcons.Actions.NextOccurence, e -> step(1)));
    controls.add(found);
    controls.add(status);
    var top = new JPanel(new BorderLayout());
    top.add(controls, BorderLayout.NORTH);
    top.add(legend, BorderLayout.SOUTH);
    add(top, BorderLayout.NORTH);
    var body = new JPanel(new BorderLayout());
    body.add(scroll, BorderLayout.CENTER);
    body.add(minimap, BorderLayout.EAST);
    split.setFirstComponent(body);
    if (isOn(Option.PREVIEW)) split.setSecondComponent(preview);
    add(split, BorderLayout.CENTER);
    body.addComponentListener(new ComponentAdapter() {
      @Override public void componentResized(ComponentEvent e) {
        updateMinimap();
      }
    });
    scroll.getVerticalScrollBar().setUnitIncrement(JBUI.scale(20));
    shortcut(IdeActions.ACTION_GOTO_BACK, () -> !past.isEmpty(), () -> travel(past, future));
    shortcut(IdeActions.ACTION_GOTO_FORWARD, () -> !future.isEmpty(), () -> travel(future, past));
    EditorFactory.getInstance().getEventMulticaster().addCaretListener(new CaretListener() {
      @Override public void caretPositionChanged(CaretEvent e) {
        if (e.getEditor().getProject() == project && isOn(Option.FOLLOW_CARET)
            && e.getEditor().getEditorKind() != EditorKind.PREVIEW) {
          caretMoved.cancelAllRequests();
          caretMoved.addRequest(() -> follow(e.getEditor()), 150, ModalityState.any());
        }
      }
    }, this);
    showPage();
  }

  private void showPage() {
    depth.setValue(page.depth);
    depthLabel.setText(page.callers ? "Levels up:" : "Depth:");
    back.setVisible(!past.isEmpty());
    compare.setVisible(!page.callers);
    compare.setText(page.compared == null ? "Compare" : "Compared with " + page.compared);
    forward.setVisible(!future.isEmpty());
    titled.accept(page.savedAs == null ? page.title : page.savedAs);
    if (page.hide != null) hide.setText(page.hide);
    page.hide = null;
  }

  /** Shows another diagram in this tab, which can be gone back from. */
  private void visit(Page next) {
    past.push(page);
    future.clear();
    turnTo(next);
  }

  private void travel(Deque<Page> from, Deque<Page> to) {
    if (from.isEmpty()) return;
    to.push(page);
    turnTo(from.pop());
  }

  private void turnTo(Page next) {
    page.position = scroll.getViewport().getViewPosition();
    page = next;
    if (page.position == null) page.position = new Point();
    showPage();
    refresh();
  }

  /** Selects the call that an editor's caret is on, or else the method that it is in. */
  private void follow(Editor editor) {
    var file = FileDocumentManager.getInstance().getFile(editor.getDocument());
    if (view == null || file == null || editor.isDisposed()) return;
    int offset = editor.getCaretModel().getOffset();
    var path = ReadAction.computeBlocking(() -> view.callIn(file, offset));
    if (path != null && !path.equals(page.selected)) select(path, false);
  }

  /** Selects a call. ByHand is whether the user did so here, and not in an editor. */
  private void select(String path, boolean byHand) {
    page.selected = path;
    view.select(path);
    view.scrollToSelected();
    showPreview();
    if (byHand && isOn(Option.OPEN_SELECTED) && view.selected() != null) {
      open(view.selected().target(), false);
    }
  }

  private void showPreview() {
    if (split.getSecondComponent() == null || view.selected() == null) return;
    var target = view.selected().target();
    var file = ReadAction.computeBlocking(() -> fileOf(target));
    var range = ReadAction.computeBlocking(() -> rangeOf(target));
    if (file != null && range != null) preview.show(file, range.getStartOffset());
  }

  /** The keys that work while the diagram has the focus, as in a tree. */
  private void addKeys(DiagramView view) {
    key(view, "DOWN", () -> select(view.neighbor(1), true));
    key(view, "UP", () -> select(view.neighbor(-1), true));
    key(view, "HOME", () -> select("", true));
    key(view, "LEFT", () -> {
      var call = view.selected();
      if (call != null && call.fold() == Fold.OPEN) toggle(call);
      else select(view.parent(), true);
    });
    key(view, "RIGHT", () -> {
      var call = view.selected();
      if (call != null && call.fold() == Fold.CLOSED) toggle(call);
      else select(view.neighbor(1), true);
    });
    key(view, "ENTER", () -> {
      if (view.selected() != null) open(view.selected().target(), true);
    });
    key(view, "SPACE", () -> set(Option.PREVIEW, !isOn(Option.PREVIEW)));
  }

  private static void key(JComponent component, String key, Runnable action) {
    component.getInputMap().put(KeyStroke.getKeyStroke(key), key);
    component.getActionMap().put(key, new AbstractAction() {
      @Override public void actionPerformed(ActionEvent e) {
        action.run();
      }
    });
  }

  /** What can be turned on and off for every diagram of the project. */
  private enum Option {
    ARGUMENTS("Show Arguments", true),
    COVERAGE("Gray Out What Did Not Run, after Run with Coverage", true),
    FIELDS("Show Reads and Writes of Fields", false),
    LIBRARIES("Follow into Libraries with Attached Sources", false),
    JDK("Follow into the JDK", false),
    PREVIEW("Preview the Selected Call's Code (Space)", false),
    FOLLOW_CARET("Select the Call at the Editor's Caret", false),
    OPEN_SELECTED("Open the Selected Call in the Editor", false);

    final String label;
    final boolean initially;

    Option(String label, boolean initially) {
      this.label = label;
      this.initially = initially;
    }
  }

  private boolean isOn(Option option) {
    return PropertiesComponent.getInstance(project)
        .getBoolean("callseq.option." + option.name(), option.initially);
  }

  private JPopupMenu optionsMenu() {
    var menu = new JBPopupMenu();
    for (var option : Option.values()) {
      var item = new JCheckBoxMenuItem(option.label, isOn(option));
      item.addActionListener(e -> set(option, item.isSelected()));
      menu.add(item);
    }
    menu.addSeparator();
    item(menu, "Show Times from a Profile (.jfr)…", () -> {
      var descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
          .createSingleFileDescriptor("jfr").withTitle("Profile")
          .withDescription("A Java Flight Recorder file, such as IntelliJ's profiler writes");
      var file = com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, project, null);
      if (file != null) readProfile(file.toNioPath());
    });
    if (project.getUserData(PROFILE) != null) {
      item(menu, "Stop Showing Times from " + project.getUserData(PROFILE).name, () -> {
        project.putUserData(PROFILE, null);
        refresh();
      });
    }
    return menu;
  }

  /** Shows the times of a profile in this tab, and in the others once they are drawn again. */
  private void readProfile(Path file) {
    status.setText("Reading " + file.getFileName() + "…");
    AppExecutorUtil.getAppExecutorService().execute(() -> {
      try {
        project.putUserData(PROFILE, Profile.read(file));
      } catch (IOException | RuntimeException e) {
        SwingUtilities.invokeLater(() -> status.setText("Could not read the profile: " + e.getMessage()));
        return;
      }
      SwingUtilities.invokeLater(() -> {
        if (!disposed) refresh();
      });
    });
  }

  private void set(Option option, boolean on) {
    PropertiesComponent.getInstance(project)
        .setValue("callseq.option." + option.name(), on, option.initially);
    switch (option) {
      case ARGUMENTS -> arrange(() -> {});
      case FIELDS, LIBRARIES, JDK, COVERAGE -> refresh();
      case PREVIEW -> {
        split.setSecondComponent(on ? preview : null);
        if (view != null) showPreview();
      }
      case FOLLOW_CARET, OPEN_SELECTED -> {} // apply from the next change on
    }
  }

  private void addZoom(JPanel controls) {
    controls.add(new InplaceButton("Zoom out", AllIcons.General.ZoomOut, e -> zoom(zoom / ZOOM_STEP)));
    zoomLevel.setToolTipText("Back to 100%. Pinch, or scroll with "
        + (SystemInfo.isMac ? "Command" : "Ctrl") + " held, to zoom where the mouse is");
    zoomLevel.addActionListener(e -> zoom(1));
    controls.add(zoomLevel);
    controls.add(new InplaceButton("Zoom in", AllIcons.General.ZoomIn, e -> zoom(zoom * ZOOM_STEP)));
    var fit = new JButton("Fit");
    fit.addActionListener(e -> {
      if (view != null) fitMenu().show(fit, 0, fit.getHeight());
    });
    controls.add(fit);
    showMinimap.setSelected(PropertiesComponent.getInstance(project).getBoolean(MINIMAP_KEY, true));
    showMinimap.setToolTipText("Show the whole diagram at the side when it is larger than the window");
    showMinimap.addActionListener(e -> {
      PropertiesComponent.getInstance(project).setValue(MINIMAP_KEY, showMinimap.isSelected(), true);
      updateMinimap();
    });
    controls.add(showMinimap);

    int command = SystemInfo.isMac ? InputEvent.META_DOWN_MASK : InputEvent.CTRL_DOWN_MASK;
    keys(() -> zoom(zoom * ZOOM_STEP), KeyStroke.getKeyStroke(KeyEvent.VK_EQUALS, command),
        KeyStroke.getKeyStroke(KeyEvent.VK_EQUALS, command | InputEvent.SHIFT_DOWN_MASK),
        KeyStroke.getKeyStroke(KeyEvent.VK_ADD, command));
    keys(() -> zoom(zoom / ZOOM_STEP), KeyStroke.getKeyStroke(KeyEvent.VK_MINUS, command),
        KeyStroke.getKeyStroke(KeyEvent.VK_SUBTRACT, command));
  }

  private void keys(Runnable action, KeyStroke... strokes) {
    var shortcuts = Arrays.stream(strokes).map(s -> new KeyboardShortcut(s, null))
        .toArray(KeyboardShortcut[]::new);
    DumbAwareAction.create(e -> action.run())
        .registerCustomShortcutSet(new CustomShortcutSet(shortcuts), this, this);
  }

  private JPopupMenu fitMenu() {
    var menu = new JBPopupMenu();
    item(menu, "Fit Width", () -> fit(false));
    item(menu, "Fit Whole Diagram", () -> fit(true));
    return menu;
  }

  /** Shrinks the diagram until its width, or all of it, is in view. Does not enlarge it. */
  private void fit(boolean whole) {
    if (view == null) return;
    var size = view.layoutSize();
    var shown = scroll.getViewport().getExtentSize();
    // The class names shrink along, so the height that they leave grows
    double all = shown.height + scroll.getColumnHeader().getHeight();
    double height = size.height + scroll.getColumnHeader().getView().getPreferredSize().height / zoom;
    double level = Math.min(1, (double) shown.width / size.width);
    // A little less, or rounding up by a pixel brings out the scroll bars
    zoom(0.99 * (whole ? Math.min(level, all / height) : level));
    scroll.getViewport().setViewPosition(new Point(0, whole ? 0 : scroll.getViewport().getViewPosition().y));
  }

  /** Zooms while keeping the middle of the view in place. */
  private void zoom(double level) {
    if (view == null) return;
    var shown = scroll.getViewport().getViewRect();
    zoom(level, new Point((int) shown.getCenterX(), (int) shown.getCenterY()));
  }

  /** Zooms while keeping a point of the diagram in place, and returns where that is afterwards. */
  private Point zoom(double level, Point at) {
    double next = Math.clamp(level, MIN_ZOOM, MAX_ZOOM);
    // Steps should come back to the usual size, not just near it
    if (Math.abs(next - 1) < 0.01) next = 1;
    double ratio = next / view.zoom();
    var viewport = scroll.getViewport();
    var position = viewport.getViewPosition();
    var moved = new Point((int) Math.round(at.x * ratio), (int) Math.round(at.y * ratio));
    zoom = next;
    view.setZoom(next);
    zoomLevel.setText(Math.round(next * 100) + "%");
    scroll.getColumnHeader().getView().revalidate();
    scroll.validate();
    var shown = viewport.getExtentSize();
    var size = view.getPreferredSize();
    viewport.setViewPosition(new Point(
        Math.clamp(position.x + moved.x - at.x, 0, Math.max(0, size.width - shown.width)),
        Math.clamp(position.y + moved.y - at.y, 0, Math.max(0, size.height - shown.height))));
    updateMinimap();
    return moved;
  }

  /** Shows the map only if there is more than fits, counting the space that the map takes. */
  private void updateMinimap() {
    if (view == null) return;
    var size = view.getPreferredSize();
    int width = scroll.getWidth() + (minimap.isVisible() ? minimap.getWidth() : 0);
    int height = scroll.getHeight() - scroll.getInsets().top - scroll.getInsets().bottom
        - scroll.getColumnHeader().getView().getPreferredSize().height;
    boolean larger = size.width > width || size.height > height;
    minimap.setVisible(showMinimap.isSelected() && larger);
    minimap.repaint();
  }

  private void addFind() {
    find.setName("find");
    find.getEmptyText().setText("Class or method");
    found.setToolTipText("Collapsed calls are not searched");
    find.getDocument().addDocumentListener(new DocumentAdapter() {
      @Override protected void textChanged(DocumentEvent e) {
        if (view == null) return;
        find(view.matchPath());
        view.scrollToMatch();
      }
    });
    find.addKeyListener(new KeyAdapter() {
      @Override public void keyPressed(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.VK_ENTER) {
          step(e.isShiftDown() ? -1 : 1);
          e.consume();
        } else if (e.getKeyCode() == KeyEvent.VK_ESCAPE && !find.getText().isEmpty()) {
          find.setText("");
          e.consume();
        }
      }
    });
    shortcut(IdeActions.ACTION_FIND, () -> {
      find.requestFocusInWindow();
      find.selectAll();
    });
    shortcut(IdeActions.ACTION_FIND_NEXT, () -> step(1));
    shortcut(IdeActions.ACTION_FIND_PREVIOUS, () -> step(-1));
  }

  /** Runs something on the keys that the user has for an editor action, within this panel. */
  private void shortcut(String actionId, Runnable action) {
    shortcut(actionId, () -> true, action);
  }

  /** While it does not apply, the editor action has the keys. */
  private void shortcut(String actionId, BooleanSupplier applies, Runnable action) {
    var original = ActionManager.getInstance().getAction(actionId);
    if (original == null) return;
    new DumbAwareAction() {
      @Override public ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.EDT;
      }
      @Override public void update(AnActionEvent e) {
        e.getPresentation().setEnabled(applies.getAsBoolean());
      }
      @Override public void actionPerformed(AnActionEvent e) {
        action.run();
      }
    }.registerCustomShortcutSet(original.getShortcutSet(), this, this);
  }

  private void find(String path) {
    view.find(find.getText().strip(), path);
    minimap.repaint();
    showFound();
  }

  private void step(int offset) {
    if (view == null) return;
    view.step(offset);
    view.scrollToMatch();
    minimap.repaint();
    showFound();
  }

  private void showFound() {
    found.setText(find.getText().isBlank() ? "" : view.matchCount() == 0 ? "No matches"
        : view.matchPosition() + " of " + view.matchCount());
  }

  private void hideChanged() {
    PropertiesComponent.getInstance(project).setValue(HIDE_KEY, hide.getText().strip(), "");
    refresh();
  }

  void refresh() {
    Predicate<String> excluded = name -> false;
    var text = hide.getText().strip();
    if (!text.isEmpty()) {
      try {
        excluded = Pattern.compile(text).asPredicate();
      } catch (PatternSyntaxException e) {
        status.setText("Hide is not a valid regular expression: " + e.getDescription());
        return;
      }
    }
    var filter = excluded;
    var drawn = page;
    int request = ++requests;
    suites = activeSuites();
    status.setText("Reading the code…");
    if (page.compared == null || page.callers) {
      read(filter, null);
      return;
    }
    // Git is not to be waited for while holding the lock that reading the code needs
    AppExecutorUtil.getAppExecutorService().execute(() -> {
      Revision loaded = null;
      String problem = null;
      try {
        loaded = Revision.load(project, directory(drawn), drawn.compared);
      } catch (IOException | RuntimeException e) {
        problem = e.getMessage();
      }
      var revision = loaded;
      var failure = problem;
      SwingUtilities.invokeLater(() -> {
        if (request != requests || disposed) return;
        if (revision != null) {
          read(filter, revision);
        } else {
          drawn.compared = null;
          compare.setText("Compare");
          read(filter, null);
          comparison = "not compared: " + failure;
        }
      });
    });
  }

  /** The coverage that was active when this was last drawn. */
  private Collection<CoverageSuitesBundle> suites = Set.of();

  private Collection<CoverageSuitesBundle> activeSuites() {
    return Set.copyOf(CoverageDataManager.getInstance(project).activeSuites());
  }

  private void coverageChanged() {
    if (!isOn(Option.COVERAGE)) return;
    SwingUtilities.invokeLater(() -> {
      if (!disposed) refresh();
    });
  }

  /** The directory of the code that a page starts from. */
  private Path directory(Page drawn) throws IOException {
    var directory = ReadAction.computeBlocking(() -> {
      var start = drawn.start();
      var file = (start == null) ? null : PsiUtilCore.getVirtualFile(start);
      return (file == null || !file.isInLocalFileSystem()) ? null : file.toNioPath().getParent();
    });
    if (directory == null) throw new IOException("the code is not in a directory");
    return directory;
  }

  /** What there is to draw, and in words how it compares to the revision, if with one. */
  private record Drawn(Diagram diagram, String comparison, String ran) {}

  private void read(Predicate<String> filter, Revision revision) {
    comparison = "";
    compared = revision;
    int levels = page.depth;
    var drawn = page;
    boolean fields = isOn(Option.FIELDS);
    var follow = new Analyzer.Follow(isOn(Option.LIBRARIES), isOn(Option.JDK));
    var classes = java.util.List.copyOf(page.chosen);
    var toggled = Map.copyOf(page.folds);
    boolean covered = isOn(Option.COVERAGE);
    var profile = project.getUserData(PROFILE);
    ReadAction.nonBlocking(() -> read(drawn, levels, filter, classes, toggled, fields, follow, revision)
            .map(found -> {
              var runs = Runs.mark(project, found.diagram(), covered, profile);
              return new Drawn(runs.diagram(), found.comparison(), runs.summary());
            }))
        .inSmartMode(project)
        .expireWith(this)
        .coalesceBy(this)
        .finishOnUiThread(ModalityState.any(), found -> found.ifPresentOrElse(
            result -> {
              if (!result.comparison().isEmpty()) comparison = result.comparison();
              ran = result.ran();
              show(result.diagram());
            }, () -> status.setText("The method no longer exists.")))
        .submit(AppExecutorUtil.getAppExecutorService())
        .onError(error -> {
          if (error instanceof CancellationException) return; // replaced by a newer request
          SwingUtilities.invokeLater(() -> status.setText("Could not draw this: " + error));
        });
  }

  /** Reads the code, which needs its lock, and is empty if the method is gone. */
  private Optional<Drawn> read(Page drawn, int levels, Predicate<String> filter,
      java.util.List<String> classes, Map<String, Boolean> toggled, boolean fields,
      Analyzer.Follow follow, Revision revision) {
    boolean callers = drawn.callers;
    var method = drawn.start();
    if (method == null) return Optional.empty();
    var analyzer = new Analyzer(project, levels, filter, classes, toggled, fields, follow, null);
    var now = callers ? analyzer.analyzeCallers(method) : analyzer.analyze(method);
    if (revision == null) return Optional.of(new Drawn(now, "", ""));
    var before = revision.of(method);
    if (before == null) return Optional.of(new Drawn(now, "not there in " + revision.name, ""));
    var folds = new HashMap<>(toggled);
    toggled.forEach((path, open) -> {
      if (path.startsWith(Comparison.GONE)) folds.put(path.substring(Comparison.GONE.length()), open);
    });
    var result = Comparison.of(new Analyzer(project, levels, filter, classes, folds, fields, follow,
        revision).analyze(before), now, revision.name);
    return Optional.of(new Drawn(result.diagram(), result.summary()
        + (revision.hasKotlinChanges() ? " (except in Kotlin)" : ""), ""));
  }

  /** Changes the lanes, for which the code need not be read again. */
  private void arrange(Runnable change) {
    change.run();
    if (source != null) show(source);
  }

  private void show(Diagram analyzed) {
    source = analyzed;
    diagram = page.lanes.apply(source).withNotes(page.notes);
    reset.setVisible(page.lanes.isChanged());
    int count = diagram.warnings().size();
    warnings.setVisible(contexts.isSelected() && count > 0);
    warnings.setText(count + (count == 1 ? " Lock Warning" : " Lock Warnings"));
    var match = (view == null) ? null : view.matchPath();
    boolean focused = view != null && view.isFocusOwner();
    view = new DiagramView(diagram, contexts.isSelected(), isOn(Option.ARGUMENTS));
    view.setZoom(zoom);
    view.putClientProperty(Magnificator.CLIENT_PROPERTY_KEY,
        (Magnificator) (scale, at) -> zoom(zoom * scale, at));
    minimap.setView(view);
    addKeys(view);
    showLegend();
    var mouse = new MouseAdapter() {
      @Override public void mouseMoved(MouseEvent e) {
        view.hover(e.getPoint());
      }
      @Override public void mouseEntered(MouseEvent e) {
        // Nothing tells when coverage is closed
        if (suites.size() > activeSuites().size()) coverageChanged();
      }
      @Override public void mouseExited(MouseEvent e) {
        view.hover(null);
      }
      @Override public void mousePressed(MouseEvent e) {
        view.requestFocusInWindow(); // so that the find shortcuts apply here
        if (e.isPopupTrigger()) popup(e);
      }
      @Override public void mouseReleased(MouseEvent e) {
        if (e.isPopupTrigger()) popup(e);
      }
      @Override public void mouseClicked(MouseEvent e) {
        if (!SwingUtilities.isLeftMouseButton(e)) return;
        var fold = view.foldAt(e.getPoint());
        var call = view.callAt(e.getPoint());
        if (fold != null) toggle(fold);
        else if (call != null) {
          select(call.path(), false);
          open(call.target(), true);
        }
      }
    };
    view.addMouseListener(mouse);
    view.addMouseMotionListener(mouse);
    // Keep the place when a control changes
    var position = (page.position != null) ? page.position : scroll.getViewport().getViewPosition();
    page.position = null;
    scroll.setViewportView(view);
    scroll.setColumnHeaderView(view.header(new DiagramView.HeaderActions() {
      @Override public void click(String name) {
        find.setText(name + ".");
      }
      @Override public void move(String name, String before) {
        arrange(() -> page.lanes.move(source, name, before));
      }
      @Override public void popup(String name, MouseEvent event) {
        var menu = laneMenu(name);
        if (menu.getComponentCount() > 0) menu.show(event.getComponent(), event.getX(), event.getY());
      }
    }));
    scroll.validate(); // or there is nowhere to scroll to in a longer diagram
    scroll.getViewport().setViewPosition(position);
    if (focused) view.requestFocusInWindow();
    view.select(page.selected);
    showPreview();
    find(match);
    updateMinimap();

    boolean fewer = diagram.lifelines().size() < source.lifelines().size()
        || diagram.calls() < source.calls();
    var text = diagram.calls() + (fewer ? " of " + source.calls() : "") + " calls, "
        + (diagram.lifelines().size() - 1)
        + (fewer ? " of " + (source.lifelines().size() - 1) : "") + " classes";
    if (page.callers) {
      text = source.items().isEmpty() ? "Every path to this is left out by Hide"
          : (source.calls() <= 1) ? "Nothing in the project was found to call this"
          : source.items().size() + " starting points, " + text;
    }
    if (!diagram.unresolved().isEmpty()) text += ", " + diagram.unresolved().size() + " unresolved";
    if (!comparison.isEmpty()) text += ", " + comparison;
    if (!ran.isEmpty()) text += ", " + ran;
    if (diagram.truncated()) text += ", stopped at " + Analyzer.MAX_CALLS + " (lower the " + (page.callers ? "levels" : "depth") + ")";
    status.setText(text);
    status.setToolTipText(diagram.unresolved().isEmpty() ? null
        : "Unresolved: " + String.join(", ", diagram.unresolved()));
  }

  /** The menu of a class name, or of the space beside them if null. */
  JPopupMenu laneMenu(String name) {
    var menu = new JBPopupMenu();
    if (name != null) {
      if (!name.equals(page.lanes.focus())) {
        item(menu, "Focus on " + name, () -> arrange(() -> page.lanes.focus(name)));
      }
      item(menu, "Hide " + name + ", Keep What It Calls", () -> arrange(() -> page.lanes.hide(name)));
      var names = diagram.lifelines();
      int lane = names.indexOf(name);
      if (lane > 1) {
        item(menu, "Move Left", () -> arrange(() -> page.lanes.move(source, name, names.get(lane - 1))));
      }
      if (lane < names.size() - 1) {
        // Not past the hidden ones that may follow, which would seem to do nothing
        item(menu, "Move Right",
            () -> arrange(() -> page.lanes.move(source, names.get(lane + 1), name)));
      }
    }
    if (page.lanes.focus() != null || !page.lanes.hidden().isEmpty()) {
      if (menu.getComponentCount() > 0) menu.addSeparator();
      if (page.lanes.focus() != null) {
        item(menu, "Stop Focusing on " + page.lanes.focus(), () -> arrange(() -> page.lanes.focus(null)));
      }
      for (var other : page.lanes.hidden()) {
        item(menu, "Show " + other, () -> arrange(() -> page.lanes.unhide(other)));
      }
    }
    return menu;
  }

  /** The likely mistakes with locks, each of which leads to the code that it is about. */
  private JPopupMenu warningsMenu() {
    var menu = new JBPopupMenu();
    for (var warning : diagram.warnings()) {
      item(menu, warning.text(), () -> {
        select(warning.path(), false);
        open(warning.site(), true);
      });
    }
    return menu;
  }

  private JPopupMenu compareMenu() {
    var menu = new JBPopupMenu();
    if (page.compared != null) {
      item(menu, "Stop Comparing", () -> compareWith(null));
      menu.addSeparator();
    }
    item(menu, "With the Last Commit", () -> compareWith("HEAD"));
    item(menu, "With a Branch or Tag…", this::chooseBranch);
    item(menu, "With Another Commit…", () -> {
      var commit = Messages.showInputDialog(project, "Commit, such as HEAD~3 or its hash:", "Compare",
          null);
      if (commit != null && !commit.isBlank()) compareWith(commit.strip());
    });
    return menu;
  }

  private void compareWith(String name) {
    page.compared = name;
    showPage();
    refresh();
  }

  private void chooseBranch() {
    var drawn = page;
    AppExecutorUtil.getAppExecutorService().execute(() -> {
      java.util.List<String> names;
      try {
        names = Revision.names(directory(drawn));
      } catch (IOException | RuntimeException e) {
        SwingUtilities.invokeLater(() -> status.setText("Could not read the branches: " + e.getMessage()));
        return;
      }
      SwingUtilities.invokeLater(() -> {
        if (disposed) return;
        com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().createPopupChooserBuilder(names)
            .setTitle("Compare with")
            .setNamerForFiltering(name -> name)
            .setItemChosenCallback(this::compareWith)
            .createPopup().showUnderneathOf(compare);
      });
    });
  }

  private JPopupMenu savedMenu() {
    var menu = new JBPopupMenu();
    item(menu, "Save This Diagram…", () -> {
      var name = Messages.showInputDialog(project, "Name, which replaces a diagram that has it:",
          "Save Diagram", null, (page.savedAs == null) ? page.title : page.savedAs, null);
      if (name != null && !name.isBlank()) saveAs(name.strip());
    });
    var diagrams = SavedDiagrams.of(project);
    if (diagrams.names().isEmpty()) return menu;
    menu.addSeparator();
    var delete = new JMenu("Delete");
    for (var name : diagrams.names()) {
      item(menu, "Open " + name, () -> SequenceToolWindow.openSaved(project, name));
      var entry = new JMenuItem(name);
      entry.addActionListener(e -> {
        diagrams.delete(name);
        status.setText("Deleted " + name + ".");
      });
      delete.add(entry);
    }
    menu.addSeparator();
    menu.add(delete);
    return menu;
  }

  private void saveAs(String name) {
    boolean saved = ReadAction.computeBlocking(
        () -> SavedDiagrams.of(project).save(name, page, hide.getText().strip()));
    if (saved) {
      page.savedAs = name;
      titled.accept(name);
    }
    status.setText(saved ? "Saved as " + name + ", in .idea/callseq.xml."
        : "Code in a local class cannot be saved, as it has no name to find it by.");
  }

  /** Sets the user's note about a call, or removes it if empty. A saved diagram keeps it. */
  private void annotate(String path, String text) {
    if (text.isBlank()) page.notes.remove(path);
    else page.notes.put(path, text.strip());
    arrange(() -> {});
    if (page.savedAs != null) saveAs(page.savedAs);
  }

  private JPopupMenu exportMenu() {
    var menu = new JBPopupMenu();
    item(menu, "Save as PNG…", () -> save("png", this::writePng));
    item(menu, "Save as SVG…", () -> save("svg", this::writeSvg));
    menu.addSeparator();
    item(menu, "Copy as Mermaid", () -> copy(mermaid()));
    item(menu, "Copy as Markdown", () -> copy("```mermaid\n" + mermaid() + "```\n"));
    item(menu, "Save as Mermaid…", () -> save("mmd", this::writeMermaid));
    menu.addSeparator();
    item(menu, "Copy as PlantUML", () -> {
      CopyPasteManager.getInstance().setContents(new StringSelection(plantUml()));
      status.setText("Copied.");
    });
    item(menu, "Save as PlantUML…", () -> save("puml", this::writePlantUml));
    return menu;
  }

  private String mermaid() {
    return Mermaid.write(diagram, contexts.isSelected(), isOn(Option.ARGUMENTS));
  }

  private String plantUml() {
    return PlantUml.write(diagram, page.title, contexts.isSelected(), isOn(Option.ARGUMENTS));
  }

  private void writePlantUml(Path file) {
    var text = plantUml();
    write(file, "", () -> Files.writeString(file, text));
  }

  private void writeSvg(Path file) {
    var document = GenericDOMImplementation.getDOMImplementation()
        .createDocument("http://www.w3.org/2000/svg", "svg", null);
    var g = new SVGGraphics2D(document);
    g.setSVGCanvasSize(view.titledSize(page.title));
    view.paintTitled(g, page.title);
    write(file, "", () -> {
      try (var out = Files.newBufferedWriter(file)) {
        g.stream(out, true);
      }
    });
  }

  private void copy(String text) {
    CopyPasteManager.getInstance().setContents(new StringSelection(text));
    status.setText("Copied." + sizeWarning(text));
  }

  private static String sizeWarning(String mermaid) {
    return (mermaid.length() <= Mermaid.MAX_LENGTH) ? ""
        : " It is over Mermaid's usual size limit, so many sites will not draw it.";
  }

  private void save(String extension, Consumer<Path> writer) {
    var descriptor = new FileSaverDescriptor("Export Diagram", "", extension);
    var name = page.title.replaceAll("[^\\w.]+", "-") + "." + extension;
    var chosen = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
        .save(name);
    if (chosen != null) writer.accept(chosen.getFile().toPath());
  }

  private void writePng(Path file) {
    var image = view.image(page.title);
    if (image == null) {
      status.setText("Too large for an image. Collapse some calls, or export as Mermaid.");
      return;
    }
    write(file, "", () -> {
      if (!ImageIO.write(image, "png", file.toFile())) throw new IOException("no PNG writer");
    });
  }

  private void writeMermaid(Path file) {
    var text = mermaid();
    write(file, sizeWarning(text), () -> Files.writeString(file, text));
  }

  private void write(Path file, String warning, ThrowableRunnable<IOException> action) {
    status.setText("Saving…");
    AppExecutorUtil.getAppExecutorService().execute(() -> {
      String result;
      try {
        action.run();
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file);
        result = "Saved " + file + "." + warning;
      } catch (IOException e) {
        result = "Could not save " + file + ": " + e.getMessage();
      }
      var message = result;
      SwingUtilities.invokeLater(() -> status.setText(message));
    });
  }

  private void showLegend() {
    legend.removeAll();
    view.legend().entrySet().stream().limit(MAX_LEGEND).forEach(entry -> legend.add(
        new JBLabel(entry.getKey(), new ColorIcon(JBUI.scale(12), entry.getValue()), SwingConstants.LEFT)));
    int more = view.legend().size() - MAX_LEGEND;
    if (more > 0) legend.add(new JBLabel("and " + more + " more"));
    legend.setVisible(legend.getComponentCount() > 0);
    legend.revalidate();
    legend.repaint();
  }

  /** Opens a call one level past the depth, or closes it. */
  private void toggle(Call call) {
    page.folds.put(call.path(), call.fold() == Fold.CLOSED);
    refresh();
  }

  private void popup(MouseEvent event) {
    var call = view.callAt(event.getPoint());
    if (call != null) menu(call).show(view, event.getX(), event.getY());
  }

  JPopupMenu menu(Call call) {
    var name = call.className() + "." + call.methodName().replace("new ", "");
    var menu = new JBPopupMenu();
    item(menu, "Go to Method", () -> open(call.target(), true));
    item(menu, "Go to Where It Is Called", () -> open(call.site(), true));
    var method = ReadAction.computeBlocking(() -> Kotlin.method(call.target().getElement()));
    // One of the older code is not something to start from
    if (method != null && !call.path().startsWith(Comparison.GONE)
        && ReadAction.computeBlocking(() -> Kotlin.hasBody(method))) {
      item(menu, "New Diagram from Here", () -> SequenceToolWindow.open(project, method, false));
      item(menu, "Paths to Here", () -> SequenceToolWindow.open(project, method, true));
      item(menu, "Go into It in This Tab", () -> visit(new Page(method, false)));
      item(menu, "Paths to Here in This Tab", () -> visit(new Page(method, true)));
    }
    if (call.fold() != Fold.NONE) {
      item(menu, call.fold() == Fold.OPEN ? "Collapse" : "Expand", () -> toggle(call));
    }
    item(menu, page.notes.containsKey(call.path()) ? "Edit Note…" : "Add Note…", () -> {
      var text = Messages.showMultilineInputDialog(project, "Clear it to remove the note.",
          "Note on " + name, page.notes.getOrDefault(call.path(), ""), null, null);
      if (text != null) annotate(call.path(), text);
    });
    item(menu, "Highlight Every Call to " + name,
        () -> find.setText(DiagramView.qualifiedName(call)));
    menu.addSeparator();
    item(menu, "Hide " + name, () -> addHidden("^" + name.replace(".", "\\.") + "$"));
    item(menu, "Hide Everything in " + call.className(),
        () -> addHidden("^" + call.className() + "\\."));
    if (!call.implementations().isEmpty()) {
      var submenu = new JMenu("Follow Implementation");
      for (var implementation : call.implementations()) {
        var entry = new JCheckBoxMenuItem(implementation.name(),
            page.chosen.contains(implementation.qualifiedName()));
        entry.addActionListener(e -> choose(call, implementation.qualifiedName()));
        submenu.add(entry);
      }
      menu.addSeparator();
      menu.add(submenu);
    }
    return menu;
  }

  private static void item(JPopupMenu menu, String text, Runnable action) {
    var item = new JMenuItem(text);
    item.addActionListener(e -> action.run());
    menu.add(item);
  }

  /** Replaces the choice among a call's implementations, or clears it if already chosen. */
  private void choose(Call call, String implementation) {
    boolean clear = page.chosen.contains(implementation);
    call.implementations().forEach(other -> page.chosen.remove(other.qualifiedName()));
    if (!clear) page.chosen.add(implementation);
    refresh();
  }

  private void addHidden(String pattern) {
    var text = hide.getText().strip();
    hide.setText(text.isEmpty() ? pattern : text + "|" + pattern);
    hideChanged();
  }

  /** The file that an element is in, which for older code is only in memory. */
  private static VirtualFile fileOf(SmartPsiElementPointer<? extends PsiElement> pointer) {
    var element = pointer.getElement();
    return (element == null) ? null : element.getContainingFile().getViewProvider().getVirtualFile();
  }

  /** Where an element is, by its name if it has one, or null if it no longer exists. */
  private static TextRange rangeOf(SmartPsiElementPointer<? extends PsiElement> pointer) {
    var element = pointer.getElement();
    if (element instanceof PsiNameIdentifierOwner named && named.getNameIdentifier() != null) {
      element = named.getNameIdentifier();
    }
    return (element == null) ? null : element.getTextRange();
  }

  private void open(SmartPsiElementPointer<? extends PsiElement> pointer, boolean focus) {
    var file = ReadAction.computeBlocking(() -> fileOf(pointer));
    var range = ReadAction.computeBlocking(() -> rangeOf(pointer));
    if (file == null || range == null) {
      status.setText("That code no longer exists. Press Refresh.");
      return;
    }
    new com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file, range.getStartOffset())
        .navigate(focus);
  }

  DiagramView view() {
    return view;
  }

  @Override public void dispose() {
    disposed = true;
  }
}

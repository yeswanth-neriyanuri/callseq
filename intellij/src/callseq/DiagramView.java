package callseq;

import callseq.Diagram.*;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.ColorUtil;
import com.intellij.ui.JBColor;
import com.intellij.util.ui.GraphicsUtil;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.swing.*;

/** Paints a diagram. The layout is computed once, so painting only visits the visible rows. */
final class DiagramView extends JComponent {
  private static final Color LINE = new JBColor(new Color(0x8C919C), new Color(0x7A7F88));
  private static final Color ARROW = new JBColor(new Color(0x3574F0), new Color(0x6B9BFA));
  private static final Color HOVER = new JBColor(new Color(0xE7EFFD), new Color(0x2E436E));
  private static final Color MATCH = new JBColor(new Color(0xFFF2A8), new Color(0x5E5320));
  private static final Color CURRENT = new JBColor(new Color(0xFFC95C), new Color(0x94701B));
  private static final Color BAR = new JBColor(new Color(0xD5E1FB), new Color(0x35538F));

  private static final Color STOP = new JBColor(new Color(0xB3372F), new Color(0xDB7A73));

  private static final Color ADDED = new JBColor(new Color(0x208A3C), new Color(0x5FB874));
  private static final Color REMARK = new JBColor(new Color(0x00797B), new Color(0x52B8BA));
  private static final Color FIELD = new JBColor(new Color(0x8A5A00), new Color(0xC9A26D));

  private static final Color[] THREADS = {
    new JBColor(new Color(0x9B45C9), new Color(0xC58AE0)),
    new JBColor(new Color(0x208A3C), new Color(0x5FB874)),
    new JBColor(new Color(0xB8456B), new Color(0xE087A5)),
  };
  private static final Color[] LOCKS = {
    new JBColor(new Color(0xF2A20D), new Color(0xD9A343)),
    new JBColor(new Color(0x12A5A5), new Color(0x4DB8B8)),
    new JBColor(new Color(0xE0653A), new Color(0xE08F6E)),
    new JBColor(new Color(0x7A8F12), new Color(0xA9BC4F)),
  };

  /** Some 240 MB while the image is written. */
  private static final double MAX_PIXELS = 80_000_000;
  /** Below this the text is too small to read. */
  private static final double MIN_SCALE = 0.6;

  /** An arrow's row. */
  record Arrow(Call call, int y, int x1, int x2, Rectangle bounds, Color color) {}
  /** The line for an exit or a lock change, which have no arrow. */
  private record Note(String text, Color color, boolean exit, int x, int baseline,
      Rectangle bounds) {}
  /** The rows that run under the same locks. */
  private record Band(int top, int bottom, List<HeldLock> locks) {}
  /** The outline of a fragment, or the divider of its later sections. */
  private record Box(Rectangle bounds, String kind, String label, boolean divider, Color color) {}
  /** The span in which a method is running. */
  private record Bar(Rectangle bounds, Color color) {}

  private final Diagram diagram;
  private final FontMetrics metrics;
  private final int row = JBUI.scale(34);
  private final int loop = JBUI.scale(26);
  private final int pad = JBUI.scale(8);
  private final int[] columns;
  /** How many calls are running on each lifeline at the current y, during layout. */
  private final int[] running;
  private final List<Arrow> arrows = new ArrayList<>();
  private final List<Note> notes = new ArrayList<>();
  private final List<Band> bands = new ArrayList<>();
  private final Map<HeldLock, Color> lockColors = new LinkedHashMap<>();
  private final Map<Task, Color> taskColors = new LinkedHashMap<>();
  private final boolean contexts;
  private final boolean detailed;
  private final List<Box> boxes = new ArrayList<>();
  /** The color of what is only in one of two diagrams that are compared, while laying that out. */
  private Color changed;
  private final List<Bar> bars = new ArrayList<>();
  private final Dimension size;
  private double zoom = 1;
  private boolean exporting;
  private int width;
  private int y;
  private Arrow hovered;
  private List<Arrow> matches = List.of();
  private Arrow current;
  private Arrow selected;

  /** Contexts is whether to show the locks and threads, and detailed what the calls pass. */
  DiagramView(Diagram diagram, boolean contexts, boolean detailed) {
    this.detailed = detailed;
    this.diagram = diagram;
    this.contexts = contexts;
    setFont(UIUtil.getLabelFont());
    setOpaque(true);
    setBackground(UIUtil.getPanelBackground());
    metrics = getFontMetrics(getFont());
    columns = layoutColumns();
    running = new int[columns.length];
    width = columns[columns.length - 1] + metrics.stringWidth(lastName()) / 2 + 3 * pad;
    y = pad;
    layout(diagram.items(), 0);
    size = new Dimension(width + 2 * pad, y + row);
    setToolTipText("");
  }

  private String lastName() {
    return diagram.lifelines().get(diagram.lifelines().size() - 1);
  }

  /** Spaces the lifelines so that the headers and every label fit between them. */
  private int[] layoutColumns() {
    var names = diagram.lifelines();
    var gaps = new int[names.size()];
    for (int i = 1; i < gaps.length; i++) {
      gaps[i] = (metrics.stringWidth(names.get(i - 1)) + metrics.stringWidth(names.get(i))) / 2
          + 5 * pad;
    }
    widen(diagram.items(), gaps);
    var result = new int[gaps.length];
    result[0] = metrics.stringWidth(names.get(0)) / 2 + 6 * pad;
    for (int i = 1; i < gaps.length; i++) result[i] = result[i - 1] + gaps[i];
    return result;
  }

  private void widen(List<Item> items, int[] gaps) {
    for (var item : items) {
      switch (item) {
        case Call call -> {
          int label = labelWidth(call) + 4 * pad;
          int low = Math.min(call.from(), call.to());
          int high = Math.max(call.from(), call.to());
          if (low == high) {
            if (high + 1 < gaps.length) gaps[high + 1] = Math.max(gaps[high + 1], label + loop);
          } else {
            int span = Arrays.stream(gaps, low + 1, high + 1).sum();
            gaps[high] += Math.max(0, label - span);
          }
          widen(call.body(), gaps);
        }
        case Fragment fragment -> fragment.sections().forEach(s -> widen(s.items(), gaps));
        case Exit exit -> {} // may cross the lifelines
        case LockChange change -> {}
        case FieldUse use -> {}
        case Remark remark -> {}
      }
    }
  }

  /** Places the items from the current y, and returns the horizontal extent they cover. */
  private Rectangle layout(List<Item> items, int nesting) {
    Rectangle extent = null;
    for (var item : items) {
      if (item instanceof LockChange && !contexts) continue;
      var bounds = switch (item) {
        case Call call -> layoutCall(call, nesting);
        case Fragment fragment -> layoutFragment(fragment, nesting);
        case Exit exit -> layoutNote(exit.text(), STOP, true, exit.lane(), exit.context());
        case LockChange change -> layoutNote(change.text(), UIUtil.getContextHelpForeground(),
            false, change.lane(), change.context());
        case FieldUse use -> layoutNote(use.text(), FIELD, false, use.lane(), use.context());
        case Remark remark -> layoutNote(remark.text(), REMARK, false, remark.lane(), remark.context());
      };
      extent = (extent == null) ? bounds : extent.union(bounds);
    }
    return (extent == null) ? new Rectangle(columns[0], y, 0, 0) : extent;
  }

  /** The middle of the lifeline's innermost bar, which steps right with each nested call. */
  private int innermost(int lane) {
    return columns[lane] + Math.max(0, running[lane] - 1) * pad / 2;
  }

  private Rectangle layoutNote(String text, Color color, boolean exit, int lane, Context context) {
    int height = metrics.getHeight() + pad;
    var bounds = new Rectangle(innermost(lane), y, metrics.stringWidth(text) + 4 * pad,
        height);
    notes.add(new Note(text, color, exit, bounds.x, y + pad / 2 + metrics.getAscent(), bounds));
    y += height;
    extendBand(bounds, context);
    width = Math.max(width, bounds.x + bounds.width + 2 * pad);
    return bounds;
  }

  /** Adds a row to the band of its locks, or starts a new one if they differ. */
  private void extendBand(Rectangle row, Context context) {
    if (!contexts) return;
    var locks = context.locks().stream().distinct().toList();
    for (var lock : locks) lockColors.computeIfAbsent(lock, l -> LOCKS[lockColors.size() % LOCKS.length]);
    int bottom = row.y + row.height;
    var last = bands.isEmpty() ? null : bands.get(bands.size() - 1);
    if (last != null && last.locks().equals(locks)) {
      bands.set(bands.size() - 1, new Band(last.top(), bottom, locks));
    } else {
      if (last != null) {
        // The space between, such as the title of a box, is under the locks that are held on
        var common = last.locks().stream().filter(locks::contains).toList();
        if (last.bottom() < row.y && !common.isEmpty()) {
          bands.add(new Band(last.bottom(), row.y, common));
        }
      }
      bands.add(new Band(row.y, bottom, locks));
    }
  }

  private Color threadColor(Context context) {
    if (changed != null) return changed;
    return (!contexts || context.task() == null) ? ARROW
        : taskColors.computeIfAbsent(context.task(), t -> THREADS[taskColors.size() % THREADS.length]);
  }

  /** The background under a y position, tinted by the locks held there. */
  private Color backgroundAt(int position) {
    for (var band : bands) {
      if (position >= band.top() && position < band.bottom()) return tint(band.locks());
    }
    return getBackground();
  }

  private Color tint(List<HeldLock> locks) {
    var color = getBackground();
    for (var lock : locks) color = ColorUtil.mix(color, lockColors.get(lock), 0.2);
    return color;
  }

  /** What the colors stand for: each lock that is held and each task, in order of appearance. */
  Map<String, Color> legend() {
    var legend = new LinkedHashMap<String, Color>();
    lockColors.keySet().forEach(lock -> legend.putIfAbsent(
        lock.description().substring(0, 1).toUpperCase(Locale.ROOT) + lock.description().substring(1),
        tint(List.of(lock))));
    taskColors.forEach((task, color) -> legend.put("Task " + task.number() + ": " + task.name(), color));
    return legend;
  }

  /** The label with its fold button, if any. */
  private int labelWidth(Call call) {
    return metrics.stringWidth(call.label(detailed)) + (call.fold() == Fold.NONE ? 0 : button() + pad / 2);
  }

  private int button() {
    return metrics.getAscent();
  }

  private int labelX(Arrow arrow) {
    return (arrow.x1() == arrow.x2()) ? arrow.x1() + pad / 2 + loop + pad / 2
        : Math.min(arrow.x1(), arrow.x2())
            + (Math.abs(arrow.x2() - arrow.x1()) - labelWidth(arrow.call())) / 2;
  }

  private Rectangle buttonBounds(Arrow arrow) {
    return new Rectangle(labelX(arrow), arrow.y() - pad / 2 - button() + 1, button(), button());
  }

  /** Returns the call whose fold button is at the point, or null. */
  Call foldAt(Point point) {
    var arrow = arrowAt(point);
    if (arrow == null || arrow.call().fold() == Fold.NONE) return null;
    var bounds = buttonBounds(arrow);
    bounds.grow(pad / 4, pad / 4);
    return bounds.contains(unzoomed(point)) ? arrow.call() : null;
  }

  private Rectangle layoutCall(Call call, int nesting) {
    boolean self = (call.from() == call.to());
    int bar = columns[call.to()] + running[call.to()] * pad / 2;
    int x1 = innermost(call.from());
    int x2 = self ? x1 : bar;
    int text = labelWidth(call);
    int left = Math.min(x1, x2);
    int extent = self ? loop + 2 * pad + text : Math.max(Math.abs(x2 - x1), text + 2 * pad);
    var bounds = new Rectangle(left, y, extent, row);
    y += row;
    extendBand(bounds, call.context());
    var color = call.marks().contains(Runs.NOT_RUN) ? LINE : threadColor(call.context());
    arrows.add(new Arrow(call, y - pad, x1, x2, bounds, color));
    width = Math.max(width, bounds.x + bounds.width + 2 * pad);
    if (call.body().isEmpty()) return bounds;

    int start = y - pad;
    running[call.to()]++;
    var inner = layout(call.body(), nesting);
    running[call.to()]--;
    y += pad;
    int half = pad / 2;
    bars.add(new Bar(new Rectangle(bar - half, start, 2 * half, y - pad - start), color));
    return bounds.union(inner);
  }

  private Rectangle layoutFragment(Fragment fragment, int nesting) {
    var outer = changed;
    if (fragment.kind().equals(Comparison.ADDED)) changed = ADDED;
    if (fragment.kind().equals(Comparison.REMOVED)) changed = STOP;
    var color = (changed == outer) ? LINE : changed;
    try {
      return layoutFragment(fragment, nesting, color);
    } finally {
      changed = outer;
    }
  }

  private Rectangle layoutFragment(Fragment fragment, int nesting, Color color) {
    int top = y;
    int index = boxes.size();
    Rectangle extent = null;
    var dividers = new ArrayList<Integer>();
    for (var section : fragment.sections()) {
      dividers.add(y);
      y += metrics.getHeight() + pad;
      var inner = layout(section.items(), nesting + 1);
      extent = (extent == null) ? inner : extent.union(inner);
    }
    y += pad;
    int title = fragment.sections().stream()
        .mapToInt(s -> metrics.stringWidth(fragment.kind() + "  [" + s.label() + "]")).max()
        .orElse(0) + 3 * pad;
    int left = extent.x - pad;
    var outline = new Rectangle(left, top, Math.max(extent.width + 2 * pad, title), y - top);
    for (int i = 0; i < dividers.size(); i++) {
      var label = "[" + fragment.sections().get(i).label() + "]";
      var bounds = (i == 0) ? outline
          : new Rectangle(outline.x, dividers.get(i), outline.width, y - dividers.get(i));
      boxes.add(index + i, new Box(bounds, (i == 0) ? fragment.kind() : "", label, i > 0, color));
    }
    y += pad;
    width = Math.max(width, outline.x + outline.width + pad);
    return outline;
  }

  List<Arrow> arrows() {
    return arrows;
  }

  Call callAt(Point point) {
    var arrow = arrowAt(point);
    return (arrow == null) ? null : arrow.call();
  }

  double zoom() {
    return zoom;
  }

  /** Sets how large to draw, where 1 is the usual size. The layout stays as it is. */
  void setZoom(double zoom) {
    this.zoom = zoom;
    revalidate();
    repaint();
  }

  /** The place in the layout of a point on the screen. */
  private Point unzoomed(Point point) {
    return new Point((int) (point.x / zoom), (int) (point.y / zoom));
  }

  private Arrow arrowAt(Point point) {
    var place = unzoomed(point);
    return arrows.stream().filter(a -> a.bounds().contains(place)).findFirst().orElse(null);
  }

  /**
   * Highlights the calls whose Class.method() contains the text. Text with a dot is first taken as
   * the start of the name, so that "Node." does not match those of another class ending in Node.
   * Stays on the call with the path, if it matches.
   */
  void find(String text, String path) {
    matches = List.of();
    current = null;
    if (!text.isEmpty()) {
      var query = text.toLowerCase(Locale.ROOT);
      if (query.contains(".")) matches = arrows.stream().filter(a -> nameOf(a).startsWith(query)).toList();
      if (matches.isEmpty()) matches = arrows.stream().filter(a -> nameOf(a).contains(query)).toList();
      current = matches.stream().filter(a -> a.call().path().equals(path)).findFirst()
          .orElse(matches.isEmpty() ? null : matches.get(0));
    }
    repaint();
  }

  private static String nameOf(Arrow arrow) {
    return qualifiedName(arrow.call()).toLowerCase(Locale.ROOT);
  }

  static String qualifiedName(Call call) {
    return call.className() + "." + call.methodName() + "()";
  }

  /** Moves to a later or earlier match, wrapping around at the ends. */
  void step(int offset) {
    if (matches.isEmpty()) return;
    current = matches.get(Math.floorMod(matches.indexOf(current) + offset, matches.size()));
    repaint();
  }

  void scrollToMatch() {
    scrollTo(current);
  }

  void scrollToSelected() {
    scrollTo(selected);
  }

  /** Selects the call with a path, or none if there is no such call. */
  void select(String path) {
    selected = arrows.stream().filter(a -> a.call().path().equals(path)).findFirst().orElse(null);
    repaint();
  }

  Call selected() {
    return (selected == null) ? null : selected.call();
  }

  /** The path of the call some places below the selected one, or of the first. */
  String neighbor(int offset) {
    int index = (selected == null) ? 0 : arrows.indexOf(selected) + offset;
    return arrows.isEmpty() ? null : arrows.get(Math.clamp(index, 0, arrows.size() - 1)).call().path();
  }

  /** The path of the call that the selected one is made in, of those that are shown. */
  String parent() {
    if (selected == null) return neighbor(0);
    var path = selected.call().path();
    while (path.contains("/")) {
      path = path.substring(0, path.lastIndexOf('/'));
      for (var arrow : arrows) {
        if (arrow.call().path().equals(path)) return path;
      }
    }
    return selected.call().path();
  }

  /** The path of the call at a place in the code, or of one to the method there; null if none. */
  String callIn(VirtualFile file, int offset) {
    Arrow best = null;
    int length = Integer.MAX_VALUE;
    for (var arrow : arrows) {
      for (var pointer : List.of(arrow.call().site(), arrow.call().target())) {
        // Not the pointer's own range, which it lacks for a method known from the index
        var element = file.equals(pointer.getVirtualFile()) ? pointer.getElement() : null;
        if (element == null || arrow.call().path().startsWith(Comparison.GONE) || !element.getTextRange().containsOffset(offset)) continue;
        int size = element.getTextLength();
        // Of several calls to the same, stay on the selected one
        if (size < length || (size == length && arrow == selected)) {
          best = arrow;
          length = size;
        }
      }
    }
    return (best == null) ? null : best.call().path();
  }

  private void scrollTo(Arrow arrow) {
    if (arrow == null) return;
    var bounds = new Rectangle(arrow.bounds());
    bounds.grow(4 * pad, 2 * row);
    scrollRectToVisible(new Rectangle((int) (bounds.x * zoom), (int) (bounds.y * zoom),
        (int) (bounds.width * zoom), (int) (bounds.height * zoom)));
  }

  /** The path of the current match, or null. */
  String matchPath() {
    return (current == null) ? null : current.call().path();
  }

  int matchCount() {
    return matches.size();
  }

  /** The position of the current match, from one. */
  int matchPosition() {
    return matches.indexOf(current) + 1;
  }

  void hover(Point point) {
    var arrow = (point == null) ? null : arrowAt(point);
    if (arrow == hovered) return;
    hovered = arrow;
    setCursor(Cursor.getPredefinedCursor(arrow == null ? Cursor.DEFAULT_CURSOR : Cursor.HAND_CURSOR));
    repaint();
  }

  @Override public String getToolTipText(MouseEvent event) {
    var fold = foldAt(event.getPoint());
    if (fold != null) return (fold.fold() == Fold.OPEN) ? "Collapse" : "Expand";
    var call = callAt(event.getPoint());
    if (call == null) return null;
    var tip = "<html><b>" + call.className() + "." + call.methodName() + "</b>"
        + ReadAction.computeBlocking(() -> Signature.describe(call.target().getElement()));
    if (contexts) {
      var about = new ArrayList<>(call.context().locks().stream().map(HeldLock::description)
          .distinct().toList());
      if (call.context().task() != null) {
        about.add((call.async() ? "as task " : "in task ") + call.context().task().number());
      }
      if (!about.isEmpty()) tip += "<br><i>" + String.join(", ", about) + "</i>";
    }
    return tip;
  }

  @Override public Dimension getPreferredSize() {
    return new Dimension((int) Math.ceil(size.width * zoom), (int) Math.ceil(size.height * zoom));
  }

  /** The size at a zoom of 1. */
  Dimension layoutSize() {
    return size;
  }

  /** Paints the shape of the diagram, without text, at a scale for each direction. */
  void paintOverview(Graphics2D g, double scaleX, double scaleY) {
    int right = (int) (size.width * scaleX);
    for (var band : bands) {
      if (band.locks().isEmpty()) continue;
      int top = (int) (band.top() * scaleY);
      g.setColor(tint(band.locks()));
      g.fillRect(0, top, right, Math.max(1, (int) (band.bottom() * scaleY) - top));
    }
    g.setColor(ColorUtil.mix(getBackground(), LINE, 0.4));
    for (int x : columns) {
      g.drawLine((int) (x * scaleX), 0, (int) (x * scaleX), (int) (size.height * scaleY));
    }
    for (var arrow : arrows) {
      int at = (int) (arrow.y() * scaleY);
      int from = (int) (arrow.x1() * scaleX);
      int to = (int) (arrow.x2() * scaleX);
      g.setColor(arrow.color());
      g.drawLine(from, at, (from == to) ? to + 2 : to, at);
    }
    // Over everything else, as they are what one looks for
    for (var match : matches) {
      if (match != current) paintMark(g, match, scaleY, right);
    }
    if (current != null) paintMark(g, current, scaleY, right);
  }

  private void paintMark(Graphics2D g, Arrow match, double scaleY, int right) {
    g.setColor(match == current ? CURRENT : ColorUtil.mix(MATCH, CURRENT, 0.4));
    g.fillRect(0, (int) (match.y() * scaleY) - 1, right, match == current ? 4 : 2);
  }

  @Override protected void paintComponent(Graphics graphics) {
    var g = (Graphics2D) graphics.create();
    GraphicsUtil.setupAAPainting(g);
    g.scale(zoom, zoom);
    var clip = g.getClipBounds();
    if (clip == null) clip = new Rectangle(size);
    g.setColor(getBackground());
    g.fill(clip);
    g.setFont(getFont());

    for (var band : bands) {
      if (band.locks().isEmpty() || band.bottom() < clip.y || band.top() > clip.y + clip.height) continue;
      g.setColor(tint(band.locks()));
      g.fillRect(clip.x, band.top(), clip.width, band.bottom() - band.top());
    }
    for (var match : matches) {
      if (!match.bounds().intersects(clip)) continue;
      g.setColor(fill(match));
      g.fill(match.bounds());
    }
    if (hovered != null) {
      g.setColor(fill(hovered));
      g.fill(hovered.bounds());
    }
    g.setColor(LINE);
    for (int x : columns) g.drawLine(x, clip.y, x, clip.y + clip.height);
    if (selected != null && !exporting) {
      g.setColor(ARROW);
      g.draw(selected.bounds());
    }
    var solid = g.getStroke();
    var dashed = new BasicStroke(1, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10,
        new float[] {4, 4}, 0);
    for (var bar : bars.reversed()) {
      if (!bar.bounds().intersects(clip)) continue;
      g.setColor(bar.color() == ARROW ? BAR : ColorUtil.mix(getBackground(), bar.color(), 0.3));
      g.fill(bar.bounds());
      // Nested bars overlap, so their edges have to stand out in a dark theme too
      g.setColor(ColorUtil.mix(getBackground(), bar.color(), 0.7));
      g.draw(bar.bounds());
    }
    for (var box : boxes) {
      if (box.bounds().intersects(clip)) paintBox(g, box, solid, dashed);
    }
    for (var note : notes) {
      if (!note.bounds().intersects(clip)) continue;
      int half = pad / 2;
      int middle = note.baseline() - metrics.getAscent() / 2 + 1;
      g.setColor(note.color());
      if (note.exit()) {
        g.drawLine(note.x() - half, middle - half, note.x() + half, middle + half);
        g.drawLine(note.x() - half, middle + half, note.x() + half, middle - half);
      } else {
        g.fillRect(note.x() - half, middle - half, 2 * half, 2 * half);
      }
      text(g, note.text(), note.x() + 2 * pad, note.baseline(), note.color());
    }
    for (var arrow : arrows) {
      if (arrow.bounds().intersects(clip)) paintArrow(g, arrow, solid, dashed);
    }
    g.dispose();
  }

  private void paintBox(Graphics2D g, Box box, Stroke solid, Stroke dashed) {
    var bounds = box.bounds();
    g.setColor(box.color());
    if (box.divider()) {
      g.setStroke(dashed);
      g.drawLine(bounds.x, bounds.y, bounds.x + bounds.width, bounds.y);
      g.setStroke(solid);
    } else {
      g.draw(bounds);
    }
    int x = bounds.x + pad;
    int baseline = bounds.y + metrics.getAscent() + pad / 2;
    if (!box.kind().isEmpty()) {
      g.setFont(getFont().deriveFont(Font.BOLD));
      text(g, box.kind(), x, baseline, box.color() == LINE ? UIUtil.getLabelForeground() : box.color());
      x += g.getFontMetrics().stringWidth(box.kind()) + pad;
      g.setFont(getFont());
    }
    text(g, box.label(), x, baseline, UIUtil.getContextHelpForeground());
  }

  /** What an arrow's row is filled with, or null for the background. */
  private Color fill(Arrow arrow) {
    return (arrow == current) ? CURRENT : matches.contains(arrow) ? MATCH
        : (arrow == hovered) ? HOVER : null;
  }

  private void paintArrow(Graphics2D g, Arrow arrow, Stroke solid, Stroke dashed) {
    int half = pad / 2;
    int tip;
    int direction;
    int label = labelX(arrow);
    int labelY = arrow.y() - half;
    var color = arrow.color();
    g.setColor(color);
    g.setStroke(arrow.call().async() ? dashed : solid);
    if (arrow.x1() == arrow.x2()) {
      int x = arrow.x1() + half;
      int top = arrow.y() - row / 3;
      g.drawLine(x, top, x + loop, top);
      g.drawLine(x + loop, top, x + loop, arrow.y());
      g.drawLine(x, arrow.y(), x + loop, arrow.y());
      tip = x;
      direction = -1;
    } else {
      direction = (arrow.x2() > arrow.x1()) ? 1 : -1;
      tip = arrow.x2() - direction * half;
      g.drawLine(arrow.x1() + direction * half, arrow.y(), tip, arrow.y());
    }
    g.setStroke(solid);
    int back = tip - direction * pad;
    g.fillPolygon(new int[] {tip, back, back},
        new int[] {arrow.y(), arrow.y() - half, arrow.y() + half}, 3);
    if (arrow.call().fold() != Fold.NONE) {
      var button = buttonBounds(arrow);
      g.setColor(getBackground());
      g.fill(button);
      g.setColor(color);
      g.drawRect(button.x, button.y, button.width - 1, button.height - 1);
      int middleX = button.x + button.width / 2;
      int middleY = button.y + button.height / 2;
      int arm = button.width / 4;
      g.drawLine(middleX - arm, middleY, middleX + arm, middleY);
      if (arrow.call().fold() == Fold.CLOSED) {
        g.drawLine(middleX, middleY - arm, middleX, middleY + arm);
      }
      label += button.width + half;
    }
    var fill = fill(arrow);
    text(g, arrow.call().label(detailed), label, labelY,
        arrow.call().marks().contains(Runs.NOT_RUN) ? UIUtil.getContextHelpForeground() : UIUtil.getLabelForeground(),
        (fill == null) ? backgroundAt(labelY) : fill);
  }

  /** Draws text over a patch of background, so that lifelines do not cross it. */
  private void text(Graphics2D g, String text, int x, int baseline, Color color) {
    text(g, text, x, baseline, color, backgroundAt(baseline));
  }

  private static void text(Graphics2D g, String text, int x, int baseline, Color color,
      Color background) {
    var font = g.getFontMetrics();
    g.setColor(background);
    g.fillRect(x, baseline - font.getAscent(), font.stringWidth(text),
        font.getAscent() + font.getDescent() - 1);
    g.setColor(color);
    g.drawString(text, x, baseline);
  }

  /** What the user does with the class names. A name is null beside them, or on the caller. */
  interface HeaderActions {
    void click(String name);

    /** Puts a class before another, or last if that is null. */
    void move(String name, String before);

    void popup(String name, MouseEvent event);
  }

  /** The class names, which stay in place while the diagram scrolls down. */
  JComponent header(HeaderActions actions) {
    var drag = new HeaderDrag();
    var header = new JComponent() {
      @Override public String getToolTipText(MouseEvent event) {
        int lane = laneAt(event.getX());
        return (lane <= 0) ? null : "Highlight the calls to " + diagram.lifelines().get(lane)
            + ". Drag to move it, right-click to focus on it or hide it.";
      }

      @Override public Dimension getPreferredSize() {
        return new Dimension(DiagramView.this.getPreferredSize().width, (int) Math.ceil(headerHeight() * zoom));
      }

      @Override protected void paintComponent(Graphics graphics) {
        var g = (Graphics2D) graphics.create();
        GraphicsUtil.setupAAPainting(g);
        g.setColor(DiagramView.this.getBackground());
        g.fillRect(0, 0, getWidth(), getHeight());
        g.scale(zoom, zoom);
        g.setFont(DiagramView.this.getFont());
        for (int i = 0; i < columns.length; i++) {
          var name = diagram.lifelines().get(i);
          int text = metrics.stringWidth(name);
          var box = new Rectangle(columns[i] - text / 2 - pad, pad / 2,
              text + 2 * pad, metrics.getHeight() + pad);
          g.setColor(i == drag.lane && drag.moving ? HOVER : BAR);
          g.fill(box);
          g.setColor(LINE);
          g.draw(box);
          g.drawLine(columns[i], box.y + box.height, columns[i], headerHeight());
          g.setColor(UIUtil.getLabelForeground());
          g.drawString(name, columns[i] - text / 2, box.y + pad / 2 + metrics.getAscent());
        }
        if (drag.moving) {
          int x = (drag.target == columns.length) ? columns[columns.length - 1]
              + metrics.stringWidth(lastName()) / 2 + 2 * pad
              : (columns[drag.target - 1] + columns[drag.target]) / 2;
          g.setColor(ARROW);
          g.fillRect(x - 1, 0, JBUI.scale(3), headerHeight());
        }
        g.dispose();
      }
    };
    header.setOpaque(true);
    header.setToolTipText("");
    var mouse = new MouseAdapter() {
      @Override public void mouseMoved(MouseEvent e) {
        header.setCursor(Cursor.getPredefinedCursor(
            laneAt(e.getX()) > 0 ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
      }
      @Override public void mouseClicked(MouseEvent e) {
        // On a Mac, a click with Control held is a right click
        if (nameAt(e) != null && SwingUtilities.isLeftMouseButton(e) && !e.isControlDown()) {
          actions.click(nameAt(e));
        }
      }
      @Override public void mousePressed(MouseEvent e) {
        if (e.isPopupTrigger()) {
          actions.popup(nameAt(e), e);
        } else if (SwingUtilities.isLeftMouseButton(e)) {
          drag.lane = Math.max(0, laneAt(e.getX()));
          drag.start = e.getX();
        }
      }
      @Override public void mouseDragged(MouseEvent e) {
        if (drag.lane == 0 || (!drag.moving && Math.abs(e.getX() - drag.start) < pad)) return;
        drag.moving = true;
        drag.target = 1;
        while (drag.target < columns.length && columns[drag.target] * zoom < e.getX()) drag.target++;
        // The header follows the diagram when that scrolls
        scrollRectToVisible(new Rectangle(e.getX() - 2 * pad, getVisibleRect().y, 4 * pad, 1));
        header.repaint();
      }
      @Override public void mouseReleased(MouseEvent e) {
        int lane = drag.lane;
        boolean moved = drag.moving && drag.target != lane && drag.target != lane + 1;
        drag.lane = 0;
        drag.moving = false;
        header.repaint();
        if (e.isPopupTrigger()) {
          actions.popup(nameAt(e), e);
        } else if (moved) {
          var names = diagram.lifelines();
          actions.move(names.get(lane), (drag.target == names.size()) ? null : names.get(drag.target));
        }
      }
      private String nameAt(MouseEvent e) {
        int lane = laneAt(e.getX());
        return (lane <= 0) ? null : diagram.lifelines().get(lane);
      }
    };
    header.addMouseListener(mouse);
    header.addMouseMotionListener(mouse);
    return header;
  }

  private int headerHeight() {
    return metrics.getHeight() + 3 * pad;
  }

  /** The class name being dragged, and the lifeline that it would be put before. */
  private static final class HeaderDrag {
    int lane;
    int start;
    int target;
    boolean moving;
  }

  /**
   * Paints the whole diagram, with a title and the legend, at twice its size or as near to that as
   * fits in memory. Returns null if that would be too small to read.
   */
  BufferedImage image(String title) {
    var full = titledSize(title);
    double scale = Math.min(2, Math.sqrt(MAX_PIXELS / full.width / full.height));
    if (scale < MIN_SCALE) return null;
    var image = new BufferedImage((int) (full.width * scale), (int) (full.height * scale),
        BufferedImage.TYPE_3BYTE_BGR);
    var g = image.createGraphics();
    g.scale(scale, scale);
    paintTitled(g, title);
    g.dispose();
    return image;
  }

  /** The size of the whole diagram with its title and legend. */
  Dimension titledSize(String title) {
    int fullWidth = Math.max(size.width, 2 * pad + metrics.stringWidth(title));
    for (var name : legend().keySet()) {
      fullWidth = Math.max(fullWidth, 5 * pad + metrics.stringWidth(name));
    }
    return new Dimension(fullWidth, legendHeight() + headerHeight() + size.height);
  }

  private int legendHeight() {
    return 2 * pad + (metrics.getHeight() + pad) * (1 + legend().size());
  }

  /** Paints what titledSize is the size of. */
  void paintTitled(Graphics2D g, String title) {
    double shown = zoom;
    zoom = 1;
    exporting = true;
    try {
      paintAll(g, title);
    } finally {
      zoom = shown;
      exporting = false;
    }
  }

  private void paintAll(Graphics2D g, String title) {
    var header = header(null);
    header.setSize(header.getPreferredSize());
    int line = metrics.getHeight() + pad;
    var legend = legend();
    int top = legendHeight();
    var full = titledSize(title);
    GraphicsUtil.setupAAPainting(g);
    g.setColor(getBackground());
    g.fillRect(0, 0, full.width, full.height);
    g.setFont(getFont().deriveFont(Font.BOLD));
    g.setColor(UIUtil.getLabelForeground());
    int y = pad + metrics.getAscent();
    g.drawString(title, pad, y);
    g.setFont(getFont());
    for (var entry : legend.entrySet()) {
      y += line;
      g.setColor(entry.getValue());
      g.fillRect(pad, y - metrics.getAscent(), metrics.getAscent(), metrics.getAscent());
      g.setColor(UIUtil.getLabelForeground());
      g.drawString(entry.getKey(), 2 * pad + metrics.getAscent(), y);
    }
    g.translate(0, top);
    header.paint(g);
    g.translate(0, header.getHeight());
    g.setClip(0, 0, full.width, size.height);
    hovered = null;
    paintComponent(g);
  }

  /** The lifeline whose name is at an x position in the header, or -1. The first is the caller. */
  private int laneAt(int position) {
    int x = (int) (position / zoom);
    for (int i = 0; i < columns.length; i++) {
      int half = metrics.stringWidth(diagram.lifelines().get(i)) / 2 + pad;
      if (Math.abs(x - columns[i]) <= half) return i;
    }
    return -1;
  }
}

package callseq;

import callseq.Diagram.*;
import com.intellij.ui.JBColor;
import com.intellij.util.ui.GraphicsUtil;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import java.awt.*;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.swing.*;

/** Paints a diagram. The layout is computed once, so painting only visits the visible rows. */
final class DiagramView extends JComponent {
  private static final Color LINE = JBColor.namedColor("Component.borderColor", JBColor.GRAY);
  private static final Color ARROW = new JBColor(new Color(0x3574F0), new Color(0x6B9BFA));
  private static final Color HOVER = new JBColor(new Color(0xE7EFFD), new Color(0x2E436E));
  private static final Color BAR = new JBColor(new Color(0xD5E1FB), new Color(0x35538F));

  /** An arrow's row. */
  record Arrow(Call call, int y, int x1, int x2, Rectangle bounds) {}
  /** The outline of a fragment, or the divider of its later sections. */
  private record Box(Rectangle bounds, String kind, String label, boolean divider) {}
  /** The span in which a method is running. */
  private record Bar(Rectangle bounds) {}

  private final Diagram diagram;
  private final FontMetrics metrics;
  private final int row = JBUI.scale(34);
  private final int loop = JBUI.scale(26);
  private final int pad = JBUI.scale(8);
  private final int[] columns;
  private final List<Arrow> arrows = new ArrayList<>();
  private final List<Box> boxes = new ArrayList<>();
  private final List<Bar> bars = new ArrayList<>();
  private final Dimension size;
  private int width;
  private int y;
  private Arrow hovered;

  DiagramView(Diagram diagram) {
    this.diagram = diagram;
    setFont(UIUtil.getLabelFont());
    setOpaque(true);
    setBackground(UIUtil.getPanelBackground());
    metrics = getFontMetrics(getFont());
    columns = layoutColumns();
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
          int label = metrics.stringWidth(call.label()) + 4 * pad;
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
      }
    }
  }

  /** Places the items from the current y, and returns the horizontal extent they cover. */
  private Rectangle layout(List<Item> items, int nesting) {
    Rectangle extent = null;
    for (var item : items) {
      var bounds = switch (item) {
        case Call call -> layoutCall(call, nesting);
        case Fragment fragment -> layoutFragment(fragment, nesting);
      };
      extent = (extent == null) ? bounds : extent.union(bounds);
    }
    return (extent == null) ? new Rectangle(columns[0], y, 0, 0) : extent;
  }

  private Rectangle layoutCall(Call call, int nesting) {
    int x1 = columns[call.from()];
    int x2 = columns[call.to()];
    int text = metrics.stringWidth(call.label());
    boolean self = (x1 == x2);
    int left = Math.min(x1, x2);
    int extent = self ? loop + 2 * pad + text : Math.max(Math.abs(x2 - x1), text + 2 * pad);
    var bounds = new Rectangle(left, y, extent, row);
    y += row;
    arrows.add(new Arrow(call, y - pad, x1, x2, bounds));
    width = Math.max(width, bounds.x + bounds.width + 2 * pad);
    if (call.body().isEmpty()) return bounds;

    int start = y - pad;
    var inner = layout(call.body(), nesting);
    y += pad;
    int half = pad / 2;
    bars.add(new Bar(new Rectangle(x2 - half, start, 2 * half, y - pad - start)));
    return bounds.union(inner);
  }

  private Rectangle layoutFragment(Fragment fragment, int nesting) {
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
      boxes.add(index + i, new Box(bounds, (i == 0) ? fragment.kind() : "", label, i > 0));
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

  private Arrow arrowAt(Point point) {
    return arrows.stream().filter(a -> a.bounds().contains(point)).findFirst().orElse(null);
  }

  void hover(Point point) {
    var arrow = (point == null) ? null : arrowAt(point);
    if (arrow == hovered) return;
    hovered = arrow;
    setCursor(Cursor.getPredefinedCursor(arrow == null ? Cursor.DEFAULT_CURSOR : Cursor.HAND_CURSOR));
    repaint();
  }

  @Override public String getToolTipText(MouseEvent event) {
    var call = callAt(event.getPoint());
    return (call == null) ? null
        : call.className() + "." + call.methodName() + (call.async() ? " (as a task)" : "");
  }

  @Override public Dimension getPreferredSize() {
    return size;
  }

  @Override protected void paintComponent(Graphics graphics) {
    var g = (Graphics2D) graphics.create();
    GraphicsUtil.setupAAPainting(g);
    var clip = g.getClipBounds();
    if (clip == null) clip = new Rectangle(size);
    g.setColor(getBackground());
    g.fill(clip);
    g.setFont(getFont());

    if (hovered != null) {
      g.setColor(HOVER);
      g.fill(hovered.bounds());
    }
    g.setColor(LINE);
    for (int x : columns) g.drawLine(x, clip.y, x, clip.y + clip.height);
    var solid = g.getStroke();
    var dashed = new BasicStroke(1, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10,
        new float[] {4, 4}, 0);
    for (var bar : bars) {
      if (!bar.bounds().intersects(clip)) continue;
      g.setColor(BAR);
      g.fill(bar.bounds());
      g.setColor(LINE);
      g.draw(bar.bounds());
    }
    for (var box : boxes) {
      if (box.bounds().intersects(clip)) paintBox(g, box, solid, dashed);
    }
    for (var arrow : arrows) {
      if (arrow.bounds().intersects(clip)) paintArrow(g, arrow, solid, dashed);
    }
    g.dispose();
  }

  private void paintBox(Graphics2D g, Box box, Stroke solid, Stroke dashed) {
    var bounds = box.bounds();
    g.setColor(LINE);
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
      text(g, box.kind(), x, baseline, UIUtil.getLabelForeground());
      x += g.getFontMetrics().stringWidth(box.kind()) + pad;
      g.setFont(getFont());
    }
    text(g, box.label(), x, baseline, UIUtil.getContextHelpForeground());
  }

  private void paintArrow(Graphics2D g, Arrow arrow, Stroke solid, Stroke dashed) {
    int half = pad / 2;
    int tip;
    int direction;
    int label;
    int labelY = arrow.y() - half;
    g.setColor(ARROW);
    g.setStroke(arrow.call().async() ? dashed : solid);
    if (arrow.x1() == arrow.x2()) {
      int x = arrow.x1() + half;
      int top = arrow.y() - row / 3;
      g.drawLine(x, top, x + loop, top);
      g.drawLine(x + loop, top, x + loop, arrow.y());
      g.drawLine(x, arrow.y(), x + loop, arrow.y());
      tip = x;
      direction = -1;
      label = x + loop + half;
    } else {
      direction = (arrow.x2() > arrow.x1()) ? 1 : -1;
      tip = arrow.x2() - direction * half;
      g.drawLine(arrow.x1() + direction * half, arrow.y(), tip, arrow.y());
      label = Math.min(arrow.x1(), arrow.x2())
          + (Math.abs(arrow.x2() - arrow.x1()) - metrics.stringWidth(arrow.call().label())) / 2;
    }
    g.setStroke(solid);
    int back = tip - direction * pad;
    g.fillPolygon(new int[] {tip, back, back},
        new int[] {arrow.y(), arrow.y() - half, arrow.y() + half}, 3);
    text(g, arrow.call().label(), label, labelY, UIUtil.getLabelForeground());
  }

  /** Draws text over a patch of background, so that lifelines do not cross it. */
  private void text(Graphics2D g, String text, int x, int baseline, Color color) {
    var font = g.getFontMetrics();
    boolean hover = (hovered != null) && hovered.bounds().contains(x, baseline);
    g.setColor(hover ? HOVER : getBackground());
    g.fillRect(x, baseline - font.getAscent(), font.stringWidth(text),
        font.getAscent() + font.getDescent() - 1);
    g.setColor(color);
    g.drawString(text, x, baseline);
  }

  /** The class names, which stay in place while the diagram scrolls down. */
  JComponent header() {
    var header = new JComponent() {
      @Override public Dimension getPreferredSize() {
        return new Dimension(size.width, metrics.getHeight() + 3 * pad);
      }

      @Override protected void paintComponent(Graphics graphics) {
        var g = (Graphics2D) graphics.create();
        GraphicsUtil.setupAAPainting(g);
        g.setColor(DiagramView.this.getBackground());
        g.fillRect(0, 0, getWidth(), getHeight());
        g.setFont(DiagramView.this.getFont());
        for (int i = 0; i < columns.length; i++) {
          var name = diagram.lifelines().get(i);
          int text = metrics.stringWidth(name);
          var box = new Rectangle(columns[i] - text / 2 - pad, pad / 2,
              text + 2 * pad, metrics.getHeight() + pad);
          g.setColor(BAR);
          g.fill(box);
          g.setColor(LINE);
          g.draw(box);
          g.drawLine(columns[i], box.y + box.height, columns[i], getHeight());
          g.setColor(UIUtil.getLabelForeground());
          g.drawString(name, columns[i] - text / 2, box.y + pad / 2 + metrics.getAscent());
        }
        g.dispose();
      }
    };
    header.setOpaque(true);
    return header;
  }
}

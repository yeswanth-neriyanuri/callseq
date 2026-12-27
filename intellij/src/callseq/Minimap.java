package callseq;

import com.intellij.ui.ColorUtil;
import com.intellij.ui.JBColor;
import com.intellij.util.ui.JBUI;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.*;

/**
 * The whole diagram beside the part of it that is in view, which can be dragged. A tall diagram is
 * squeezed to the height, as it is the sequence of colors and search matches that tells the place.
 */
final class Minimap extends JComponent {
  private static final Color FRAME = new JBColor(new Color(0x3574F0), new Color(0x6B9BFA));

  private final JScrollPane scroll;
  private DiagramView view;

  Minimap(JScrollPane scroll) {
    this.scroll = scroll;
    setOpaque(true);
    setPreferredSize(new Dimension(JBUI.scale(120), 0));
    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
    setToolTipText("Click or drag to move around the diagram");
    scroll.getViewport().addChangeListener(e -> repaint());
    var mouse = new MouseAdapter() {
      @Override public void mousePressed(MouseEvent e) {
        moveTo(e.getPoint());
      }
      @Override public void mouseDragged(MouseEvent e) {
        moveTo(e.getPoint());
      }
    };
    addMouseListener(mouse);
    addMouseMotionListener(mouse);
  }

  void setView(DiagramView view) {
    this.view = view;
    repaint();
  }

  private double scaleX() {
    return (double) getWidth() / view.getPreferredSize().width;
  }

  private double scaleY() {
    return Math.min(scaleX(), (double) getHeight() / view.getPreferredSize().height);
  }

  /** Brings a point of the map to the middle of the view. */
  private void moveTo(Point point) {
    if (view == null) return;
    var shown = scroll.getViewport().getExtentSize();
    var size = view.getPreferredSize();
    int x = (int) (point.x / scaleX()) - shown.width / 2;
    int y = (int) (point.y / scaleY()) - shown.height / 2;
    scroll.getViewport().setViewPosition(new Point(
        Math.clamp(x, 0, Math.max(0, size.width - shown.width)),
        Math.clamp(y, 0, Math.max(0, size.height - shown.height))));
  }

  @Override protected void paintComponent(Graphics graphics) {
    var g = (Graphics2D) graphics.create();
    g.setColor(scroll.getBackground());
    g.fillRect(0, 0, getWidth(), getHeight());
    if (view != null && getWidth() > 0 && getHeight() > 0) {
      view.paintOverview(g, scaleX() * view.zoom(), scaleY() * view.zoom());
      var shown = scroll.getViewport().getViewRect();
      int height = Math.max(JBUI.scale(4), (int) (shown.height * scaleY()));
      var frame = new Rectangle((int) (shown.x * scaleX()), (int) (shown.y * scaleY()),
          Math.min(getWidth(), (int) (shown.width * scaleX())) - 1, height - 1);
      g.setColor(ColorUtil.withAlpha(FRAME, 0.15));
      g.fill(frame);
      g.setColor(FRAME);
      g.draw(frame);
    }
    g.dispose();
  }
}

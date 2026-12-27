package callseq;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.DumbAwareToggleAction;
import java.awt.Component;
import java.util.function.Consumer;
import javax.swing.JComponent;

/**
 * A menu of IntelliJ's own kind, unlike a JPopupMenu, whose items it does not highlight. What is
 * chosen also runs with the lock that reading code needs.
 */
final class Menu extends DefaultActionGroup {
  void item(String text, Runnable action) {
    add(named(text, new DumbAwareAction() {
      @Override public ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
      }
      @Override public void actionPerformed(AnActionEvent event) {
        action.run();
      }
    }));
  }

  void check(String text, boolean on, Consumer<Boolean> action) {
    add(named(text, new DumbAwareToggleAction() {
      @Override public ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
      }
      @Override public boolean isSelected(AnActionEvent event) {
        return on;
      }
      @Override public void setSelected(AnActionEvent event, boolean selected) {
        action.accept(selected);
      }
    }));
  }

  Menu submenu(String text) {
    var menu = named(text, new Menu());
    menu.setPopup(true);
    add(menu);
    return menu;
  }

  /** Not as a constructor's argument, where an underscore would mark a shortcut. */
  private static <T extends AnAction> T named(String text, T action) {
    action.getTemplatePresentation().setText(text, false);
    return action;
  }

  boolean isEmpty() {
    return getChildrenCount() == 0;
  }

  void showUnder(Component component) {
    show(component, 0, component.getHeight());
  }

  void show(Component component, int x, int y) {
    if (isEmpty()) return;
    var popup = ActionManager.getInstance().createActionPopupMenu("CallSequence", this);
    if (component instanceof JComponent target) popup.setTargetComponent(target);
    popup.getComponent().show(component, x, y);
  }
}

package callseq;

import callseq.Diagram.*;
import java.util.List;

/** Writes a diagram as the text of a Mermaid sequence diagram. */
final class Mermaid {
  /** The text length past which Mermaid refuses to draw, unless its configuration is changed. */
  static final int MAX_LENGTH = 50_000;

  private final StringBuilder out = new StringBuilder("sequenceDiagram\n");
  private final boolean contexts;
  private final boolean detailed;

  private Mermaid(boolean contexts, boolean detailed) {
    this.contexts = contexts;
    this.detailed = detailed;
  }

  /** Contexts is whether to include the locks and tasks, and detailed what the calls pass. */
  static String write(Diagram diagram, boolean contexts, boolean detailed) {
    var writer = new Mermaid(contexts, detailed);
    for (int i = 0; i < diagram.lifelines().size(); i++) {
      writer.line(1, "participant p" + i + " as " + escape(diagram.lifelines().get(i)));
    }
    writer.write(diagram.items(), 1);
    return writer.out.toString();
  }

  private void write(List<Item> items, int indent) {
    for (var item : items) {
      switch (item) {
        case Call call -> write(call, indent);
        case Exit exit -> note(exit.lane(), exit.text(), indent);
        case LockChange change -> {
          if (contexts) note(change.lane(), change.text(), indent);
        }
        case FieldUse use -> note(use.lane(), use.text(), indent);
        case Remark remark -> note(remark.lane(), remark.text(), indent);
        case Fragment fragment -> {
          for (int i = 0; i < fragment.sections().size(); i++) {
            var section = fragment.sections().get(i);
            // The section that is an else already says so by its keyword
            line(indent, (i == 0) ? kind(fragment) + " " + escape(section.label()) : "else");
            write(section.items(), indent + 1);
          }
          line(indent, "end");
        }
      }
    }
  }

  /** What was added or removed has no box of its own in Mermaid. */
  private static String kind(Fragment fragment) {
    return Comparison.isOwn(fragment)
        ? "opt " + fragment.kind() : fragment.kind();
  }

  private void write(Call call, int indent) {
    var label = call.label(detailed);
    if (call.fold() == Fold.CLOSED && call.note().isEmpty()) label += " …";
    if (contexts && call.async()) label += " (task " + call.context().task().number() + ")";
    line(indent, "p" + call.from() + (call.async() ? "-)" : "->>") + "p" + call.to() + ": "
        + escape(label));
    if (!call.body().isEmpty()) {
      line(indent, "activate p" + call.to());
      write(call.body(), indent + 1);
      line(indent, "deactivate p" + call.to());
    }
  }

  private void note(int lane, String text, int indent) {
    line(indent, "Note right of p" + lane + ": " + escape(text));
  }

  private void line(int indent, String text) {
    out.append("  ".repeat(indent)).append(text).append('\n');
  }

  /** Replaces the characters that Mermaid gives a meaning to with its entity codes. */
  private static String escape(String text) {
    var escaped = new StringBuilder();
    for (char c : text.toCharArray()) {
      switch (c) {
        case '#', ';', '<', '>', '%', '{', '}' -> escaped.append('#').append((int) c).append(';');
        default -> escaped.append(c);
      }
    }
    return escaped.toString();
  }
}

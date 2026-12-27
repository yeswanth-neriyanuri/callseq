package callseq;

import callseq.Diagram.*;
import java.util.List;

/** Writes a diagram as the text of a PlantUML sequence diagram. */
final class PlantUml {
  private final StringBuilder out = new StringBuilder("@startuml\nhide footbox\n");
  private final boolean contexts;
  private final boolean detailed;

  private PlantUml(boolean contexts, boolean detailed) {
    this.contexts = contexts;
    this.detailed = detailed;
  }

  /** Contexts is whether to include the locks and tasks, and detailed what the calls pass. */
  static String write(Diagram diagram, String title, boolean contexts, boolean detailed) {
    var writer = new PlantUml(contexts, detailed);
    writer.line(0, "title " + escape(title));
    for (int i = 0; i < diagram.lifelines().size(); i++) {
      writer.line(0, "participant \"" + escape(diagram.lifelines().get(i)) + "\" as p" + i);
    }
    writer.write(diagram.items(), 0);
    return writer.out.append("@enduml\n").toString();
  }

  private void write(List<Item> items, int indent) {
    for (var item : items) {
      switch (item) {
        case Call call -> write(call, indent);
        case Exit exit -> note(exit.lane(), exit.text(), indent);
        case FieldUse use -> note(use.lane(), use.text(), indent);
        case Remark remark -> note(remark.lane(), remark.text(), indent);
        case LockChange change -> {
          if (contexts) note(change.lane(), change.text(), indent);
        }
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

  private static String kind(Fragment fragment) {
    return Comparison.isOwn(fragment)
        ? "group " + fragment.kind() : fragment.kind();
  }

  private void write(Call call, int indent) {
    var label = call.label(detailed);
    if (call.fold() == Fold.CLOSED && call.note().isEmpty()) label += " …";
    if (contexts && call.async()) label += " (task " + call.context().task().number() + ")";
    line(indent, "p" + call.from() + (call.async() ? " ->> p" : " -> p") + call.to() + " : " + escape(label));
    if (!call.body().isEmpty()) {
      line(indent, "activate p" + call.to());
      write(call.body(), indent + 1);
      line(indent, "deactivate p" + call.to());
    }
  }

  private void note(int lane, String text, int indent) {
    line(indent, "note right of p" + lane + " : " + escape(text));
  }

  private void line(int indent, String text) {
    out.append("  ".repeat(indent)).append(text).append('\n');
  }

  /** Writes the characters that PlantUML gives a meaning to by their number. */
  private static String escape(String text) {
    var escaped = new StringBuilder();
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      boolean doubled = i > 0 && c == text.charAt(i - 1) && "*/_-.=#".indexOf(c) >= 0;
      if (doubled || "<>\\~\"%|".indexOf(c) >= 0) escaped.append(String.format("<U+%04X>", (int) c));
      else escaped.append(c);
    }
    return escaped.toString();
  }
}

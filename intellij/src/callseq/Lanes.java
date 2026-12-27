package callseq;

import callseq.Diagram.*;
import java.util.*;

/**
 * Which of a diagram's lifelines to show, and in what order. They are known by name, so that a
 * choice outlasts drawing the diagram again. The caller's always stays, and is first.
 */
final class Lanes {
  private final Set<String> hidden = new LinkedHashSet<>();
  private String focus;
  private List<String> order = List.of();

  void hide(String name) {
    hidden.add(name);
    if (name.equals(focus)) focus = null;
  }

  void unhide(String name) {
    hidden.remove(name);
  }

  /** Shows only the calls to and from a lifeline, or all if null. */
  void focus(String name) {
    focus = name;
    hidden.remove(name);
  }

  /** Puts a lifeline before another, or last if that is null. */
  void move(Diagram source, String name, String before) {
    if (name.equals(before)) return;
    var names = new ArrayList<>(ordered(source.lifelines()));
    names.remove(name);
    names.add((before == null) ? names.size() : names.indexOf(before), name);
    order = names;
  }

  void reset() {
    hidden.clear();
    focus = null;
    order = List.of();
  }

  List<String> order() {
    return order;
  }

  void restore(Collection<String> hidden, String focus, List<String> order) {
    this.hidden.addAll(hidden);
    this.focus = focus;
    this.order = List.copyOf(order);
  }

  Set<String> hidden() {
    return Collections.unmodifiableSet(hidden);
  }

  String focus() {
    return focus;
  }

  boolean isChanged() {
    return !hidden.isEmpty() || focus != null || !order.isEmpty();
  }

  /** All names but the caller's. One that is new since they were moved goes where it would be. */
  private List<String> ordered(List<String> lifelines) {
    var natural = List.copyOf(new LinkedHashSet<>(lifelines.subList(1, lifelines.size())));
    var names = new ArrayList<>(order);
    names.retainAll(natural);
    for (int i = 0; i < natural.size(); i++) {
      if (!names.contains(natural.get(i))) {
        names.add((i == 0) ? 0 : names.indexOf(natural.get(i - 1)) + 1, natural.get(i));
      }
    }
    return names;
  }

  Diagram apply(Diagram source) {
    if (!isChanged()) return source;
    var arrangement = new Arrangement(source.lifelines());
    var items = arrangement.keep(source.items(), 0, false, false);
    var used = new TreeSet<Integer>();
    int calls = collect(items, used);
    used.remove(0);

    var names = ordered(source.lifelines());
    var lanes = new ArrayList<>(used);
    lanes.sort(Comparator.comparingInt(lane -> names.indexOf(source.lifelines().get(lane))));
    lanes.add(0, 0);
    return new Diagram(lanes.stream().map(source.lifelines()::get).toList(),
        renumber(items, lanes), calls, source.unresolved(), source.truncated(),
        source.warnings());
  }

  /** Counts the calls, and collects the lifelines that are in use. */
  private static int collect(List<Item> items, Set<Integer> used) {
    int calls = 0;
    for (var item : items) {
      switch (item) {
        case Call call -> {
          used.add(call.from());
          used.add(call.to());
          calls += 1 + collect(call.body(), used);
        }
        case Exit exit -> used.add(exit.lane());
        case LockChange change -> used.add(change.lane());
        case FieldUse use -> used.add(use.lane());
        case Remark remark -> used.add(remark.lane());
        case Fragment fragment -> {
          for (var section : fragment.sections()) calls += collect(section.items(), used);
        }
      }
    }
    return calls;
  }

  private static List<Item> renumber(List<Item> items, List<Integer> lanes) {
    return items.stream().<Item>map(item -> switch (item) {
      case Call call -> call.with(lanes.indexOf(call.from()), lanes.indexOf(call.to()),
          call.async(), renumber(call.body(), lanes));
      case Exit exit -> new Exit(lanes.indexOf(exit.lane()), exit.label(), exit.condition(),
          exit.loopOnly(), exit.context());
      case LockChange change -> new LockChange(lanes.indexOf(change.lane()), change.lock(),
          change.taken(), change.context());
      case FieldUse use -> new FieldUse(lanes.indexOf(use.lane()), use.accesses(), use.context());
      case Remark remark -> remark; // added after this
      case Fragment fragment -> new Fragment(fragment.kind(), fragment.sections().stream()
          .map(s -> new Section(s.label(), renumber(s.items(), lanes))).toList());
    }).toList();
  }

  private final class Arrangement {
    final boolean[] isHidden;
    final boolean[] isFocus;
    final boolean focused;

    Arrangement(List<String> lifelines) {
      isHidden = new boolean[lifelines.size()];
      isFocus = new boolean[lifelines.size()];
      for (int i = 1; i < isHidden.length; i++) {
        isHidden[i] = hidden.contains(lifelines.get(i));
        isFocus[i] = lifelines.get(i).equals(focus);
      }
      // The class may be gone from the diagram for now, say at a lower depth
      focused = lifelines.subList(1, lifelines.size()).contains(focus);
    }

    /**
     * Leaves out calls, and puts those that they go on to make in their place.
     *
     * @param lane the nearest lifeline around these items that is not hidden
     * @param lifted whether the call that made these items was left out
     * @param async whether a call that was left out had handed these items to another thread
     */
    List<Item> keep(List<Item> items, int lane, boolean lifted, boolean async) {
      return Analyzer.prune(keepAll(items, lane, lifted, async));
    }

    private List<Item> keepAll(List<Item> items, int lane, boolean lifted, boolean async) {
      var kept = new ArrayList<Item>();
      for (var item : items) {
        switch (item) {
          case Call call -> {
            int from = isHidden[call.from()] ? lane : call.from();
            int inner = isHidden[call.to()] ? lane : call.to();
            boolean shown = !isHidden[call.to()] && (!focused || isFocus[from] || isFocus[call.to()]);
            boolean handedOver = async || call.async();
            if (shown) {
              kept.add(call.with(from, call.to(), handedOver, keep(call.body(), inner, false, false)));
            } else {
              kept.addAll(keepAll(call.body(), inner, true, handedOver));
            }
          }
          // It is the method that was left out which returns, not the one that these are now in
          case Exit exit -> {
            if (!lifted) kept.add(exit);
          }
          case Remark remark -> kept.add(remark);
          case FieldUse use -> {
            if (!lifted) kept.add(use);
          }
          case LockChange change -> {
            if (!lifted || !focused) {
              kept.add(new LockChange(isHidden[change.lane()] ? lane : change.lane(), change.lock(),
                  change.taken(), change.context()));
            }
          }
          case Fragment fragment -> kept.add(new Fragment(fragment.kind(),
              fragment.sections().stream().map(s -> new Section(s.label(),
                  keepAll(s.items(), lane, lifted, async))).toList()));
        }
      }
      return kept;
    }
  }
}

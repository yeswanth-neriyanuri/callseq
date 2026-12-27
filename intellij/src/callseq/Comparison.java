package callseq;

import callseq.Diagram.*;
import java.util.*;

/**
 * Merges a diagram with the one of older code. What is only in one of them is put into a box that
 * says so, and a call that passes something else than before is marked with what it was.
 */
final class Comparison {
  static final String ADDED = "added";
  static final String REMOVED = "removed";
  /** Starts the kind of a box that is gone while what it held is not. */
  static final String WAS = "was ";
  /** Starts the paths of calls that are gone, as the present calls may have the same. */
  static final String GONE = "-";

  private final String name;
  private final List<String> lifelines;
  private final List<String> older;
  /** The calls that were drawn in full, to compare one that refers to them. */
  private final Map<String, Call> drawn = new HashMap<>();
  private final Map<String, Call> drawnNow = new HashMap<>();
  private int added;
  private int removed;
  private int changed;

  private Comparison(Diagram old, Diagram now, String name) {
    this.name = name;
    lifelines = new ArrayList<>(now.lifelines());
    older = old.lifelines();
    index(old.items(), older, drawn);
    index(now.items(), lifelines, drawnNow);
  }

  /** The merged diagram, and in words how much differs. */
  record Result(Diagram diagram, String summary) {}

  static Result of(Diagram old, Diagram now, String name) {
    var comparison = new Comparison(old, now, name);
    var items = List.<Item>of(comparison.merge((Call) old.items().get(0), (Call) now.items().get(0)));
    var unresolved = new TreeSet<>(now.unresolved());
    for (var call : old.unresolved()) {
      if (!now.unresolved().contains(call)) unresolved.add(call + " (" + name + ")");
    }
    var summary = comparison.added + comparison.removed + comparison.changed == 0
        ? "the same as " + name : "compared with " + name + ": " + comparison.added + " added, "
        + comparison.removed + " removed, " + comparison.changed + " changed";
    return new Result(new Diagram(comparison.lifelines, items, now.calls() + comparison.removed,
        unresolved, old.truncated() || now.truncated(), now.warnings()), summary);
  }

  private static void index(List<Item> items, List<String> lifelines, Map<String, Call> drawn) {
    for (var item : items) {
      if (item instanceof Fragment fragment) fragment.sections().forEach(s -> index(s.items(), lifelines, drawn));
      if (!(item instanceof Call call)) continue;
      if (call.fold() == Fold.OPEN) drawn.putIfAbsent(key(call, lifelines), call);
      index(call.body(), lifelines, drawn);
    }
  }

  private Call merge(Call old, Call now) {
    var marks = new ArrayList<>(now.marks());
    if (!old.arguments().equals(now.arguments()) || !old.marks().equals(now.marks())) {
      changed++;
      marks.add("was " + old.withNote("").label(true));
    } else if (old.async() != now.async()) {
      changed++;
      marks.add("was " + (old.async() ? "handed to another thread" : "called directly"));
    }
    var before = old;
    if (old.fold() == Fold.CLOSED) {
      before = drawn.get(key(old, older));
    }
    if (now.fold() == Fold.CLOSED && before != null && drawnNow.get(key(now, lifelines)) instanceof Call shown
        && !within(before.body(), older).equals(within(shown.body(), lifelines))) {
      changed++;
      marks.add("changed inside");
    }
    // What is folded away on either side cannot be compared
    var body = (now.fold() == Fold.CLOSED || before == null) ? now.body()
        : merge(before.body(), now.body());
    return now.with(marks, now.path(), body);
  }

  /** Lines up what both have in common, in order, and boxes what lies between. */
  private List<Item> merge(List<Item> old, List<Item> now) {
    var common = new int[old.size() + 1][now.size() + 1];
    for (int i = old.size() - 1; i >= 0; i--) {
      for (int j = now.size() - 1; j >= 0; j--) {
        common[i][j] = key(old.get(i), older).equals(key(now.get(j), lifelines))
            ? common[i + 1][j + 1] + 1 : Math.max(common[i + 1][j], common[i][j + 1]);
      }
    }
    var result = new ArrayList<Item>();
    var before = new ArrayList<Item>();
    var after = new ArrayList<Item>();
    int i = 0;
    int j = 0;
    while (i < old.size() || j < now.size()) {
      boolean both = i < old.size() && j < now.size();
      if (both && key(old.get(i), older).equals(key(now.get(j), lifelines))) {
        flush(before, after, result);
        result.add(merge(old.get(i++), now.get(j++)));
      } else if (j == now.size() || (both && common[i + 1][j] >= common[i][j + 1])) {
        before.add(old.get(i++));
      } else {
        after.add(now.get(j++));
      }
    }
    flush(before, after, result);
    return result;
  }

  private Item merge(Item old, Item now) {
    if (old instanceof Call then && now instanceof Call call) return merge(then, call);
    if (!(old instanceof Fragment then && now instanceof Fragment fragment)) return now;
    var sections = new ArrayList<Section>();
    for (int i = 0; i < fragment.sections().size(); i++) {
      var section = fragment.sections().get(i);
      sections.add(new Section(section.label(), merge(then.sections().get(i).items(), section.items())));
    }
    return new Fragment(fragment.kind(), sections);
  }

  /** The items of a body, without those of its calls. */
  private static List<String> within(List<Item> items, List<String> lifelines) {
    var keys = new ArrayList<String>();
    for (var item : items) {
      keys.add(key(item, lifelines));
      if (item instanceof Fragment fragment) {
        fragment.sections().forEach(s -> keys.addAll(within(s.items(), lifelines)));
      }
    }
    return keys;
  }

  /** What makes two items the same, of which the parts may still differ. */
  private static String key(Item item, List<String> lifelines) {
    return switch (item) {
      case Call call -> "call " + lifelines.get(call.to()) + "." + call.methodName();
      case Fragment fragment -> fragment.kind() + fragment.sections().stream().map(Section::label).toList();
      case Exit exit -> "exit " + exit.text();
      case LockChange change -> change.text();
      case FieldUse use -> use.text();
      case Remark remark -> remark.text();
    };
  }

  /** Boxes what differs, except that a box with another condition is still the same if much of it is. */
  private void flush(List<Item> before, List<Item> after, List<Item> result) {
    if (before.isEmpty() && after.isEmpty()) return;
    int size = result.size();
    for (int i = 0; i < before.size(); i++) {
      for (int j = 0; j < after.size(); j++) {
        if (!(before.get(i) instanceof Fragment old && after.get(j) instanceof Fragment now)
            || !isAlike(old, now)) continue;
        box(before.subList(0, i), after.subList(0, j), result);
        changed++;
        var merged = (Fragment) merge(old, now);
        var sections = new ArrayList<>(merged.sections());
        var first = sections.get(0);
        sections.set(0, new Section(first.label() + " (was " + old.sections().get(0).label() + ")",
            first.items()));
        result.add(new Fragment(merged.kind(), sections));
        before.subList(0, i + 1).clear();
        after.subList(0, j + 1).clear();
        flush(before, after, result);
        return;
      }
    }
    for (int i = 0; i < before.size(); i++) {
      if (!(before.get(i) instanceof Fragment old) || !holds(old, older, after, lifelines)) continue;
      var section = old.sections().get(0);
      var shared = shared(section.items(), older, after, lifelines);
      box(before.subList(0, i), after.subList(0, shared[0]), result);
      changed++;
      result.add(new Fragment(WAS + old.kind(), List.of(new Section(section.label(),
          merge(section.items(), after.subList(shared[0], shared[1]))))));
      box(before.subList(i + 1, before.size()), after.subList(shared[1], after.size()), result);
      after.clear();
    }
    for (int i = 0; i < after.size(); i++) {
      if (!(after.get(i) instanceof Fragment now) || !holds(now, lifelines, before, older)) continue;
      var section = now.sections().get(0);
      var shared = shared(section.items(), lifelines, before, older);
      box(before.subList(0, shared[0]), after.subList(0, i), result);
      changed++;
      result.add(new Fragment(now.kind(), List.of(new Section(section.label() + " (new)",
          merge(before.subList(shared[0], shared[1]), section.items())))));
      box(before.subList(shared[1], before.size()), after.subList(i + 1, after.size()), result);
      before.clear();
    }
    if (result.size() == size) box(before, after, result);
    before.clear();
    after.clear();
  }

  /** Whether much of what is in a box is in the other code without the box. */
  private static boolean holds(Fragment box, List<String> boxLanes, List<Item> others, List<String> lanes) {
    if (box.sections().size() != 1) return false;
    return share(within(box.sections().get(0).items(), boxLanes), within(others, lanes));
  }

  /** From where to where the others have something of what is in a box. */
  private static int[] shared(List<Item> inside, List<String> insideLanes, List<Item> others,
      List<String> lanes) {
    var keys = within(inside, insideLanes);
    int first = -1;
    int last = -1;
    for (int i = 0; i < others.size(); i++) {
      if (Collections.disjoint(within(List.of(others.get(i)), lanes), keys)) continue;
      if (first < 0) first = i;
      last = i;
    }
    return new int[] {first, last + 1};
  }

  /** Whether at least half of the first list is also in the second. */
  private static boolean share(List<String> some, List<String> others) {
    int common = 0;
    for (var key : some) if (others.remove(key)) common++;
    return common > 0 && common * 2 >= some.size();
  }

  private boolean isAlike(Fragment old, Fragment now) {
    if (!old.kind().equals(now.kind()) || old.sections().size() != now.sections().size()) return false;
    var keys = within(List.of(old), older);
    var others = within(List.of(now), lifelines);
    keys.remove(0); // the box itself
    others.remove(0);
    return (keys.size() <= others.size()) ? share(keys, others) : share(others, keys);
  }

  private void box(List<Item> before, List<Item> after, List<Item> result) {
    if (!before.isEmpty()) {
      removed += count(before);
      result.add(new Fragment(REMOVED, List.of(new Section("since " + name, gone(before)))));
    }
    if (!after.isEmpty()) {
      added += count(after);
      result.add(new Fragment(ADDED, List.of(new Section("since " + name, List.copyOf(after)))));
    }
  }

  /** Whether a box is one of these, which the formats to export to do not know. */
  static boolean isOwn(Fragment fragment) {
    return fragment.kind().equals(ADDED) || fragment.kind().equals(REMOVED) || fragment.kind().startsWith(WAS);
  }

  private static int count(List<Item> items) {
    return items.stream().mapToInt(item -> switch (item) {
      case Call call -> 1 + count(call.body());
      case Fragment fragment -> fragment.sections().stream().mapToInt(s -> count(s.items())).sum();
      default -> 0;
    }).sum();
  }

  /** The items of the old diagram, with the columns of the merged one. */
  private List<Item> gone(List<Item> items) {
    return items.stream().<Item>map(item -> switch (item) {
      case Call call -> call.with(lane(call.from()), lane(call.to()), call.async(), gone(call.body()))
          .with(call.marks(), GONE + call.path(), gone(call.body()));
      case Fragment fragment -> new Fragment(fragment.kind(), fragment.sections().stream()
          .map(s -> new Section(s.label(), gone(s.items()))).toList());
      case Exit exit -> new Exit(lane(exit.lane()), exit.label(), exit.condition(), exit.loopOnly(), exit.context());
      case LockChange c -> new LockChange(lane(c.lane()), c.lock(), c.taken(), c.context());
      case FieldUse use -> new FieldUse(lane(use.lane()), use.accesses(), use.context());
      case Remark remark -> remark;
    }).toList();
  }

  private int lane(int old) {
    var type = older.get(old);
    int lane = lifelines.indexOf(type);
    if (lane >= 0) return lane;
    lifelines.add(type);
    return lifelines.size() - 1;
  }
}

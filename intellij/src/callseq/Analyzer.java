package callseq;

import callseq.Diagram.*;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.LocalSearchScope;
import com.intellij.psi.search.SearchScope;
import com.intellij.psi.search.searches.OverridingMethodsSearch;
import com.intellij.psi.search.searches.ReferencesSearch;
import com.intellij.psi.util.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Follows the calls that a method makes into the project's own source. Trivial getters are left
 * out. An abstract call is followed when it has one implementation, or when one was chosen. A
 * lambda or task is followed to where it is run, through variables and arguments.
 * Requires a read action and finished indexes.
 */
final class Analyzer {
  static final int MAX_CALLS = 5_000;
  static final int MAX_LABEL = 70;

  /** The locks that a method leaves taken for its caller, or releases for it. */
  private record Effect(List<HeldLock> taken, List<HeldLock> released) {
    static final Effect NONE = new Effect(List.of(), List.of());
  }

  private enum Verb { TAKE, TRY, RELEASE }

  /** A call on a lock. */
  private record LockCall(Verb verb, HeldLock lock) {}

  /** A lock that a condition tells was taken; drawn is whether an earlier one already did. */
  private record Attempt(HeldLock lock, boolean drawn) {}

  /** Whose code to go into, besides the project's, if its sources are attached. */
  record Follow(boolean libraries, boolean jdk) {}

  /** A body that a call can reach, with what is known of the functions passed to it. */
  private record Code(PsiParameterListOwner element, Map<PsiParameter, List<Code>> functions) {}

  private final Project project;
  private final int maxDepth;
  private final Predicate<String> excluded;
  private final List<PsiClass> chosen;
  private final Map<String, Boolean> folds;
  private final boolean fields;
  private final Follow follow;

  private final Map<PsiClass, Integer> lifelines = new LinkedHashMap<>();
  private final Map<PsiMethod, List<PsiMethod>> overriders = new HashMap<>();
  private final Map<PsiVariable, List<PsiExpression>> assigned = new HashMap<>();
  private final Map<Code, Integer> expanded = new HashMap<>();
  private final Deque<PsiElement> stack = new ArrayDeque<>();
  private final Set<String> unresolved = new TreeSet<>();
  private final Warnings warnings = new Warnings();
  private final Map<PsiMethod, Effect> effects = new HashMap<>();
  /** The bodies drawn since the enclosing call began, to not draw a passed function twice. */
  private Set<PsiElement> ran = new HashSet<>();
  /** When looking for the paths to a method, that method and those that lead to it. */
  private PsiMethod goal;
  private Set<PsiMethod> leading;
  private boolean includeTests;
  private final Revision revision;
  private Spring spring;
  private boolean truncated;
  private int calls;
  private int tasks;

  /**
   * Folds maps a call's path to whether the user opened or closed it, overriding the depth. Fields
   * is whether to include the uses of fields that can change. Revision is null for the present code.
   */
  Analyzer(Project project, int maxDepth, Predicate<String> excluded, Collection<String> chosen,
      Map<String, Boolean> folds, boolean fields, Follow follow, Revision revision) {
    this.follow = follow;
    this.revision = revision;
    this.fields = fields;
    this.project = project;
    this.maxDepth = maxDepth;
    this.excluded = excluded;
    this.folds = folds;
    var scope = GlobalSearchScope.allScope(project);
    this.chosen = chosen.stream()
        .map(name -> JavaPsiFacade.getInstance(project).findClass(name, scope))
        .filter(Objects::nonNull).toList();
  }

  Diagram analyze(PsiMethod start) {
    includeTests = isTest(start);
    spring = new Spring(project, includeTests);
    var root = call(0, new Code(start, Map.of()), start, start, 0, false, null, "",
        new Context(List.of(), null));
    return diagram(List.of(root));
  }

  /** Draws every path to a method from up to the maximum depth of calls away. */
  Diagram analyzeCallers(PsiMethod target) {
    includeTests = isTest(target);
    spring = new Spring(project, includeTests);
    var finder = new CallerFinder(target, maxDepth, GlobalSearchScope.projectScope(project), spring,
        m -> isSource(m) && (includeTests || !isTest(m)));
    goal = target;
    leading = finder.methods();
    truncated = finder.truncated();
    var paths = new ArrayList<Item>();
    for (var start : finder.starts()) {
      if (excluded.test(ownerAndName(start))) continue;
      var call = call(0, new Code(start, Map.of()), start, start, 0, false, null,
          ownerAndName(start) + start.getParameterList().getText(), new Context(List.of(), null));
      if (call.body().isEmpty() && !start.equals(target)) continue;
      paths.add(finder.hasMoreCallers(start) ? call.withNote("has callers, raise levels") : call);
    }
    unresolved.clear(); // calls beside the paths, which are not drawn
    return diagram(paths);
  }

  private Diagram diagram(List<Item> items) {
    var names = Stream.concat(Stream.of("Caller"),
        lifelines.keySet().stream().map(Analyzer::nameOf)).toList();
    return new Diagram(names, items, calls, unresolved, truncated, warnings.all());
  }

  /** The declared method is the one named at the call, or null for a lambda. The mark may be null. */
  private Call call(int from, Code code, PsiMethod declared, PsiElement site, int depth,
      boolean async, String mark, String path, Context context) {
    ProgressManager.checkCanceled();
    var element = code.element();
    var repository = spring.repositoryOf(site);
    boolean generated = repository != null && element.equals(declared) && element.getBody() == null;
    var owner = generated ? repository : ownerOf(element);
    int to = lifelines.computeIfAbsent(owner, c -> lifelines.size() + 1);
    // A path is drawn in full, once
    int remaining = (leading != null) ? 1 : Math.max(0, maxDepth - depth - 1);
    var others = (declared == null) ? List.<PsiMethod>of() : implementations(declared);
    calls++;
    ran.add(element);

    var marks = new ArrayList<String>();
    if (depth == 0 && element instanceof PsiMethod method && spring.trigger(method) != null) {
      marks.add(spring.trigger(method));
    }
    if (mark != null) marks.add(mark);
    var inside = context;
    HeldLock begun = null;
    if (element instanceof PsiMethod method) {
      var bypass = (depth == 0) ? Spring.bypass(method, null, site)
          : Spring.bypass(method, declared, site);
      marks.addAll(spring.marks(method, bypass, inTransaction(context)));
      var transaction = (bypass == null) ? spring.transaction(method) : Spring.Transaction.UNCHANGED;
      if (transaction == Spring.Transaction.NONE || transaction == Spring.Transaction.NEW) {
        inside = outsideTransaction(context);
      }
      if (transaction == Spring.Transaction.NEW
          || (transaction == Spring.Transaction.REQUIRED && !inTransaction(context))) {
        begun = inTransaction(context) ? NEW_TRANSACTION : TRANSACTION;
        inside = plus(inside, begun);
      }
    }

    var note = "";
    var fold = Fold.NONE;
    List<Item> body = List.of();
    if (element.equals(goal)) {
      note = "target";
    } else if (generated) {
      note = "by Spring Data";
    } else if (element instanceof PsiMethod method && isAbstract(method)) {
      note = others.isEmpty() ? "abstract" : others.size() + (others.size() == 1 ? " implementation" : " implementations");
    } else if (stack.contains(element)) {
      note = "recursive";
    } else if (depth > 0 && calls >= MAX_CALLS) {
      truncated = true;
      note = "not followed";
    } else {
      boolean repeated = expanded.getOrDefault(code, -1) >= remaining;
      if (depth == 0 || folds.getOrDefault(path, remaining > 0 && !repeated)) {
        expanded.merge(code, remaining, Math::max);
        body = scan(code, to, depth, false, path, inside);
        if (begun != null && body.stream().anyMatch(Analyzer::hasCall)) {
          body = Stream.of(List.of(new LockChange(to, begun, true, inside)), body,
              List.of(new LockChange(to, begun, false, inside))).<Item>flatMap(List::stream).toList();
        }
        fold = (body.isEmpty() || depth == 0) ? Fold.NONE : Fold.OPEN;
      } else if (!scan(code, to, depth, true, path, inside).isEmpty()) {
        fold = Fold.CLOSED;
        if (repeated && !folds.containsKey(path)) note = "shown above";
      }
    }
    if (note.isEmpty() && leading == null && element.equals(declared) && !others.isEmpty()) {
      note = "+" + others.size() + (others.size() == 1 ? " override" : " overrides");
    }

    var pointers = SmartPointerManager.getInstance(project);
    return new Call(from, to, nameOf(owner), nameOf(element),
        Signature.arguments(site, element, element instanceof PsiMethod && declared != null), note, List.copyOf(marks), async,
        pointers.createSmartPsiElementPointer(Kotlin.declaration(element)),
        pointers.createSmartPsiElementPointer(Kotlin.declaration(site)),
        others.stream().map(PsiMethod::getContainingClass)
            .filter(c -> c.getQualifiedName() != null)
            .map(c -> new Implementation(c.getQualifiedName(), nameOf(c)))
            .distinct().sorted(Comparator.comparing(Implementation::name)).toList(),
        path, fold, context, body);
  }

  /** Returns the calls in a body; a probe only finds out whether there are any. */
  private List<Item> scan(Code code, int self, int depth, boolean probe, String path,
      Context context) {
    stack.push(code.element());
    try {
      var scanner = new BodyScanner(code, self, depth, probe, path, context);
      var items = scanner.capture(scanner::visitBody);
      scanner.finishStored();
      var effect = scanner.effect(context);
      // What it does to the caller's locks is worth opening it for
      if (probe && leading == null && !effect.equals(Effect.NONE)) return List.of(new Fragment("", List.of()));
      return probe ? items : prune(items, effect);
    } finally {
      stack.pop();
    }
  }

  private static final HeldLock TRANSACTION = new HeldLock("transaction", "transaction", Mode.TRANSACTION);
  private static final HeldLock NEW_TRANSACTION =
      new HeldLock("new transaction", "new transaction", Mode.TRANSACTION);

  private static boolean inTransaction(Context context) {
    return context.locks().stream().anyMatch(HeldLock::isTransaction);
  }

  private static Context outsideTransaction(Context context) {
    return new Context(context.locks().stream().filter(l -> !l.isTransaction()).toList(),
        context.task());
  }

  /** Drops what there is no use in showing without the calls that it is about. */
  static List<Item> prune(List<Item> items) {
    return prune(items, Effect.NONE);
  }

  private static List<Item> prune(List<Item> items, Effect effect) {
    var used = new HashSet<HeldLock>(effect.taken());
    used.addAll(effect.released());
    collectLocks(items, used);
    return prune(items, false, false, used);
  }

  private static void collectLocks(List<Item> items, Set<HeldLock> used) {
    for (var item : items) {
      if (item instanceof Call call) {
        used.addAll(call.context().locks());
      } else if (item instanceof FieldUse use) {
        used.addAll(use.context().locks());
      } else if (item instanceof Fragment fragment) {
        fragment.sections().forEach(section -> collectLocks(section.items(), used));
      }
    }
  }

  /**
   * Drops the exits that skip nothing, then whatever is left empty.
   *
   * @param follows whether calls are drawn after these items
   * @param loops whether calls are drawn after these items in the enclosing loop
   * @param locks the locks that a drawn call is made under; taking any other is dropped too
   */
  private static List<Item> prune(List<Item> items, boolean follows, boolean loops,
      Set<HeldLock> locks) {
    var result = new ArrayDeque<Item>();
    for (var item : items.reversed()) {
      switch (item) {
        case Call call -> {
          result.addFirst(call);
          follows = loops = true;
        }
        case Exit exit -> {
          if (exit.loopOnly() ? loops : follows) result.addFirst(exit);
        }
        case FieldUse use -> result.addFirst(use);
        case Remark remark -> result.addFirst(remark);
        case LockChange change -> {
          if (locks.contains(change.lock())) result.addFirst(change);
        }
        case Fragment fragment -> {
          boolean hasCall = hasCall(fragment);
          boolean loop = fragment.kind().equals("loop");
          boolean after = follows || (loop && hasCall);
          boolean afterInLoop = loop ? hasCall : loops;
          var sections = fragment.sections().stream()
              .map(s -> new Section(s.label(), prune(s.items(), after, afterInLoop, locks))).toList();
          var kept = simplify(fragment.kind(), sections);
          if (kept != null) result.addFirst(kept);
          // Leaving a try block is not what skips its catch section
          if (!fragment.sections().get(0).label().startsWith("catch ")) {
            follows |= hasCall;
            loops |= hasCall;
          }
        }
      }
    }
    return List.copyOf(result);
  }

  /** Removes an empty branch, and turns a guard clause into a single line. */
  private static Item simplify(String kind, List<Section> sections) {
    var first = sections.get(0);
    if (sections.size() == 2) {
      if (first.items().isEmpty()) {
        first = new Section("not (" + first.label() + ")", sections.get(1).items());
      } else if (!sections.get(1).items().isEmpty()) {
        return new Fragment(kind, sections);
      }
      kind = "opt";
    }
    if (first.items().isEmpty()) return null;
    if (kind.equals("opt") && first.items().size() == 1
        && first.items().get(0) instanceof Exit exit && exit.condition().isEmpty()) {
      return new Exit(exit.lane(), exit.label(), first.label(), exit.loopOnly(),
          exit.context());
    }
    return new Fragment(kind, List.of(first));
  }

  private static boolean hasCall(Item item) {
    return switch (item) {
      case Call call -> true;
      case Exit exit -> false;
      case LockChange change -> false;
      case FieldUse use -> false;
      case Remark remark -> false;
      case Fragment fragment -> fragment.sections().stream()
          .flatMap(s -> s.items().stream()).anyMatch(Analyzer::hasCall);
    };
  }

  /** A lock that was taken or released. */
  private record Change(HeldLock lock, boolean taken) {}

  /** A break from a loop, or a return if that is null, and what is held once it has left. */
  private static final class LoopExit {
    final PsiLoopStatement left;
    Context context;

    LoopExit(PsiLoopStatement left, Context context) {
      this.left = left;
      this.context = context;
    }
  }

  private final class BodyScanner extends JavaRecursiveElementVisitor {
    final Code code;
    final int self;
    final int depth;
    final boolean probe;
    final String path;
    /** Lambdas put in a variable, drawn where they are written only if nothing here runs them. */
    Map<PsiLambdaExpression, List<Item>> stored = new LinkedHashMap<>();
    List<Item> out = new ArrayList<>();
    /** What a return statement leaves. */
    String exiting;
    Context context;
    /** The tryLock calls that an if statement accounts for, and the variables that keep the result. */
    final Set<PsiMethodCallExpression> tried = new HashSet<>();
    final Set<PsiVariable> checked = new HashSet<>();
    /** The locks that were released without having been taken here. */
    final List<HeldLock> foreign = new ArrayList<>();
    /** The returns and breaks so far, and every lock that was taken or released. */
    List<LoopExit> exits = new ArrayList<>();
    final List<Change> changes = new ArrayList<>();
    /** How many calls of each name are drawn so far. */
    final Map<String, Integer> named = new HashMap<>();

    BodyScanner(Code code, int self, int depth, boolean probe, String path, Context context) {
      this.code = code;
      this.self = self;
      this.depth = depth;
      this.probe = probe;
      this.path = path;
      this.exiting = nameOf(code.element());
      this.context = context;
    }

    /** Draws a call to a body, and returns it unless hidden; a probe only leaves a mark. */
    Call emit(Code target, PsiMethod declared, PsiElement site, boolean async) {
      return emit(target, declared, site, async, null);
    }

    /** The mark says why this body is the one that is reached, if that needs saying. */
    Call emit(Code target, PsiMethod declared, PsiElement site, boolean async, String mark) {
      if (leading != null) {
        var candidates = leadingTargets(target, declared);
        if (candidates.size() > 1) {
          for (var candidate : candidates) {
            fragment("opt", "if it is " + nameOf(ownerOf(candidate.element())),
                () -> draw(candidate, declared, site, async, mark));
          }
          return null;
        }
        return candidates.isEmpty() ? null : draw(candidates.get(0), declared, site, async, mark);
      }
      return isHidden(target.element()) ? null : draw(target, declared, site, async, mark);
    }

    boolean leads(Code function) {
      if (function.element() instanceof PsiMethod method) return leading.contains(method);
      return !stack.contains(function.element())
          && !scan(function, self, depth + 1, true, path, context).isEmpty();
    }

    /** The bodies that a call can reach which lead to the goal. */
    List<Code> leadingTargets(Code target, PsiMethod declared) {
      if (stack.contains(target.element()) || excluded.test(ownerAndName(target.element()))) {
        return List.of();
      }
      if (!(target.element() instanceof PsiMethod method)) {
        return leads(target) ? List.of(target) : List.of();
      }
      if (leading.contains(method)) return List.of(target);
      return implementations(declared == null ? method : declared).stream()
          .filter(m -> leading.contains(m) && !stack.contains(m))
          .filter(m -> !excluded.test(ownerAndName(m)))
          .map(m -> resolveTo(m, Arrays.stream(method.getParameterList().getParameters())
              .map(target.functions()::get).toList())).toList();
    }

    Call draw(Code target, PsiMethod declared, PsiElement site, boolean handedOver, String mark) {
      if (probe) {
        out.add(new Fragment("", List.of()));
        return null;
      }
      boolean async = handedOver || (target.element() instanceof PsiMethod method
          && spring.isAsync(method) && Spring.bypass(method, declared, site) == null);
      var callContext = async ? newTask(ownerAndName(target.element())) : context;
      var name = ownerAndName(target.element());
      // Told apart by count rather than place, so that it outlasts changes to the code
      int count = named.merge(name, 1, Integer::sum);
      var call = call(self, target, declared, site, depth + 1, async, mark,
          path + "/" + name + "#" + count, callContext);
      if (leading != null && call.body().isEmpty() && call.fold() == Fold.NONE
          && !target.element().equals(goal)) {
        expanded.remove(target); // it was not drawn, so must not be called shown above
        return null;
      }
      out.add(call);
      return call;
    }

    Context newTask(String name) {
      return new Context(List.of(), probe ? null : new Task(++tasks, name));
    }

    void visitBody() {
      if (code.element() instanceof PsiMethod method && Kotlin.is(method)) {
        Kotlin.read(method, exiting, new KotlinDrawing());
        return;
      }
      var body = code.element().getBody();
      if (code.element() instanceof PsiMethod method
          && method.hasModifierProperty(PsiModifier.SYNCHRONIZED)) {
        holding(thisLock(method.getContainingClass(),
            method.hasModifierProperty(PsiModifier.STATIC)), method, () -> visit(body));
      } else {
        visit(body);
      }
    }

    /** Draws a Kotlin function in the same way as a method. */
    final class KotlinDrawing implements Kotlin.Drawing {
      @Override public void fragment(String kind, String label, Runnable action) {
        BodyScanner.this.fragment(kind, label, action);
      }

      @Override public void branches(String condition, Runnable then, Runnable otherwise) {
        BodyScanner.this.branches(condition, then, otherwise);
      }

      @Override public void exit(String label, boolean loopOnly) {
        BodyScanner.this.exit(label, loopOnly);
      }

      @Override public void repeated(Runnable action) {
        BodyScanner.this.repeated(action);
      }

      @Override public void task(Runnable action) {
        within(newTask("lambda in " + nameOf(code.element())), action);
      }

      @Override public void holding(HeldLock lock, PsiElement site, Runnable action) {
        BodyScanner.this.holding(lock, site, action);
      }

      @Override public void lock(HeldLock lock, boolean taken, PsiElement site) {
        if (taken) take(lock, site);
        else release(lock);
      }

      @Override public void use(String kind, String name, PsiField field) {
        if (isState(field)) BodyScanner.this.use(kind, name, field);
      }

      @Override public boolean call(PsiMethod called, PsiElement site, boolean asReference) {
        var method = followed(called);
        if (!isSource(method)) {
          if (path != null && waits(called)) {
            warnings.waiting(ownerAndName(called) + "()", context.locks(), path, site);
          }
          return false;
        }
        Runnable draw = () -> emit(resolve(method, null), method, site, false);
        if (asReference) BodyScanner.this.fragment("opt", "when the method reference is run", draw);
        else draw.run();
        return true;
      }

      @Override public boolean isTask(PsiMethod method, int parameter) {
        return Analyzer.isTask(method, functionType(method, parameter));
      }

      @Override public void unresolved(PsiElement site) {
        if (!probe) unresolved.add(shorten(site));
      }
    }

    void within(Context other, Runnable action) {
      var outer = context;
      context = other;
      action.run();
      context = outer;
    }

    void holding(HeldLock lock, PsiElement site, Runnable action) {
      var before = context;
      int entered = exits.size();
      take(lock, site);
      action.run();
      exits.subList(entered, exits.size()).forEach(e -> e.context = without(e.context, lock));
      if (context.locks().contains(lock)) release(lock);
      context = before;
    }

    /** How the locks held at the end differ from those at the start. */
    Effect effect(Context before) {
      var taken = new ArrayList<>(context.locks());
      before.locks().forEach(taken::remove);
      var released = new ArrayList<>(before.locks());
      context.locks().forEach(released::remove);
      released.addAll(foreign);
      return new Effect(taken.stream().filter(HeldLock::isLock).toList(), released);
    }

    /** Changes what is held as a method that was called did; shown is whether it was drawn. */
    void apply(Effect effect, boolean shown, PsiElement site) {
      for (var lock : effect.released()) {
        if (shown) change(lock, false);
        else release(lock);
      }
      for (var lock : effect.taken()) {
        if (shown) change(lock, true);
        else take(lock, site);
      }
    }

    void take(Attempt attempt, PsiElement site) {
      if (attempt.drawn()) change(attempt.lock(), true);
      else take(attempt.lock(), site);
    }

    void take(HeldLock lock, PsiElement site) {
      if (path != null) {
        warnings.taking(lock, context.locks(), ownerAndName(code.element()), path, site);
      }
      change(lock, true);
      if (!probe) out.add(new LockChange(self, lock, true, context));
    }

    void release(HeldLock lock) {
      if (!probe) out.add(new LockChange(self, lock, false, context));
      if (lock.isLock() && !context.locks().contains(lock)) foreign.add(lock);
      change(lock, false);
    }

    void change(HeldLock lock, boolean taken) {
      context = taken ? plus(context, lock) : without(context, lock);
      changes.add(new Change(lock, taken));
    }

    /** What is held after a loop that only a break or return leaves, given the exits before it. */
    void leaveEndless(PsiLoopStatement loop, int before) {
      var inside = exits.subList(before, exits.size());
      var breaks = inside.stream().filter(e -> loop.equals(e.left)).toList();
      (breaks.isEmpty() ? inside.stream().filter(e -> e.left == null) : breaks.stream())
          .map(e -> e.context).reduce(this::both).ifPresent(held -> context = held);
    }

    static boolean isEndless(PsiExpression condition) {
      return condition == null || condition.getText().equals("true");
    }

    /** What is held after a branch or not: only the locks held either way. */
    Context both(Context one, Context other) {
      var locks = new ArrayList<>(one.locks());
      locks.retainAll(other.locks());
      return new Context(List.copyOf(locks), one.task());
    }

    /** Handles a call on a java.util.concurrent lock, and returns whether it was one. */
    boolean visitLock(PsiMethodCallExpression expression) {
      var call = lockCall(expression, context);
      if (call == null) return false;
      switch (call.verb()) {
        case TAKE -> {
          take(call.lock(), expression);
          if (path != null && !isReleasedAlways(expression, call.lock())) {
            warnings.notReleased(call.lock(), path, expression);
          }
        }
        case TRY -> {
          // One that is kept in a variable or returned is taken once that is checked
          var parent = PsiUtil.skipParenthesizedExprUp(expression.getParent());
          boolean kept = parent instanceof PsiLocalVariable || parent instanceof PsiReturnStatement
              || (parent instanceof PsiAssignmentExpression);
          if (!kept && !tried.contains(expression)) take(call.lock(), expression);
        }
        case RELEASE -> release(call.lock());
      }
      return true;
    }

    /** False if it is unlocked further down in a way that an exception would skip. */
    boolean isReleasedAlways(PsiMethodCallExpression taking, HeldLock lock) {
      var calls = PsiTreeUtil.findChildrenOfType(code.element().getBody(), PsiMethodCallExpression.class);
      var releases = calls.stream().filter(c -> c.getTextOffset() > taking.getTextOffset()
          && lockCall(c, plus(context, lock)) instanceof LockCall other
          && other.verb() == Verb.RELEASE && other.lock().isSameLock(lock)).toList();
      if (releases.isEmpty()) return true; // left to whoever else has it
      if (releases.stream().anyMatch(Analyzer::isInFinally)) return true;
      int end = releases.get(releases.size() - 1).getTextOffset();
      return calls.stream().noneMatch(c -> c.getTextOffset() > taking.getTextRange().getEndOffset()
          && c.getTextOffset() < end && lockCall(c, context) == null);
    }

    /** Finds the locks that a condition being true, or being false, shows were taken. */
    List<Attempt> tryLocks(PsiExpression condition, boolean outcome) {
      var value = PsiUtil.skipParenthesizedExprDown(condition);
      if (value instanceof PsiPrefixExpression not
          && not.getOperationTokenType() == JavaTokenType.EXCL) {
        return tryLocks(not.getOperand(), !outcome);
      }
      if (value instanceof PsiPolyadicExpression several) {
        if (several.getOperationTokenType() == (outcome ? JavaTokenType.ANDAND : JavaTokenType.OROR)) {
          return Arrays.stream(several.getOperands())
              .flatMap(operand -> tryLocks(operand, outcome).stream()).toList();
        }
        // A stamp is zero if the lock was not taken
        if (several.getOperationTokenType() != (outcome ? JavaTokenType.NE : JavaTokenType.EQEQ)
            || several.getOperands().length != 2 || !several.getOperands()[1].getText().matches("0[lL]?")) {
          return List.of();
        }
        return attempt(several.getOperands()[0]);
      }
      return outcome ? attempt(value) : List.of();
    }

    /** The lock that was taken if an expression is true, or a stamp other than zero. */
    List<Attempt> attempt(PsiExpression expression) {
      var value = PsiUtil.skipParenthesizedExprDown(expression);
      if (value instanceof PsiAssignmentExpression assignment) return attempt(assignment.getRExpression());
      if (value instanceof PsiReferenceExpression reference
          && reference.resolve() instanceof PsiLocalVariable variable) {
        var values = assignedTo(variable);
        var lock = (values.size() == 1) ? triedLock(values.get(0)) : null;
        return (lock == null) ? List.of() : List.of(new Attempt(lock, !checked.add(variable)));
      }
      var lock = triedLock(value);
      if (lock == null) return List.of();
      tried.add((PsiMethodCallExpression) value);
      return List.of(new Attempt(lock, false));
    }

    HeldLock triedLock(PsiExpression expression) {
      if (!(PsiUtil.skipParenthesizedExprDown(expression) instanceof PsiMethodCallExpression call)) return null;
      var direct = lockCall(call, context);
      if (direct != null) return (direct.verb() == Verb.TRY) ? direct.lock() : null;
      // A method that only returns the result of trying
      var body = (call.resolveMethod() instanceof PsiMethod method && isSource(method))
          ? method.getBody() : null;
      return (body != null && body.getStatementCount() == 1
          && body.getStatements()[0] instanceof PsiReturnStatement result
          && PsiUtil.skipParenthesizedExprDown(result.getReturnValue()) instanceof PsiMethodCallExpression inner
          && lockCall(inner, context) instanceof LockCall attempt && attempt.verb() == Verb.TRY)
          ? attempt.lock() : null;
    }

    void finishStored() {
      stored.forEach((lambda, items) -> {
        if (!ran.contains(lambda)) {
          within(new Context(List.of(), context.task()), () -> items.addAll(inline(lambda)));
        }
      });
    }

    /** The calls of a lambda, whose own returns do not leave this method. */
    List<Item> inline(PsiLambdaExpression lambda) {
      var outer = exiting;
      exiting = "lambda";
      var before = context;
      var outerStored = stored;
      stored = new LinkedHashMap<>();
      var outerExits = exits;
      exits = new ArrayList<>();
      var items = capture(() -> visit(lambda.getBody()));
      exits = outerExits;
      finishStored();
      stored = outerStored;
      context = before;
      exiting = outer;
      return probe ? items : prune(items);
    }

    List<Item> capture(Runnable action) {
      var saved = out;
      out = new ArrayList<>();
      try {
        action.run();
        return out;
      } finally {
        out = saved;
      }
    }

    void visit(PsiElement element) {
      if (element != null) element.accept(this);
    }

    void fragment(String kind, String label, Runnable action) {
      var items = capture(action);
      if (!items.isEmpty()) out.add(new Fragment(kind, List.of(new Section(label, items))));
    }

    void branches(String condition, Runnable then, Runnable otherwise) {
      var first = capture(then);
      var second = capture(otherwise);
      if (!first.isEmpty() && !second.isEmpty()) {
        out.add(new Fragment("alt",
            List.of(new Section(condition, first), new Section("else", second))));
      } else if (!first.isEmpty()) {
        out.add(new Fragment("opt", List.of(new Section(condition, first))));
      } else if (!second.isEmpty()) {
        out.add(new Fragment("opt", List.of(new Section("not (" + condition + ")", second))));
      }
    }

    @Override public void visitMethodCallExpression(PsiMethodCallExpression expression) {
      var qualifier = expression.getMethodExpression().getQualifierExpression();
      visit(qualifier);
      var method = then(expression.resolveMethod(), expression);
      if (method != null && visitLock(expression)) return;
      if (method != null && path != null && waits(method)) {
        warnings.waiting(ownerAndName(method) + "()", context.locks(), path, expression);
      }
      if (fields && method != null && qualifier instanceof PsiReferenceExpression reference
          && reference.resolve() instanceof PsiField field && isAtomic(field)) {
        visit(expression.getArgumentList());
        var name = method.getName();
        use(name.matches("get(Plain|Opaque|Acquire)?|(int|long)Value|sum") ? "reads"
            : name.matches("(lazyS|s)et.*") ? "writes" : "updates", shorten(reference, 30), field);
        return;
      }
      if (qualifier != null && method != null
          && method.equals(LambdaUtil.getFunctionalInterfaceMethod(method.getContainingClass()))) {
        var functions = functions(qualifier, method, code.functions(), new HashSet<>());
        if (functions != null || isTask(method)) {
          for (var argument : expression.getArgumentList().getExpressions()) visit(argument);
          if (functions == null) {
            // Something from a queue, say: offer the project's classes that it could be
            if (!implementations(method).isEmpty()) emit(resolve(method, null), method, expression, false);
          } else if (functions.size() == 1) {
            emit(functions.get(0), null, expression, false);
          } else {
            for (var function : functions) {
              fragment("opt", "if it is " + nameAmong(functions, function),
                  () -> emit(function, null, expression, false));
            }
          }
          return;
        }
      }
      invoke(expression, method, expression.getArgumentList());
    }

    @Override public void visitNewExpression(PsiNewExpression expression) {
      if (expression.isArrayCreation()) {
        super.visitNewExpression(expression);
        return;
      }
      visit(expression.getQualifier());
      // A class without an explicit constructor resolves to none, which is not a failure
      var type = expression.getClassOrAnonymousClassReference();
      boolean known = (type != null)
          && (type.resolve() != null || (revision != null && revision.hasClass(type)));
      var constructor = then(expression.resolveMethod(), expression);
      if (constructor == null && known) {
        visit(expression.getArgumentList());
      } else {
        invoke(expression, constructor, expression.getArgumentList());
      }
    }

    void invoke(PsiElement site, PsiMethod called, PsiExpressionList list) {
      var arguments = (list == null) ? PsiExpression.EMPTY_ARRAY : list.getExpressions();
      for (var argument : arguments) {
        if (!(argument instanceof PsiFunctionalExpression)) visit(argument);
      }
      if (called == null) {
        if (!probe) unresolved.add(shorten(site));
        for (var argument : arguments) {
          if (argument instanceof PsiFunctionalExpression) visit(argument);
        }
        return;
      }

      boolean handsOver = IntStream.range(0, arguments.length).anyMatch(i -> isTask(called, functionType(called, i)));
      // What a library runs elsewhere is better shown as a task than followed there
      var method = handsOver ? called : followed(called);
      var functions = new ArrayList<List<Code>>();
      for (int i = 0; i < arguments.length; i++) {
        var sam = functionType(method, i);
        var found = (sam == null) ? null
            : functions(arguments[i], sam, code.functions(), new HashSet<>());
        // Paths that differ only in a function beside the point are the same path
        functions.add((found == null || leading == null) ? found
            : found.stream().filter(this::leads).toList());
      }
      var pick = pick(site, method);
      var repository = spring.repositoryOf(site);
      boolean generated = pick == null && repository != null && leading == null && !isSource(method)
          && !excluded.test(nameOf(repository) + "." + method.getName());
      boolean source = pick != null || generated || isSource(method);
      var before = ran;
      ran = new HashSet<>();
      Call call = null;
      if (pick != null) {
        // When looking for paths, no other class's method will do
        call = emit(resolveTo(pick.method(), functions), (leading == null) ? method : null, site,
            false, implementations(method).size() > 1 ? "bean: " + pick.reason() : null);
      } else if (source) {
        call = emit(resolve(method, functions), method, site, false);
      }
      if (source && !generated && (call == null || !call.async())) {
        apply(effectOf((pick != null) ? pick.method() : resolve(method)), call != null, site);
      }
      if (spring.publishes(method) && arguments.length > 0) publish(arguments[0], site);
      boolean drawnAbove = call != null
          && (call.note().equals("shown above") || call.note().equals("recursive"));
      for (int i = 0; i < arguments.length; i++) {
        var argument = arguments[i];
        boolean task = !source && isTask(method, functionType(method, i));
        var passed = (functions.get(i) == null) ? List.<Code>of() : functions.get(i);
        if (drawnAbove || passed.stream().anyMatch(f -> ran.contains(f.element()))) continue;
        if (argument instanceof PsiLambdaExpression lambda) {
          if (task) {
            within(newTask("lambda in " + nameOf(code.element())),
                () -> fragment("opt", "when the task is run", () -> out.addAll(inline(lambda))));
          } else {
            within(runBy(method, site), () -> visit(lambda));
          }
        } else if (argument instanceof PsiFunctionalExpression && !task) {
          within(runBy(method, site), () -> visit(argument));
        } else if (task) {
          for (var function : passed) emit(function, null, argument, true);
        } else if (!source || call != null || leading != null) {
          for (var function : passed) {
            within(runBy(method, site), () -> fragment("opt",
                "when " + method.getName() + "() runs it",
                () -> emit(function, null, argument, false)));
          }
        }
      }
      ran.addAll(before);
    }

    /** The bean that Spring injected to be called here, unless the user chose a class. */
    Spring.Pick pick(PsiElement site, PsiMethod method) {
      if (!(site instanceof PsiMethodCallExpression expression)
          || !PsiUtil.canBeOverridden(method)) return null;
      var pick = spring.pick(expression.getMethodExpression().getQualifierExpression(), method,
          Analyzer.this::assignedTo);
      return (pick == null || !isSource(pick.method())
          || chosen.stream().anyMatch(type -> InheritanceUtil.isInheritorOrSelf(type,
              method.getContainingClass(), true))) ? null : pick;
    }

    /** Draws the listeners of an event, which is a call to each of them. */
    void publish(PsiExpression event, PsiElement site) {
      var type = PsiUtil.resolveClassInClassTypeOnly(event.getType());
      for (var listener : spring.listeners(event)) {
        var phase = Spring.phase(listener);
        boolean within = phase == null || phase.equals("before commit");
        var mark = "event" + ((type == null) ? "" : " " + nameOf(type))
            + ((phase == null) ? "" : " " + phase);
        within(within ? context : outsideTransaction(context),
            () -> emit(new Code(listener, Map.of()), null, site, false, mark));
      }
    }

    /** The map runs the function given to compute and the like while it has the entry locked. */
    Context runBy(PsiMethod method, PsiElement site) {
      if (Spring.runsInTransaction(method)) {
        return inTransaction(context) ? context : plus(context, TRANSACTION);
      }
      var qualifier = (site instanceof PsiMethodCallExpression call)
          ? call.getMethodExpression().getQualifierExpression() : null;
      if (qualifier == null || !Set.of("compute", "computeIfAbsent", "computeIfPresent", "merge")
          .contains(method.getName()) || !InheritanceUtil.isInheritor(
              PsiUtil.resolveClassInClassTypeOnly(qualifier.getType()),
              "java.util.concurrent.ConcurrentHashMap")) return context;
      var entry = new HeldLock("entry of " + lockOf(qualifier).key(),
          lockOf(qualifier).name() + " entry", Mode.ENTRY);
      if (path != null) {
        warnings.taking(entry, context.locks(), ownerAndName(code.element()), path, site);
      }
      return plus(context, entry);
    }

    @Override public void visitLambdaExpression(PsiLambdaExpression expression) {
      var label = "when the lambda is run";
      var parent = PsiUtil.skipParenthesizedExprUp(expression.getParent());
      if (!probe && (parent instanceof PsiVariable || parent instanceof PsiAssignmentExpression)) {
        var items = new ArrayList<Item>();
        stored.put(expression, items);
        out.add(new Fragment("opt", List.of(new Section(label, items))));
      } else {
        fragment("opt", label, () -> out.addAll(inline(expression)));
      }
    }

    @Override public void visitMethodReferenceExpression(PsiMethodReferenceExpression expression) {
      visit(expression.getQualifierExpression());
      if (expression.resolve() instanceof PsiMethod now && then(now, expression) instanceof PsiMethod method
          && isSource(method)) {
        fragment("opt", "when the method reference is run",
            () -> emit(resolve(method, null), method, expression, false));
      }
    }

    /** The field is named as in the code, which tells whose it is. */
    void use(String kind, String name, PsiField field) {
      // Beside the paths to a method, they would only be in the way
      if (!fields || leading != null) return;
      var access = new Access(kind, (field.hasModifierProperty(PsiModifier.VOLATILE) ? "volatile " : "")
          + name.replaceFirst("^this\\.", ""));
      if (!out.isEmpty() && out.get(out.size() - 1) instanceof FieldUse last
          && last.context().equals(context)) {
        out.set(out.size() - 1, new FieldUse(self,
            Stream.concat(last.accesses().stream(), Stream.of(access)).toList(), context));
      } else {
        out.add(new FieldUse(self, List.of(access), context));
      }
    }

    @Override public void visitReferenceExpression(PsiReferenceExpression expression) {
      super.visitReferenceExpression(expression);
      if (fields && expression.resolve() instanceof PsiField field && isState(field)) {
        boolean written = PsiUtil.isAccessedForWriting(expression);
        use(!written ? "reads" : PsiUtil.isAccessedForReading(expression) ? "updates" : "writes",
            shorten(expression, 30), field);
      }
    }

    /** A value is computed before it is written. */
    @Override public void visitAssignmentExpression(PsiAssignmentExpression expression) {
      visit(expression.getRExpression());
      visit(expression.getLExpression());
    }

    void exit(String label, boolean loopOnly) {
      if (!probe) out.add(new Exit(self, label, "", loopOnly, context));
    }

    @Override public void visitReturnStatement(PsiReturnStatement statement) {
      super.visitReturnStatement(statement);
      var value = statement.getReturnValue();
      exit(exiting + " returns" + ((value == null) ? "" : " " + shorten(value, 30)), false);
      exits.add(new LoopExit(null, context));
    }

    @Override public void visitThrowStatement(PsiThrowStatement statement) {
      super.visitThrowStatement(statement);
      var type = PsiUtil.resolveClassInClassTypeOnly(
          (statement.getException() == null) ? null : statement.getException().getType());
      exit(exiting + " throws" + ((type == null) ? "" : " " + nameOf(type)), false);
    }

    @Override public void visitBreakStatement(PsiBreakStatement statement) {
      if (!(statement.findExitedStatement() instanceof PsiLoopStatement loop)) return;
      exit("break", true);
      exits.add(new LoopExit(loop, context));
    }

    @Override public void visitContinueStatement(PsiContinueStatement statement) {
      exit("continue", true);
    }

    /** A local or anonymous class's body runs later, if at all, so it is not entered. */
    @Override public void visitClass(PsiClass type) {}

    @Override public void visitIfStatement(PsiIfStatement statement) {
      var takenIfTrue = tryLocks(statement.getCondition(), true);
      var takenIfFalse = tryLocks(statement.getCondition(), false);
      visit(statement.getCondition());
      var then = statement.getThenBranch();
      var otherwise = statement.getElseBranch();
      var ends = new Context[2];
      var before = context;
      branches(shorten(statement.getCondition()), () -> {
        takenIfTrue.forEach(a -> take(a, statement.getCondition()));
        visit(then);
        ends[0] = context;
        context = before;
      }, () -> {
        if (otherwise != null) takenIfFalse.forEach(a -> take(a, statement.getCondition()));
        visit(otherwise);
        ends[1] = context;
      });
      if (leaves(then)) {
        context = ends[1];
        if (otherwise == null) takenIfFalse.forEach(a -> take(a, statement.getCondition()));
      } else {
        context = leaves(otherwise) ? ends[0] : both(ends[0], ends[1]);
      }
    }

    /** Whether the code after a statement is never reached from it. */
    boolean leaves(PsiStatement statement) {
      return switch (statement) {
        case PsiReturnStatement s -> true;
        case PsiThrowStatement s -> true;
        case PsiBreakStatement s -> true;
        case PsiContinueStatement s -> true;
        case PsiIfStatement s -> leaves(s.getThenBranch()) && leaves(s.getElseBranch());
        case PsiBlockStatement s -> leaves(s.getCodeBlock());
        case PsiTryStatement s -> leaves(s.getFinallyBlock()) || (leaves(s.getTryBlock())
            && Arrays.stream(s.getCatchBlocks()).allMatch(this::leaves));
        case null, default -> false;
      };
    }

    boolean leaves(PsiCodeBlock block) {
      return block != null && block.getStatementCount() > 0
          && leaves(block.getStatements()[block.getStatementCount() - 1]);
    }

    @Override public void visitSynchronizedStatement(PsiSynchronizedStatement statement) {
      visit(statement.getLockExpression());
      if (statement.getLockExpression() != null) {
        holding(monitor(lockOf(statement.getLockExpression())), statement.getLockExpression(),
            () -> visit(statement.getBody()));
      }
    }

    @Override public void visitTryStatement(PsiTryStatement statement) {
      visit(statement.getResourceList());
      var before = context;
      int entered = exits.size();
      visit(statement.getTryBlock());
      var end = context;
      for (var section : statement.getCatchSections()) {
        context = before;
        visit(section);
        if (!leaves(section.getCatchBlock())) end = both(end, context);
      }
      context = end;
      int left = exits.size();
      int changed = changes.size();
      visit(statement.getFinallyBlock());
      // A return or break from the block goes through this too
      for (var exit : exits.subList(entered, left)) {
        for (var change : changes.subList(changed, changes.size())) {
          exit.context = change.taken() ? plus(exit.context, change.lock())
              : without(exit.context, change.lock());
        }
      }
    }

    /** A lock that a loop's body takes may not be held once the loop ends. */
    void repeated(Runnable action) {
      var before = context;
      action.run();
      context = both(before, context);
    }

    @Override public void visitConditionalExpression(PsiConditionalExpression expression) {
      visit(expression.getCondition());
      branches(shorten(expression.getCondition()), () -> visit(expression.getThenExpression()),
          () -> visit(expression.getElseExpression()));
    }

    @Override public void visitSwitchStatement(PsiSwitchStatement statement) {
      visitSwitch(statement);
    }

    @Override public void visitSwitchExpression(PsiSwitchExpression expression) {
      visitSwitch(expression);
    }

    void visitSwitch(PsiSwitchBlock block) {
      visit(block.getExpression());
      if (block.getBody() == null) return;
      var label = "";
      var group = new ArrayList<PsiStatement>();
      for (var statement : block.getBody().getStatements()) {
        if (statement instanceof PsiSwitchLabeledRuleStatement rule) {
          within(context, () -> fragment("opt", caseLabel(rule), () -> visit(rule.getBody())));
        } else if (statement instanceof PsiSwitchLabelStatement next) {
          visitCase(label, group);
          label = group.isEmpty() && !label.isEmpty()
              ? label + " or " + caseLabel(next) : caseLabel(next);
          group.clear();
        } else {
          group.add(statement);
        }
      }
      visitCase(label, group);
    }

    void visitCase(String label, List<PsiStatement> statements) {
      within(context, () -> fragment("opt", label, () -> statements.forEach(this::visit)));
    }

    String caseLabel(PsiSwitchLabelStatementBase label) {
      return label.isDefaultCase() ? "default" : "case " + shorten(label.getCaseLabelElementList());
    }

    @Override public void visitCatchSection(PsiCatchSection section) {
      var type = (section.getParameter() == null) ? null : section.getParameter().getTypeElement();
      fragment("opt", "catch " + shorten(type), () -> visit(section.getCatchBlock()));
    }

    @Override public void visitWhileStatement(PsiWhileStatement statement) {
      var taken = tryLocks(statement.getCondition(), false);
      int before = exits.size();
      repeated(() -> fragment("loop", shorten(statement.getCondition()),
          () -> super.visitWhileStatement(statement)));
      if (isEndless(statement.getCondition())) leaveEndless(statement, before);
      taken.forEach(a -> take(a, statement.getCondition()));
    }

    @Override public void visitDoWhileStatement(PsiDoWhileStatement statement) {
      int before = exits.size();
      repeated(() -> fragment("loop", shorten(statement.getCondition()),
          () -> super.visitDoWhileStatement(statement)));
      if (isEndless(statement.getCondition())) leaveEndless(statement, before);
    }

    @Override public void visitForStatement(PsiForStatement statement) {
      visit(statement.getInitialization());
      var condition = statement.getCondition();
      int before = exits.size();
      repeated(() -> fragment("loop", (condition == null) ? "forever" : shorten(condition), () -> {
        visit(condition);
        visit(statement.getBody());
        visit(statement.getUpdate());
      }));
      if (isEndless(condition)) leaveEndless(statement, before);
    }

    @Override public void visitForeachStatement(PsiForeachStatement statement) {
      visit(statement.getIteratedValue());
      repeated(() -> fragment("loop", "each " + statement.getIterationParameter().getName() + " in "
          + shorten(statement.getIteratedValue()), () -> visit(statement.getBody())));
    }
  }

  /** Picks the body that a call reaches: a chosen class's, or an only implementation. */
  private Code resolve(PsiMethod method, List<List<Code>> arguments) {
    return resolveTo(resolve(method), arguments);
  }

  private static Code resolveTo(PsiMethod target, List<List<Code>> arguments) {
    var functions = new HashMap<PsiParameter, List<Code>>();
    var parameters = target.getParameterList().getParameters();
    for (int i = 0; arguments != null && i < Math.min(parameters.length, arguments.size()); i++) {
      if (arguments.get(i) != null) functions.put(parameters[i], arguments.get(i));
    }
    return new Code(target, functions);
  }

  private PsiMethod resolve(PsiMethod method) {
    if (!PsiUtil.canBeOverridden(method)) return method;
    var declared = compiled(method);
    for (var type : chosen) {
      var found = InheritanceUtil.isInheritorOrSelf(type, declared.getContainingClass(), true)
          ? MethodSignatureUtil.findMethodBySuperMethod(type, declared, true) : null;
      if (found != null) found = followed(found);
      if (found != null && Kotlin.hasBody(found)) return found;
    }
    if (isAbstract(method)) {
      var candidates = implementations(method);
      // A library interface has implementations elsewhere too, so an only one proves nothing
      if (candidates.size() == 1 && (isSource(method) || compiled(method) != method)) return candidates.get(0);
    }
    return method;
  }

  /**
   * Finds the functions that an expression can hold, by following variables to what is assigned.
   * Returns null if that is unknown, and an empty list if it can only be null.
   */
  private List<Code> functions(PsiExpression expression, PsiMethod sam,
      Map<PsiParameter, List<Code>> known, Set<PsiVariable> seen) {
    var value = PsiUtil.skipParenthesizedExprDown(expression);
    if (value instanceof PsiTypeCastExpression cast) {
      return functions(cast.getOperand(), sam, known, seen);
    }
    if (value instanceof PsiLambdaExpression lambda) {
      // Only what the lambda captures, so that equal lambdas compare equal
      var captured = new HashMap<PsiParameter, List<Code>>();
      for (var reference : PsiTreeUtil.findChildrenOfType(lambda, PsiReferenceExpression.class)) {
        if (reference.resolve() instanceof PsiParameter p && known.containsKey(p)) {
          captured.put(p, known.get(p));
        }
      }
      return List.of(new Code(lambda, captured));
    }
    if (value instanceof PsiMethodReferenceExpression reference) {
      return (reference.resolve() instanceof PsiMethod now && then(now, reference) instanceof PsiMethod method
          && isSource(method))
          ? List.of(resolve(method, null)) : null;
    }
    if (value instanceof PsiConditionalExpression conditional) {
      return merge(Stream.of(conditional.getThenExpression(), conditional.getElseExpression())
          .map(branch -> functions(branch, sam, known, seen)).toList());
    }
    if (value == null) return null;
    if (PsiTypes.nullType().equals(value.getType())) return List.of();

    var type = PsiUtil.resolveClassInClassTypeOnly(value.getType());
    var declared = (revision == null) ? sam : revision.now(sam);
    if (type != null && InheritanceUtil.isInheritorOrSelf(type, declared.getContainingClass(), true)) {
      var method = MethodSignatureUtil.findMethodBySuperMethod(type, declared, true);
      if (method != null) method = then(method, null);
      if (method != null && Kotlin.hasBody(method) && isSource(method)) {
        return List.of(new Code(method, Map.of()));
      }
    }
    if (value instanceof PsiMethodCallExpression call
        && TAKING.matcher(String.valueOf(call.getMethodExpression().getReferenceName())).find()) {
      return kept(call.getMethodExpression().getQualifierExpression(), sam, seen);
    }
    if (!(value instanceof PsiReferenceExpression reference)
        || !(reference.resolve() instanceof PsiVariable variable)) return null;
    if (variable instanceof PsiParameter parameter) {
      return (parameter.getDeclarationScope() instanceof PsiForeachStatement each)
          ? kept(each.getIteratedValue(), sam, seen) : known.get(parameter);
    }
    if (!seen.add(variable)) return List.of();
    var values = assignedTo(variable);
    var scope = (variable instanceof PsiField) ? Map.<PsiParameter, List<Code>>of() : known;
    return values.isEmpty() ? null
        : merge(values.stream().map(v -> functions(v, sam, scope, seen)).toList());
  }

  private static final Pattern TAKING =
      Pattern.compile("(?i)get|poll|take|remove|pop|peek|element|pull|first|last|next");
  private static final Pattern PUTTING =
      Pattern.compile("(?i)add|offer|put|push|enqueue|append|insert|set|register");

  /** Finds the functions that are put in the queue or collection that an expression names. */
  private List<Code> kept(PsiExpression container, PsiMethod sam, Set<PsiVariable> seen) {
    if (!(PsiUtil.skipParenthesizedExprDown(container) instanceof PsiReferenceExpression reference)
        || !(reference.resolve() instanceof PsiVariable variable)
        || variable instanceof PsiParameter || variable instanceof PsiCompiledElement) return null;
    if (!seen.add(variable)) return List.of();
    var found = new ArrayList<List<Code>>();
    for (var use : usesOf(variable)) {
      if (use.getParent() instanceof PsiReferenceExpression name
          && name.getParent() instanceof PsiMethodCallExpression call
          && PUTTING.matcher(String.valueOf(name.getReferenceName())).find()) {
        for (var argument : call.getArgumentList().getExpressions()) {
          found.add(passed(argument, sam, seen));
        }
      }
    }
    return found.isEmpty() ? null : merge(found);
  }

  /** As functions, but also through the parameters of the method that it is in, from its callers. */
  private List<Code> passed(PsiExpression expression, PsiMethod sam, Set<PsiVariable> seen) {
    if (!(PsiUtil.skipParenthesizedExprDown(expression) instanceof PsiReferenceExpression reference)
        || !(reference.resolve() instanceof PsiParameter parameter)
        || !(parameter.getDeclarationScope() instanceof PsiMethod method)) {
      return functions(expression, sam, Map.of(), seen);
    }
    if (!seen.add(parameter)) return List.of();
    int index = method.getParameterList().getParameterIndex(parameter);
    var found = new ArrayList<List<Code>>();
    for (var use : usesOf(method)) {
      if (use.getParent() instanceof PsiMethodCallExpression call
          && call.getArgumentList().getExpressionCount() > index) {
        found.add(passed(call.getArgumentList().getExpressions()[index], sam, seen));
      }
    }
    return found.isEmpty() ? null : merge(found);
  }

  /** Where something is used, in an order that stays the same. */
  private List<PsiElement> usesOf(PsiModifierListOwner element) {
    boolean nearby = element instanceof PsiLocalVariable
        || element.hasModifierProperty(PsiModifier.PRIVATE);
    SearchScope scope = nearby ? new LocalSearchScope(element.getContainingFile())
        : GlobalSearchScope.projectScope(project);
    return ReferencesSearch.search(element, scope).findAll().stream().map(PsiReference::getElement)
        .sorted(IN_SOURCE).toList();
  }

  /** The order in the source, by file. A search finds things in any order. */
  static final Comparator<PsiElement> IN_SOURCE =
      Comparator.comparing((PsiElement e) -> e.getContainingFile().getName())
          .thenComparing(PsiElement::getTextOffset)
          .thenComparing(e -> String.valueOf(PsiUtilCore.getVirtualFile(e)));

  private static List<Code> merge(List<List<Code>> branches) {
    var found = branches.stream().filter(Objects::nonNull).flatMap(List::stream).distinct().toList();
    return (found.isEmpty() && branches.contains(null)) ? null : found;
  }

  /** Names a function, by its class if another one's method is called the same. */
  private static String nameAmong(List<Code> functions, Code function) {
    var name = nameOf(function.element());
    return functions.stream().filter(f -> nameOf(f.element()).equals(name)).count() == 1 ? name
        : function.element() instanceof PsiMethod ? nameOf(ownerOf(function.element())) : name;
  }

  /** The values given to a variable in its own file. */
  private List<PsiExpression> assignedTo(PsiVariable variable) {
    var values = assigned.get(variable);
    if (values != null) return values;
    values = new ArrayList<>();
    if (variable.getContainingFile() instanceof PsiJavaFile file
        && !(file instanceof PsiCompiledElement)) {
      if (variable.getInitializer() != null) values.add(variable.getInitializer());
      for (var reference : ReferencesSearch.search(variable, new LocalSearchScope(file)).findAll()) {
        if (PsiUtil.skipParenthesizedExprUp(reference.getElement().getParent())
                instanceof PsiAssignmentExpression assignment
            && assignment.getRExpression() != null
            && PsiTreeUtil.isAncestor(assignment.getLExpression(), reference.getElement(), false)) {
          values.add(assignment.getRExpression());
        }
      }
    }
    assigned.put(variable, values);
    return values;
  }

  /** Whether a field of the project can change, so that when it is used matters. */
  private boolean isState(PsiField field) {
    return field.getContainingClass() != null && !field.hasModifierProperty(PsiModifier.FINAL)
        && !(field instanceof PsiCompiledElement);
  }

  private static boolean isAtomic(PsiField field) {
    var type = PsiUtil.resolveClassInClassTypeOnly(field.getType());
    return type != null && String.valueOf(type.getQualifiedName())
        .startsWith("java.util.concurrent.atomic.") && !(field instanceof PsiCompiledElement);
  }

  private boolean writesState(PsiParameterListOwner element) {
    return PsiTreeUtil.findChildrenOfType(element.getBody(), PsiReferenceExpression.class).stream()
        .anyMatch(r -> PsiUtil.isAccessedForWriting(r) && r.resolve() instanceof PsiField field
            && isState(field));
  }

  /** The method that a parameter's functional interface declares, or null if it is not one. */
  private PsiMethod functionType(PsiMethod method, int index) {
    var parameter = method.getParameterList().getParameter(index);
    return (parameter == null) ? null
        : LambdaUtil.getFunctionalInterfaceMethod(parameter.getType());
  }

  private static Context plus(Context context, HeldLock lock) {
    var locks = new ArrayList<>(context.locks());
    locks.add(lock);
    return new Context(List.copyOf(locks), context.task());
  }

  private static Context without(Context context, HeldLock lock) {
    var locks = new ArrayList<>(context.locks());
    int index = locks.lastIndexOf(lock);
    if (index >= 0) locks.remove(index);
    return new Context(List.copyOf(locks), context.task());
  }

  /** What a method does to the locks of its caller. Cheap for those that do not mention any. */
  private Effect effectOf(PsiMethod method) {
    var known = effects.get(method);
    if (known != null) return known;
    effects.put(method, Effect.NONE); // for when it calls itself
    if (method.getBody() == null || !isSource(method)
        || !LOCKING.matcher(method.getBody().getText()).find()) return Effect.NONE;
    var before = new Context(List.of(), null);
    var scanner = new BodyScanner(new Code(method, Map.of()), 0, 0, true, null, before);
    var outer = ran;
    ran = new HashSet<>();
    scanner.capture(scanner::visitBody);
    ran = outer;
    var effect = scanner.effect(before);
    effects.put(method, effect);
    return effect;
  }

  private static final Pattern LOCKING =
      Pattern.compile("[lL]ock(Interruptibly|Read|Write)?\\s*\\(");

  /** What a call does to a java.util.concurrent lock, or null if nothing. */
  private LockCall lockCall(PsiMethodCallExpression expression, Context context) {
    var qualifier = expression.getMethodExpression().getQualifierExpression();
    var name = expression.getMethodExpression().getReferenceName();
    if (qualifier == null || name == null) return null;
    var type = PsiUtil.resolveClassInClassTypeOnly(qualifier.getType());
    if (InheritanceUtil.isInheritor(type, "java.util.concurrent.locks.Lock")) {
      return switch (name) {
        case "lock", "lockInterruptibly" -> new LockCall(Verb.TAKE, lockOf(qualifier));
        case "tryLock" -> new LockCall(Verb.TRY, lockOf(qualifier));
        case "unlock" -> new LockCall(Verb.RELEASE, lockOf(qualifier));
        default -> null;
      };
    }
    if (!InheritanceUtil.isInheritor(type, "java.util.concurrent.locks.StampedLock")) return null;
    var lock = lockOf(qualifier);
    var read = new HeldLock(lock.key(), lock.name() + " (read)", Mode.STAMPED_READ);
    var write = new HeldLock(lock.key(), lock.name() + " (write)", Mode.STAMPED_WRITE);
    var optimistic = new HeldLock(lock.key(), lock.name(), Mode.OPTIMISTIC);
    return switch (name) {
      case "readLock", "readLockInterruptibly" -> new LockCall(Verb.TAKE, read);
      case "writeLock", "writeLockInterruptibly" -> new LockCall(Verb.TAKE, write);
      case "tryReadLock" -> new LockCall(Verb.TRY, read);
      case "tryWriteLock" -> new LockCall(Verb.TRY, write);
      case "tryOptimisticRead" -> new LockCall(Verb.TAKE, optimistic);
      case "validate" -> new LockCall(Verb.RELEASE, optimistic);
      case "unlockRead" -> new LockCall(Verb.RELEASE, read);
      case "unlockWrite" -> new LockCall(Verb.RELEASE, write);
      case "unlock" -> new LockCall(Verb.RELEASE, context.locks().contains(read) ? read : write);
      default -> null;
    };
  }

  private static boolean isInFinally(PsiElement element) {
    var block = PsiTreeUtil.getParentOfType(element, PsiCodeBlock.class);
    while (block != null) {
      if (block.getParent() instanceof PsiTryStatement statement
          && block == statement.getFinallyBlock()) return true;
      block = PsiTreeUtil.getParentOfType(block, PsiCodeBlock.class);
    }
    return false;
  }

  /** Whether a method of the JDK waits for another thread, or for time to pass. */
  private static boolean waits(PsiMethod method) {
    var type = method.getContainingClass();
    if (type == null || !(method instanceof PsiCompiledElement)) return false;
    return switch (method.getName()) {
      case "sleep" -> InheritanceUtil.isInheritor(type, "java.lang.Thread")
          || InheritanceUtil.isInheritor(type, "java.util.concurrent.TimeUnit");
      case "join" -> InheritanceUtil.isInheritor(type, "java.lang.Thread")
          || InheritanceUtil.isInheritor(type, "java.util.concurrent.CompletableFuture");
      case "get" -> InheritanceUtil.isInheritor(type, "java.util.concurrent.Future");
      case "await" -> InheritanceUtil.isInheritor(type, "java.util.concurrent.CountDownLatch")
          || InheritanceUtil.isInheritor(type, "java.util.concurrent.CyclicBarrier");
      case "put", "take" -> InheritanceUtil.isInheritor(type, "java.util.concurrent.BlockingQueue");
      case "acquire" -> InheritanceUtil.isInheritor(type, "java.util.concurrent.Semaphore");
      case "awaitTermination", "invokeAll", "invokeAny" ->
          InheritanceUtil.isInheritor(type, "java.util.concurrent.ExecutorService");
      case "waitFor" -> InheritanceUtil.isInheritor(type, "java.lang.Process");
      default -> false;
    };
  }

  /** The monitor of an object, which is another lock than the object may itself be. */
  static HeldLock monitor(HeldLock lock) {
    return new HeldLock("monitor of " + lock.key(), lock.name(), lock.mode());
  }

  private HeldLock lockOf(PsiExpression expression) {
    var value = PsiUtil.skipParenthesizedExprDown(expression);
    var mode = readOrWrite(value);
    if (mode != null) {
      var whole = lockOf(((PsiMethodCallExpression) value).getMethodExpression().getQualifierExpression());
      return new HeldLock(whole.key(), whole.name() + (mode == Mode.READ ? " (read)" : " (write)"), mode);
    }
    if (value instanceof PsiReferenceExpression alias && alias.resolve() instanceof PsiVariable variable
        && !(variable instanceof PsiParameter)) {
      var values = assignedTo(variable);
      var only = (values.size() == 1) ? PsiUtil.skipParenthesizedExprDown(values.get(0)) : null;
      if (readOrWrite(only) != null || (variable instanceof PsiLocalVariable
          && only instanceof PsiReferenceExpression other && other.resolve() instanceof PsiField)) {
        return lockOf(only);
      }
    }
    if (value instanceof PsiThisExpression) {
      var name = thisName(PsiUtil.resolveClassInClassTypeOnly(value.getType()), false);
      return new HeldLock(name, name, Mode.LOCK);
    }
    if (value instanceof PsiReferenceExpression reference
        && reference.resolve() instanceof PsiField field && field.getContainingClass() != null) {
      return new HeldLock(nameOf(field.getContainingClass()) + "." + field.getName(),
          field.getName(), Mode.LOCK);
    }
    var text = shorten(value, 30);
    return new HeldLock(text, text, Mode.LOCK);
  }

  /** Which half of a ReadWriteLock an expression gets, or null if it does not. */
  private static Mode readOrWrite(PsiExpression expression) {
    if (!(expression instanceof PsiMethodCallExpression call)) return null;
    var qualifier = call.getMethodExpression().getQualifierExpression();
    var name = String.valueOf(call.getMethodExpression().getReferenceName());
    if (qualifier == null || !name.matches("(read|write)Lock") || !InheritanceUtil.isInheritor(
        PsiUtil.resolveClassInClassTypeOnly(qualifier.getType()),
        "java.util.concurrent.locks.ReadWriteLock")) return null;
    return name.equals("readLock") ? Mode.READ : Mode.WRITE;
  }

  private static HeldLock thisLock(PsiClass type, boolean statically) {
    var name = thisName(type, statically);
    return monitor(new HeldLock(name, name, Mode.LOCK));
  }

  private static String thisName(PsiClass type, boolean statically) {
    return (type == null) ? "this" : statically ? nameOf(type) + ".class" : "this " + nameOf(type);
  }

  /** Whether the library method runs a function given to it on another thread. */
  private static boolean isTask(PsiMethod method, PsiMethod sam) {
    return isTask(sam) || (sam != null && method.getName().endsWith("Async")
        && InheritanceUtil.isInheritor(method.getContainingClass(),
            "java.util.concurrent.CompletionStage"));
  }

  private static boolean isTask(PsiMethod sam) {
    return sam != null && Set.of("java.lang.Runnable", "java.util.concurrent.Callable")
        .contains(String.valueOf(sam.getContainingClass().getQualifiedName()));
  }

  private List<PsiMethod> implementations(PsiMethod method) {
    if (!PsiUtil.canBeOverridden(method)) return List.of();
    // Not computeIfAbsent, whose map must not change while the search runs
    var known = overriders.get(method);
    if (known == null) {
      var declared = compiled(method);
      // A library's interface may be implemented by the library itself
      var scope = declared != method ? GlobalSearchScope.allScope(project)
          : GlobalSearchScope.projectScope(project);
      known = OverridingMethodsSearch.search(declared, scope, true)
          .findAll().stream().map(m -> then(m, null)).filter(Objects::nonNull)
          .map(m -> declared != method ? followed(m) : m)
          .filter(m -> Kotlin.hasBody(m) && (includeTests || !isTest(m)))
          .sorted(IN_SOURCE).toList();
      if (revision != null) {
        known = Stream.concat(known.stream(), revision.goneImplementations(declared).stream()).toList();
      }
      overriders.put(method, known);
    }
    return known;
  }

  /** The class file's version of an abstract method in a library's source, which searches know. */
  private PsiMethod compiled(PsiMethod method) {
    if (revision != null && revision.now(method) != method) return revision.now(method);
    var file = PsiUtilCore.getVirtualFile(method);
    if (method.getBody() != null || method instanceof PsiCompiledElement || file == null
        || !ProjectFileIndex.getInstance(project).isInLibrarySource(file)) return method;
    var name = method.getContainingClass().getQualifiedName();
    var type = (name == null) ? null
        : JavaPsiFacade.getInstance(project).findClass(name, GlobalSearchScope.allScope(project));
    var found = (type == null) ? null : type.findMethodBySignature(method, false);
    return (found == null) ? method : found;
  }

  /** Whether only overriders do the work: no body, or a placeholder one that just throws. */
  private boolean isAbstract(PsiMethod method) {
    if (Kotlin.is(method)) return method.hasModifierProperty(PsiModifier.ABSTRACT);
    var body = method.getBody();
    return body == null || (body.getStatementCount() == 1
        && body.getStatements()[0] instanceof PsiThrowStatement
        && !implementations(method).isEmpty());
  }

  private boolean isSource(PsiMethod method) {
    if (Revision.isGone(method)) return true;
    var file = PsiUtilCore.getVirtualFile(method);
    if (file == null || method.getContainingClass() == null) return false;
    var index = ProjectFileIndex.getInstance(project);
    return index.isInSourceContent(file) || (index.isInLibrarySource(file) && isFollowed(method));
  }

  private boolean isFollowed(PsiMethod method) {
    if (leading != null) return false; // the paths are looked for in the project alone
    return String.valueOf(method.getContainingClass().getQualifiedName())
        .matches("(java|javax|jdk|sun|com\\.sun)\\..*") ? follow.jdk() : follow.libraries();
  }

  /**
   * The method in the revision that is drawn, or null if it has none. The site is where it is
   * called, to look for one that the present code has no more, or null.
   */
  private PsiMethod then(PsiMethod method, PsiElement site) {
    if (revision == null) return method;
    var found = (method == null) ? null : revision.of(method);
    return (found == null && site != null) ? revision.called(site) : found;
  }

  /** The source of a library's method, if that is to be followed and is attached. */
  private PsiMethod followed(PsiMethod now) {
    var method = Objects.requireNonNullElse(then(now, null), now);
    return method instanceof PsiCompiledElement && method.getContainingClass() != null
        && isFollowed(method) && method.getNavigationElement() instanceof PsiMethod source
        && !(source instanceof PsiCompiledElement) && source.getBody() != null ? source : method;
  }

  private boolean isTest(PsiMethod method) {
    var file = PsiUtilCore.getVirtualFile(method);
    return file != null && ProjectFileIndex.getInstance(project).isInTestSourceContent(file);
  }

  private boolean isHidden(PsiParameterListOwner element) {
    if (excluded.test(nameOf(ownerOf(element)) + "." + nameOf(element).replace("new ", ""))) return true;
    if (!(element instanceof PsiMethod method) || !isAbstract(method)) {
      return isTrivial(element) && !(fields && writesState(element));
    }
    var candidates = implementations(method);
    return !candidates.isEmpty() && candidates.stream().allMatch(Analyzer::isTrivial);
  }

  /** A body of at most one statement that calls nothing: getters, setters, constants, no-ops. */
  private static boolean isTrivial(PsiParameterListOwner element) {
    if (element instanceof PsiMethod method && Kotlin.is(method)) return Kotlin.isTrivial(method);
    var body = element.getBody();
    if (body == null) return true;
    long statements = !(body instanceof PsiCodeBlock block) ? 1 : Arrays.stream(block.getStatements())
        .filter(s -> !(s instanceof PsiExpressionStatement e && isSuperCall(e.getExpression())))
        .count();
    return statements <= 1 && PsiTreeUtil.findChildrenOfAnyType(body, false,
        PsiMethodCallExpression.class, PsiNewExpression.class, PsiMethodReferenceExpression.class)
        .stream().allMatch(Analyzer::isSuperCall);
  }

  private static boolean isSuperCall(PsiElement element) {
    return element instanceof PsiMethodCallExpression call
        && call.getMethodExpression().textMatches("super");
  }

  static String ownerAndName(PsiParameterListOwner element) {
    return nameOf(ownerOf(element)) + "." + nameOf(element);
  }

  private static PsiClass ownerOf(PsiParameterListOwner element) {
    return (element instanceof PsiMethod method) ? method.getContainingClass()
        : PsiTreeUtil.getParentOfType(element, PsiClass.class);
  }

  private static String nameOf(PsiParameterListOwner element) {
    if (element instanceof PsiMethod method) {
      return (method.isConstructor() ? "new " : "") + method.getName();
    }
    var parent = PsiTreeUtil.getParentOfType(element, PsiMethod.class, PsiField.class);
    return "lambda in " + ((parent instanceof PsiNamedElement named) ? named.getName() : "initializer");
  }

  static String nameOf(PsiClass type) {
    if (type instanceof PsiAnonymousClass anonymous) {
      return "anonymous " + anonymous.getBaseClassReference().getReferenceName();
    }
    return type.getName();
  }

  private static String shorten(PsiElement element) {
    return shorten(element, MAX_LABEL);
  }

  private static String shorten(PsiElement element, int length) {
    if (element == null) return "?";
    var line = element.getText().replaceAll("\\s+", " ").strip();
    return line.length() <= length ? line : line.substring(0, length) + "…";
  }
}

package callseq;

import callseq.Diagram.*;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.searches.OverridingMethodsSearch;
import com.intellij.psi.util.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Follows the calls that a method makes into the project's own source. Trivial getters are left
 * out. An abstract call is followed when it has one implementation, or when one was chosen.
 * Requires a read action and finished indexes.
 */
final class Analyzer {
  static final int MAX_CALLS = 5_000;
  static final int MAX_LABEL = 70;

  private final Project project;
  private final int maxDepth;
  private final Predicate<String> excluded;
  private final List<PsiClass> chosen;

  private final Map<PsiClass, Integer> lifelines = new LinkedHashMap<>();
  private final Map<PsiMethod, List<PsiMethod>> overriders = new HashMap<>();
  private final Map<PsiMethod, Integer> expanded = new HashMap<>();
  private final Deque<PsiMethod> stack = new ArrayDeque<>();
  private final Set<String> unresolved = new TreeSet<>();
  private boolean truncated;
  private int calls;

  Analyzer(Project project, int maxDepth, Predicate<String> excluded, Collection<String> chosen) {
    this.project = project;
    this.maxDepth = maxDepth;
    this.excluded = excluded;
    var scope = GlobalSearchScope.projectScope(project);
    this.chosen = chosen.stream()
        .map(name -> JavaPsiFacade.getInstance(project).findClass(name, scope))
        .filter(Objects::nonNull).toList();
  }

  Diagram analyze(PsiMethod start) {
    var root = call(0, start, start, 0, false);
    var names = Stream.concat(Stream.of("Caller"),
        lifelines.keySet().stream().map(Analyzer::nameOf)).toList();
    return new Diagram(nameOf(start.getContainingClass()) + "." + start.getName(),
        names, List.of(root), calls, unresolved, truncated);
  }

  private Call call(int from, PsiMethod declared, PsiElement site, int depth, boolean async) {
    ProgressManager.checkCanceled();
    // The starting method is drawn as asked for, even if another implementation was chosen
    var method = (depth == 0) ? declared : resolve(declared);
    var owner = method.getContainingClass();
    int to = lifelines.computeIfAbsent(owner, c -> lifelines.size() + 1);
    int remaining = maxDepth - depth - 1;
    var others = implementations(declared);
    calls++;

    var note = "";
    List<Item> body = List.of();
    if (isAbstract(method)) {
      note = others.size() + " implementations";
    } else if (stack.contains(method)) {
      note = "recursive";
    } else if (expanded.getOrDefault(method, -1) >= remaining) {
      note = scan(method, to, depth, true).isEmpty() ? "" : "shown above";
    } else if (calls >= MAX_CALLS) {
      truncated = true;
      note = "not followed";
    } else if (remaining <= 0) {
      note = scan(method, to, depth, true).isEmpty() ? "" : "more, raise depth";
    } else {
      expanded.put(method, remaining);
      body = scan(method, to, depth, false);
    }
    if (note.isEmpty() && method.equals(declared) && !others.isEmpty()) {
      note = "+" + others.size() + (others.size() == 1 ? " override" : " overrides");
    }

    var pointers = SmartPointerManager.getInstance(project);
    var name = (method.isConstructor() ? "new " : "") + method.getName();
    return new Call(from, to, nameOf(owner), name, note, async,
        pointers.createSmartPsiElementPointer(method), pointers.createSmartPsiElementPointer(site),
        others.stream().map(PsiMethod::getContainingClass)
            .filter(c -> c.getQualifiedName() != null)
            .map(c -> new Implementation(c.getQualifiedName(), nameOf(c)))
            .distinct().sorted(Comparator.comparing(Implementation::name)).toList(),
        body);
  }

  /** Returns the calls in a body; a probe only finds out whether there are any. */
  private List<Item> scan(PsiMethod method, int self, int depth, boolean probe) {
    stack.push(method);
    try {
      var scanner = new BodyScanner(self, depth, probe);
      return scanner.capture(() -> method.getBody().accept(scanner));
    } finally {
      stack.pop();
    }
  }

  private final class BodyScanner extends JavaRecursiveElementVisitor {
    final int self;
    final int depth;
    final boolean probe;
    List<Item> out = new ArrayList<>();

    BodyScanner(int self, int depth, boolean probe) {
      this.self = self;
      this.depth = depth;
      this.probe = probe;
    }

    void emit(PsiMethod method, PsiElement site, boolean async) {
      if (isHidden(resolve(method))) return;
      out.add(probe
          ? new Fragment("", List.of())
          : call(self, method, site, depth + 1, async));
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

    void branches(String condition, PsiElement then, PsiElement otherwise) {
      var first = capture(() -> visit(then));
      var second = capture(() -> visit(otherwise));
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
      visit(expression.getMethodExpression().getQualifierExpression());
      invoke(expression, expression.resolveMethod(), expression.getArgumentList());
    }

    @Override public void visitNewExpression(PsiNewExpression expression) {
      if (expression.isArrayCreation()) {
        super.visitNewExpression(expression);
        return;
      }
      visit(expression.getQualifier());
      // A class without an explicit constructor resolves to none, which is not a failure
      var type = expression.getClassOrAnonymousClassReference();
      boolean known = (type != null) && (type.resolve() != null);
      var constructor = expression.resolveMethod();
      if (constructor == null && known) {
        visit(expression.getArgumentList());
      } else {
        invoke(expression, constructor, expression.getArgumentList());
      }
    }

    void invoke(PsiElement site, PsiMethod method, PsiExpressionList list) {
      var arguments = (list == null) ? PsiExpression.EMPTY_ARRAY : list.getExpressions();
      for (var argument : arguments) {
        if (!(argument instanceof PsiFunctionalExpression)) visit(argument);
      }
      if (method == null) {
        if (!probe) unresolved.add(shorten(site));
      } else if (isSource(method)) {
        emit(method, site, false);
      } else {
        for (var argument : arguments) handOff(argument);
      }
      for (var argument : arguments) {
        if (argument instanceof PsiFunctionalExpression) visit(argument);
      }
    }

    /** Follows a task given to the library, such as executor.execute(task), into its run(). */
    void handOff(PsiExpression argument) {
      if (argument instanceof PsiFunctionalExpression) return;
      var type = PsiUtil.resolveClassInClassTypeOnly(argument.getType());
      if (type == null) return;
      for (var name : List.of("java.lang.Runnable", "java.util.concurrent.Callable")) {
        if (!InheritanceUtil.isInheritor(type, name)) continue;
        var task = JavaPsiFacade.getInstance(project).findClass(name, type.getResolveScope());
        if (task == null) continue;
        var method = MethodSignatureUtil.findMethodBySuperMethod(type, task.getMethods()[0], true);
        if (method != null && isSource(method)) emit(method, argument, true);
        return;
      }
    }

    @Override public void visitLambdaExpression(PsiLambdaExpression expression) {
      fragment("opt", "when the lambda is run", () -> visit(expression.getBody()));
    }

    @Override public void visitMethodReferenceExpression(PsiMethodReferenceExpression expression) {
      visit(expression.getQualifierExpression());
      if (expression.resolve() instanceof PsiMethod method && isSource(method)) {
        fragment("opt", "when the method reference is run", () -> emit(method, expression, false));
      }
    }

    /** A local or anonymous class's body runs later, if at all, so it is not entered. */
    @Override public void visitClass(PsiClass type) {}

    @Override public void visitIfStatement(PsiIfStatement statement) {
      visit(statement.getCondition());
      branches(shorten(statement.getCondition()),
          statement.getThenBranch(), statement.getElseBranch());
    }

    @Override public void visitConditionalExpression(PsiConditionalExpression expression) {
      visit(expression.getCondition());
      branches(shorten(expression.getCondition()),
          expression.getThenExpression(), expression.getElseExpression());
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
          fragment("opt", caseLabel(rule), () -> visit(rule.getBody()));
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
      fragment("opt", label, () -> statements.forEach(this::visit));
    }

    String caseLabel(PsiSwitchLabelStatementBase label) {
      return label.isDefaultCase() ? "default" : "case " + shorten(label.getCaseLabelElementList());
    }

    @Override public void visitCatchSection(PsiCatchSection section) {
      var type = (section.getParameter() == null) ? null : section.getParameter().getTypeElement();
      fragment("opt", "catch " + shorten(type), () -> visit(section.getCatchBlock()));
    }

    @Override public void visitWhileStatement(PsiWhileStatement statement) {
      fragment("loop", shorten(statement.getCondition()),
          () -> super.visitWhileStatement(statement));
    }

    @Override public void visitDoWhileStatement(PsiDoWhileStatement statement) {
      fragment("loop", shorten(statement.getCondition()),
          () -> super.visitDoWhileStatement(statement));
    }

    @Override public void visitForStatement(PsiForStatement statement) {
      visit(statement.getInitialization());
      var condition = statement.getCondition();
      fragment("loop", (condition == null) ? "forever" : shorten(condition), () -> {
        visit(condition);
        visit(statement.getBody());
        visit(statement.getUpdate());
      });
    }

    @Override public void visitForeachStatement(PsiForeachStatement statement) {
      visit(statement.getIteratedValue());
      fragment("loop", "each " + statement.getIterationParameter().getName() + " in "
          + shorten(statement.getIteratedValue()), () -> visit(statement.getBody()));
    }
  }

  /** Picks the body that a call reaches: a chosen class's, or an only implementation. */
  private PsiMethod resolve(PsiMethod method) {
    if (!PsiUtil.canBeOverridden(method)) return method;
    for (var type : chosen) {
      var found = InheritanceUtil.isInheritorOrSelf(type, method.getContainingClass(), true)
          ? MethodSignatureUtil.findMethodBySuperMethod(type, method, true) : null;
      if (found != null && found.getBody() != null) return found;
    }
    if (isAbstract(method)) {
      var candidates = implementations(method);
      if (candidates.size() == 1) return candidates.get(0);
    }
    return method;
  }

  private List<PsiMethod> implementations(PsiMethod method) {
    if (!PsiUtil.canBeOverridden(method)) return List.of();
    // Not computeIfAbsent, whose map must not change while the search runs
    var known = overriders.get(method);
    if (known == null) {
      known = OverridingMethodsSearch.search(method, GlobalSearchScope.projectScope(project), true)
          .findAll().stream().filter(m -> m.getBody() != null).toList();
      overriders.put(method, known);
    }
    return known;
  }

  /** Whether only overriders do the work: no body, or a placeholder one that just throws. */
  private boolean isAbstract(PsiMethod method) {
    var body = method.getBody();
    return body == null || (body.getStatementCount() == 1
        && body.getStatements()[0] instanceof PsiThrowStatement
        && !implementations(method).isEmpty());
  }

  private boolean isSource(PsiMethod method) {
    var file = PsiUtilCore.getVirtualFile(method);
    return file != null && method.getContainingClass() != null
        && ProjectFileIndex.getInstance(project).isInSourceContent(file);
  }

  private boolean isHidden(PsiMethod method) {
    if (excluded.test(nameOf(method.getContainingClass()) + "." + method.getName())) return true;
    if (!isAbstract(method)) return isTrivial(method);
    var candidates = implementations(method);
    return !candidates.isEmpty() && candidates.stream().allMatch(Analyzer::isTrivial);
  }

  /** A body of at most one statement that calls nothing: getters, setters, constants, no-ops. */
  private static boolean isTrivial(PsiMethod method) {
    long statements = Arrays.stream(method.getBody().getStatements())
        .filter(s -> !(s instanceof PsiExpressionStatement e && isSuperCall(e.getExpression())))
        .count();
    return statements <= 1 && PsiTreeUtil.findChildrenOfAnyType(method.getBody(),
        PsiMethodCallExpression.class, PsiNewExpression.class, PsiMethodReferenceExpression.class)
        .stream().allMatch(Analyzer::isSuperCall);
  }

  private static boolean isSuperCall(PsiElement element) {
    return element instanceof PsiMethodCallExpression call
        && call.getMethodExpression().textMatches("super");
  }

  static String nameOf(PsiClass type) {
    if (type instanceof PsiAnonymousClass anonymous) {
      return "anonymous " + anonymous.getBaseClassReference().getReferenceName();
    }
    return type.getName();
  }

  private static String shorten(PsiElement element) {
    if (element == null) return "?";
    var line = element.getText().replaceAll("\\s+", " ").strip();
    return line.length() <= MAX_LABEL ? line : line.substring(0, MAX_LABEL) + "…";
  }
}

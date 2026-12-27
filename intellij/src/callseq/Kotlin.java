package callseq;

import callseq.Diagram.*;
import com.intellij.psi.*;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiUtil;
import java.util.List;
import java.util.Set;
import org.jetbrains.uast.*;
import org.jetbrains.uast.visitor.AbstractUastVisitor;

/**
 * Reads the body of a Kotlin function, which other code sees as a method without one. It is read
 * through the model that IntelliJ shares between languages, so the Kotlin plugin is not needed for
 * Java. The scope functions and those that run a lambda once are drawn as the code that they run.
 */
final class Kotlin extends AbstractUastVisitor {
  private static final Set<String> INLINE = Set.of("let", "run", "with", "apply", "also", "use",
      "runCatching", "runBlocking", "withContext", "coroutineScope", "supervisorScope", "measureTimeMillis");
  private static final Set<String> LOOPS = Set.of("forEach", "forEachIndexed", "map", "mapNotNull",
      "flatMap", "filter", "onEach", "associate", "associateWith", "associateBy", "repeat", "any", "all", "none");
  private static final Set<String> TASKS = Set.of("thread", "launch", "async", "future", "submit",
      "runAsync", "supplyAsync");

  /** What to draw with. The site is where a call is made. */
  interface Drawing {
    void fragment(String kind, String label, Runnable action);

    void branches(String condition, Runnable then, Runnable otherwise);

    void exit(String label, boolean loopOnly);

    void repeated(Runnable action);

    void task(Runnable action);

    void holding(HeldLock lock, PsiElement site, Runnable action);

    void lock(HeldLock lock, boolean taken, PsiElement site);

    void use(String kind, String name, PsiField field);

    /** Returns whether it is a method to follow, and not a library's. */
    boolean call(PsiMethod method, PsiElement site, boolean asReference);

    boolean isTask(PsiMethod method, int parameter);

    void unresolved(PsiElement site);
  }

  private final Drawing drawing;
  private final String name;

  private Kotlin(Drawing drawing, String name) {
    this.drawing = drawing;
    this.name = name;
  }

  static void read(PsiMethod method, String name, Drawing drawing) {
    var body = body(method);
    if (body != null) body.accept(new Kotlin(drawing, name));
  }

  static boolean is(PsiElement element) {
    return element != null && element.getLanguage().getID().equals("kotlin");
  }

  static boolean hasBody(PsiMethod method) {
    return is(method) ? body(method) != null : method.getBody() != null;
  }

  private static UExpression body(PsiMethod method) {
    var function = UastContextKt.toUElement(method, UMethod.class);
    return (function == null) ? null : function.getUastBody();
  }

  /** The method that an element declares, or null. */
  static PsiMethod method(PsiElement element) {
    if (element instanceof PsiMethod method) return method;
    var function = is(element) ? UastContextKt.toUElement(element, UMethod.class) : null;
    return (function == null) ? null : function.getJavaPsi();
  }

  /** The method around an element, or null. */
  static PsiMethod methodAround(PsiElement element) {
    var function = UastContextKt.getUastParentOfType(element, UMethod.class, false);
    return (function == null) ? null : function.getJavaPsi();
  }

  /** What stands for an element in the code, which outlasts the method made up for it. */
  static PsiElement declaration(PsiElement element) {
    return is(element) && element.getNavigationElement() != null ? element.getNavigationElement() : element;
  }

  /** The method that is called by a name, or null. */
  static PsiMethod called(PsiElement element) {
    for (var parent = element; parent != null && !(parent instanceof PsiFile); parent = parent.getParent()) {
      var found = UastContextKt.toUElement(parent);
      if (found instanceof UCallExpression call) return call.resolve();
      if (found instanceof UCallableReferenceExpression reference) {
        return (reference.resolve() instanceof PsiMethod method) ? method : null;
      }
      if (found instanceof UMethod || found instanceof UBlockExpression) return null;
    }
    return null;
  }

  static List<String> arguments(PsiElement site) {
    var call = UastContextKt.toUElement(site, UCallExpression.class);
    return (call == null) ? null : call.getValueArguments().stream()
        .map(a -> (a instanceof ULambdaExpression) ? "lambda" : text(a)).toList();
  }

  /** Whether it calls nothing, and does not do more than one thing. */
  static boolean isTrivial(PsiMethod method) {
    var body = body(method);
    if (body == null) return true;
    if (body instanceof UBlockExpression block && block.getExpressions().size() > 1) return false;
    var found = new boolean[1];
    body.accept(new AbstractUastVisitor() {
      @Override public boolean visitCallExpression(UCallExpression node) {
        return found[0] = true;
      }
    });
    return !found[0];
  }

  /** The start of a function, up to its body. */
  static String header(PsiElement function) {
    var text = function.getText().replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("\\s+", " ").strip();
    int parameters = text.indexOf('(', text.indexOf("fun "));
    int end = (parameters < 0) ? -1 : text.indexOf(')', parameters);
    if (end < 0) return "";
    var result = text.substring(end + 1).replaceFirst("\\s*[{=].*", "");
    return text.substring(parameters, end + 1) + result;
  }

  private static String text(UElement element) {
    var source = (element == null) ? null : element.getSourcePsi();
    var text = (source == null) ? "" : source.getText().replaceAll("\\s+", " ").strip();
    return text.length() <= Analyzer.MAX_LABEL ? text : text.substring(0, Analyzer.MAX_LABEL) + "…";
  }

  private void visit(UElement element) {
    if (element != null) element.accept(this);
  }

  @Override public boolean visitQualifiedReferenceExpression(UQualifiedReferenceExpression node) {
    visit(node.getReceiver());
    var selector = node.getSelector();
    if (node.getAccessType().getName().equals("?.") && selector instanceof UCallExpression call
        && INLINE.contains(String.valueOf(call.getMethodName()))) {
      drawing.fragment("opt", text(node.getReceiver()) + " != null", () -> visit(selector));
    } else {
      visit(selector);
    }
    return true;
  }

  @Override public boolean visitCallExpression(UCallExpression call) {
    var site = call.getSourcePsi();
    var arguments = call.getValueArguments();
    var called = String.valueOf(call.getMethodName());
    for (var argument : arguments) {
      if (!(argument instanceof ULambdaExpression)) visit(argument);
    }
    var lambdas = arguments.stream().filter(ULambdaExpression.class::isInstance)
        .map(a -> ((ULambdaExpression) a).getBody()).toList();
    Runnable run = () -> lambdas.forEach(this::visit);
    if (site == null) {
      run.run();
      return true;
    }
    var method = call.resolve();
    if (method != null && drawing.call(method, site, false)) {
      if (!lambdas.isEmpty()) drawing.fragment("opt", "when " + called + "() runs it", run);
      return true;
    }
    if (method == null && call.getReturnType() == null) drawing.unresolved(site);

    var receiver = call.getReceiver();
    if (called.equals("synchronized") && arguments.size() == 2) {
      drawing.holding(Analyzer.monitor(lockOf(arguments.get(0))), site, run);
    } else if (receiver != null && isA(receiver, "java.util.concurrent.locks.Lock")) {
      switch (called) {
        case "withLock" -> drawing.holding(lockOf(receiver), site, run);
        case "lock", "lockInterruptibly", "tryLock" -> drawing.lock(lockOf(receiver), true, site);
        case "unlock" -> drawing.lock(lockOf(receiver), false, site);
        default -> run.run();
      }
    } else if (receiver != null && Set.of("read", "write").contains(called) && !lambdas.isEmpty()
        && isA(receiver, "java.util.concurrent.locks.ReentrantReadWriteLock")) {
      drawing.holding(mode(lockOf(receiver), called.equals("read")), site, run);
    } else if (lambdas.isEmpty()) {
      return true;
    } else if (TASKS.contains(called) || (method != null && java.util.stream.IntStream
        .range(0, arguments.size()).anyMatch(i -> drawing.isTask(method, i)))) {
      drawing.task(() -> drawing.fragment("opt", "when the task is run", run));
    } else if (INLINE.contains(called)) {
      run.run();
    } else if (LOOPS.contains(called)) {
      var over = called.equals("repeat") ? text(arguments.get(0)) + " times" : "each in " + text(receiver);
      drawing.repeated(() -> drawing.fragment("loop", over, run));
    } else {
      drawing.fragment("opt", "when " + called + "() runs it", run);
    }
    return true;
  }

  private static boolean isA(UExpression expression, String type) {
    return InheritanceUtil.isInheritor(PsiUtil.resolveClassInClassTypeOnly(expression.getExpressionType()), type);
  }

  /** Named like the Java analysis names it, so that both mean the same lock. */
  private static HeldLock lockOf(UExpression expression) {
    var value = UastUtils.skipParenthesizedExprDown(expression);
    if (value instanceof UQualifiedReferenceExpression qualified && qualified.getSelector()
        instanceof UReferenceExpression property && qualified.getReceiver() != null
        && Set.of("readLock", "writeLock").contains(text(property).replace("()", ""))) {
      return mode(lockOf(qualified.getReceiver()), text(property).startsWith("read"));
    }
    var target = (value instanceof UResolvable reference) ? reference.resolve() : null;
    var field = fieldOf(target);
    if (field != null) {
      return new HeldLock(Analyzer.nameOf(field.getContainingClass()) + "." + field.getName(),
          field.getName(), Mode.LOCK);
    }
    var type = (value instanceof UThisExpression)
        ? PsiUtil.resolveClassInClassTypeOnly(value.getExpressionType()) : null;
    var name = (type == null) ? text(value) : "this " + Analyzer.nameOf(type);
    return new HeldLock(name, name, Mode.LOCK);
  }

  private static HeldLock mode(HeldLock lock, boolean read) {
    return new HeldLock(lock.key(), lock.name() + (read ? " (read)" : " (write)"), read ? Mode.READ : Mode.WRITE);
  }

  /** The field of a property, which other code only reaches through the property's methods. */
  private static PsiField fieldOf(PsiElement target) {
    if (target instanceof PsiField field) return field.getContainingClass() == null ? null : field;
    if (!(target instanceof PsiMethod accessor) || accessor.getContainingClass() == null
        || !accessor.getName().matches("[gs]et.+")) return null;
    var property = accessor.getName().substring(3);
    return accessor.getContainingClass().findFieldByName(
        Character.toLowerCase(property.charAt(0)) + property.substring(1), false);
  }

  /** A property with a getter of its own is a call, if it does not look like one. */
  @Override public boolean visitSimpleNameReferenceExpression(USimpleNameReferenceExpression node) {
    var target = node.resolve();
    if (target instanceof PsiMethod accessor && node.getSourcePsi() != null && hasBody(accessor)
        && accessor.getName().matches("(get|is).+")) {
      drawing.call(accessor, node.getSourcePsi(), false);
    } else if (fieldOf(target) instanceof PsiField field) {
      drawing.use("reads", node.getIdentifier(), field);
    }
    return true;
  }

  @Override public boolean visitBinaryExpression(UBinaryExpression node) {
    if (!(node.getOperator() instanceof UastBinaryOperator.AssignOperator)) return false;
    visit(node.getRightOperand());
    var target = node.getLeftOperand();
    if (target instanceof UQualifiedReferenceExpression qualified) {
      visit(qualified.getReceiver());
      target = qualified.getSelector();
    }
    if (target instanceof UResolvable reference && fieldOf(reference.resolve()) instanceof PsiField field) {
      drawing.use(node.getOperator() == UastBinaryOperator.ASSIGN ? "writes" : "updates",
          text(node.getLeftOperand()).replaceFirst("^this\\.", ""), field);
    } else if (!(target instanceof USimpleNameReferenceExpression)) {
      visit(target);
    }
    return true;
  }

  @Override public boolean visitCallableReferenceExpression(UCallableReferenceExpression node) {
    if (node.resolve() instanceof PsiMethod method && node.getSourcePsi() != null) {
      drawing.call(method, node.getSourcePsi(), true);
    }
    return true;
  }

  @Override public boolean visitLambdaExpression(ULambdaExpression node) {
    drawing.fragment("opt", "when the lambda is run", () -> visit(node.getBody()));
    return true;
  }

  /** The body of an object runs later, if at all, so it is not entered. */
  @Override public boolean visitObjectLiteralExpression(UObjectLiteralExpression node) {
    return true;
  }

  @Override public boolean visitClass(UClass node) {
    return true;
  }

  @Override public boolean visitIfExpression(UIfExpression node) {
    visit(node.getCondition());
    drawing.branches(text(node.getCondition()), () -> visit(node.getThenExpression()),
        () -> visit(node.getElseExpression()));
    return true;
  }

  /** An elvis operator is given as a variable for its left side, and an if for its right. */
  @Override public boolean visitExpressionList(UExpressionList node) {
    if (!node.getKind().getName().equals("elvis")) return false;
    String left = null;
    for (var part : node.getExpressions()) {
      if (part instanceof UDeclarationsExpression variables) {
        for (var variable : variables.getDeclarations()) {
          if (variable instanceof UVariable v) {
            visit(v.getUastInitializer());
            left = text(v.getUastInitializer());
          }
        }
      } else if (part instanceof UIfExpression check) {
        drawing.fragment("opt", left + " == null", () -> visit(check.getElseExpression()));
      }
    }
    return true;
  }

  @Override public boolean visitSwitchExpression(USwitchExpression node) {
    visit(node.getExpression());
    for (var part : node.getBody().getExpressions()) {
      if (!(part instanceof USwitchClauseExpressionWithBody clause)) continue;
      var cases = clause.getCaseValues().stream().map(Kotlin::text).filter(c -> !c.isEmpty()).toList();
      var label = cases.isEmpty() ? "else" : (node.getExpression() == null ? "" : "case ")
          + String.join(", ", cases);
      drawing.fragment("opt", label, () -> {
        if (node.getExpression() == null) clause.getCaseValues().forEach(this::visit);
        clause.getBody().getExpressions().forEach(this::visit);
      });
    }
    return true;
  }

  @Override public boolean visitForEachExpression(UForEachExpression node) {
    visit(node.getIteratedValue());
    drawing.repeated(() -> drawing.fragment("loop", "each " + node.getParameter().getName() + " in "
        + text(node.getIteratedValue()), () -> visit(node.getBody())));
    return true;
  }

  @Override public boolean visitWhileExpression(UWhileExpression node) {
    loop(node.getCondition(), node.getBody(), true);
    return true;
  }

  @Override public boolean visitDoWhileExpression(UDoWhileExpression node) {
    loop(node.getCondition(), node.getBody(), false);
    return true;
  }

  private void loop(UExpression condition, UExpression body, boolean conditionFirst) {
    drawing.repeated(() -> drawing.fragment("loop", text(condition), () -> {
      if (conditionFirst) visit(condition);
      visit(body);
      if (!conditionFirst) visit(condition);
    }));
  }

  @Override public boolean visitTryExpression(UTryExpression node) {
    visit(node.getTryClause());
    for (var section : node.getCatchClauses()) {
      var types = section.getTypes().stream().map(PsiType::getPresentableText).toList();
      drawing.fragment("opt", "catch " + String.join(" | ", types), () -> visit(section.getBody()));
    }
    visit(node.getFinallyClause());
    return true;
  }

  /** Those that the model adds, for the value of the last expression, are not in the code. */
  private static boolean isWritten(UExpression jump, String keyword) {
    return jump.getSourcePsi() != null && jump.getSourcePsi().getText().startsWith(keyword);
  }

  @Override public boolean visitReturnExpression(UReturnExpression node) {
    visit(node.getReturnExpression());
    if (isWritten(node, "return")) {
      var value = text(node.getReturnExpression());
      if (value.length() > 30) value = value.substring(0, 30) + "…";
      drawing.exit((node.getLabel() == null ? name : "lambda") + " returns"
          + (value.isEmpty() ? "" : " " + value), false);
    }
    return true;
  }

  @Override public boolean visitThrowExpression(UThrowExpression node) {
    visit(node.getThrownExpression());
    var type = PsiUtil.resolveClassInClassTypeOnly(node.getThrownExpression().getExpressionType());
    drawing.exit(name + " throws" + (type == null ? "" : " " + Analyzer.nameOf(type)), false);
    return true;
  }

  @Override public boolean visitBreakExpression(UBreakExpression node) {
    if (isWritten(node, "break")) drawing.exit("break", true);
    return true;
  }

  @Override public boolean visitContinueExpression(UContinueExpression node) {
    drawing.exit("continue", true);
    return true;
  }
}

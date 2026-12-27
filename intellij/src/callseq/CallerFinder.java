package callseq;

import com.intellij.openapi.progress.ProgressManager;
import com.intellij.psi.*;
import com.intellij.psi.search.SearchScope;
import com.intellij.psi.search.searches.MethodReferencesSearch;
import com.intellij.psi.search.searches.ReferencesSearch;
import com.intellij.psi.util.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Finds the methods that lead to a method, up to some number of calls away. A lambda counts as
 * part of the method that it is written in, or of those using the field that it is kept in.
 */
final class CallerFinder {
  static final int MAX_METHODS = 1_000;

  private final SearchScope scope;
  private final Predicate<PsiMethod> relevant;
  private final Map<PsiMethod, Set<PsiMethod>> callers = new LinkedHashMap<>();
  private final Set<PsiMethod> unexplored = new HashSet<>();
  private final PsiMethod goal;
  private final Spring spring;

  /** Relevant selects the project's own methods, which are the only ones to report. */
  CallerFinder(PsiMethod goal, int levels, SearchScope scope, Spring spring,
      Predicate<PsiMethod> relevant) {
    this.goal = goal;
    this.spring = spring;
    this.scope = scope;
    this.relevant = relevant;
    var frontier = List.of(goal);
    for (int level = 0; !frontier.isEmpty(); level++) {
      var next = new ArrayList<PsiMethod>();
      for (var method : frontier) {
        if (callers.containsKey(method)) continue;
        var found = callersOf(method);
        callers.put(method, found);
        if (level < levels && callers.size() < MAX_METHODS) {
          next.addAll(found);
        } else {
          unexplored.add(method);
        }
      }
      frontier = next;
    }
    // Of the callers past the limit, keep those that were also found nearer
    unexplored.removeIf(method -> !callers.get(method).retainAll(callers.keySet()));
  }

  /** The goal and everything found to lead to it. */
  Set<PsiMethod> methods() {
    return callers.keySet();
  }

  boolean truncated() {
    return callers.size() >= MAX_METHODS;
  }

  /** Whether a method has callers that are further away than was asked for. */
  boolean hasMoreCallers(PsiMethod method) {
    return unexplored.contains(method);
  }

  /** The methods to start from so that every one found is on some path. */
  List<PsiMethod> starts() {
    var starts = new ArrayList<PsiMethod>();
    for (var entry : callers.entrySet()) {
      if (entry.getValue().isEmpty()) starts.add(entry.getKey());
    }
    var reached = new HashSet<PsiMethod>();
    starts.forEach(start -> reach(start, reached));
    // What remains only leads into a cycle of calls, so start from its furthest member
    for (var method : new ArrayList<>(callers.keySet()).reversed()) {
      if (!reached.contains(method)) {
        starts.add(method);
        reach(method, reached);
      }
    }
    starts.sort(Comparator.comparing((PsiMethod m) -> !m.getContainingClass()
            .equals(goal.getContainingClass()))
        .thenComparing(m -> String.valueOf(m.getContainingClass().getQualifiedName()))
        .thenComparing(PsiMethod::getTextOffset));
    return starts;
  }

  private void reach(PsiMethod start, Set<PsiMethod> reached) {
    var pending = new ArrayDeque<>(List.of(start));
    while (!pending.isEmpty()) {
      var method = pending.pop();
      if (!reached.add(method)) continue;
      callers.forEach((callee, from) -> {
        if (from.contains(method)) pending.push(callee);
      });
    }
  }

  private Set<PsiMethod> callersOf(PsiMethod method) {
    ProgressManager.checkCanceled();
    var found = new LinkedHashSet<PsiMethod>();
    var declarations = new LinkedHashSet<PsiMethod>();
    addDeclarations(method, declarations);
    for (var declaration : declarations) {
      if (relevant.test(declaration) || isBeanService(method, declaration)) {
        for (var reference : MethodReferencesSearch.search(declaration, scope, true).findAll()) {
          var element = reference.getElement();
          if (declarations.contains(called(element))) addUsers(element, found, new HashSet<>());
        }
      } else if (declaration.equals(
          LambdaUtil.getFunctionalInterfaceMethod(declaration.getContainingClass()))) {
        // The library runs it, given an instance, so what matters is who made that
        for (var reference : ReferencesSearch.search(method.getContainingClass(), scope).findAll()) {
          if (reference.getElement().getParent() instanceof PsiNewExpression created) {
            addUsers(created, found, new HashSet<>());
          }
        }
      }
    }
    for (var publication : spring.publications(method)) {
      addUsers(publication, found, new HashSet<>());
    }
    found.remove(method);
    // Where a cycle of calls is started from depends on the order
    return found.stream().sorted(Analyzer.IN_SOURCE).collect(Collectors.toCollection(LinkedHashSet::new));
  }

  /** Whether a bean implements the method of a library's interface, through which it is called. */
  private boolean isBeanService(PsiMethod method, PsiMethod declaration) {
    return spring.isBean(method.getContainingClass())
        && !String.valueOf(declaration.getContainingClass().getQualifiedName()).startsWith("java.");
  }

  /** Collects a method and those that it overrides, any of which a call may name. */
  private static void addDeclarations(PsiMethod method, Set<PsiMethod> declarations) {
    if (!declarations.add(method) || method.isConstructor()) return;
    for (var overridden : method.findSuperMethods()) addDeclarations(overridden, declarations);
  }

  /**
   * Returns the method that a reference calls. The search also finds the calls that can only reach
   * another class's override, which this tells apart, and mentions in Javadoc, which call nothing.
   */
  private static PsiElement called(PsiElement element) {
    if (Kotlin.is(element)) return Kotlin.called(element);
    if (element instanceof PsiMethodReferenceExpression reference) return reference.resolve();
    if (element.getParent() instanceof PsiAnonymousClass type
        && type.getParent() instanceof PsiNewExpression created) return created.resolveMethod();
    return (element.getParent() instanceof PsiCall call) ? call.resolveMethod()
        : (element instanceof PsiEnumConstant constant) ? constant.resolveMethod() : null;
  }

  /** Adds the methods that evaluate an expression, or that use the field it is kept in. */
  private void addUsers(PsiElement expression, Set<PsiMethod> users, Set<PsiField> seen) {
    if (expression instanceof PsiFunctionalExpression || expression instanceof PsiNewExpression) {
      var field = fieldHolding(expression);
      if (field != null) {
        if (!seen.add(field)) return;
        int before = users.size();
        for (var reference : ReferencesSearch.search(field, scope).findAll()) {
          if (reference.getElement() instanceof PsiReferenceExpression use
              && !PsiUtil.isAccessedForWriting(use)) {
            addUsers(use, users, seen);
          }
        }
        if (users.size() > before) return;
      }
    }
    if (Kotlin.is(expression)) {
      var method = Kotlin.methodAround(expression);
      if (method != null && relevant.test(method)) users.add(method);
      return;
    }
    var around = PsiTreeUtil.getParentOfType(expression, PsiLambdaExpression.class,
        PsiMethod.class, PsiClass.class);
    if (around instanceof PsiLambdaExpression) {
      addUsers(around, users, seen);
    } else if (around instanceof PsiMethod method && relevant.test(method)) {
      users.add(method);
    }
  }

  private static PsiField fieldHolding(PsiElement expression) {
    var child = expression;
    var parent = child.getParent();
    while (parent instanceof PsiParenthesizedExpression || parent instanceof PsiTypeCastExpression
        || parent instanceof PsiConditionalExpression) {
      child = parent;
      parent = child.getParent();
    }
    if (parent instanceof PsiField field) return field;
    return (parent instanceof PsiAssignmentExpression assignment
        && assignment.getRExpression() == child
        && assignment.getLExpression() instanceof PsiReferenceExpression target
        && target.resolve() instanceof PsiField field) ? field : null;
  }
}

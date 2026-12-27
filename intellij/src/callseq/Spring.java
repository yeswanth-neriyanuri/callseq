package callseq;

import com.intellij.codeInsight.AnnotationUtil;
import com.intellij.codeInsight.MetaAnnotationUtil;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.GlobalSearchScopes;
import com.intellij.psi.search.searches.*;
import com.intellij.psi.util.*;
import java.beans.Introspector;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * What Spring does that the calls in the source do not show: which bean is injected, what the
 * proxy around a bean adds, and who hears an event. Finds nothing if the project has no Spring.
 */
final class Spring {
  private static final String ROOT = "org.springframework.";
  private static final List<String> TRANSACTIONAL = List.of(
      ROOT + "transaction.annotation.Transactional",
      "jakarta.transaction.Transactional", "javax.transaction.Transactional");
  private static final List<String> ASYNC = List.of(ROOT + "scheduling.annotation.Async",
      "jakarta.ejb.Asynchronous", "javax.ejb.Asynchronous");
  private static final List<String> CACHED = List.of(ROOT + "cache.annotation.Cacheable",
      ROOT + "cache.annotation.CachePut", ROOT + "cache.annotation.CacheEvict");
  private static final List<String> COMPONENT = List.of(ROOT + "stereotype.Component");
  private static final List<String> CONDITIONAL = List.of(ROOT + "context.annotation.Conditional");
  private static final String QUALIFIER = ROOT + "beans.factory.annotation.Qualifier";
  private static final String PRIMARY = ROOT + "context.annotation.Primary";
  private static final String BEAN = ROOT + "context.annotation.Bean";
  private static final String LISTENER = ROOT + "context.event.EventListener";
  private static final String AFTER_TRANSACTION =
      ROOT + "transaction.event.TransactionalEventListener";
  private static final Set<String> RESOURCE =
      Set.of("jakarta.annotation.Resource", "javax.annotation.Resource");
  private static final Set<String> INJECTED = Set.of(ROOT + "beans.factory.annotation.Autowired",
      "jakarta.inject.Inject", "javax.inject.Inject",
      "jakarta.annotation.Resource", "javax.annotation.Resource");

  /** A bean's class, or as much as its factory method tells of it, and what can select it. */
  private record Bean(PsiClass type, PsiModifierListOwner source, Set<String> names) {}

  /** The method of the bean that is injected, and what decided on it if there was a choice. */
  record Pick(PsiMethod method, String reason) {}

  /** An annotation in effect on a method, and whether it is on the method itself. */
  private record Advice(PsiAnnotation annotation, boolean onMethod) {}

  /** How a method runs with regard to transactions. */
  enum Transaction { UNCHANGED, REQUIRED, NEW, NONE }

  private final Project project;
  private final GlobalSearchScope scope;
  private final boolean used;
  private final Map<PsiClass, List<Bean>> beans = new HashMap<>();
  private final Map<PsiMethod, Map<List<String>, Optional<Advice>>> advised = new HashMap<>();
  private final Map<PsiClass, Boolean> beanClasses = new HashMap<>();
  /** The methods that make a bean, with the class of each. */
  private Map<PsiMethod, PsiClass> factories;
  private List<PsiMethod> listeners;
  private List<PsiMethodCallExpression> publications;

  Spring(Project project, boolean includeTests) {
    this.project = project;
    this.scope = includeTests ? GlobalSearchScope.projectScope(project)
        : GlobalSearchScopes.projectProductionScope(project);
    this.used = find(COMPONENT.get(0)) != null;
  }

  private PsiClass find(String name) {
    return JavaPsiFacade.getInstance(project).findClass(name, GlobalSearchScope.allScope(project));
  }

  // Injection

  /**
   * Finds which bean's method is called through an injected field or parameter, or null if that
   * is not certain. Assigned returns the values that are given to a field.
   */
  Pick pick(PsiExpression qualifier, PsiMethod method,
      Function<PsiVariable, List<PsiExpression>> assigned) {
    if (!used || !(PsiUtil.skipParenthesizedExprDown(qualifier) instanceof PsiReferenceExpression use)
        || !(use.resolve() instanceof PsiVariable variable)) return null;
    var point = injectionPoint(variable, assigned);
    var type = (point == null) ? null : PsiUtil.resolveClassInClassTypeOnly(point.getType());
    if (type == null) return null;

    var factory = JavaPsiFacade.getElementFactory(project);
    var candidates = beansOf(type).stream()
        .filter(b -> point.getType().isAssignableFrom(factory.createType(b.type()))).toList();
    var reason = "the only bean";
    var qualified = qualifierOf(point);
    if (qualified != null) {
      if (qualified.isEmpty()) return null; // a qualifier of the project's own making
      candidates = named(candidates, qualified);
      reason = "@Qualifier";
    }
    if (candidates.size() > 1) {
      // Which of them exist depends on how the application is run
      if (candidates.stream().anyMatch(Spring::isConditional)) return null;
      var primary = candidates.stream()
          .filter(b -> AnnotationUtil.isAnnotated(b.source(), PRIMARY, 0)).toList();
      var sameName = named(candidates, point.getName());
      boolean nameFirst = AnnotationUtil.isAnnotated(variable, RESOURCE, 0) && !sameName.isEmpty();
      boolean byName = nameFirst || primary.isEmpty();
      candidates = byName ? sameName : primary;
      reason = byName ? "same name" : "@Primary";
    }
    if (candidates.size() != 1) return null;
    var found = MethodSignatureUtil.findMethodBySuperMethod(candidates.get(0).type(), method, true);
    return (found == null || found.getBody() == null) ? null : new Pick(found, reason);
  }

  private static List<Bean> named(List<Bean> beans, String name) {
    return beans.stream().filter(b -> b.names().contains(name)).toList();
  }

  private static boolean isConditional(Bean bean) {
    return Stream.of(bean.source(), bean.type(), PsiTreeUtil.getParentOfType(bean.source(), PsiClass.class))
        .anyMatch(e -> e != null && MetaAnnotationUtil.isMetaAnnotated(e, CONDITIONAL));
  }

  /** The field or parameter that Spring fills in, or null if a variable gets its value elsewhere. */
  private PsiVariable injectionPoint(PsiVariable variable,
      Function<PsiVariable, List<PsiExpression>> assigned) {
    if (variable instanceof PsiParameter parameter) {
      return (parameter.getDeclarationScope() instanceof PsiMethod method
          && (AnnotationUtil.isAnnotated(method, INJECTED, 0)
              || AnnotationUtil.isAnnotated(method, BEAN, 0)
              || (method.isConstructor() && isBean(method.getContainingClass())))) ? parameter : null;
    }
    if (!(variable instanceof PsiField field)) return null;
    if (AnnotationUtil.isAnnotated(field, INJECTED, 0)) return field;
    if (!isBean(field.getContainingClass())) return null;
    var values = assigned.apply(field);
    if (values.isEmpty()) {
      // Lombok writes the constructor
      return field.hasModifierProperty(PsiModifier.FINAL) ? field : null;
    }
    return (values.size() == 1
        && PsiUtil.skipParenthesizedExprDown(values.get(0)) instanceof PsiReferenceExpression value
        && value.resolve() instanceof PsiParameter parameter)
        ? injectionPoint(parameter, assigned) : null;
  }

  /** The name that a bean must have, null if any will do, or empty if it is not known. */
  private static String qualifierOf(PsiVariable point) {
    var resource = AnnotationUtil.findAnnotation(point, RESOURCE);
    if (resource != null) return strings(resource, "name").stream().findFirst().orElse(null);
    var found = MetaAnnotationUtil.findMetaAnnotations(point, List.of(QUALIFIER)).findFirst();
    if (found.isEmpty()) return null;
    var plain = AnnotationUtil.findAnnotation(point, QUALIFIER);
    return (plain == null) ? "" : strings(plain, "value").stream().findFirst().orElse("");
  }

  boolean isBean(PsiClass type) {
    if (!used || type == null) return false;
    var known = beanClasses.get(type);
    if (known == null) {
      known = MetaAnnotationUtil.isMetaAnnotated(type, COMPONENT)
          || factories().containsValue(type);
      beanClasses.put(type, known);
    }
    return known;
  }

  private List<Bean> beansOf(PsiClass type) {
    var known = beans.get(type);
    if (known != null) return known;
    var found = new ArrayList<Bean>();
    Stream.concat(Stream.of(type), ClassInheritorsSearch.search(type, scope, true).findAll().stream())
        .filter(c -> !c.isInterface() && !c.hasModifierProperty(PsiModifier.ABSTRACT))
        .filter(c -> MetaAnnotationUtil.isMetaAnnotated(c, COMPONENT))
        .forEach(c -> found.add(new Bean(c, c, namesOf(c))));
    factories().forEach((factory, made) -> {
      if (InheritanceUtil.isInheritorOrSelf(made, type, true)) {
        found.add(new Bean(made, factory, namesOf(factory)));
      }
    });
    beans.put(type, found);
    return found;
  }

  /** The class that a factory method creates, or else the one that it declares. */
  private static PsiClass madeBy(PsiMethod factory) {
    var made = PsiUtil.findReturnStatements(factory);
    var value = (made.length == 1) ? PsiUtil.skipParenthesizedExprDown(made[0].getReturnValue()) : null;
    return PsiUtil.resolveClassInClassTypeOnly((value instanceof PsiNewExpression)
        ? value.getType() : factory.getReturnType());
  }

  private static Set<String> namesOf(PsiModifierListOwner source) {
    var names = new HashSet<String>();
    var annotation = (source instanceof PsiMethod) ? AnnotationUtil.findAnnotation(source, BEAN)
        : MetaAnnotationUtil.findMetaAnnotations(source, COMPONENT).findFirst().orElse(null);
    // The annotation that is written on the class has the name, not the one that it stands for
    if (source instanceof PsiClass type) {
      annotation = Arrays.stream(type.getAnnotations()).filter(a -> COMPONENT.contains(a.getQualifiedName())
          || (a.resolveAnnotationType() != null
              && MetaAnnotationUtil.isMetaAnnotated(a.resolveAnnotationType(), COMPONENT)))
          .findFirst().orElse(annotation);
    }
    if (annotation != null) {
      names.addAll(strings(annotation, "value"));
      names.addAll(strings(annotation, "name"));
    }
    if (names.isEmpty()) {
      var name = ((PsiNamedElement) source).getName();
      names.add((source instanceof PsiMethod) ? name : Introspector.decapitalize(name));
    }
    var qualifier = AnnotationUtil.findAnnotation(source, QUALIFIER);
    if (qualifier != null) names.addAll(strings(qualifier, "value"));
    return names;
  }

  private Map<PsiMethod, PsiClass> factories() {
    if (factories == null) {
      factories = new LinkedHashMap<>();
      for (var factory : annotated(BEAN)) {
        var made = madeBy(factory);
        if (made != null) factories.put(factory, made);
      }
    }
    return factories;
  }

  private List<PsiMethod> annotated(String annotation) {
    var type = used ? find(annotation) : null;
    return (type == null) ? List.of()
        : List.copyOf(AnnotatedElementsSearch.searchPsiMethods(type, scope).findAll());
  }

  /** The Spring Data interface that a call is made on, whose methods have no code, or null. */
  PsiClass repositoryOf(PsiElement site) {
    if (!used || !(site instanceof PsiMethodCallExpression call)) return null;
    var qualifier = call.getMethodExpression().getQualifierExpression();
    var type = (qualifier == null) ? null : PsiUtil.resolveClassInClassTypeOnly(qualifier.getType());
    return (type != null && isRepository(type) && scope.contains(PsiUtilCore.getVirtualFile(type)))
        ? type : null;
  }

  static boolean isRepository(PsiClass type) {
    return type.isInterface()
        && InheritanceUtil.isInheritor(type, ROOT + "data.repository.Repository");
  }

  // What a proxy adds. It is only in the way of calls that are made through a reference to a bean

  /**
   * Why annotations have no effect on a call, or null if they do. Declared is the method that the
   * site names, or null if it is run in some other way.
   */
  static String bypass(PsiMethod method, PsiMethod declared, PsiElement site) {
    if (method.hasModifierProperty(PsiModifier.PRIVATE)) return "private method";
    if (method.hasModifierProperty(PsiModifier.STATIC)) return "static method";
    if (declared == null) return null;
    PsiExpression qualifier;
    if (site instanceof PsiMethodCallExpression call) {
      qualifier = call.getMethodExpression().getQualifierExpression();
      if (qualifier == null) return "called on itself";
    } else if (site instanceof PsiMethodReferenceExpression reference) {
      qualifier = reference.getQualifierExpression();
    } else {
      return null;
    }
    qualifier = PsiUtil.skipParenthesizedExprDown(qualifier);
    if (qualifier instanceof PsiThisExpression || qualifier instanceof PsiSuperExpression) {
      return "called on itself";
    }
    return (qualifier instanceof PsiNewExpression) ? "not a bean" : null;
  }

  Transaction transaction(PsiMethod method) {
    var advice = advice(method, TRANSACTIONAL);
    return (advice == null) ? Transaction.UNCHANGED : switch (propagation(advice.annotation())) {
      case "REQUIRES_NEW" -> Transaction.NEW;
      case "NOT_SUPPORTED", "NEVER" -> Transaction.NONE;
      case "SUPPORTS", "MANDATORY" -> Transaction.UNCHANGED;
      default -> Transaction.REQUIRED;
    };
  }

  private static String propagation(PsiAnnotation annotation) {
    var name = String.valueOf(annotation.getQualifiedName()).startsWith(ROOT) ? "propagation" : "value";
    return constant(annotation, name);
  }

  boolean isAsync(PsiMethod method) {
    return advice(method, ASYNC) != null;
  }

  /** The annotations to show on a call, with a warning for those that a bypass disables. */
  List<String> marks(PsiMethod method, String bypass, boolean inTransaction) {
    if (!used || method.isConstructor()) return List.of();
    var marks = new ArrayList<String>();
    var transactional = advice(method, TRANSACTIONAL);
    if (transactional != null) {
      var text = "@Transactional";
      var propagation = propagation(transactional.annotation());
      if (!propagation.isEmpty() && !propagation.equals("REQUIRED")) text += " " + propagation;
      if ("true".equals(constant(transactional.annotation(), "readOnly"))) text += " read-only";
      // Without the proxy the caller's transaction, if any, goes on, which may be all it asks for
      boolean harmless = inTransaction && transaction(method) == Transaction.REQUIRED;
      mark(marks, text, transactional, harmless && bypass != null ? "" : bypass);
    }
    for (var names : List.of(ASYNC, CACHED)) {
      var advice = advice(method, names);
      if (advice != null) {
        var name = advice.annotation().getQualifiedName();
        mark(marks, "@" + name.substring(name.lastIndexOf('.') + 1), advice, bypass);
      }
    }
    return marks;
  }

  private static void mark(List<String> marks, String text, Advice advice, String bypass) {
    if (bypass == null) {
      marks.add(text);
    } else if (advice.onMethod() && !bypass.isEmpty()) {
      marks.add(text + " ignored: " + bypass);
    }
  }

  /** Looks on the method, then its class, then the same for the methods that it overrides. */
  private Advice advice(PsiMethod method, List<String> names) {
    if (!used || method.isConstructor() || method.getContainingClass() == null) return null;
    return advised.computeIfAbsent(method, m -> new HashMap<>())
        .computeIfAbsent(names, n -> Optional.ofNullable(findAdvice(method, n))).orElse(null);
  }

  private static Advice findAdvice(PsiMethod method, List<String> names) {
    var own = MetaAnnotationUtil.findMetaAnnotations(method, names).findFirst();
    if (own.isPresent()) return new Advice(own.get(), true);
    if (method.hasModifierProperty(PsiModifier.PRIVATE)
        || method.hasModifierProperty(PsiModifier.STATIC)) return null;
    var type = MetaAnnotationUtil.findMetaAnnotationsInHierarchy(method.getContainingClass(), names)
        .findFirst();
    if (type.isPresent()) return new Advice(type.get(), false);
    for (var overridden : method.findSuperMethods()) {
      var found = MetaAnnotationUtil.findMetaAnnotations(overridden, names).findFirst();
      if (found.isPresent()) return new Advice(found.get(), true);
    }
    return null;
  }

  /** Whether a library method runs the function given to it in a transaction. */
  static boolean runsInTransaction(PsiMethod method) {
    return method.getName().startsWith("execute") && InheritanceUtil.isInheritor(
        method.getContainingClass(), ROOT + "transaction.support.TransactionOperations");
  }

  // Events

  boolean publishes(PsiMethod method) {
    return used && method.getName().equals("publishEvent") && InheritanceUtil.isInheritor(
        method.getContainingClass(), ROOT + "context.ApplicationEventPublisher");
  }

  /** The methods that hear an event, in the order that they are run. */
  List<PsiMethod> listeners(PsiExpression event) {
    return listeners().stream().filter(m -> hears(m, event.getType()))
        .sorted(Comparator.comparingInt(Spring::order)).toList();
  }

  /** The calls that publish an event which a method hears. */
  List<PsiMethodCallExpression> publications(PsiMethod listener) {
    if (!listeners().contains(listener)) return List.of();
    if (publications == null) {
      publications = new ArrayList<>();
      var publisher = find(ROOT + "context.ApplicationEventPublisher");
      for (var method : publisher.findMethodsByName("publishEvent", false)) {
        for (var reference : MethodReferencesSearch.search(method, scope, true).findAll()) {
          if (reference.getElement().getParent() instanceof PsiMethodCallExpression call
              && !publications.contains(call)) publications.add(call);
        }
      }
    }
    return publications.stream().filter(call -> !call.getArgumentList().isEmpty()
        && hears(listener, call.getArgumentList().getExpressions()[0].getType())).toList();
  }

  private List<PsiMethod> listeners() {
    if (listeners == null) {
      var found = new LinkedHashSet<PsiMethod>();
      found.addAll(annotated(LISTENER));
      found.addAll(annotated(AFTER_TRANSACTION));
      var type = used ? find(ROOT + "context.ApplicationListener") : null;
      if (type != null) {
        for (var listener : beansOf(type)) {
          found.addAll(List.of(listener.type().findMethodsByName("onApplicationEvent", false)));
        }
      }
      found.removeIf(m -> m.getBody() == null || m.hasModifierProperty(PsiModifier.STATIC)
          || !m.getContainingFile().isPhysical());
      // Those that wait for the transaction run after the others
      listeners = found.stream().sorted(Comparator.comparing((PsiMethod m) -> phase(m) != null)
          .thenComparing(Analyzer.IN_SOURCE)).toList();
    }
    return listeners;
  }

  private static boolean hears(PsiMethod listener, PsiType event) {
    if (event == null) return false;
    var type = TypeConversionUtil.erasure(event);
    var annotation = AnnotationUtil.findAnnotation(listener, LISTENER, AFTER_TRANSACTION);
    var classes = (annotation == null) ? List.<PsiType>of()
        : Stream.of("value", "classes").flatMap(name -> values(annotation, name).stream())
            .filter(PsiClassObjectAccessExpression.class::isInstance)
            .map(v -> ((PsiClassObjectAccessExpression) v).getOperand().getType()).toList();
    if (classes.isEmpty()) {
      var parameter = listener.getParameterList().getParameter(0);
      classes = (parameter == null) ? List.of() : List.of(parameter.getType());
    }
    return classes.stream().anyMatch(c -> TypeConversionUtil.erasure(c).isAssignableFrom(type));
  }

  private static int order(PsiMethod listener) {
    for (var element : List.of(listener, listener.getContainingClass())) {
      var annotation = AnnotationUtil.findAnnotation(element, ROOT + "core.annotation.Order");
      if (annotation != null && evaluate(annotation.findAttributeValue("value")) instanceof Integer i) {
        return i;
      }
    }
    return Integer.MAX_VALUE;
  }

  /** When a listener runs with regard to the publisher's transaction, or null if within it. */
  static String phase(PsiMethod listener) {
    var annotation = AnnotationUtil.findAnnotation(listener, AFTER_TRANSACTION);
    if (annotation == null) return null;
    var phase = constant(annotation, "phase");
    return (phase.isEmpty() ? "after commit" : phase.toLowerCase(Locale.ROOT).replace('_', ' '));
  }

  // What starts a method from outside

  /** The request that a method handles, or the annotation that has something else run it, or null. */
  String trigger(PsiMethod method) {
    if (!used) return null;
    for (var annotation : method.getAnnotations()) {
      var name = String.valueOf(annotation.getQualifiedName());
      var last = name.substring(name.lastIndexOf('.') + 1);
      if (name.startsWith(ROOT + "web.bind.annotation.") && last.endsWith("Mapping")) {
        var verb = last.equals("RequestMapping") ? constant(annotation, "method")
            : last.replace("Mapping", "").toUpperCase(Locale.ROOT);
        var type = AnnotationUtil.findAnnotation(method.getContainingClass(),
            ROOT + "web.bind.annotation.RequestMapping");
        var path = ((type == null) ? "" : path(type)) + path(annotation);
        return (verb + " " + (path.isEmpty() ? "/" : path)).strip();
      }
      if (name.startsWith(ROOT) && (last.endsWith("Listener") || last.equals("Scheduled"))) {
        return "@" + last;
      }
    }
    return null;
  }

  private static String path(PsiAnnotation annotation) {
    var paths = Stream.of("value", "path").flatMap(n -> strings(annotation, n).stream()).toList();
    if (paths.isEmpty() || paths.get(0).isEmpty()) return "";
    return paths.get(0).startsWith("/") ? paths.get(0) : "/" + paths.get(0);
  }

  // Annotation attributes

  private static List<PsiAnnotationMemberValue> values(PsiAnnotation annotation, String name) {
    var value = annotation.findDeclaredAttributeValue(name);
    return (value == null) ? List.of() : AnnotationUtil.arrayAttributeValues(value);
  }

  private static List<String> strings(PsiAnnotation annotation, String name) {
    return values(annotation, name).stream().map(Spring::evaluate)
        .filter(String.class::isInstance).map(String.class::cast).filter(s -> !s.isEmpty()).toList();
  }

  private static Object evaluate(PsiAnnotationMemberValue value) {
    return (value instanceof PsiExpression expression)
        ? JavaPsiFacade.getInstance(value.getProject()).getConstantEvaluationHelper()
            .computeConstantExpression(expression) : null;
  }

  /** The name of the constant that an attribute is set to, or an empty string. */
  private static String constant(PsiAnnotation annotation, String name) {
    return values(annotation, name).stream().findFirst()
        .map(v -> v.getText().substring(v.getText().lastIndexOf('.') + 1)).orElse("");
  }
}

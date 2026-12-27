import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.*;
import javax.lang.model.element.*;
import javax.lang.model.type.*;
import javax.lang.model.util.*;
import javax.tools.*;

/**
 * Draws a sequence diagram of everything a Java method calls, by reading the source with javac.
 *
 * <pre>
 * java CallSeq.java --src DIR[:DIR...] [--cp JARS] [--depth N] [--impl Class,Class]
 *                   [--exclude REGEX] [--out FILE.html] Class.method
 * </pre>
 *
 * Only calls into the given source are drawn. Trivial getters are hidden. An abstract call is
 * followed when it has one implementation, or when --impl names the class to assume.
 */
public class CallSeq {
  static final int MAX_LABEL = 70;

  final Map<TypeElement, TypeElement> sourceTypes = new LinkedHashMap<>();
  final Map<String, String> participants = new LinkedHashMap<>();
  final Map<ExecutableElement, Integer> expanded = new HashMap<>();
  final Deque<ExecutableElement> stack = new ArrayDeque<>();
  final Set<String> unresolved = new TreeSet<>();
  final Set<String> undecided = new TreeSet<>();
  List<String> out = new ArrayList<>();
  int arrows;

  Trees trees;
  Elements elements;
  Types types;
  int maxDepth = 5;
  Set<String> impls = Set.of();
  Predicate<String> excluded = name -> false;

  public static void main(String[] args) throws Exception {
    new CallSeq().run(args);
  }

  void run(String[] args) throws Exception {
    String src = null, cp = "", entry = null;
    Path output = null;
    for (int i = 0; i < args.length; i++) {
      if (args[i].startsWith("--") && i + 1 == args.length) fail(args[i] + " needs a value");
      switch (args[i]) {
        case "--src" -> src = args[++i];
        case "--cp" -> cp = args[++i];
        case "--depth" -> maxDepth = Integer.parseInt(args[++i]);
        case "--impl" -> impls = Set.of(args[++i].split(","));
        case "--exclude" -> excluded = Pattern.compile(args[++i]).asPredicate();
        case "--out" -> output = Path.of(args[++i]);
        default -> {
          if (args[i].startsWith("--") || entry != null) fail("Unexpected argument " + args[i]);
          entry = args[i];
        }
      }
    }
    if (src == null || entry == null) {
      fail("Usage: java CallSeq.java --src DIR[:DIR...] [--cp JARS] [--depth N] "
          + "[--impl Class,Class] [--exclude REGEX] [--out FILE.html] Class.method");
    }

    analyze(src, cp);
    var known = sourceTypes.keySet().stream().map(t -> t.getSimpleName().toString())
        .collect(Collectors.toSet());
    for (var impl : impls) {
      if (!known.contains(impl)) fail("--impl class not found in the source: " + impl);
    }

    var start = findEntry(entry);
    int caller = participant("Caller");
    call("p" + caller, start, 0, false);

    var diagram = new StringBuilder("sequenceDiagram\n  autonumber\n");
    participants.forEach((name, id) ->
        diagram.append("  participant ").append(id).append(" as ").append(escape(name)).append('\n'));
    out.forEach(line -> diagram.append("  ").append(line).append('\n'));

    if (output == null) output = Path.of(entry.replaceAll("\\W+", "-") + ".html");
    Files.writeString(output, html(signature(start), diagram.toString()));
    System.out.printf("%d calls across %d classes, depth %d -> %s%n",
        arrows, participants.size() - 1, maxDepth, output.toAbsolutePath());
    report("Not followed, several implementations (choose with --impl)", undecided);
    report("Could not resolve (missing from --src or --cp?)", unresolved);
  }

  void analyze(String src, String cp) throws Exception {
    var files = new ArrayList<Path>();
    for (var root : src.split(java.io.File.pathSeparator)) {
      try (var walk = Files.walk(Path.of(root))) {
        walk.filter(p -> p.toString().endsWith(".java"))
            .filter(p -> !p.endsWith("module-info.java")).forEach(files::add);
      }
    }
    if (files.isEmpty()) fail("No Java files in " + src);
    var compiler = ToolProvider.getSystemJavaCompiler();
    var manager = compiler.getStandardFileManager(null, null, null);
    // Errors are tolerated; calls that they leave unresolved are reported at the end
    var task = (JavacTask) compiler.getTask(null, manager, d -> {},
        List.of("-proc:none", "-Xlint:none", "--should-stop=ifError=FLOW", "-classpath", cp),
        null, manager.getJavaFileObjectsFromPaths(files));
    var units = task.parse();
    task.analyze();
    trees = Trees.instance(task);
    elements = task.getElements();
    types = task.getTypes();
    for (var unit : units) {
      new TreePathScanner<Void, Void>() {
        @Override public Void visitClass(ClassTree tree, Void unused) {
          if (trees.getElement(getCurrentPath()) instanceof TypeElement type) {
            sourceTypes.put(type, type);
          }
          return super.visitClass(tree, null);
        }
      }.scan(unit, null);
    }
  }

  ExecutableElement findEntry(String entry) {
    var wanted = entry.replace(" ", "");
    var matches = sourceTypes.keySet().stream()
        .flatMap(t -> ElementFilter.methodsIn(t.getEnclosedElements()).stream())
        .filter(m -> bodyOf(m) != null)
        .filter(m -> signature(m).equals(wanted)
            || (className(m) + "." + m.getSimpleName()).equals(wanted))
        .toList();
    if (matches.isEmpty()) fail("No method with a body matches " + entry);
    if (matches.size() > 1) {
      fail("Several methods match, pick one (in quotes):\n  "
          + matches.stream().map(this::signature).collect(Collectors.joining("\n  ")));
    }
    return matches.get(0);
  }

  /** Draws the arrow for a call and, depth permitting, the calls that its body makes. */
  void call(String from, ExecutableElement declared, int depth, boolean async) {
    var method = resolve(declared);
    if (depth > 0 && isHidden(method)) return;

    var to = "p" + participant(className(method));
    var body = bodyOf(method);
    var label = (method.getKind() == ElementKind.CONSTRUCTOR)
        ? "new " + className(method)
        : method.getSimpleName().toString();
    int remaining = maxDepth - depth - 1;

    String suffix = "";
    boolean expand = false;
    if (body == null) {
      int count = implementations(method).size();
      suffix = " [" + count + " implementations]";
      if (count > 0) undecided.add(signature(method) + ": " + count);
    } else if (stack.contains(method)) {
      suffix = " [recursive]";
    } else if (expanded.getOrDefault(method, -1) >= remaining) {
      suffix = drawBody(method, body, to, depth, true).isEmpty() ? "" : " [shown above]";
    } else if (remaining <= 0) {
      suffix = drawBody(method, body, to, depth, true).isEmpty() ? "" : " [more, raise --depth]";
    } else {
      expand = true;
    }

    arrows++;
    out.add(from + (async ? "-)" : "->>") + to + ": " + escape(label + "()" + suffix));
    if (expand) {
      expanded.put(method, remaining);
      var lines = drawBody(method, body, to, depth, false);
      if (!lines.isEmpty()) {
        out.add("activate " + to);
        out.addAll(lines);
        out.add("deactivate " + to);
      }
    }
  }

  /** Returns the diagram lines of a body; a probe only finds out whether there are any. */
  List<String> drawBody(ExecutableElement method, TreePath body, String self, int depth,
      boolean probe) {
    stack.push(method);
    try {
      var scanner = new BodyScanner(self, depth, probe);
      return scanner.capture(() -> scanner.scan(body, null));
    } finally {
      stack.pop();
    }
  }

  class BodyScanner extends TreePathScanner<Void, Void> {
    final String self;
    final int depth;
    final boolean probe;

    BodyScanner(String self, int depth, boolean probe) {
      this.self = self;
      this.depth = depth;
      this.probe = probe;
    }

    void emit(ExecutableElement method, boolean async) {
      if (!probe) {
        call(self, method, depth + 1, async);
      } else if (!isHidden(resolve(method))) {
        out.add("call");
      }
    }

    List<String> capture(Runnable action) {
      var saved = out;
      out = new ArrayList<>();
      try {
        action.run();
        return out;
      } finally {
        out = saved;
      }
    }

    void fragment(String kind, String label, Runnable action) {
      var lines = capture(action);
      if (lines.isEmpty()) return;
      out.add(kind + " " + escape(label));
      out.addAll(lines);
      out.add("end");
    }

    @Override public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
      scan(tree.getMethodSelect(), null);
      invoke(tree, tree.getArguments());
      return null;
    }

    @Override public Void visitNewClass(NewClassTree tree, Void unused) {
      // An anonymous class's body runs later, if at all, so it is not entered
      scan(tree.getEnclosingExpression(), null);
      invoke(tree, tree.getArguments());
      return null;
    }

    void invoke(Tree tree, List<? extends ExpressionTree> arguments) {
      arguments.stream().filter(a -> !isCallback(a)).forEach(a -> scan(a, null));
      var element = trees.getElement(getCurrentPath());
      if (element instanceof ExecutableElement method && method.asType().getKind() != TypeKind.ERROR) {
        if (isSource(method)) {
          emit(method, false);
        } else {
          arguments.forEach(a -> handOff(a));
        }
      } else if (!probe) {
        unresolved.add(shorten(tree.toString()));
      }
      arguments.stream().filter(this::isCallback).forEach(a -> scan(a, null));
    }

    /** Follows a task given to the library, such as executor.execute(task), into its run(). */
    void handOff(ExpressionTree argument) {
      var type = trees.getTypeMirror(new TreePath(getCurrentPath(), argument));
      if (!(type instanceof DeclaredType declared)
          || !(declared.asElement() instanceof TypeElement element)
          || !sourceTypes.containsKey(element)) return;
      for (var name : List.of("java.lang.Runnable", "java.util.concurrent.Callable")) {
        var task = elements.getTypeElement(name);
        if (types.isSubtype(types.erasure(type), types.erasure(task.asType()))) {
          var method = findIn(element, ElementFilter.methodsIn(task.getEnclosedElements()).get(0));
          if (method != null && isSource(method)) emit(method, true);
          return;
        }
      }
    }

    boolean isCallback(ExpressionTree tree) {
      return tree instanceof LambdaExpressionTree || tree instanceof MemberReferenceTree;
    }

    @Override public Void visitLambdaExpression(LambdaExpressionTree tree, Void unused) {
      fragment("opt", "when the lambda is run", () -> scan(tree.getBody(), null));
      return null;
    }

    @Override public Void visitMemberReference(MemberReferenceTree tree, Void unused) {
      scan(tree.getQualifierExpression(), null);
      if (trees.getElement(getCurrentPath()) instanceof ExecutableElement method
          && isSource(method)) {
        fragment("opt", "when the method reference is run", () -> emit(method, false));
      }
      return null;
    }

    @Override public Void visitClass(ClassTree tree, Void unused) {
      return null;
    }

    @Override public Void visitIf(IfTree tree, Void unused) {
      scan(tree.getCondition(), null);
      var condition = text(tree.getCondition());
      var then = capture(() -> scan(tree.getThenStatement(), null));
      var otherwise = capture(() -> scan(tree.getElseStatement(), null));
      if (then.isEmpty()) {
        fragment("opt", "not (" + condition + ")", () -> out.addAll(otherwise));
      } else {
        fragment(otherwise.isEmpty() ? "opt" : "alt", condition, () -> {
          out.addAll(then);
          if (!otherwise.isEmpty()) {
            out.add("else");
            out.addAll(otherwise);
          }
        });
      }
      return null;
    }

    @Override public Void visitConditionalExpression(ConditionalExpressionTree tree, Void unused) {
      scan(tree.getCondition(), null);
      var condition = text(tree.getCondition());
      fragment("opt", condition, () -> scan(tree.getTrueExpression(), null));
      fragment("opt", "not (" + condition + ")", () -> scan(tree.getFalseExpression(), null));
      return null;
    }

    @Override public Void visitCase(CaseTree tree, Void unused) {
      var label = tree.getLabels().stream().map(Object::toString).collect(Collectors.joining(", "));
      fragment("opt", "case " + label, () -> super.visitCase(tree, null));
      return null;
    }

    @Override public Void visitCatch(CatchTree tree, Void unused) {
      fragment("opt", "catch " + tree.getParameter().getType(), () -> scan(tree.getBlock(), null));
      return null;
    }

    @Override public Void visitWhileLoop(WhileLoopTree tree, Void unused) {
      fragment("loop", text(tree.getCondition()), () -> super.visitWhileLoop(tree, null));
      return null;
    }

    @Override public Void visitDoWhileLoop(DoWhileLoopTree tree, Void unused) {
      fragment("loop", text(tree.getCondition()), () -> super.visitDoWhileLoop(tree, null));
      return null;
    }

    @Override public Void visitForLoop(ForLoopTree tree, Void unused) {
      scan(tree.getInitializer(), null);
      var condition = (tree.getCondition() == null) ? "forever" : text(tree.getCondition());
      fragment("loop", condition, () -> {
        scan(tree.getCondition(), null);
        scan(tree.getStatement(), null);
        scan(tree.getUpdate(), null);
      });
      return null;
    }

    @Override public Void visitEnhancedForLoop(EnhancedForLoopTree tree, Void unused) {
      scan(tree.getExpression(), null);
      fragment("loop", "each " + tree.getVariable().getName() + " in " + text(tree.getExpression()),
          () -> scan(tree.getStatement(), null));
      return null;
    }
  }

  /** Picks the method body that a call reaches: the --impl class's, or an only implementation. */
  ExecutableElement resolve(ExecutableElement method) {
    if (method.getKind() == ElementKind.CONSTRUCTOR
        || method.getModifiers().contains(Modifier.STATIC)) return method;
    for (var type : sourceTypes.keySet()) {
      if (impls.contains(type.getSimpleName().toString()) && isSubtype(type, method)) {
        var found = findIn(type, method);
        if (found != null && bodyOf(found) != null) return found;
      }
    }
    if (bodyOf(method) == null) {
      var candidates = implementations(method);
      if (candidates.size() == 1) return candidates.get(0);
    }
    return method;
  }

  /** Finds the method that an instance of the type would run, looking up its superclasses. */
  ExecutableElement findIn(TypeElement type, ExecutableElement method) {
    for (var t = type; t != null; t = (TypeElement) types.asElement(t.getSuperclass())) {
      for (var candidate : ElementFilter.methodsIn(t.getEnclosedElements())) {
        if (candidate.equals(method) || elements.overrides(candidate, method, type)) {
          return candidate;
        }
      }
    }
    return null;
  }

  List<ExecutableElement> implementations(ExecutableElement method) {
    return sourceTypes.keySet().stream()
        .filter(type -> isSubtype(type, method))
        .flatMap(type -> ElementFilter.methodsIn(type.getEnclosedElements()).stream()
            .filter(m -> bodyOf(m) != null && elements.overrides(m, method, type)))
        .toList();
  }

  boolean isSubtype(TypeElement type, ExecutableElement method) {
    return types.isSubtype(types.erasure(type.asType()),
        types.erasure(method.getEnclosingElement().asType()));
  }

  boolean isSource(ExecutableElement method) {
    return sourceTypes.containsKey(method.getEnclosingElement());
  }

  boolean isHidden(ExecutableElement method) {
    if (excluded.test(className(method) + "." + method.getSimpleName())) return true;
    if (bodyOf(method) != null) return isTrivial(method);
    if (method.getKind() == ElementKind.CONSTRUCTOR || !method.getModifiers().contains(Modifier.ABSTRACT)) {
      return true; // implicit constructors and record accessors, or native
    }
    var candidates = implementations(method);
    return !candidates.isEmpty() && candidates.stream().allMatch(this::isTrivial);
  }

  /** A body of at most one statement that calls nothing: getters, setters, constants, no-ops. */
  boolean isTrivial(ExecutableElement method) {
    var block = (BlockTree) bodyOf(method).getLeaf();
    var calls = new boolean[1];
    new TreeScanner<Void, Void>() {
      @Override public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
        calls[0] |= !tree.getMethodSelect().toString().equals("super");
        return super.visitMethodInvocation(tree, null);
      }
      @Override public Void visitNewClass(NewClassTree tree, Void unused) {
        calls[0] = true;
        return null;
      }
    }.scan(block, null);
    long statements = block.getStatements().stream()
        .filter(s -> !s.toString().startsWith("super(")).count();
    return !calls[0] && statements <= 1;
  }

  TreePath bodyOf(ExecutableElement method) {
    var path = trees.getPath(method);
    return (path != null && path.getLeaf() instanceof MethodTree tree && tree.getBody() != null)
        ? new TreePath(path, tree.getBody())
        : null;
  }

  int participant(String name) {
    participants.putIfAbsent(name, "p" + participants.size());
    return Integer.parseInt(participants.get(name).substring(1));
  }

  String className(ExecutableElement method) {
    var type = method.getEnclosingElement();
    return type.getSimpleName().isEmpty() ? "anonymous class" : type.getSimpleName().toString();
  }

  String signature(ExecutableElement method) {
    return className(method) + "." + method.getSimpleName() + method.getParameters().stream()
        .map(p -> types.erasure(p.asType()).toString().replaceAll("@\\S+ |[\\w.]+\\.", ""))
        .collect(Collectors.joining(",", "(", ")"));
  }

  static String text(ExpressionTree tree) {
    var text = shorten(tree.toString());
    return (tree instanceof ParenthesizedTree && text.endsWith(")"))
        ? text.substring(1, text.length() - 1) : text;
  }

  static String shorten(String text) {
    var line = text.replaceAll("\\s+", " ").strip();
    return line.length() <= MAX_LABEL ? line : line.substring(0, MAX_LABEL) + "…";
  }

  /** Replaces the characters that Mermaid gives a meaning to with its entity codes. */
  static String escape(String text) {
    return text.replace("#", "#35;").replaceAll("(?<!#35);", "#59;")
        .replace("<", "#lt;").replace(">", "#gt;");
  }

  static void report(String title, Set<String> items) {
    if (items.isEmpty()) return;
    System.out.println(title + ":");
    items.forEach(item -> System.out.println("  " + item));
  }

  static void fail(String message) {
    System.err.println(message);
    System.exit(1);
  }

  static String html(String title, String diagram) {
    return """
        <!DOCTYPE html>
        <html lang="en">
        <meta charset="utf-8">
        <title>%s</title>
        <style>
          body { font: 14px system-ui; margin: 16px; background: white; color: #222 }
          pre { margin: 0 }
        </style>
        <h1 style="font-size: 18px">%s</h1>
        <pre class="mermaid">
        %s</pre>
        <script type="module">
          import mermaid from 'https://cdn.jsdelivr.net/npm/mermaid@11/dist/mermaid.esm.min.mjs';
          mermaid.initialize({ maxTextSize: 5000000, sequence: { useMaxWidth: false } });
          await mermaid.run();
        </script>
        </html>
        """.formatted(title, title, diagram.replace("&", "&amp;"));
  }
}

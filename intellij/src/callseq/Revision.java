package callseq;

import com.intellij.lang.java.JavaLanguage;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.psi.*;
import com.intellij.psi.impl.source.PsiFileImpl;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.*;
import com.intellij.testFramework.LightVirtualFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * The code as it was at a branch, tag or commit. Only the Java files that differ are read from git,
 * without a checkout, and the rest is the project's.
 */
final class Revision {
  final String name;
  private final Project project;
  private final Path root;
  /** The state of each file that differs, by its path in the repository: added, deleted or modified. */
  private final Map<String, Character> changes;
  /** Keeps the files in memory, which the elements of the diagram are in. */
  private final Map<String, Optional<PsiJavaFile>> files = new ConcurrentHashMap<>();

  private final Map<PsiFile, List<PsiClass>> classes = new ConcurrentHashMap<>();
  private final Map<String, Set<String>> mentions = new ConcurrentHashMap<>();
  private final Map<PsiMethod, Optional<PsiMethod>> methods = new ConcurrentHashMap<>();

  private Revision(Project project, Path root, String name, Map<String, Character> changes) {
    this.project = project;
    this.root = root;
    this.name = name;
    this.changes = changes;
  }

  /** Runs git, so not to be used while holding a lock on the code. */
  static Revision load(Project project, Path directory, String name) throws IOException {
    var root = Path.of(git(directory, "rev-parse", "--show-toplevel").strip());
    git(root, "rev-parse", "--verify", "--quiet", "--end-of-options", name + "^{commit}");
    var changes = new TreeMap<String, Character>();
    var found = git(root, "diff", "--name-status", "--no-renames", "--no-ext-diff", "-z",
        "--end-of-options", name, "--").split("\0");
    for (int i = 0; i + 1 < found.length; i += 2) changes.put(found[i + 1], found[i].charAt(0));
    for (var file : git(root, "ls-files", "--others", "--exclude-standard", "-z").split("\0")) {
      if (!file.isEmpty()) changes.put(file, 'A');
    }
    var documents = FileDocumentManager.getInstance();
    for (var document : documents.getUnsavedDocuments()) {
      var file = documents.getFile(document);
      var path = (file == null || !file.isInLocalFileSystem()) ? null : file.toNioPath();
      if (path != null && path.startsWith(root)) changes.putIfAbsent(relative(root, path), 'M');
    }
    return new Revision(project, root, name, changes);
  }

  /** The names of the branches and tags, the latest first. */
  static List<String> names(Path directory) throws IOException {
    return git(directory, "for-each-ref", "--sort=-committerdate", "--format=%(refname:short)",
        "refs/heads", "refs/remotes", "refs/tags").lines().toList();
  }

  private static String git(Path directory, String... arguments) throws IOException {
    var command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(arguments));
    var builder = new ProcessBuilder(command).directory(directory.toFile());
    builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
    var process = builder.start();
    process.getOutputStream().close();
    var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    var error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).strip();
    try {
      if (process.waitFor() != 0) {
        throw new IOException(error.isEmpty() ? "git does not know that name" : error);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException(e);
    }
    return output;
  }

  private static String relative(Path root, Path file) {
    return root.relativize(file).toString().replace('\\', '/');
  }

  boolean hasKotlinChanges() {
    return changes.keySet().stream().anyMatch(f -> f.endsWith(".kt"));
  }

  private boolean isOld(PsiElement element) {
    return element.getContainingFile() != null && element.getContainingFile().getUserData(OLD) != null;
  }

  /** The method as it was, or null if there was none. One that is already from then is itself. */
  PsiMethod of(PsiMethod method) {
    if (method.getContainingClass() == null || isOld(method)) return method;
    return methods.computeIfAbsent(method, m -> Optional.ofNullable(find(m))).orElse(null);
  }

  private PsiMethod find(PsiMethod method) {
    if (!differs(method)) return method;
    var type = then(method.getContainingClass());
    return (type == null) ? null : find(type, method);
  }

  private boolean differs(PsiElement element) {
    var path = pathOf(element);
    return path != null && path.endsWith(".java") && changes.containsKey(path);
  }

  private String pathOf(PsiElement element) {
    var file = PsiUtilCore.getVirtualFile(element);
    if (file == null || !file.isInLocalFileSystem()) return null;
    try {
      var path = file.toNioPath().toRealPath();
      return path.startsWith(root) ? relative(root, path) : null;
    } catch (IOException e) {
      return null;
    }
  }

  private static PsiMethod find(PsiClass type, PsiMethod method) {
    var named = type.findMethodsByName(method.getName(), false);
    for (var candidate : named) {
      if (types(candidate).equals(types(method))) return candidate;
    }
    return (named.length == 1) ? named[0] : null;
  }

  private static List<String> types(PsiMethod method) {
    return Arrays.stream(method.getParameterList().getParameters())
        .map(p -> p.getType().getPresentableText()).toList();
  }

  /** The class as it was, or null if there was none. */
  private PsiClass then(PsiClass type) {
    if (type.getQualifiedName() != null) return named(type.getQualifiedName(), pathOf(type));
    // One without a name is taken to be the one in the same place among its like
    var old = file(pathOf(type));
    if (old == null) return null;
    int index = alike(type.getContainingFile(), type).indexOf(type);
    var candidates = alike(old, type);
    return index < candidates.size() ? candidates.get(index) : null;
  }

  private List<PsiClass> classes(PsiFile file) {
    return (file == null) ? List.of() : classes.computeIfAbsent(file,
        f -> List.copyOf(PsiTreeUtil.findChildrenOfType(f, PsiClass.class)));
  }

  private List<PsiClass> alike(PsiFile file, PsiClass type) {
    return classes(file).stream()
        .filter(c -> c.getQualifiedName() == null
            && Objects.equals(Analyzer.nameOf(c), Analyzer.nameOf(type))).toList();
  }

  /** The class by its full name, which is in the file with the path or in one that is gone since. */
  private PsiClass named(String qualified, String path) {
    var own = in(file(path), qualified);
    if (own != null) return own;
    return gone().filter(f -> {
      var top = f.substring(f.lastIndexOf('/') + 1).replace(".java", "");
      return ("." + qualified + ".").contains("." + top + ".");
    }).map(f -> in(file(f), qualified)).filter(Objects::nonNull).findFirst().orElse(null);
  }

  private PsiClass in(PsiJavaFile file, String qualified) {
    return classes(file).stream()
        .filter(c -> qualified.equals(c.getQualifiedName())).findFirst().orElse(null);
  }

  private Stream<String> gone() {
    return changes.entrySet().stream()
        .filter(e -> e.getValue() == 'D' && e.getKey().endsWith(".java")).map(Map.Entry::getKey);
  }

  private PsiJavaFile file(String path) {
    if (path == null || !changes.containsKey(path) || changes.get(path) == 'A') return null;
    return files.computeIfAbsent(path, p -> Optional.ofNullable(read(p))).orElse(null);
  }

  private PsiJavaFile read(String path) {
    String text;
    try {
      text = StringUtil.convertLineSeparators(git(root, "show", name + ":" + path));
    } catch (IOException e) {
      return null; // not there then, as an unsaved file that git does not know
    }
    var file = PsiFileFactory.getInstance(project).createFileFromText(
        path.substring(path.lastIndexOf('/') + 1), JavaLanguage.INSTANCE, text, false, false);
    if (file.getViewProvider().getVirtualFile() instanceof LightVirtualFile light) light.setWritable(false);
    // What it refers to is looked for from where the file is, or else in the whole project
    var virtual = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByNioFile(root.resolve(path));
    var now = (virtual == null) ? null : PsiManager.getInstance(project).findFile(virtual);
    file.putUserData(OLD, true);
    if (now != null) {
      ((PsiFileImpl) file).setOriginalFile(now);
    } else {
      file.putUserData(GONE, true);
    }
    return (file instanceof PsiJavaFile java) ? java : null;
  }

  private static final com.intellij.openapi.util.Key<Boolean> OLD =
      com.intellij.openapi.util.Key.create("callseq.old");
  private static final com.intellij.openapi.util.Key<Boolean> GONE =
      com.intellij.openapi.util.Key.create("callseq.gone");

  /** Whether the file of an element no longer exists, so that the project does not know it. */
  static boolean isGone(PsiElement element) {
    return element.getContainingFile() != null
        && element.getContainingFile().getUserData(GONE) != null;
  }

  /** The method as it is now, or itself if there is none, for searches that only know those. */
  PsiMethod now(PsiMethod method) {
    var type = method.getContainingClass();
    if (type == null || type.getQualifiedName() == null || !isOld(method)) return method;
    var found = JavaPsiFacade.getInstance(project)
        .findClass(type.getQualifiedName(), GlobalSearchScope.allScope(project));
    var current = (found == null) ? null : find(found, method);
    return (current == null) ? method : current;
  }

  /**
   * The implementations of a method in files that are gone since.
   * ponytail: only those that name its class, so not one that inherits from another that is gone.
   */
  List<PsiMethod> goneImplementations(PsiMethod declared) {
    var type = declared.getContainingClass();
    if (type == null || type.getName() == null) return List.of();
    var naming = naming(type.getName());
    return gone().filter(naming::contains).map(this::file).filter(Objects::nonNull)
        .flatMap(f -> classes(f).stream())
        .filter(c -> InheritanceUtil.isInheritorOrSelf(c, declared.getContainingClass(), true)
            && c != declared.getContainingClass())
        .map(c -> find(c, declared)).filter(Objects::nonNull).toList();
  }

  /** The files that contained a name. */
  private Set<String> naming(String word) {
    return mentions.computeIfAbsent(word, w -> {
      try {
        var found = new HashSet<String>();
        for (var file : git(root, "grep", "-l", "-z", "-w", "-F", "-e", w, name, "--", "*.java").split("\0")) {
          found.add(file.substring(file.indexOf(':') + 1));
        }
        return found;
      } catch (IOException e) {
        return Set.of(); // how git says that there are none
      }
    });
  }

  /** What a call in the old code meant, if that is not in the project any more; else null. */
  PsiMethod called(PsiElement site) {
    if (!(site instanceof PsiCallExpression call) || !isOld(site)) return null;
    int count = (call.getArgumentList() == null) ? 0 : call.getArgumentList().getExpressionCount();
    if (call instanceof PsiNewExpression created) {
      var type = type(created.getClassOrAnonymousClassReference());
      return (type == null) ? null : pick(type.getConstructors(), count);
    }
    if (!(call instanceof PsiMethodCallExpression named)) return null;
    var name = named.getMethodExpression().getReferenceName();
    var qualifier = PsiUtil.skipParenthesizedExprDown(named.getMethodExpression().getQualifierExpression());
    if (name == null) return null;
    if (qualifier == null) {
      for (var type = PsiTreeUtil.getParentOfType(site, PsiClass.class); type != null;
          type = PsiTreeUtil.getParentOfType(type, PsiClass.class)) {
        var found = inherited(type, name, count, new HashSet<>());
        if (found != null) return found;
      }
      return null;
    }
    PsiClass type;
    if (qualifier.getType() instanceof PsiClassType known) {
      type = (known.resolve() == null) ? simplyNamed(known.getClassName()) : known.resolve();
    } else if (qualifier instanceof PsiMethodCallExpression chained && called(chained) != null) {
      type = PsiUtil.resolveClassInClassTypeOnly(called(chained).getReturnType());
    } else {
      type = (qualifier instanceof PsiReferenceExpression reference) ? type(reference) : null;
    }
    return (type == null) ? null : inherited(type, name, count, new HashSet<>());
  }

  /** Whether there was a class that a reference in the old code named. */
  boolean hasClass(PsiJavaCodeReferenceElement reference) {
    return type(reference) != null;
  }

  private PsiClass type(PsiJavaCodeReferenceElement reference) {
    if (reference == null) return null;
    return (reference.resolve() instanceof PsiClass type) ? orThen(type)
        : simplyNamed(reference.getReferenceName());
  }

  private PsiClass orThen(PsiClass type) {
    var old = (differs(type) && !isOld(type)) ? then(type) : null;
    return (old == null) ? type : old;
  }

  private PsiClass simplyNamed(String name) {
    return gone().filter(f -> f.endsWith("/" + name + ".java") || f.equals(name + ".java"))
        .map(this::file).filter(Objects::nonNull).flatMap(f -> Arrays.stream(f.getClasses()))
        .filter(c -> Objects.equals(c.getName(), name)).findFirst().orElse(null);
  }

  private PsiMethod inherited(PsiClass type, String name, int count, Set<PsiClass> seen) {
    var old = orThen(type);
    if (!seen.add(old)) return null;
    var found = pick(old.findMethodsByName(name, false), count);
    if (found != null) return found;
    for (var parent : old.getSuperTypes()) {
      var resolved = (parent.resolve() == null) ? simplyNamed(parent.getClassName()) : parent.resolve();
      var inherited = (resolved == null) ? null : inherited(resolved, name, count, seen);
      if (inherited != null) return inherited;
    }
    return null;
  }

  private static PsiMethod pick(PsiMethod[] candidates, int count) {
    return Arrays.stream(candidates).filter(m -> m.getParameterList().getParametersCount() == count
        || m.isVarArgs()).findFirst().orElse(null);
  }
}

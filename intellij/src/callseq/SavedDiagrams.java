package callseq;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.components.*;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import java.util.*;
import java.util.stream.Stream;

/** The diagrams that were saved in a project, in a file that can be shared with it. */
@Service(Service.Level.PROJECT)
@State(name = "CallSequences", storages = @Storage("callseq.xml"))
public final class SavedDiagrams 
    implements PersistentStateComponent<SavedDiagrams.Content>, Disposable {
  /** What is written to the file, which needs fields that are public and can be set. */
  public static final class Content {
    public Map<String, Saved> diagrams = new TreeMap<>();
  }

  /** How to draw a diagram again, and what was added to it. */
  public static final class Saved {
    public String type = "";
    public String method = "";
    public List<String> parameters = new ArrayList<>();
    public boolean callers;
    public int depth = Page.DEFAULT_DEPTH;
    public String hide = "";
    public Map<String, Boolean> folds = new TreeMap<>();
    public List<String> chosen = new ArrayList<>();
    public List<String> hiddenLanes = new ArrayList<>();
    public String focus = "";
    public String compared = "";
    public List<String> order = new ArrayList<>();
    public Map<String, String> notes = new TreeMap<>();
  }

  private Content content = new Content();

  @Override public void dispose() {}

  static SavedDiagrams of(Project project) {
    return project.getService(SavedDiagrams.class);
  }

  @Override public Content getState() {
    return content;
  }

  @Override public void loadState(Content loaded) {
    content = loaded;
  }

  List<String> names() {
    return List.copyOf(content.diagrams.keySet());
  }

  void delete(String name) {
    content.diagrams.remove(name);
  }

  /** Returns whether it can be found again by name, which code in a local class cannot. */
  boolean save(String name, Page page, String hide) {
    var method = page.start();
    if (method == null || method.getContainingClass() == null
        || method.getContainingClass().getQualifiedName() == null) return false;
    var saved = new Saved();
    saved.type = method.getContainingClass().getQualifiedName();
    saved.method = method.getName();
    saved.parameters = parameters(method);
    saved.callers = page.callers;
    saved.depth = page.depth;
    saved.hide = hide;
    saved.folds = new TreeMap<>(page.folds);
    saved.chosen = new ArrayList<>(page.chosen);
    saved.hiddenLanes = new ArrayList<>(page.lanes.hidden());
    saved.focus = Objects.requireNonNullElse(page.lanes.focus(), "");
    saved.order = new ArrayList<>(page.lanes.order());
    saved.notes = new TreeMap<>(page.notes);
    saved.compared = Objects.requireNonNullElse(page.compared, "");
    content.diagrams.put(name, saved);
    return true;
  }

  /** Finds the method of a saved diagram, or returns null if it no longer exists. Needs indexes. */
  Page open(Project project, String name) {
    var saved = content.diagrams.get(name);
    var type = (saved == null) ? null
        : JavaPsiFacade.getInstance(project).findClass(saved.type, GlobalSearchScope.allScope(project));
    if (type == null) return null;
    var candidates = Stream.of(type.getMethods()).filter(m -> m.getName().equals(saved.method)).toList();
    // With other parameters by now, it is still the one if there is no other
    var method = candidates.stream().filter(m -> parameters(m).equals(saved.parameters)).findFirst()
        .orElse(candidates.size() == 1 ? candidates.get(0) : null);
    if (method == null) return null;
    var page = new Page(method, saved.callers);
    page.savedAs = name;
    page.depth = saved.depth;
    page.hide = saved.hide;
    page.folds.putAll(saved.folds);
    page.chosen.addAll(saved.chosen);
    page.lanes.restore(saved.hiddenLanes, saved.focus.isEmpty() ? null : saved.focus, saved.order);
    page.notes.putAll(saved.notes);
    page.compared = saved.compared.isEmpty() ? null : saved.compared;
    return page;
  }

  private static List<String> parameters(PsiMethod method) {
    var types = new ArrayList<String>();
    for (var parameter : method.getParameterList().getParameters()) {
      types.add(parameter.getType().getCanonicalText());
    }
    return types;
  }
}

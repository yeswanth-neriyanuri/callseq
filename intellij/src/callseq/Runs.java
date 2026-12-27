package callseq;

import callseq.Diagram.*;
import com.intellij.coverage.CoverageDataManager;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.util.*;
import com.intellij.rt.coverage.data.LineData;
import com.intellij.rt.coverage.data.ProjectData;
import java.util.*;

/**
 * Marks the calls that were not run, by the coverage that the editor shows, and what share of the
 * time was spent in the others, by a profile. Either may be missing.
 */
final class Runs {
  static final String NOT_RUN = "not run";

  private final List<ProjectData> coverage;
  private final Profile profile;
  private BitSet within = new BitSet();
  private int ran;
  private int notRun;

  private Runs(List<ProjectData> coverage, Profile profile) {
    this.coverage = coverage;
    this.profile = profile;
  }

  /** The diagram with marks, and in words what they are from. */
  record Result(Diagram diagram, String summary) {}

  static Result mark(Project project, Diagram diagram, boolean covered, Profile profile) {
    var data = !covered ? List.<ProjectData>of()
        : CoverageDataManager.getInstance(project).activeSuites().stream()
            .map(s -> s.getCoverageData()).filter(Objects::nonNull).toList();
    if (data.isEmpty() && profile == null) return new Result(diagram, "");
    var runs = new Runs(data, profile);
    if (profile != null && !diagram.items().isEmpty() && diagram.items().get(0) instanceof Call root) {
      runs.within = profile.in(root.target().getElement());
    }
    var marked = new Diagram(diagram.lifelines(), runs.mark(diagram.items()), diagram.calls(),
        diagram.unresolved(), diagram.truncated(), diagram.warnings());
    var summary = new ArrayList<String>();
    if (runs.ran + runs.notRun > 0) summary.add(runs.ran + " ran and " + runs.notRun + " did not");
    else if (!data.isEmpty()) summary.add("not in the coverage");
    if (profile != null) {
      long samples = profile.weigh(runs.within);
      summary.add(samples == 0 ? "never seen in " + profile.name : samples + " samples in " + profile.name);
    }
    return new Result(marked, String.join(", ", summary));
  }

  private List<Item> mark(List<Item> items) {
    return items.stream().map(item -> switch (item) {
      case Call call -> mark(call);
      case Fragment fragment -> fragment.kind().equals(Comparison.REMOVED) ? fragment
          : new Fragment(fragment.kind(), fragment.sections().stream()
              .map(s -> new Section(s.label(), mark(s.items()))).toList());
      default -> item;
    }).toList();
  }

  private Item mark(Call call) {
    var site = call.site().getElement();
    var target = call.target().getElement();
    if (site == null || target == null) return call;
    var marks = new ArrayList<>(call.marks());
    var hit = isRun(site, target);
    if (hit != null) {
      if (hit) {
        ran++;
      } else {
        notRun++;
        marks.add(NOT_RUN);
      }
    }
    if (profile != null) {
      var share = profile.share(site, target, call.async(), within);
      if (!share.isEmpty()) marks.add(share);
    }
    return call.with(marks, call.path(), mark(call.body()));
  }

  /** Whether a call was made, as far as its line and the lines of what it calls tell; or null. */
  private Boolean isRun(PsiElement site, PsiElement target) {
    if (coverage.isEmpty()) return null;
    var made = (site == target) ? null : isRun(site, lineOf(site), lineOf(site));
    if (Boolean.FALSE.equals(made)) return false;
    if (target instanceof PsiCompiledElement) return made; // has no lines, short of decompiling it
    var body = isRun(target, line(target, target.getTextRange().getStartOffset()),
        line(target, target.getTextRange().getEndOffset()));
    return (body == null) ? made : body;
  }

  private Boolean isRun(PsiElement element, int first, int last) {
    var name = className(element);
    if (name == null) return null;
    Boolean result = null;
    for (var data : coverage) {
      var type = data.getClassData(name);
      if (type == null || type.getLines() == null) continue;
      for (int i = first; i <= last && i < type.getLines().length; i++) {
        if (!(type.getLines()[i] instanceof LineData line)) continue;
        if (line.getHits() > 0) return true;
        result = false;
      }
    }
    return result;
  }

  /** The name that the virtual machine has for the class around an element, or null. */
  static String className(PsiElement element) {
    var type = Kotlin.is(element)
        ? (Kotlin.methodAround(element) instanceof PsiMethod method ? method.getContainingClass() : null)
        : PsiTreeUtil.getParentOfType(element, PsiClass.class);
    return (type == null) ? null : ClassUtil.getJVMClassName(type);
  }

  /** The line of a call, which the compiler takes from the name in it. */
  static int lineOf(PsiElement site) {
    var name = (site instanceof PsiMethodCallExpression call)
        ? call.getMethodExpression().getReferenceNameElement() : null;
    return line(site, (name == null ? site : name).getTextRange().getStartOffset());
  }

  static int line(PsiElement element, int offset) {
    var file = element.getContainingFile();
    var document = (file == null) ? null : file.getViewProvider().getDocument();
    return (document == null || offset > document.getTextLength()) ? -1
        : document.getLineNumber(offset) + 1;
  }
}

package callseq;

import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;

/**
 * The stacks that a profiler sampled, from a Java Flight Recorder file, which IntelliJ's profiler
 * writes too. Tells what share of the time that a method ran was spent in a call that it makes.
 */
final class Profile {
  private static final Set<String> SAMPLES = Set.of("jdk.ExecutionSample", "jdk.CPUTimeSample");

  final String name;
  /** How often each different stack was seen. */
  private final List<Integer> counts = new ArrayList<>();
  /** The stacks that each method is in, and those that each call from a line is in. */
  private final Map<String, BitSet> methods = new HashMap<>();
  private final Map<String, BitSet> calls = new HashMap<>();

  private Profile(String name) {
    this.name = name;
  }

  static Profile read(Path file) throws IOException {
    var profile = new Profile(file.getFileName().toString());
    var known = new HashMap<List<String>, Integer>();
    try (var recording = new RecordingFile(file)) {
      while (recording.hasMoreEvents()) {
        var event = recording.readEvent();
        if (!SAMPLES.contains(event.getEventType().getName()) || event.getStackTrace() == null) continue;
        var stack = new ArrayList<String>();
        for (var frame : event.getStackTrace().getFrames()) {
          if (frame.isJavaFrame()) stack.add(describe(frame));
        }
        var index = known.putIfAbsent(stack, known.size());
        if (index == null) profile.add(stack);
        else profile.counts.set(index, profile.counts.get(index) + 1);
      }
    }
    if (profile.counts.isEmpty()) throw new IOException("it has no samples of running code");
    return profile;
  }

  private static String describe(RecordedFrame frame) {
    var type = frame.getMethod().getType().getName();
    // The code of a lambda is in a method such as lambda$name$0
    var method = frame.getMethod().getName().replaceFirst("^(lambda\\$.+)\\$\\d+$", "$1");
    return outermost(type) + " " + method + " " + frame.getLineNumber();
  }

  private static String outermost(String type) {
    int inner = type.indexOf('$');
    return (inner < 0) ? type : type.substring(0, inner);
  }

  private void add(List<String> stack) {
    int index = counts.size();
    counts.add(1);
    String callee = null;
    for (var frame : stack) {
      var parts = frame.split(" ");
      methods.computeIfAbsent(parts[0] + " " + parts[1], k -> new BitSet()).set(index);
      if (callee != null) {
        calls.computeIfAbsent(parts[0] + " " + parts[2] + " " + callee, k -> new BitSet()).set(index);
      }
      callee = parts[1];
    }
  }

  /** The stacks that a method or lambda is in. */
  BitSet in(PsiElement target) {
    var type = (target == null) ? null : Runs.className(target);
    var found = (type == null) ? null : methods.get(outermost(type) + " " + nameOf(target));
    return (found == null) ? new BitSet() : found;
  }

  long weigh(BitSet stacks) {
    return stacks.stream().mapToLong(counts::get).sum();
  }

  /**
   * The share of a call in the stacks given, or nothing if it is in none. What another thread
   * runs is not called from the site, so that counts wherever it was, and against every stack.
   */
  String share(PsiElement site, PsiElement target, boolean async, BitSet within) {
    if (site == target) return "";
    var stacks = new BitSet();
    long all;
    if (async) {
      stacks.or(in(target));
      all = counts.stream().mapToLong(Integer::longValue).sum();
    } else {
      var type = Runs.className(site);
      var found = (type == null) ? null
          : calls.get(outermost(type) + " " + Runs.lineOf(site) + " " + nameOf(target));
      stacks.or(found != null ? found : isLambda(target) ? in(target) : stacks);
      stacks.and(within);
      all = weigh(within);
    }
    long samples = weigh(stacks);
    if (samples == 0) return "";
    long percent = Math.round(100.0 * samples / all);
    return (percent == 0 ? "<1" : percent) + "%" + (async ? " of all" : "");
  }

  private static boolean isLambda(PsiElement target) {
    return target instanceof PsiLambdaExpression;
  }

  private static String nameOf(PsiElement target) {
    var method = isLambda(target) ? PsiTreeUtil.getParentOfType(target, PsiMethod.class) : Kotlin.method(target);
    var name = (method == null) ? "static" : method.isConstructor() ? "<init>" : method.getName();
    return !isLambda(target) ? name : "lambda$" + name.replace("<init>", "new");
  }
}

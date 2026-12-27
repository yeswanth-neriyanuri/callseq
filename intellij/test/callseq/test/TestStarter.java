package callseq.test;

import com.intellij.ide.impl.ProjectUtil;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.actionSystem.ex.ActionUtil;
import com.intellij.openapi.actionSystem.impl.SimpleDataContext;
import com.intellij.openapi.application.WriteIntentReadAction;
import com.intellij.openapi.application.*;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.projectRoots.*;
import com.intellij.openapi.wm.*;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.concurrent.Callable;
import javax.imageio.ImageIO;
import javax.swing.*;

/** Drives the installed plugin the way a user does: action, controls, clicks and menus. */
public final class TestStarter implements ApplicationStarter {
  private Project project;
  private Path output;
  private int failures;

  @Override public int getRequiredModality() {
    return NOT_IN_EDT;
  }

  @Override public void main(List<String> args) {
    try {
      output = Path.of(args.get(2));
      run(Path.of(args.get(1)), args.get(3), args.get(4).equals("app"));
    } catch (Throwable t) {
      t.printStackTrace();
      failures++;
    }
    System.out.println(failures == 0 ? "ok" : failures + " FAILED");
    System.out.flush();
    Runtime.getRuntime().halt(failures == 0 ? 0 : 1);
  }

  private void run(Path directory, String jdkHome, boolean app) throws Exception {
    ApplicationManager.getApplication().invokeAndWait(() -> WriteAction.run(() -> {
      var type = SdkType.findByName("JavaSDK");
      var sdk = ProjectJdkTable.getInstance().createSdk("test-jdk", type);
      var change = sdk.getSdkModificator();
      change.setHomePath(jdkHome);
      change.commitChanges();
      type.setupSdkPaths(sdk);
      ProjectJdkTable.getInstance().addJdk(sdk);
    }));
    project = ProjectUtil.openOrImport(directory);
    DumbService.getInstance(project).waitForSmartMode();

    registerToolWindow();
    if (app) {
      testSpringApp();
      testLanes();
      testZoom();
      testArguments();
      testKeys();
      testHistory();
      testCaret();
      testLibraries();
      testKotlin();
      testSaved();
      testCompare();
      testRuns();
      return;
    }
    testSample();
    testStored();
    testFolding();
    testLocks();
    testFields();
    testSplits();
    testQueues();
    testOrder();
    testJdk();
    testPaths();
    testFind();
    testExport();
    testCaffeine();
    testCaffeineSince();
    testCaffeinePaths();
    testSpring();
    for (var name : List.of("locks", "caffeine", "caffeine-paths", "spring")) {
      for (var extension : List.of(".png", ".mmd", ".svg", ".puml")) {
        var file = output.resolve("export-" + name + extension);
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (System.nanoTime() < deadline
            && !isComplete(file)) Thread.sleep(200);
        check("exported " + file.getFileName(), true, isComplete(file));
      }
    }
  }

  /** Whether an export is fully written. A cut-off image fails to decode, or lacks its end marker. */
  private static boolean isComplete(Path file) throws Exception {
    if (!java.nio.file.Files.exists(file)) return false;
    var bytes = java.nio.file.Files.readAllBytes(file);
    if (file.toString().endsWith(".puml")) {
      var text = new String(bytes);
      return text.startsWith("@startuml\n") && text.endsWith("@enduml\n")
          && text.lines().filter(l -> l.strip().startsWith("activate ")).count()
          == text.lines().filter(l -> l.strip().startsWith("deactivate ")).count()
          && text.lines().filter(l -> l.strip().matches("(opt|alt|loop) .*")).count()
          == text.lines().filter(l -> l.strip().equals("end")).count();
    }
    if (file.toString().endsWith(".svg")) {
      var factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
      return factory.newDocumentBuilder().parse(file.toFile()).getElementsByTagName("text").getLength() > 5;
    }
    if (file.toString().endsWith(".mmd")) return new String(bytes).matches("(?s).*\n  deactivate p\\d+\n");
    var end = new String(bytes, Math.max(0, bytes.length - 8), Math.min(8, bytes.length),
        java.nio.charset.StandardCharsets.ISO_8859_1);
    if (!end.startsWith("IEND")) return false;
    var image = ImageIO.read(file.toFile());
    int background = image.getRGB(0, 0);
    for (int y = image.getHeight() / 2; y < image.getHeight(); y++) {
      for (int x = 0; x < image.getWidth(); x++) {
        if (image.getRGB(x, y) != background) return true;
      }
    }
    return false;
  }

  /** A windowless IDE ignores declared tool windows, so the declared one is registered here. */
  private void registerToolWindow() throws Exception {
    var declared = ToolWindowEP.EP_NAME.getExtensionList().stream()
        .filter(e -> "Call Sequence".equals(e.id)).findFirst().orElseThrow();
    var factory = declared.getToolWindowFactory(declared.getPluginDescriptor());
    edt(() -> {
      var window = ToolWindowManager.getInstance(project).registerToolWindow(
          RegisterToolWindowTask.closable(declared.id, com.intellij.icons.AllIcons.Hierarchy.Subtypes));
      factory.createToolWindowContent(project, window);
      return null;
    });
  }

  private void testSample() throws Exception {
    var panel = show("Sample", "entry");
    has(panel, "alt flag && size < 3");
    has(panel, "Circle.draw()");
    has(panel, "Animal.speak() [2 implementations]");
    has(panel, "loop i < 2");
    hasNot(panel, "Circle.name()");
    has(panel, "Job.run() -");
    has(panel, "opt when the lambda is run");
    has(panel, "Sample.entry() [recursive]");
    has(panel, "Sample.helper() + [shown above]");
    has(panel, "1 unresolved");
    hasNot(panel, "Sample.size()");

    edt(() -> { menu(panel, "Animal.speak()", "Follow Implementation", "Cat"); return null; });
    await(panel, "Cat.speak()");
    hasNot(panel, "Animal.speak()");

    edt(() -> { field(panel, JSpinner.class).setValue(2); return null; });
    await(panel, "Sample.helper() +\n");

    edt(() -> { menu(panel, "Circle.draw()", "Hide Circle.draw"); return null; });
    awaitGone(panel, "Circle.draw()");
    edt(() -> {
      var hide = field(panel, JTextField.class);
      hide.setText("(");
      hide.postActionEvent();
      return null;
    });
    has(panel, "not a valid regular expression");
    edt(() -> {
      var hide = field(panel, JTextField.class);
      hide.setText("");
      hide.postActionEvent();
      return null;
    });
    await(panel, "Circle.draw()");

    edt(() -> { click(panel, "Circle.draw()"); return null; });
    check("click opens the called method", "draw", wordAtCaret());
    edt(() -> { menu(panel, "Circle.draw()", "Go to Where It Is Called"); return null; });
    check("menu opens the call site", "one", wordAtCaret());
    int tabs = tabs();
    edt(() -> { menu(panel, "Sample.helper()", "New Diagram from Here"); return null; });
    check("a new diagram opens a tab", tabs + 1, tabs());
    picture(panel, "sample.png");
  }

  private void testStored() throws Exception {
    var panel = show("Stored", "entry");
    var expected = """
        Stored.entry()
        exit key == null -> entry returns -1
        loop i < 3
        exit key.isEmpty() -> continue
        Stored.work() -
        Stored.log()
        opt if it is onEvent
        Stored.onEvent() -
        Stored.work() + [shown above]
        Stored.pass() -
        Stored.log()
        Stored.passAgain() -
        opt task != null
        Task.run()
        Stored.pass() -
        Stored.log()
        Stored.passAgain()
        Stored.lambda in entry() -
        Stored.work() + [shown above]
        opt when the lambda is run
        Stored.work() + [shown above]
        opt when the lambda is run
        opt when the lambda is run
        Stored.onEvent() + [shown above]
        Shelf.keep()
        opt when keep() runs it
        Stored.onEvent() + [shown above]
        Runnable.run() [N implementations]
        opt not (key.length() > 3)
        Stored.work() + [shown above]
        """;
    check("stored functions and exits", expected, text(panel).split("\n", 2)[1]
        .replaceAll("\\d+ implementations", "N implementations"));
    picture(panel, "stored.png");
  }

  private void testFolding() throws Exception {
    var panel = show("Sample", "entry");
    edt(() -> { field(panel, JSpinner.class).setValue(2); return null; });
    await(panel, "Sample.helper() +\n");
    hasNot(panel, "Sample.deep()");
    edt(() -> { fold(panel, "Sample.helper()"); return null; });
    await(panel, "Sample.helper() -\nSample.deep() +\n");
    edt(() -> { fold(panel, "Sample.deep()"); return null; });
    await(panel, "Sample.deep() -\nSample.deeper()");
    edt(() -> { fold(panel, "Sample.helper()"); return null; });
    awaitGone(panel, "Sample.deep()");
  }

  private void testLocks() throws Exception {
    var panel = show("Locks", "entry");
    var expected = """
        Locks.entry()
        Locks.free()
        locks lock
        Locks.held() {lock}
        Job2.run() - async task 1
        Locks.inTask() task 1
        locks lock
        Locks.held() {lock} task 1
        unlocks lock
        opt when the task is run
        Locks.inTask() task 2
        unlocks lock
        Locks.free()
        alt lock.tryLock()
        locks lock
        Locks.held() {lock}
        unlocks lock
        else
        Locks.free()
        locks key
        Locks.heldKey() {key}
        unlocks key
        opt when the lambda is run
        Locks.heldEntry() {map entry}
        Locks.guarded() -
        locks this Locks
        Locks.heldThis() {this Locks}
        unlocks this Locks
        Locks.bail() -
        exit !lock.tryLock() -> bail returns
        locks lock
        Locks.held() {lock}
        opt map.isEmpty()
        unlocks lock
        exit  -> bail returns
        Locks.held() {lock}
        unlocks lock
        Locks.free()
        locks lock
        unlocks lock
        Locks.free()
        """;
    check("locks and tasks", expected, text(panel).split("\n", 2)[1]);
    checkShades(panel);
    picture(panel, "locks.png");
    edt(() -> {
      com.intellij.ui.JBColor.setDark(true);
      UIManager.put("Panel.background", new Color(0x1E1F22));
      UIManager.put("Label.foreground", new Color(0xDFE1E5));
      return null;
    });
    edt(() -> { field(panel, JSpinner.class).setValue(5); return null; });
    await(panel, "Locks.entry()");
    Thread.sleep(500);
    picture(panel, "dark.png");
    edt(() -> {
      com.intellij.ui.JBColor.setDark(false);
      UIManager.put("Panel.background", null);
      UIManager.put("Label.foreground", null);
      return null;
    });
    int height = view(panel).getPreferredSize().height;
    edt(() -> {
      field(panel, JCheckBox.class).doClick(0);
      return null;
    });
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (edt(() -> view(panel).getPreferredSize().height) >= height
        && System.nanoTime() < deadline) Thread.sleep(50);
    check("unticking removes the lock lines", true, view(panel).getPreferredSize().height < height);
    edt(() -> { field(panel, JCheckBox.class).doClick(0); return null; });
  }

  private void testFields() throws Exception {
    var panel = show("Fields", "entry");
    hasNot(panel, "reads");
    hasNot(panel, "setReady");
    menuItem(panel, "optionsMenu", "Show Reads and Writes of Fields");
    await(panel, "writes count");
    var expected = """
        Fields.entry()
        Fields.compute()
        writes count
        Fields.setReady() -
        writes volatile ready
        reads count
        opt count > LIMIT
        updates count, reads next, updates next.count
        locks this Fields
        writes volatile ready
        unlocks this Fields
        updates hits, reads hits
        exit hits.get() > by -> entry returns
        Fields.leaf() -
        writes next, writes count
        Fields.idle()
        """;
    check("uses of fields", expected, text(panel).split("\n", 2)[1]);
    picture(panel, "fields.png");
    var large = show("com.github.benmanes.caffeine.cache.BoundedLocalCache", "maintenance");
    has(large, "writes");
    menuItem(panel, "optionsMenu", "Show Reads and Writes of Fields");
    awaitGone(panel, "writes count");
  }

  private void testSplits() throws Exception {
    var expected = """
        Splits.modes()
        locks both (read)
        Splits.work() {both (read)}
        unlocks both (read)
        locks both (write)
        Splits.work() {both (write)}
        unlocks both (write)
        begins optimistic read of stamped
        Splits.work() {stamped}
        checks optimistic read of stamped
        opt !stamped.validate(stamp)
        locks stamped (read)
        Splits.work() {stamped (read)}
        unlocks stamped (read)
        exit write == 0L -> modes returns
        locks stamped (write)
        Splits.work() {stamped (write)}
        unlocks stamped (write)
        Splits.work()
        """;
    var modes = show("Splits", "modes");
    check("lock modes", expected, text(modes).split("\n", 2)[1]);
    check("no warnings of good code", List.of(), warnings(modes));
    picture(modes, "modes.png");
    expected = """
        Splits.split()
        Splits.acquire() -
        locks one
        Splits.work() {one}
        Splits.release() - {one}
        unlocks one
        Splits.work()
        Splits.tryAcquire()
        opt tryAcquire()
        locks one
        Splits.work() {one}
        Splits.release() + [shown above] {one}
        opt locked
        locks two
        Splits.work() {two}
        opt locked
        unlocks two
        Splits.work()
        """;
    var split = show("Splits", "split");
    check("locks taken elsewhere", expected, text(split).split("\n", 2)[1]);
    check("no warnings of split locks", List.of(), warnings(split));
    picture(split, "split.png");
    var loops = show("Splits", "loops");
    java.nio.file.Files.writeString(output.resolve("loops.txt"), text(loops));
    has(loops, "Splits.work() {one}\nunlocks one\nSplits.polite()");
    has(loops, "\nSplits.work()\nSplits.spin()");
    has(loops, "Splits.work() {two}\nunlocks two\nSplits.work()\n");
    edt(() -> { field(loops, JSpinner.class).setValue(2); return null; });
    await(loops, "Splits.patient() +");
    has(loops, "Splits.work() {one}\nunlocks one\n");
    check("a depth of 1 would be no different", 2,
        edt(() -> ((SpinnerNumberModel) field(loops, JSpinner.class).getModel()).getMinimum()));
    var write = show("com.github.benmanes.caffeine.cache.BoundedLocalCache", "afterWrite");
    java.nio.file.Files.writeString(output.resolve("after-write.txt"), text(write));
    has(write, "BoundedLocalCache.maintenance() - {evictionLock}\n");
    var mistakes = show("Splits", "mistakes");
    check("mistakes with locks", List.of(
        "one stays locked if something throws, as no finally block unlocks it",
        "waits forever: takes stamped (read) while holding stamped (write), as a StampedLock is not reentrant",
        "waits forever: takes both (write) while holding both (read)",
        "CountDownLatch.await() may wait while holding both (read) and both (write)",
        "map entry is changed from within a change of the same map, which may hang or throw",
        "may deadlock: Splits.second takes one while holding two, and Splits.first the other way around"),
        warnings(mistakes));
    check("taking a lock again is fine", List.of(), warnings(show("Splits", "fine")));
    menuItem(mistakes, "warningsMenu", "waits forever: takes both (write) while holding both (read)");
    check("a warning opens its code", "both", wordAtCaret());
    check("and selects the call", "mistakes", selected(mistakes));
    picture(mistakes, "mistakes.png");
  }

  private static List<String> warnings(JComponent panel) throws Exception {
    return edt(() -> {
      var texts = new ArrayList<String>();
      for (var warning : (List<?>) call(diagram(panel), "warnings")) texts.add((String) call(warning, "text"));
      return texts;
    });
  }

  private void testOrder() throws Exception {
    var labels = text(show("Many", "goal", "callseq.ShowCallers")).lines()
        .filter(line -> line.startsWith("opt if it is ")).map(line -> line.substring(13)).toList();
    check("classes in the order of the source",
        List.of("Golf", "Bravo", "Hotel", "Alpha", "Foxtrot", "Delta", "Echo", "Charlie"), labels);
  }

  private void testQueues() throws Exception {
    var panel = show("Queues", "drain");
    var expected = """
        Queues.drain()
        loop task != null
        opt if it is byReference
        Queues.byReference() -
        Queues.work()
        opt if it is Add
        Add.run() -
        Queues.work()
        opt if it is Remove
        Remove.run() -
        Queues.work()
        Queues.lambda in produce() -
        Queues.work()
        loop each hook in hooks
        Queues.lambda in produce() -
        Queues.work()
        """;
    check("tasks from a queue", expected, text(panel).split("\n", 2)[1]);
    picture(panel, "queues.png");
    var drain = show("com.github.benmanes.caffeine.cache.BoundedLocalCache", "drainWriteBuffer");
    has(drain, "AddTask.run()");
    has(drain, "RemovalTask.run()");
    has(drain, "UpdateTask.run()");
    picture(drain, "caffeine-queue.png");
  }

  private void testJdk() throws Exception {
    var panel = show("Queues", "schedule");
    hasNot(panel, "ConcurrentLinkedQueue");
    var work = show("Splits", "work");
    hasNot(work, "PrintStream");
    menuItem(work, "optionsMenu", "Follow into the JDK");
    await(work, "PrintStream.println()");
    var tasks = show("Sample", "entry");
    has(tasks, "Job.run() -");
    menuItem(work, "optionsMenu", "Follow into the JDK");
    awaitGone(work, "PrintStream.println()");
  }

  private void testKotlin() throws Exception {
    var panel = show("mix.Shelf", "put");
    java.nio.file.Files.writeString(output.resolve("kotlin.txt"), text(panel));
    var expected = """
        Shelf.put()
        exit name == null -> put returns -1
        alt known.isEmpty()
        Shelf.step()
        else
        Shelf.step()
        locks lock
        Shelf.step() {lock}
        unlocks lock
        locks this Shelf
        Shelf.step() {this Shelf}
        unlocks this Shelf
        opt box != null
        Box.open() -
        Shelf.step()
        Sticker.print()
        ShelfKt.shout()
        loop each letter in known
        Shelf.step()
        opt case 1
        Shelf.step()
        opt else
        Shelf.step()
        opt when the task is run
        Shelf.step() task 1
        opt when the task is run
        Shelf.step() task 2
        loop each in listOf(1, 2)
        Shelf.step()
        ShelfKt.shout()
        Shelf.getSize() -
        Shelf.step()
        """;
    check("Kotlin", expected, text(panel).split("\n", 2)[1]);
    check("Kotlin arguments", true, labels(panel, true).containsAll(List.of("put(name)", "step(3)", "print(2)")));
    picture(panel, "kotlin.png");
    edt(() -> { click(panel, "Sticker.print()"); return null; });
    check("a Kotlin function opens", "print", wordAtCaret());
    var view = view(panel);
    var at = find(view, "ShelfKt.shout()");
    check("its tooltip", "<html><b>ShelfKt.shout</b>()", edt(() -> view.getToolTipText(new MouseEvent(
        view, MouseEvent.MOUSE_MOVED, 0, 0, at.x, at.y, 0, false))));
    menuItem(panel, "optionsMenu", "Show Reads and Writes of Fields");
    await(panel, "updates count");
    menuItem(panel, "optionsMenu", "Show Reads and Writes of Fields");
    awaitGone(panel, "updates count");
    edt(() -> { menu(panel, "Shelf.step()", "Paths to Here in This Tab"); return null; });
    await(panel, "starting points");
    java.nio.file.Files.writeString(output.resolve("kotlin-paths.txt"), text(panel));
    has(panel, "Shelf.put()");
    has(panel, "Box.open()");
    has(panel, "Shelf.step() [target]");
  }

  private void testRuns() throws Exception {
    var panel = show("runs.Mill", "grind");
    hasNot(panel, "not run");
    var coverage = com.intellij.coverage.CoverageDataManager.getInstance(project);
    var runner = com.intellij.coverage.CoverageRunner.EP_NAME.getExtensionList().stream()
        .filter(r -> r.getId().equals("idea")).findFirst().orElseThrow();
    edt(() -> {
      var suite = coverage.addExternalCoverageSuite(output.resolve("mill.ic"), runner);
      coverage.chooseSuitesBundle(new com.intellij.coverage.CoverageSuitesBundle(suite));
      return null;
    });
    await(panel, "11 ran and 3 did not");
    has(panel, "Mill.explode() - [not run]\nMill.work() [not run]\nMill.work() [not run]\n");
    has(panel, "Mill.slow() -\n");
    picture(panel, "coverage.png");
    menuItem(panel, "optionsMenu", "Gray Out What Did Not Run, after Run with Coverage");
    awaitGone(panel, "not run");
    edt(() -> {
      var read = panel.getClass().getDeclaredMethod("readProfile", Path.class);
      read.setAccessible(true);
      return read.invoke(panel, output.resolve("mill.jfr"));
    });
    await(panel, "samples in mill.jfr");
    java.nio.file.Files.writeString(output.resolve("runs.txt"), text(panel));
    picture(panel, "profile.png");
    var share = java.util.regex.Pattern.compile("Mill\\.(slow|fast)\\(\\) - \\[(\\d+)%]").matcher(text(panel));
    var shares = new TreeMap<String, Integer>();
    while (share.find()) shares.put(share.group(1), Integer.valueOf(share.group(2)));
    // Three quarters of the work, give or take what sampling misses
    check("a profile's shares " + shares, true, shares.size() == 2 && shares.get("slow") > 60
        && shares.get("slow") < 90 && shares.get("slow") + shares.get("fast") > 90);
    menuItem(panel, "optionsMenu", "Stop Showing Times from mill.jfr");
    awaitGone(panel, "samples in");
    menuItem(panel, "optionsMenu", "Gray Out What Did Not Run, after Run with Coverage");
    await(panel, "not run");
    edt(() -> {
      for (var bundle : List.copyOf(coverage.activeSuites())) coverage.closeSuitesBundle(bundle);
      var view = view(panel);
      view.dispatchEvent(new MouseEvent(view, MouseEvent.MOUSE_ENTERED, 0, 0, 5, 5, 0, false));
      return null;
    });
    awaitGone(panel, "not run");
  }

  private void testCompare() throws Exception {
    var panel = show("versions.Shop", "sell");
    var plain = text(panel).split("\n", 2)[1];
    invoke(panel, "compareWith", "main");
    await(panel, "compared with main");
    var lines = text(panel);
    java.nio.file.Files.writeString(output.resolve("compared.txt"), lines);
    picture(panel, "compared.png");
    check("compared with main", """
        Shop.sell()
        Desk.greet() - [was greet(item)]
        Desk.count()
        Desk.count()
        removed since main
        Desk.stamp() -
        Desk.count()
        Desk.count()
        opt item.isEmpty() || item == null (was item.isEmpty())
        Desk.greet() + [shown above]
        added since main
        Desk.close() -
        Desk.count()
        Desk.count()
        removed since main
        Ledger.write() -
        Ledger.flush()
        Payment.pay() [2 implementations]
        added since main
        locks this Shop
        Archive.keep() {this Shop}
        unlocks this Shop
        Cash.pay()
        was opt known()
        Desk.count() [was count("loud")]
        Desk.close() + [changed inside] [shown above]
        """, lines.split("\n", 2)[1]);
    edt(() -> { click(panel, "Ledger.flush()"); return null; });
    check("the old code opens", "flush", wordAtCaret());
    menuItem(panel, "optionsMenu", "Preview the Selected Call's Code (Space)");
    edt(() -> { click(panel, "Desk.stamp()"); return null; });
    check("also of a file that is still there", "stamp", wordAtCaret());
    check("the preview shows it too", true, edt(() -> {
      var field = panel.getClass().getDeclaredField("preview");
      field.setAccessible(true);
      var editor = field.get(panel).getClass().getDeclaredField("editor");
      editor.setAccessible(true);
      var shown = (com.intellij.openapi.editor.Editor) editor.get(field.get(panel));
      return shown.getDocument().getText().substring(shown.getCaretModel().getOffset()).startsWith("stamp");
    }));
    menuItem(panel, "optionsMenu", "Preview the Selected Call's Code (Space)");
    menuItem(panel, "compareMenu", "With the Last Commit");
    await(panel, "compared with HEAD");
    has(panel, "Cash.pay()");
    has(panel, "removed since HEAD\nPayment.pay()");
    invoke(panel, "compareWith", "nothing-like-it");
    await(panel, "not compared: git does not know that name");
    check("shown without", plain, text(panel).split("\n", 2)[1]);
    var same = show("versions.Desk", "greet");
    invoke(same, "compareWith", "main");
    await(same, "the same as main");
    var added = show("versions.Archive", "keep");
    invoke(added, "compareWith", "main");
    await(added, "not there in main");
  }

  private void testSaved() throws Exception {
    var panel = show("shop.OrderController", "place");
    edt(() -> { fold(panel, "DefaultOrders.joined()"); return null; });
    await(panel, "DefaultOrders.joined() +");
    laneMenu(panel, "Mail", "Hide Mail, Keep What It Calls");
    laneMenu(panel, "Till", "Move Left");
    annotate(panel, "Audit.record()", "Own transaction.\nSurvives a rollback.");
    has(panel, "Audit.record() - [@Transactional REQUIRES_NEW] {transaction}\nnote Own transaction.\n"
        + "note Survives a rollback.\nbegins new transaction\n");
    annotate(panel, "Till.open()", "A leaf.");
    var expected = text(panel).split("\n", 2)[1];
    var lanes = lifelines(panel);
    invoke(panel, "saveAs", "Placing an order");
    check("the tab is named", "Placing an order", title());
    picture(panel, "notes.png");
    int tabs = tabs();
    // Goes through the text of the file, as after a restart
    edt(() -> {
      var type = panel.getClass().getClassLoader().loadClass("callseq.SavedDiagrams");
      var service = (com.intellij.openapi.components.PersistentStateComponent<?>) project.getService(type);
      reload(service);
      return null;
    });
    menuItem(panel, "savedMenu", "Open Placing an order");
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (tabs() == tabs && System.nanoTime() < deadline) Thread.sleep(50);
    var opened = edt(() -> ToolWindowManager.getInstance(project).getToolWindow("Call Sequence")
        .getContentManager().getSelectedContent().getComponent());
    await(opened, "note Own transaction.");
    check("a saved diagram looks the same", expected, text(opened).split("\n", 2)[1]);
    check("also its columns", lanes, lifelines(opened));
    edt(() -> { menu(opened, "Till.open()", "Remove Note"); return null; });
    hasNot(opened, "A leaf.");
    var other = show("shop.Till", "open");
    menuItem(other, "savedMenu", "Open Placing an order");
    deadline = System.nanoTime() + 10_000_000_000L;
    while (tabs() < tabs + 3 && System.nanoTime() < deadline) Thread.sleep(50);
    var again = edt(() -> ToolWindowManager.getInstance(project).getToolWindow("Call Sequence")
        .getContentManager().getSelectedContent().getComponent());
    await(again, "note Own transaction.");
    hasNot(again, "A leaf.");
  }

  private static <T> void reload(com.intellij.openapi.components.PersistentStateComponent<T> service)
      throws Exception {
    var xml = com.intellij.util.xmlb.XmlSerializer.serialize(service.getState());
    @SuppressWarnings("unchecked") var type = (Class<T>) service.getState().getClass();
    var text = com.intellij.openapi.util.JDOMUtil.write(xml);
    service.loadState(com.intellij.util.xmlb.XmlSerializer.deserialize(
        com.intellij.openapi.util.JDOMUtil.load(text), type));
  }

  private static void annotate(JComponent panel, String call, String text) throws Exception {
    edt(() -> {
      var view = view(panel);
      var callAt = view.getClass().getDeclaredMethod("callAt", Point.class);
      callAt.setAccessible(true);
      var path = call(callAt.invoke(view, find(view, call)), "path");
      var annotate = panel.getClass().getDeclaredMethod("annotate", String.class, String.class);
      annotate.setAccessible(true);
      return annotate.invoke(panel, path, text);
    });
  }

  private static void invoke(JComponent panel, String method, String argument) throws Exception {
    edt(() -> {
      var found = panel.getClass().getDeclaredMethod(method, String.class);
      found.setAccessible(true);
      return found.invoke(panel, argument);
    });
  }

  private void testLibraries() throws Exception {
    var panel = show("shop.Reports", "nightly");
    hasNot(panel, "TransactionOperations");
    menuItem(panel, "optionsMenu", "Follow into Libraries with Attached Sources");
    await(panel, "TransactionOperations.executeWithoutResult()");
    java.nio.file.Files.writeString(output.resolve("libraries.txt"), text(panel));
    edt(() -> {
      menu(panel, "TransactionOperations.execute()", "Follow Implementation", "TransactionTemplate");
      return null;
    });
    await(panel, "TransactionTemplate.execute() -");
    has(panel, "TransactionTemplate.rollbackOnException() +");
    edt(() -> { click(panel, "TransactionOperations.executeWithoutResult()"); return null; });
    check("the library's source opens", "executeWithoutResult", wordAtCaret());
    menuItem(panel, "optionsMenu", "Follow into Libraries with Attached Sources");
    awaitGone(panel, "TransactionOperations");
  }

  private void testPaths() throws Exception {
    var panel = show("Paths", "goal", "callseq.ShowCallers");
    var expected = """
        Paths.direct()
        opt ready
        Paths.middle() -
        Paths.goal() [target]
        Paths.locked()
        locks lock
        Paths.middle() + [shown above] {lock}
        unlocks lock
        Paths.inTask()
        Cleaner.run() - async task 1
        Paths.goal() [target] task 1
        Paths.inLambda()
        opt when the task is run
        Paths.goal() [target] task 2
        Paths.throughField()
        Paths.lambda in stored() -
        Paths.viaField() -
        Paths.goal() [target]
        Paths.throughInterface()
        BigStore.save() -
        Paths.goal() [target]
        """;
    check("paths to a method", expected, text(panel).split("\n", 2)[1]);
    picture(panel, "paths.png");
    edt(() -> { field(panel, JSpinner.class).setValue(1); return null; });
    await(panel, "Paths.middle() [has callers, raise levels]");
    hasNot(panel, "Paths.direct()");
    has(show("Paths", "unrelatedToo", "callseq.ShowCallers"), "Nothing in the project");
  }

  private void testFind() throws Exception {
    var panel = show("Stored", "entry");
    typeInFind(panel, "work");
    check("typing highlights the matches", "1 of 5", found(panel));
    press(panel, KeyEvent.VK_ENTER, 0);
    check("Enter goes to the next", "2 of 5", found(panel));
    press(panel, KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK);
    press(panel, KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK);
    check("Shift+Enter wraps around", "5 of 5", found(panel));
    picture(panel, "find.png");
    int depth = edt(() -> (Integer) field(panel, JSpinner.class).getValue());
    edt(() -> { field(panel, JSpinner.class).setValue(depth + 1); return null; });
    await(panel, "Stored.entry()");
    Thread.sleep(500);
    check("the match survives drawing again", "5 of 5", found(panel));
    typeInFind(panel, "WORK()");
    check("case does not matter", "1 of 5", found(panel));
    typeInFind(panel, "nowhere");
    check("nothing matches", "No matches", found(panel));
    press(panel, KeyEvent.VK_ESCAPE, 0);
    check("Escape clears", "", found(panel));

    edt(() -> { menu(panel, "Stored.pass()", "Highlight Every Call to Stored.pass"); return null; });
    check("the menu matches the exact name", "1 of 2", found(panel));
    edt(() -> {
      var header = (JComponent) field(panel, JScrollPane.class).getColumnHeader().getView();
      for (int x = 0; x < header.getPreferredSize().width; x++) {
        var at = new MouseEvent(header, MouseEvent.MOUSE_CLICKED, 0, 0, x, 10, 1, false,
            MouseEvent.BUTTON1);
        if (String.valueOf(header.getToolTipText(at)).startsWith("Highlight the calls to Task.")) {
          header.dispatchEvent(at);
          return null;
        }
      }
      throw new AssertionError("No header for Task");
    });
    check("a class name highlights its calls", "1 of 1", found(panel));
  }

  private static JTextField findBox(Container root) {
    for (var child : root.getComponents()) {
      if ("find".equals(child.getName())) return (JTextField) child;
      if (child instanceof JPanel inner && findBox(inner) != null) return findBox(inner);
    }
    return null;
  }

  private static void typeInFind(JComponent panel, String text) throws Exception {
    edt(() -> { findBox(panel).setText(text); return null; });
  }

  private static void press(JComponent panel, int key, int modifiers) throws Exception {
    edt(() -> {
      var event = new KeyEvent(findBox(panel), KeyEvent.KEY_PRESSED, 0, modifiers, key,
          KeyEvent.CHAR_UNDEFINED);
      for (var listener : findBox(panel).getKeyListeners()) listener.keyPressed(event);
      return null;
    });
  }

  /** The label that follows the find box and its two buttons. */
  private static String found(JComponent panel) throws Exception {
    return edt(() -> {
      var controls = findBox(panel).getParent();
      int index = Arrays.asList(controls.getComponents()).indexOf(findBox(panel));
      return ((JLabel) controls.getComponent(index + 3)).getText();
    });
  }

  private void testCaffeinePaths() throws Exception {
    long begin = System.nanoTime();
    var panel = show("com.github.benmanes.caffeine.cache.BoundedLocalCache", "evictEntries",
        "callseq.ShowCallers");
    System.out.printf("Caffeine paths, 3 up: %d ms, %s%n",
        (System.nanoTime() - begin) / 1_000_000, status(panel));
    has(panel, "BoundedLocalCache.performCleanUp() -\nlocks evictionLock\n"
        + "BoundedLocalCache.maintenance() - {evictionLock}\n"
        + "BoundedLocalCache.evictEntries() [target] {evictionLock}\n");
    hasNot(panel, "\nBoundedLocalCache.expireEntries() [has callers");
    checkShades(panel);
    darkPicture(panel, "caffeine-paths-dark.png");
    java.nio.file.Files.writeString(output.resolve("caffeine-paths.txt"), text(panel));
    picture(panel, "caffeine-paths.png");
    checkShades(show("com.github.benmanes.caffeine.cache.BoundedLocalCache", "evictEntry",
        "callseq.ShowCallers"));
    var access = show("com.github.benmanes.caffeine.cache.BoundedLocalCache", "onAccess",
        "callseq.ShowCallers");
    has(access, "BoundedLocalCache.drainReadBuffer()");
  }

  private void testSpringApp() throws Exception {
    var panel = show("shop.OrderController", "place");
    var expected = """
        OrderController.place() [POST /orders/{id}]
        DefaultOrders.place() - [@Transactional]
        begins transaction
        CardPayments.pay() - [bean: @Primary] {transaction}
        Gateway.send() {transaction}
        CashPayments.pay() - [bean: @Qualifier] {transaction}
        Till.open() {transaction}
        CardPayments.pay() + [bean: same name] [shown above] {transaction}
        Tax.of() [2 implementations] {transaction}
        OrderRepository.save() [by Spring Data] {transaction}
        OrderRepository.findByName() [by Spring Data] {transaction}
        DefaultOrders.audit() - [@Transactional REQUIRES_NEW ignored: called on itself] {transaction}
        Gateway.send() {transaction}
        DefaultOrders.joined() - {transaction}
        Gateway.send() {transaction}
        Audit.record() - [@Transactional REQUIRES_NEW] {transaction}
        begins new transaction
        Gateway.send() {new transaction}
        ends new transaction
        Audit.outside() - [@Transactional NOT_SUPPORTED] {transaction}
        Gateway.send()
        Mail.send() - [@Async] async task 1
        Gateway.send() task 1
        Mail.sendAll() - {transaction}
        Mail.send() + [@Async ignored: called on itself] [shown above] {transaction}
        Listeners.first() - [event OrderPlaced] {transaction}
        Gateway.send() {transaction}
        Listeners.onOrder() - [event OrderPlaced] {transaction}
        Gateway.send() {transaction}
        Listeners.later() - [event OrderPlaced, @Async] async task 2
        Gateway.send() task 2
        Listeners.onCommit() - [event OrderPlaced after commit]
        Gateway.send()
        OldListener.onApplicationEvent() - [event OldEvent] {transaction}
        Gateway.send() {transaction}
        ends transaction
        """;
    check("what Spring adds", expected, text(panel).split("\n", 2)[1]);
    picture(panel, "shop.png");

    var paths = show("shop.Gateway", "send", "callseq.ShowCallers");
    edt(() -> { field(paths, JSpinner.class).setValue(5); return null; });
    await(paths, "OrderController.place() [POST /orders/{id}]");
    has(paths, "Listeners.onCommit() - [event OrderPlaced after commit]\nGateway.send() [target]\n");
    has(paths, "Reports.nightly() [@Scheduled]\n");
    hasNot(paths, "BrokenPayments");
    java.nio.file.Files.writeString(output.resolve("shop-paths.txt"), text(paths));
    picture(paths, "shop-paths.png");

    var listener = show("shop.Listeners", "onCommit", "callseq.ShowCallers");
    has(listener, "DefaultOrders.place() - [@Transactional]\n");
    has(listener, "Listeners.onCommit() [event OrderPlaced after commit] [target]\n");

    var report = show("shop.Reports", "nightly");
    has(report, "Reports.nightly() [@Scheduled]\nopt when the lambda is run\n"
        + "Gateway.send() {transaction}\n");
    has(report, "Mail.send() - [@Async ignored: not a bean]\n");
  }

  private void testLanes() throws Exception {
    var panel = show("shop.OrderController", "place");
    var all = arrows(panel);
    var before = status(panel);

    laneMenu(panel, "CardPayments", "Hide CardPayments, Keep What It Calls");
    var expected = new ArrayList<String>(all);
    expected.remove("DefaultOrders -> CardPayments.pay()");
    expected.remove("DefaultOrders -> CardPayments.pay()");
    expected.set(expected.indexOf("CardPayments -> Gateway.send()"), "DefaultOrders -> Gateway.send()");
    check("a hidden class's calls are its caller's", expected, arrows(panel));
    check("the status tells what is left", "30 of 32 calls, 11 of 12 classes", status(panel));
    laneMenu(panel, "Mail", "Hide Mail, Keep What It Calls");
    has(panel, "Gateway.send() async task 1\n");
    laneMenu(panel, "Audit", "Hide Audit, Keep What It Calls");
    has(panel, "begins new transaction\nGateway.send() {new transaction}\nends new transaction\n");
    edt(() -> { field(panel, JSpinner.class).setValue(5); return null; });
    await(panel, "OrderController.place()");
    Thread.sleep(500);
    check("hidden classes stay hidden", false, lifelines(panel).contains("CardPayments"));
    picture(panel, "hidden.png");
    laneMenu(panel, null, "Show CardPayments");
    check("a class can be shown again", true, lifelines(panel).contains("CardPayments"));

    press(panel, "Reset Columns");
    check("reset brings back every call", all, arrows(panel));
    check("and the status", before, status(panel));

    laneMenu(panel, "Audit", "Focus on Audit");
    check("focus keeps the calls to and from a class", List.of("DefaultOrders -> Audit.record()",
        "Audit -> Gateway.send()", "DefaultOrders -> Audit.outside()", "Audit -> Gateway.send()"),
        arrows(panel));
    check("and the classes in them", List.of("Caller", "DefaultOrders", "Gateway", "Audit"),
        lifelines(panel));
    has(panel, "begins new transaction\nGateway.send() {new transaction}\nends new transaction\n");
    picture(panel, "focus.png");
    laneMenu(panel, "Audit", "Stop Focusing on Audit");
    check("focus ends", all, arrows(panel));

    drag(panel, "Gateway", "OrderController", -5);
    check("dragged to the front", List.of("Caller", "Gateway", "OrderController", "DefaultOrders",
        "CardPayments"), lifelines(panel).subList(0, 5));
    check("moving changes no call", all, arrows(panel));
    drag(panel, "Gateway", "OldListener", 5);
    check("dragged to the end", "Gateway", lifelines(panel).get(lifelines(panel).size() - 1));
    drag(panel, "Gateway", "OldListener", 5);
    check("dropped where it was", "Gateway", lifelines(panel).get(lifelines(panel).size() - 1));
    laneMenu(panel, "Gateway", "Move Left");
    check("moved left", "OldListener", lifelines(panel).get(lifelines(panel).size() - 1));
    laneMenu(panel, "Gateway", "Move Right");
    check("moved right", "Gateway", lifelines(panel).get(lifelines(panel).size() - 1));
    picture(panel, "moved.png");
  }

  private void testKeys() throws Exception {
    var panel = show("shop.OrderController", "place");
    key(panel, "DOWN");
    check("the first key selects the first call", "place", selected(panel));
    key(panel, "DOWN", "DOWN", "DOWN");
    check("down goes into calls", "send", selected(panel));
    key(panel, "LEFT");
    check("left goes to the caller", "pay", selected(panel));
    key(panel, "LEFT");
    await(panel, "CardPayments.pay() + [bean: @Primary]");
    check("then closes it, and it stays selected", "pay", selected(panel));
    key(panel, "RIGHT");
    await(panel, "CardPayments.pay() - ");
    key(panel, "ENTER");
    check("Enter opens the code", "pay", wordAtCaret());
    key(panel, "SPACE");
    var preview = edt(() -> previewOf(panel));
    check("Space shows the code", true, preview != null);
    key(panel, "RIGHT");
    check("the preview is at the selected method", "send",
        edt(() -> wordAt(previewOf(panel))));
    check("the editor stays where it was", "pay", wordAtCaret());
    edt(() -> {
      panel.setSize(1100, 400);
      layout(panel);
      return null;
    });
    edt(() -> {
      layout(panel);
      var image = new BufferedImage(1100, 400, BufferedImage.TYPE_INT_RGB);
      panel.paint(image.createGraphics());
      return ImageIO.write(image, "png", new File(output.toFile(), "preview.png"));
    });
    menuItem(panel, "optionsMenu", "Open the Selected Call in the Editor");
    key(panel, "DOWN", "DOWN");
    check("or it can follow", "open", wordAtCaret());
    menuItem(panel, "optionsMenu", "Open the Selected Call in the Editor");
    key(panel, "SPACE");
    check("Space hides the code", true, edt(() -> previewOf(panel)) == null);
  }

  private void testHistory() throws Exception {
    var panel = show("shop.OrderController", "place");
    check("nothing to go back to", 0, edt(() -> arrowsShown(panel)));
    edt(() -> { fold(panel, "DefaultOrders.joined()"); return null; });
    await(panel, "DefaultOrders.joined() +");
    var before = text(panel);
    int tabs = tabs();
    edt(() -> { menu(panel, "Mail.sendAll()", "Go into It in This Tab"); return null; });
    awaitGone(panel, "OrderController.place()");
    has(panel, "Mail.sendAll()\nMail.send() -");
    check("it is the same tab", tabs, tabs());
    check("with another title", "Mail.sendAll", title());
    edt(() -> { menu(panel, "Gateway.send()", "Paths to Here in This Tab"); return null; });
    await(panel, "starting points");
    check("depth says levels", "Paths to Gateway.send", title());
    travel(panel, "past", "future");
    travel(panel, "past", "future");
    await(panel, "OrderController.place()");
    check("back brings back what was folded", before, text(panel));
    check("and the title", "OrderController.place", title());
    travel(panel, "future", "past");
    await(panel, "\nMail.sendAll()\n");
    check("both ways are offered", 2, edt(() -> arrowsShown(panel)));
  }

  private void testCaret() throws Exception {
    var panel = show("shop.OrderController", "place");
    menuItem(panel, "optionsMenu", "Follow the Editor: Select the Call at Its Caret");
    caret("audit.outside()");
    awaitSelected(panel, "outside");
    caret("class Till { void open() { System");
    awaitSelected(panel, "open");
    menuItem(panel, "optionsMenu", "Follow the Editor: Select the Call at Its Caret");
    caret("audit.outside()");
    Thread.sleep(400);
    check("turned off", "open", selected(panel));
  }

  /** Puts the caret at the end of some text of the open file. */
  private void caret(String text) throws Exception {
    edt(() -> {
      var editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
      int at = editor.getDocument().getText().indexOf(text);
      if (at < 0) throw new AssertionError("Not in the open file: " + text);
      editor.getCaretModel().moveToOffset(at + text.length());
      return null;
    });
  }

  private void awaitSelected(JComponent panel, String name) throws Exception {
    long deadline = System.nanoTime() + 5_000_000_000L;
    while (!name.equals(selected(panel)) && System.nanoTime() < deadline) Thread.sleep(50);
    check("the call at the caret", name, selected(panel));
  }

  private static String selected(JComponent panel) throws Exception {
    return edt(() -> {
      var call = call(view(panel), "selected");
      return (call == null) ? "none" : (String) call(call, "methodName");
    });
  }

  private static void key(JComponent panel, String... keys) throws Exception {
    for (var key : keys) {
      edt(() -> {
        var view = view(panel);
        var name = view.getInputMap().get(KeyStroke.getKeyStroke(key));
        view.getActionMap().get(name).actionPerformed(new ActionEvent(view, 0, key));
        return null;
      });
    }
  }

  private static com.intellij.openapi.editor.Editor previewOf(JComponent panel) throws Exception {
    for (var child : panel.getComponents()) {
      if (child instanceof com.intellij.openapi.ui.Splitter split && split.getSecondComponent() != null) {
        var editor = split.getSecondComponent().getClass().getDeclaredField("editor");
        editor.setAccessible(true);
        return (com.intellij.openapi.editor.Editor) editor.get(split.getSecondComponent());
      }
    }
    return null;
  }

  private static String wordAt(com.intellij.openapi.editor.Editor editor) {
    return editor.getDocument().getText().substring(editor.getCaretModel().getOffset())
        .split("\\W", 2)[0];
  }

  private String title() throws Exception {
    return edt(() -> ToolWindowManager.getInstance(project).getToolWindow("Call Sequence")
        .getContentManager().getSelectedContent().getDisplayName());
  }

  /** How many of the back and forward buttons there are. */
  private static int arrowsShown(JComponent panel) {
    var controls = findBox(panel).getParent();
    return (controls.getComponent(0).isVisible() ? 1 : 0) + (controls.getComponent(1).isVisible() ? 1 : 0);
  }

  private static void travel(JComponent panel, String from, String to) throws Exception {
    edt(() -> {
      var travel = panel.getClass().getDeclaredMethod("travel", Deque.class, Deque.class);
      travel.setAccessible(true);
      var fields = new Object[2];
      for (int i = 0; i < 2; i++) {
        var field = panel.getClass().getDeclaredField(i == 0 ? from : to);
        field.setAccessible(true);
        fields[i] = field.get(panel);
      }
      return travel.invoke(panel, fields);
    });
  }

  private void testArguments() throws Exception {
    var panel = show("shop.OrderController", "place");
    check("what the calls pass", true, labels(panel, true).containsAll(List.of(
        "save(\"order\") [by Spring Data]", "first(event) [event OrderPlaced]")));
    check("or not", true, labels(panel, false).contains("save() [by Spring Data]"));
    var view = view(panel);
    var at = find(view, "OrderRepository.save()");
    var tip = edt(() -> view.getToolTipText(new MouseEvent(view, MouseEvent.MOUSE_MOVED, 0, 0, at.x,
        at.y, 0, false)));
    check("the tooltip has the types", "<html><b>OrderRepository.save</b>(S): S"
        + "<br><i>in a transaction</i>", tip.replaceFirst("S \\w+\\)", "S)"));
    var pay = find(view, "CardPayments.pay()");
    check("and the Javadoc, which may be inherited", true, edt(() -> view.getToolTipText(
        new MouseEvent(view, MouseEvent.MOUSE_MOVED, 0, 0, pay.x, pay.y, 0, false)))
        .contains("(): void<br>Takes the money &lt;now&gt;.<br>"));
    int wide = edt(() -> view(panel).getPreferredSize().width);
    menuItem(panel, "optionsMenu", "Show Arguments");
    check("without arguments it may be narrower", true,
        edt(() -> view(panel).getPreferredSize().width) <= wide);
    menuItem(panel, "optionsMenu", "Show Arguments");
  }

  private static List<String> labels(JComponent panel, boolean detailed) throws Exception {
    return edt(() -> {
      var arrows = view(panel).getClass().getDeclaredMethod("arrows");
      arrows.setAccessible(true);
      var labels = new ArrayList<String>();
      for (var arrow : (List<?>) arrows.invoke(view(panel))) {
        var call = call(arrow, "call");
        var label = call.getClass().getDeclaredMethod("label", boolean.class);
        label.setAccessible(true);
        labels.add((String) label.invoke(call, detailed));
      }
      return labels;
    });
  }

  private void testZoom() throws Exception {
    var panel = show("shop.OrderController", "place");
    var scroll = field(panel, JScrollPane.class);
    edt(() -> { panel.setSize(900, 500); layout(panel); layout(panel); return null; });
    var full = edt(() -> view(panel).getPreferredSize());
    var target = find(view(panel), "Audit.record()");

    zoomBy(panel, "zoom", 0.5);
    check("half the size", new Dimension((full.width + 1) / 2, (full.height + 1) / 2),
        edt(() -> view(panel).getPreferredSize()));
    var half = new Point(target.x / 2 + 1, target.y / 2 + 1);
    check("a call is found where it is drawn", "Audit.record", edt(() -> nameAt(view(panel), half)));
    check("the header is as wide", (full.width + 1) / 2,
        edt(() -> scroll.getColumnHeader().getView().getPreferredSize().width));
    drag(panel, "Gateway", "OrderController", -5);
    check("names can be dragged when zoomed", "Gateway", lifelines(panel).get(1));
    check("the zoom outlasts drawing again", (full.height + 1) / 2,
        edt(() -> view(panel).getPreferredSize().height));
    press(panel, "Reset Columns");
    press(panel, "50%");
    check("back to the usual size", full, edt(() -> view(panel).getPreferredSize()));

    // What is under the mouse stays there
    edt(() -> { scroll.getViewport().setViewPosition(new Point(400, 300)); return null; });
    edt(() -> {
      var at = SwingUtilities.convertPoint(view(panel), new Point(700, 450), scroll);
      int command = com.intellij.openapi.util.SystemInfo.isMac ? InputEvent.META_DOWN_MASK
          : InputEvent.CTRL_DOWN_MASK;
      scroll.dispatchEvent(new MouseWheelEvent(scroll, MouseEvent.MOUSE_WHEEL, 0, command, at.x,
          at.y, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, -1));
      return null;
    });
    check("scrolling with the key held zooms around the mouse", new Point(540, 390),
        edt(() -> scroll.getViewport().getViewPosition()));
    press(panel, "120%");

    menuItem(panel, "fitMenu", "Fit Width");
    check("the width fits", true, edt(() -> view(panel).getPreferredSize().width
        <= scroll.getViewport().getWidth()));
    var map = edt(() -> Arrays.stream(scroll.getParent()
        .getComponents()).filter(c -> c.getClass().getSimpleName().equals("Minimap")).findFirst()
        .orElseThrow());
    check("the map is there for a tall diagram", true, map.isVisible());
    press(panel, edt(() -> zoomLabel(panel)));
    edt(() -> { layout(panel); return null; });
    edt(() -> {
      map.dispatchEvent(new MouseEvent(map, MouseEvent.MOUSE_PRESSED, 0,
          InputEvent.BUTTON1_DOWN_MASK, map.getWidth() - 1, map.getHeight() - 1, 1, false,
          MouseEvent.BUTTON1));
      return null;
    });
    check("the map moves the view to its far corner", true, edt(() -> {
      var shown = scroll.getViewport().getViewRect();
      return shown.x + shown.width == full.width && shown.y > 0;
    }));
    typeInFind(panel, "record");
    edt(() -> {
      layout(panel);
      var image = new BufferedImage(900, 500, BufferedImage.TYPE_INT_RGB);
      panel.paint(image.createGraphics());
      return ImageIO.write(image, "png", new File(output.toFile(), "minimap.png"));
    });

    menuItem(panel, "fitMenu", "Fit Whole Diagram");
    edt(() -> { layout(panel); return null; });
    check("everything fits", true, edt(() -> {
      var size = view(panel).getPreferredSize();
      var shown = scroll.getViewport().getSize();
      return size.width <= shown.width && size.height <= shown.height;
    }));
    check("so there is no map", false, map.isVisible());
    edt(() -> {
      layout(panel);
      var image = new BufferedImage(900, 500, BufferedImage.TYPE_INT_RGB);
      panel.paint(image.createGraphics());
      return ImageIO.write(image, "png", new File(output.toFile(), "fit.png"));
    });
    export(panel, "zoomed");
    long deadline = System.nanoTime() + 20_000_000_000L;
    var file = output.resolve("export-zoomed.png");
    while (System.nanoTime() < deadline && !isComplete(file)) Thread.sleep(200);
    check("a picture is saved at full size", true, ImageIO.read(file.toFile()).getWidth() >= full.width);
  }

  private static String zoomLabel(JComponent panel) {
    return Arrays.stream(findBox(panel).getParent().getComponents())
        .filter(JButton.class::isInstance).map(c -> ((JButton) c).getText())
        .filter(t -> t.endsWith("%")).findFirst().orElseThrow();
  }

  private static void zoomBy(JComponent panel, String method, double level) throws Exception {
    edt(() -> {
      var zoom = panel.getClass().getDeclaredMethod(method, double.class);
      zoom.setAccessible(true);
      return zoom.invoke(panel, level);
    });
  }

  private static void menuItem(JComponent panel, String menu, String item) throws Exception {
    edt(() -> {
      var build = panel.getClass().getDeclaredMethod(menu);
      build.setAccessible(true);
      choose(build.invoke(panel), item);
      return null;
    });
  }

  /** Runs what is under these names in a menu, one in the other. */
  private static void choose(Object menu, String... path) throws Exception {
    var found = (com.intellij.openapi.actionSystem.AnAction) menu;
    for (var name : path) {
      found = Arrays.stream(((com.intellij.openapi.actionSystem.DefaultActionGroup) found)
              .getChildActionsOrStubs())
          .filter(a -> name.equals(a.getTemplatePresentation().getText())).findFirst()
          .orElseThrow(() -> new AssertionError("No menu item " + name));
    }
    found.actionPerformed(com.intellij.openapi.actionSystem.AnActionEvent.createEvent(
        com.intellij.openapi.actionSystem.DataContext.EMPTY_CONTEXT,
        found.getTemplatePresentation().clone(), "test",
        com.intellij.openapi.actionSystem.ActionUiKind.NONE, null));
  }

  /** The shade of a lock ends with the calls under it, and not at the edge of the window. */
  private void checkShades(JComponent panel) throws Exception {
    int overflowing = edt(() -> {
      var view = view(panel);
      int width = view.getPreferredSize().width;
      int height = Math.min(view.getPreferredSize().height, 3000);
      var image = new BufferedImage(width + 100, height, BufferedImage.TYPE_INT_RGB);
      var g = image.createGraphics();
      g.setClip(0, 0, width + 100, height);
      var size = view.getSize();
      view.setSize(width + 100, height); // or it does not paint there
      view.paint(g);
      view.setSize(size);
      g.dispose();
      int count = 0;
      for (int y = 0; y < height; y++) {
        if (image.getRGB(width + 50, y) != view.getBackground().getRGB()) count++;
      }
      return count;
    });
    check("rows shaded beyond the diagram", 0, overflowing);
  }

  private void darkPicture(JComponent panel, String name) throws Exception {
    edt(() -> {
      com.intellij.ui.JBColor.setDark(true);
      var before = view(panel).getBackground();
      view(panel).setBackground(new Color(0x1E1F22));
      UIManager.put("Label.foreground", new Color(0xDFE1E5));
      var image = new BufferedImage(1400, 1100, BufferedImage.TYPE_INT_RGB);
      var g = image.createGraphics();
      g.setClip(0, 0, 1400, 1100);
      view(panel).setSize(view(panel).getPreferredSize());
      view(panel).paint(g);
      ImageIO.write(image, "png", new File(output.toFile(), name));
      com.intellij.ui.JBColor.setDark(false);
      view(panel).setBackground(before);
      UIManager.put("Label.foreground", null);
      return null;
    });
  }

  private static List<?> lifelines(JComponent panel) throws Exception {
    return edt(() -> (List<?>) call(diagram(panel), "lifelines"));
  }

  private static Object diagram(JComponent panel) throws Exception {
    var diagram = view(panel).getClass().getDeclaredField("diagram");
    diagram.setAccessible(true);
    return diagram.get(view(panel));
  }

  /** Each call in order, with the lifelines that its arrow is drawn between. */
  private static List<String> arrows(JComponent panel) throws Exception {
    return edt(() -> {
      var names = (List<?>) call(diagram(panel), "lifelines");
      var arrows = view(panel).getClass().getDeclaredMethod("arrows");
      arrows.setAccessible(true);
      var lines = new ArrayList<String>();
      for (var arrow : (List<?>) arrows.invoke(view(panel))) {
        var call = call(arrow, "call");
        lines.add(names.get((Integer) call(call, "from")) + " -> "
            + names.get((Integer) call(call, "to")) + "." + call(call, "methodName") + "()");
      }
      return lines;
    });
  }

  private static void laneMenu(JComponent panel, String lane, String item) throws Exception {
    edt(() -> {
      var build = panel.getClass().getDeclaredMethod("laneMenu", String.class);
      build.setAccessible(true);
      choose(build.invoke(panel, lane), item);
      return null;
    });
  }

  private static void press(JComponent panel, String button) throws Exception {
    edt(() -> {
      for (var child : findBox(panel).getParent().getComponents()) {
        if (child instanceof JButton b && b.getText().equals(button) && b.isVisible()) {
          b.doClick(0);
          return null;
        }
      }
      throw new AssertionError("No button " + button);
    });
  }

  /** Drags a class name to some way beside the middle of another. */
  private static void drag(JComponent panel, String lane, String to, int offset) throws Exception {
    edt(() -> {
      var header = (JComponent) field(panel, JScrollPane.class).getColumnHeader().getView();
      header.setSize(header.getPreferredSize());
      int from = middle(header, lane);
      int target = middle(header, to) + offset;
      for (var step : new int[][] {{MouseEvent.MOUSE_PRESSED, from}, {MouseEvent.MOUSE_DRAGGED,
          (from + target) / 2}, {MouseEvent.MOUSE_DRAGGED, target}, {MouseEvent.MOUSE_RELEASED, target}}) {
        header.dispatchEvent(new MouseEvent(header, step[0], 0, InputEvent.BUTTON1_DOWN_MASK,
            step[1], 10, 1, false, MouseEvent.BUTTON1));
        if (step[0] == MouseEvent.MOUSE_DRAGGED) {
          header.paint(new BufferedImage(header.getWidth(), header.getHeight(),
              BufferedImage.TYPE_INT_RGB).createGraphics());
        }
      }
      return null;
    });
  }

  private static int middle(JComponent header, String lane) {
    int first = -1;
    int last = -1;
    for (int x = 0; x < header.getWidth(); x++) {
      var tip = header.getToolTipText(new MouseEvent(header, MouseEvent.MOUSE_MOVED, 0, 0, x, 10, 0,
          false));
      if (tip == null || !tip.startsWith("Highlight the calls to " + lane + ".")) continue;
      if (first < 0) first = x;
      last = x;
    }
    if (first < 0) throw new AssertionError("No header for " + lane);
    return (first + last) / 2;
  }

  private void testSpring() throws Exception {
    long begin = System.nanoTime();
    var panel = show("org.springframework.context.support.AbstractApplicationContext", "refresh");
    System.out.printf("Spring depth 4: %d ms, %s%n",
        (System.nanoTime() - begin) / 1_000_000, status(panel));
    has(show("org.springframework.context.support.AbstractApplicationContext",
        "finishBeanFactoryInitialization", "callseq.ShowCallers"), "left out by Hide");
    edt(() -> {
      var hide = field(panel, JTextField.class);
      hide.setText("");
      hide.postActionEvent();
      return null;
    });
    begin = System.nanoTime();
    var paths = show("org.springframework.beans.factory.support.DefaultListableBeanFactory",
        "preInstantiateSingletons", "callseq.ShowCallers");
    System.out.printf("Spring paths, 3 up: %d ms, %s%n",
        (System.nanoTime() - begin) / 1_000_000, status(paths));
    picture(paths, "spring-paths.png");
    has(paths, "AbstractApplicationContext.finishBeanFactoryInitialization() -");
    has(panel, "AbstractApplicationContext.invokeBeanFactoryPostProcessors()");
    has(panel, "AbstractApplicationContext.finishBeanFactoryInitialization()");
    picture(panel, "spring.png");
    begin = System.nanoTime();
    edt(() -> { field(panel, JSpinner.class).setValue(6); return null; });
    await(panel, "DefaultListableBeanFactory.");
    System.out.printf("Spring depth 6: %d ms, %s%n",
        (System.nanoTime() - begin) / 1_000_000, status(panel));
    java.nio.file.Files.writeString(output.resolve("spring-warnings.txt"), String.join("\n", warnings(panel)));
  }

  private void testCaffeineSince() throws Exception {
    var panel = show("com.github.benmanes.caffeine.cache.BoundedLocalCache", "afterWrite");
    long start = System.nanoTime();
    invoke(panel, "compareWith", "v3.2.0");
    await(panel, "compared with v3.2.0");
    long first = System.nanoTime();
    invoke(panel, "compareWith", null);
    awaitGone(panel, "compared with");
    long second = System.nanoTime();
    invoke(panel, "compareWith", "v3.2.0");
    await(panel, "compared with v3.2.0");
    System.out.println("compared in " + (first - start) / 1_000_000 + " ms, again in "
        + (System.nanoTime() - second) / 1_000_000);
    java.nio.file.Files.writeString(output.resolve("compared-caffeine.txt"), text(panel)
        + "\n" + edt(() -> {
          var status = panel.getClass().getDeclaredField("status");
          status.setAccessible(true);
          return ((JLabel) status.get(panel)).getToolTipText();
        }));
    picture(panel, "compared-caffeine.png");
  }

  private void testCaffeine() throws Exception {
    long begin = System.nanoTime();
    var panel = show("com.github.benmanes.caffeine.cache.BoundedLocalCache", "getIfPresent");
    System.out.printf("Caffeine depth 4: %d ms, %s%n",
        (System.nanoTime() - begin) / 1_000_000, status(panel));
    has(panel, "BoundedLocalCache.scheduleDrainBuffers()");
    has(panel, "PerformCleanupTask.run() - async");
    has(panel, "BoundedLocalCache.maintenance()");
    hasNot(panel, " unresolved");
    has(panel, "exit drainStatusOpaque() >= PROCESSING_TO_IDLE -> scheduleDrainBuffers returns\n");
    hasNot(panel, "BoundedLocalCache.windowMaximum()");
    edt(() -> {
      var hide = field(panel, JTextField.class);
      hide.setText("^(Node|InternalReference|StatsCounter|LocalCache)\\.|[tT]icker|statsCounter"
          + "|drainStatus|refresh");
      hide.postActionEvent();
      return null;
    });
    awaitGone(panel, "Node.getValue()");
    picture(panel, "caffeine.png");
    begin = System.nanoTime();
    edt(() -> { field(panel, JSpinner.class).setValue(10); return null; });
    await(panel, "FrequencySketch.frequency()");
    has(panel, "BoundedLocalCache.onAccess()");
    has(panel, "BoundedLocalCache.performCleanUp() - task 1\nlocks evictionLock\n"
        + "BoundedLocalCache.maintenance() - {evictionLock} task 1\n");
    has(panel, "opt catch Throwable\nBoundedLocalCache.maintenance() - {evictionLock}\n");
    has(panel, "BoundedLocalCache.hasExpired() - {evictionLock, data entry, node} task 1\n");
    System.out.printf("Caffeine depth 10: %d ms, %s%n",
        (System.nanoTime() - begin) / 1_000_000, status(panel));
    java.nio.file.Files.writeString(output.resolve("caffeine-warnings.txt"), String.join("\n", warnings(panel)));
  }

  /** Invokes the registered action with the caret on the method, and returns the new tab. */
  private JComponent show(String type, String name) throws Exception {
    return show(type, name, "callseq.Show");
  }

  private JComponent show(String type, String name, String actionId) throws Exception {
    var method = DumbService.getInstance(project).runReadActionInSmartMode(() -> Arrays.stream(JavaPsiFacade.getInstance(project)
        .findClass(type, GlobalSearchScope.projectScope(project)).findMethodsByName(name, false))
        .filter(m -> m.getBody() != null || m.getLanguage().getID().equals("kotlin")).findFirst()
        .orElseThrow());
    var place = ReadAction.computeBlocking(() -> method.getBody() != null ? method.getBody().getTextOffset()
        : method.getNavigationElement().getTextRange().getEndOffset() - 1);
    var file = ReadAction.computeBlocking(() -> method.getNavigationElement().getContainingFile());
    var panel = edt(() -> WriteIntentReadAction.computeThrowable(() -> { // as IntelliJ runs actions
      var editor = FileEditorManager.getInstance(project).openTextEditor(new OpenFileDescriptor(
          project, file.getVirtualFile(), place),
          true);
      var context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project)
          .add(CommonDataKeys.EDITOR, editor)
          .add(CommonDataKeys.PSI_FILE, file).build();
      var action = ActionManager.getInstance().getAction(actionId);
      var event = AnActionEvent.createEvent(action, context, null, "test", ActionUiKind.NONE, null);
      ReadAction.runBlocking(() -> action.update(event));
      check("action is offered on " + name, true, event.getPresentation().isEnabledAndVisible());
      action.actionPerformed(event);
      return ToolWindowManager.getInstance(project).getToolWindow("Call Sequence")
          .getContentManager().getSelectedContent().getComponent();
    }));
    if (!poll(panel, "Reading", false) && !text(panel).contains("Nothing")
        && !text(panel).contains("left out by Hide")) fail("no diagram of " + name);
    return panel;
  }

  private int tabs() throws Exception {
    return edt(() -> ToolWindowManager.getInstance(project).getToolWindow("Call Sequence")
        .getContentManager().getContentCount());
  }

  private String wordAtCaret() throws Exception {
    return edt(() -> {
      var editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
      var text = editor.getDocument().getText().substring(editor.getCaretModel().getOffset());
      return text.split("\\W", 2)[0];
    });
  }

  private static JComponent view(JComponent panel) {
    return (JComponent) field(panel, JScrollPane.class).getViewport().getView();
  }

  private static <T> T field(Container root, Class<T> type) {
    if (root instanceof com.intellij.openapi.ui.Splitter split) {
      return field((Container) split.getFirstComponent(), type);
    }
    for (var child : root.getComponents()) {
      if (type.isInstance(child)) return type.cast(child);
      // Not into a scroll pane or a spinner, which have text fields of their own
      if ((child.getClass() == JPanel.class || child instanceof com.intellij.openapi.ui.Splitter)) {
        var found = field((Container) child, type);
        if (found != null) return found;
      }
    }
    return null;
  }

  private static Point find(JComponent view, String call) {
    for (int y = 0; y < view.getPreferredSize().height; y += 4) {
      for (int x = 0; x < view.getPreferredSize().width; x += 4) {
        if (call.equals(nameAt(view, new Point(x, y)) + "()")) return new Point(x, y);
      }
    }
    throw new AssertionError("Not on the diagram: " + call);
  }

  private static String nameAt(JComponent view, Point point) {
    try {
      var callAt = view.getClass().getDeclaredMethod("callAt", Point.class);
      callAt.setAccessible(true);
      var found = callAt.invoke(view, point);
      return (found == null) ? null : call(found, "className") + "." + call(found, "methodName");
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static void click(JComponent panel, String call) {
    var view = view(panel);
    var point = find(view, call);
    view.setSize(view.getPreferredSize());
    view.dispatchEvent(new MouseEvent(view, MouseEvent.MOUSE_CLICKED, 0,
        InputEvent.BUTTON1_DOWN_MASK, point.x, point.y, 1, false, MouseEvent.BUTTON1));
  }

  /** Clicks the fold button beside the first call with the name. */
  private static void fold(JComponent panel, String call) throws Exception {
    var view = view(panel);
    var foldAt = view.getClass().getDeclaredMethod("foldAt", Point.class);
    foldAt.setAccessible(true);
    var size = view.getPreferredSize();
    for (int y = 0; y < size.height; y += 3) {
      for (int x = 0; x < size.width; x += 3) {
        var hit = (Record) foldAt.invoke(view, new Point(x, y));
        if (hit == null) continue;
        var lines = new StringBuilder();
        describe(hit, lines);
        if (!lines.toString().startsWith(call)) continue;
        view.setSize(size);
        view.dispatchEvent(new MouseEvent(view, MouseEvent.MOUSE_CLICKED, 0,
            InputEvent.BUTTON1_DOWN_MASK, x, y, 1, false, MouseEvent.BUTTON1));
        return;
      }
    }
    throw new AssertionError("No fold button for " + call);
  }

  /** Builds the call's real menu and presses an item; a popup cannot be shown without a screen. */
  private static void menu(JComponent panel, String call, String... path) throws Exception {
    var view = view(panel);
    var callAt = view.getClass().getDeclaredMethod("callAt", Point.class);
    callAt.setAccessible(true);
    var target = callAt.invoke(view, find(view, call));
    var build = panel.getClass().getDeclaredMethod("menu", target.getClass());
    build.setAccessible(true);
    choose(build.invoke(panel, target), path);
  }

  /** The status line, then every call and fragment of the diagram. */
  private String text(JComponent panel) throws Exception {
    return edt(() -> {
      var lines = new StringBuilder(status(panel)).append('\n');
      var view = view(panel);
      if (view != null) {
        var diagram = view.getClass().getDeclaredField("diagram");
        diagram.setAccessible(true);
        describe((Record) diagram.get(view), lines);
      }
      return lines.toString();
    });
  }

  private static void describe(Record item, StringBuilder lines) throws Exception {
    var values = new HashMap<String, Object>();
    for (var component : item.getClass().getRecordComponents()) {
      component.getAccessor().setAccessible(true);
      values.put(component.getName(), component.getAccessor().invoke(item));
    }
    switch (item.getClass().getSimpleName()) {
      case "Call" -> {
        var note = values.get("note").toString();
        lines.append(values.get("className")).append('.').append(values.get("methodName"))
            .append("()").append(switch (values.get("fold").toString()) {
              case "OPEN" -> " -";
              case "CLOSED" -> " +";
              default -> "";
            }).append(((List<?>) values.get("marks")).isEmpty() ? "" : " " + values.get("marks"))
            .append(note.isEmpty() ? "" : " [" + note + "]")
            .append(values.get("async").equals(true) ? " async" : "").append(context(values)).append('\n');
      }
      case "Fragment" -> lines.append(values.get("kind")).append(' ');
      case "Remark" -> lines.append("note ").append(call(item, "text")).append('\n');
      case "LockChange", "FieldUse" -> lines.append(call(item, "text")).append('\n');
      case "Exit" -> lines.append("exit ").append(values.get("condition")).append(" -> ")
          .append(values.get("label")).append('\n');
      case "Section" -> lines.append(values.get("label")).append('\n');
      default -> {}
    }
    for (var name : List.of("items", "sections", "body")) {
      if (values.get(name) instanceof List<?> children) {
        for (var child : children) describe((Record) child, lines);
      }
    }
  }

  /** The locks held at a call, and the number of the task it runs in. */
  private static String context(Map<String, Object> values) throws Exception {
    var context = values.get("context");
    var names = new ArrayList<String>();
    for (var lock : (List<?>) call(context, "locks")) names.add(call(lock, "name").toString());
    var task = call(context, "task");
    return (names.isEmpty() ? "" : " {" + String.join(", ", names) + "}")
        + (task == null ? "" : " task " + call(task, "number"));
  }

  private static Object call(Object target, String method) throws Exception {
    var accessor = target.getClass().getDeclaredMethod(method);
    accessor.setAccessible(true);
    return accessor.invoke(target);
  }

  private static String status(JComponent panel) {
    var labels = new StringBuilder();
    var controls = (Container) ((Container) panel.getComponent(0)).getComponent(0);
    for (var child : controls.getComponents()) {
      if (child instanceof JLabel label) labels.append(label.getText()).append(' ');
    }
    return labels.toString().replaceAll("(Depth|Levels up): Hide: Find: ", "").strip();
  }

  private void picture(JComponent panel, String name) throws Exception {
    edt(() -> {
      var view = view(panel);
      var header = (JComponent) field(panel, JScrollPane.class).getColumnHeader().getView();
      view.setSize(view.getPreferredSize());
      header.setSize(header.getPreferredSize());
      var image = new BufferedImage(view.getWidth(), view.getHeight() + header.getHeight(),
          BufferedImage.TYPE_INT_RGB);
      var g = image.createGraphics();
      header.paint(g);
      g.translate(0, header.getHeight());
      view.paint(g);
      ImageIO.write(image, "png", new File(output.toFile(), name));
      export(panel, name.replace(".png", ""));

      panel.setSize(1100, 400);
      layout(panel);
      var whole = new BufferedImage(1100, 400, BufferedImage.TYPE_INT_RGB);
      panel.paint(whole.createGraphics());
      return ImageIO.write(whole, "png", new File(output.toFile(), "panel-" + name));
    });
  }

  /** Writes both formats, as the save dialogs would. */
  private void export(JComponent panel, String name) throws Exception {
    for (var format : List.of("Png", "Mermaid", "Svg", "PlantUml")) {
      var write = panel.getClass().getDeclaredMethod("write" + format, Path.class);
      write.setAccessible(true);
      write.invoke(panel, output.resolve("export-" + name + switch (format) {
        case "Png" -> ".png";
        case "Mermaid" -> ".mmd";
        case "Svg" -> ".svg";
        default -> ".puml";
      }));
    }
  }

  private void testExport() throws Exception {
    var panel = show("Locks", "entry");
    menuItem(panel, "exportMenu", "Copy as Markdown");
    String copied = com.intellij.openapi.ide.CopyPasteManager.getInstance()
        .getContents(java.awt.datatransfer.DataFlavor.stringFlavor);
    var expected = """
        ```mermaid
        sequenceDiagram
          participant p0 as Caller
          participant p1 as Locks
          participant p2 as Job2
          p0->>p1: entry(key)
          activate p1
            p1->>p1: free()
            Note right of p1: locks lock
            p1->>p1: held()
            p1-)p2: run() (task 1)
            activate p2
              p2->>p1: inTask()
              Note right of p2: locks lock
              p2->>p1: held()
              Note right of p2: unlocks lock
            deactivate p2
            opt when the task is run
              p1->>p1: inTask()
            end
            Note right of p1: unlocks lock
            p1->>p1: free()
            alt lock.tryLock()
        """;
    check("copied Markdown", expected, copied.substring(0, Math.min(expected.length(), copied.length())));
    check("the Markdown block is closed", true, copied.endsWith("deactivate p1\n```\n"));
    await(panel, "Copied.");
  }

  private static void layout(Container container) {
    container.doLayout();
    for (var child : container.getComponents()) {
      if (child instanceof Container inner) layout(inner);
    }
  }

  private void await(JComponent panel, String expected) throws Exception {
    if (!poll(panel, expected, true)) fail("missing: " + expected + "\n" + text(panel));
  }

  private void awaitGone(JComponent panel, String unexpected) throws Exception {
    if (!poll(panel, unexpected, false)) fail("still there: " + unexpected + "\n" + text(panel));
  }

  private boolean poll(JComponent panel, String text, boolean present) throws Exception {
    long deadline = System.nanoTime() + 20_000_000_000L;
    while (System.nanoTime() < deadline) {
      var current = text(panel);
      if (!current.startsWith("Reading") && current.contains(text) == present) return true;
      Thread.sleep(50);
    }
    return false;
  }

  private void has(JComponent panel, String expected) throws Exception {
    var text = text(panel);
    if (!text.contains(expected)) fail("missing: " + expected + "\n" + text);
  }

  private void hasNot(JComponent panel, String unexpected) throws Exception {
    var text = text(panel);
    if (text.contains(unexpected)) fail("unexpected: " + unexpected + "\n" + text);
  }

  private void check(String what, Object expected, Object actual) {
    if (!expected.equals(actual)) fail(what + ": expected " + expected + ", was " + actual);
  }

  private void fail(String message) {
    failures++;
    System.out.println("FAIL " + message);
  }

  private static <T> T edt(Callable<T> action) throws Exception {
    var result = new Object[2];
    // Without IntelliJ's locks, as a user's clicks on the diagram come
    SwingUtilities.invokeAndWait(() -> {
      try {
        result[0] = action.call();
      } catch (Throwable t) {
        result[1] = t;
      }
    });
    if (result[1] instanceof Throwable t) throw new Exception(t);
    @SuppressWarnings("unchecked") var value = (T) result[0];
    return value;
  }
}

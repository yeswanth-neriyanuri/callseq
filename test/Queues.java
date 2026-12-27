import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;

/** Tasks that are put somewhere, to be run from there. */
class Queues {
  final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
  final LinkedBlockingQueue<Runnable> mixed = new LinkedBlockingQueue<>();
  final List<Hook> hooks = new ArrayList<>();

  interface Hook { void called(String name); }

  void produce() {
    schedule(new Add());
    schedule(new Remove());
    tasks.add(this::byReference);
    mixed.offer(() -> work(1));
    hooks.add(name -> work(2));
  }

  void schedule(Runnable task) { tasks.offer(task); }

  void drain() throws InterruptedException {
    for (Runnable task = tasks.poll(); task != null; task = tasks.poll()) {
      task.run();
    }
    mixed.take().run();
    for (var hook : hooks) hook.called("a");
  }

  void byReference() { work(3); }
  void work(int step) { System.out.println(); System.out.println(); }

  final class Add implements Runnable { @Override public void run() { work(4); } }
  final class Remove implements Runnable { @Override public void run() { work(5); } }
}

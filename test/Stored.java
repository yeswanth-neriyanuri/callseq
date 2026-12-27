import java.util.Queue;
import java.util.function.Consumer;

/** Functions kept in variables or passed along, and exits that skip later calls. */
class Stored {
  final Consumer<String> callback;
  final Shelf shelf = new Shelf();
  Queue<Runnable> queue;

  Stored(boolean loud) {
    callback = loud ? this::onEvent : e -> {};
  }

  int entry(String key) {
    if (key == null) {
      return -1;
    }
    for (int i = 0; i < 3; i++) {
      if (key.isEmpty()) continue;
      work();
    }
    callback.accept(key);
    pass(new Task());
    pass(null);
    Runnable local = () -> work();
    local.run();
    Runnable unused = () -> work();
    Runnable nested = () -> {
      Runnable inner = () -> onEvent(key);
    };
    shelf.keep(callback);
    queue.poll().run();
    if (key.length() > 3) {
      throw new IllegalStateException();
    } else {
      work();
    }
    if (key.length() > 2) {
      return 1;
    }
    return 0;
  }

  void onEvent(String event) { work(); }
  void pass(Runnable task) { log(); passAgain(task); }
  void passAgain(Runnable task) { if (task != null) task.run(); }
  void work() { log(); }
  void log() { System.out.println(); }
}

class Task implements Runnable {
  @Override public void run() { System.out.println("task"); }
}

class Shelf {
  Consumer<String> kept;
  void keep(Consumer<String> value) { System.out.println("keeping"); kept = value; }
}

import java.util.concurrent.Executor;

class Sample {
  Shape one; Animal many; Executor executor; Job job; int size;

  void entry(boolean flag) {
    size();
    if (flag && size < 3) { one.draw(); one.name(); } else { many.speak(); }
    for (int i = 0; i < 2; i++) { helper(); }
    executor.execute(job);
    Runnable later = () -> helper();
    entry(false);
    missing.call();
  }
  int size() { return size; }
  void helper() { deep(); }
  void deep() { deeper(); }
  void deeper() { System.out.println(); }
}
interface Shape {
  void draw();
  default String name() { throw new UnsupportedOperationException(); }
}
class Circle implements Shape { public void draw() { System.out.println("circle"); }
  @Override public String name() { return "circle"; }
 }
interface Animal { void speak(); }
class Dog implements Animal { public void speak() { System.out.println("dog"); } }
class Cat implements Animal { public void speak() { System.out.println("cat"); } }
class Job implements Runnable { public void run() { new Sample().helper(); } }

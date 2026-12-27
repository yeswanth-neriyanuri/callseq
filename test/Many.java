/** Many classes that a call can reach, which are to be drawn in the order that they are written. */
class Many {
  void entry(Step step) { step.run(); }
  static void goal() { System.out.println(); System.out.println(); }

  interface Step { void run(); }
  static class Golf implements Step { public void run() { goal(); } }
  static class Bravo implements Step { public void run() { goal(); } }
  static class Hotel implements Step { public void run() { goal(); } }
  static class Alpha implements Step { public void run() { goal(); } }
  static class Foxtrot implements Step { public void run() { goal(); } }
  static class Delta implements Step { public void run() { goal(); } }
  static class Echo implements Step { public void run() { goal(); } }
  static class Charlie implements Step { public void run() { goal(); } }
}

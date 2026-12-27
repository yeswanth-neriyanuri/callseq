package versions;

class Desk {
  void greet(String name) { count(name); count(name); }
  void stamp(String name) { count(name); count("stamp"); }
  void count(String name) { System.out.println(name); System.out.println(); }
  void close() { count("close"); }
}

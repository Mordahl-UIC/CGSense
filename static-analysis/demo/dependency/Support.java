package demo.library;

public class Support {
  public static void check(Object value) {
    java.util.Objects.requireNonNull(value);
  }
}

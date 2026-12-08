package cgsense.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cgsense.model.BuildTool;
import cgsense.model.Commit;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalCheckoutTest {
  private static final Commit COMMIT = new Commit("abc", BuildTool.MAVEN);

  /** The project is the user's own checkout: closing must not delete any of it. */
  @Test
  void closeKeepsTheProjectFiles(@TempDir Path tmp) throws Exception {
    Path project = Files.createDirectories(tmp.resolve("project/src"));
    Files.writeString(project.resolve("A.java"), "class A {}");

    Checkout.local(COMMIT, tmp.resolve("project")).close();

    assertEquals("class A {}", Files.readString(project.resolve("A.java")));
  }

  /** After copyTo the checkout points at the copy, and the original is left as it was. */
  @Test
  void copyToSwitchesToTheCopy(@TempDir Path tmp) throws Exception {
    Path project = Files.createDirectories(tmp.resolve("project/src"));
    Files.writeString(project.resolve("A.java"), "class A {}");
    Path copy = tmp.resolve("copy");

    try (Checkout checkout = Checkout.local(COMMIT, tmp.resolve("project"))) {
      checkout.copyTo(copy);
      assertEquals(copy, checkout.dir());
    }

    assertEquals("class A {}", Files.readString(copy.resolve("src/A.java")));
    assertEquals("class A {}", Files.readString(project.resolve("A.java")));
  }
}

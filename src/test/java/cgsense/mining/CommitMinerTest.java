package cgsense.mining;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cgsense.model.ChangedFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.util.io.DisabledOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommitMinerTest {
  private static final String MAIN = "src/main/java/p/A.java";
  private static final String OTHER_MAIN = "src/main/java/p/B.java";
  private static final String TEST = "src/test/java/p/ATest.java";
  private static final String POM = "pom.xml";

  private static final String A_BEFORE =
      "package p;\n\nclass A {\n  int f() {\n    return 1;\n  }\n}\n";
  private static final String A_AFTER =
      "package p;\n\nclass A {\n  int f() {\n    return 2;\n  }\n}\n";

  @TempDir Path dir;
  private Git git;

  @BeforeEach
  void init() throws Exception {
    git = Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call();
  }

  @AfterEach
  void close() {
    git.close();
  }

  private RevCommit commit(Map<String, String> files) throws Exception {
    for (Map.Entry<String, String> file : files.entrySet()) {
      Path path = dir.resolve(file.getKey());
      Files.createDirectories(path.getParent());
      Files.writeString(path, file.getValue());
    }
    git.add().addFilepattern(".").call();
    PersonIdent who = new PersonIdent("test", "test@example.com");
    return git.commit().setMessage("c").setAuthor(who).setCommitter(who).call();
  }

  private RevCommit baseline() throws Exception {
    return commit(
        Map.of(POM, "<project/>", MAIN, A_BEFORE, TEST, "package p;\n\nclass ATest {}\n"));
  }

  private RevCommit deleteAndCommit(String... paths) throws Exception {
    for (String path : paths) {
      Files.delete(dir.resolve(path));
      git.rm().addFilepattern(path).call();
    }
    PersonIdent who = new PersonIdent("test", "test@example.com");
    return git.commit().setMessage("delete").setAuthor(who).setCommitter(who).call();
  }

  private Optional<List<ChangedFile>> candidate(RevCommit parent, RevCommit child)
      throws IOException {
    try (DiffFormatter diff = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
      diff.setRepository(git.getRepository());
      return CommitMiner.candidateFiles(git.getRepository(), diff, parent, child);
    }
  }

  private static Map<String, String> files(String... pathsAndContents) {
    Map<String, String> files = new LinkedHashMap<>();
    for (int i = 0; i < pathsAndContents.length; i += 2) {
      files.put(pathsAndContents[i], pathsAndContents[i + 1]);
    }
    return files;
  }

  /** A class with {@code n} extra statements added to the method body. */
  private static String withExtraLines(String className, int n) {
    StringBuilder body = new StringBuilder();
    for (int i = 0; i < n; i++) {
      body.append("    int x").append(i).append(" = ").append(i).append(";\n");
    }
    return "package p;\n\nclass "
        + className
        + " {\n  int f() {\n"
        + body
        + "    return 1;\n  }\n}\n";
  }

  @Test
  void acceptsSmallMainJavaChange() throws Exception {
    RevCommit parent = baseline();
    RevCommit child = commit(files(MAIN, A_AFTER));
    assertEquals(Optional.of(List.of(new ChangedFile(MAIN, 1, 1))), candidate(parent, child));
  }

  @Test
  void acceptsJavaFileAddition() throws Exception {
    RevCommit parent = baseline();
    RevCommit child = commit(files(OTHER_MAIN, "package p;\nclass B {}\n"));

    assertEquals(Optional.of(List.of(new ChangedFile(OTHER_MAIN, 2, 0))), candidate(parent, child));
  }

  @Test
  void acceptsJavaFileDeletion() throws Exception {
    RevCommit parent =
        commit(
            files(
                POM,
                "<project/>",
                MAIN,
                A_BEFORE,
                TEST,
                "package p;\n\nclass ATest {}\n",
                OTHER_MAIN,
                "package p;\nclass B {}\n"));
    RevCommit child = deleteAndCommit(OTHER_MAIN);

    assertEquals(Optional.of(List.of(new ChangedFile(OTHER_MAIN, 0, 2))), candidate(parent, child));
  }

  @Test
  void rejectsChangeTouchingTests() throws Exception {
    RevCommit parent = baseline();
    RevCommit child = commit(files(MAIN, A_AFTER, TEST, "package p;\n\nclass ATest { int y; }\n"));
    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void rejectsChangeThatDeletesTestFile() throws Exception {
    RevCommit parent = baseline();
    Files.writeString(dir.resolve(MAIN), A_AFTER);
    git.add().addFilepattern(MAIN).call();
    RevCommit child = deleteAndCommit(TEST);

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void rejectsChangeTouchingBuildFile() throws Exception {
    RevCommit parent = baseline();
    RevCommit child = commit(files(MAIN, A_AFTER, POM, "<project><!-- x --></project>"));
    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void rejectsCommentAndFormattingOnlyChange() throws Exception {
    RevCommit parent = baseline();
    RevCommit child =
        commit(
            files(
                MAIN, "package p;\n\n// note\nclass A {\n  /* why */ int f() { return 1; }\n}\n"));
    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void handlesEmptyCommit() throws Exception {
    RevCommit parent = baseline();
    PersonIdent who = new PersonIdent("test", "test@example.com");
    RevCommit child =
        git.commit()
            .setMessage("empty")
            .setAuthor(who)
            .setCommitter(who)
            .setAllowEmpty(true)
            .call();

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void handlesFileWithoutTrailingNewline() throws Exception {
    String beforeWithoutTrailingNewline =
        "package p;\n\nclass A {\n  int f() {\n    return 1;\n  }\n}";
    RevCommit parent = commit(files(POM, "<project/>", MAIN, beforeWithoutTrailingNewline));
    String changedWithoutTrailingNewline =
        "package p;\n\nclass A {\n  int f() {\n    return 2;\n  }\n}";
    RevCommit child = commit(files(MAIN, changedWithoutTrailingNewline));

    assertEquals(Optional.of(List.of(new ChangedFile(MAIN, 1, 1))), candidate(parent, child));
  }

  @Test
  void acceptsExactlyNineteenChangedJavaLines() throws Exception {
    RevCommit parent = baseline();
    RevCommit child = commit(files(MAIN, withExtraLines("A", 19)));

    assertEquals(Optional.of(List.of(new ChangedFile(MAIN, 19, 0))), candidate(parent, child));
  }

  @Test
  void rejectsExactlyTwentyChangedJavaLines() throws Exception {
    RevCommit parent = baseline();
    RevCommit child = commit(files(MAIN, withExtraLines("A", 20)));

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void rejectsLimitSpreadAcrossMultipleJavaFiles() throws Exception {
    RevCommit parent =
        commit(files(POM, "<project/>", MAIN, A_BEFORE, OTHER_MAIN, withExtraLines("B", 0)));
    RevCommit child =
        commit(files(MAIN, withExtraLines("A", 10), OTHER_MAIN, withExtraLines("B", 10)));

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void acceptsMultipleJavaFilesBelowCombinedLimit() throws Exception {
    RevCommit parent =
        commit(files(POM, "<project/>", MAIN, A_BEFORE, OTHER_MAIN, withExtraLines("B", 0)));
    RevCommit child =
        commit(files(MAIN, withExtraLines("A", 5), OTHER_MAIN, withExtraLines("B", 5)));

    assertEquals(
        Optional.of(List.of(new ChangedFile(MAIN, 5, 0), new ChangedFile(OTHER_MAIN, 5, 0))),
        candidate(parent, child));
  }

  @Test
  void rejectsRepoWithoutRootBuildFile() throws Exception {
    RevCommit parent = commit(files(MAIN, A_BEFORE));
    RevCommit child = commit(files(MAIN, A_AFTER));
    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void acceptsGradleBuildFiles() throws Exception {
    RevCommit parent = commit(files("build.gradle.kts", "plugins { java }", MAIN, A_BEFORE));
    RevCommit child = commit(files(MAIN, A_AFTER));
    assertTrue(candidate(parent, child).isPresent());
  }

  @Test
  void rejectsGeneratedOnlyChange() throws Exception {
    String generated = "src/generated/java/p/G.java";
    RevCommit parent = commit(files(POM, "<project/>", MAIN, A_BEFORE, generated, "class G {}"));
    RevCommit child = commit(files(generated, "class G { int x; }"));
    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void rejectsNestedTestSourceChange() throws Exception {
    String nestedTest = "module-a/src/test/java/p/ATest.java";
    RevCommit parent =
        commit(files(POM, "<project/>", MAIN, A_BEFORE, nestedTest, "class ATest {}\n"));
    RevCommit child = commit(files(MAIN, A_AFTER, nestedTest, "class ATest { int changed; }\n"));

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void rejectsTestsDirectoryChange() throws Exception {
    String testsFile = "module-a/tests/p/ATest.java";
    RevCommit parent =
        commit(files(POM, "<project/>", MAIN, A_BEFORE, testsFile, "class ATest {}\n"));
    RevCommit child = commit(files(MAIN, A_AFTER, testsFile, "class ATest { int changed; }\n"));

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void doesNotTreatContestDirectoryAsTestDirectory() throws Exception {
    String contestSource = "src/main/java/contest/A.java";
    RevCommit parent = commit(files(POM, "<project/>", contestSource, A_BEFORE));
    RevCommit child = commit(files(contestSource, A_AFTER));

    assertEquals(
        Optional.of(List.of(new ChangedFile(contestSource, 1, 1))), candidate(parent, child));
  }

  @Test
  void rejectsNestedGeneratedSourceOnlyChange() throws Exception {
    String generated = "module-a/target/generated/sources/p/G.java";
    RevCommit parent = commit(files(POM, "<project/>", MAIN, A_BEFORE, generated, "class G {}\n"));
    RevCommit child = commit(files(generated, "class G { int changed; }\n"));

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void acceptsRealCodeWhenGeneratedCodeAlsoChanges() throws Exception {
    String generated = "module-a/target/generated/sources/p/G.java";
    RevCommit parent = commit(files(POM, "<project/>", MAIN, A_BEFORE, generated, "class G {}\n"));
    RevCommit child = commit(files(MAIN, A_AFTER, generated, "class G { int changed; }\n"));

    Optional<List<ChangedFile>> result = candidate(parent, child);
    assertTrue(result.isPresent());
    assertTrue(result.get().contains(new ChangedFile(MAIN, 1, 1)));
    assertTrue(result.get().contains(new ChangedFile(generated, 1, 1)));
  }

  @Test
  void rejectsNestedPomChange() throws Exception {
    String nestedPom = "module-a/pom.xml";
    RevCommit parent = commit(files(POM, "<project/>", MAIN, A_BEFORE, nestedPom, "<project/>\n"));
    RevCommit child =
        commit(files(MAIN, A_AFTER, nestedPom, "<project><version>2</version></project>\n"));

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void rejectsGradlePropertiesChange() throws Exception {
    String gradleProperties = "gradle.properties";
    RevCommit parent =
        commit(files(POM, "<project/>", MAIN, A_BEFORE, gradleProperties, "version=1\n"));
    RevCommit child = commit(files(MAIN, A_AFTER, gradleProperties, "version=2\n"));

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void rejectsSettingsGradleKtsChange() throws Exception {
    String settings = "settings.gradle.kts";
    RevCommit parent =
        commit(files(POM, "<project/>", MAIN, A_BEFORE, settings, "rootProject.name = \"one\"\n"));
    RevCommit child = commit(files(MAIN, A_AFTER, settings, "rootProject.name = \"two\"\n"));

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void acceptsRepositoryWithParentAndChildBuildFilesUnchanged() throws Exception {
    RevCommit parent = baseline();
    RevCommit child = commit(files(MAIN, A_AFTER));

    assertEquals(Optional.of(List.of(new ChangedFile(MAIN, 1, 1))), candidate(parent, child));
  }

  @Test
  void rejectsWhenBuildFileRemovedInChild() throws Exception {
    RevCommit parent = baseline();
    RevCommit child = deleteAndCommit(POM);

    assertTrue(candidate(parent, child).isEmpty());
  }

  @Test
  void rejectsWhenBuildFileAddedOnlyInChild() throws Exception {
    RevCommit parent = commit(files(MAIN, A_BEFORE));
    RevCommit child = commit(files(POM, "<project/>", MAIN, A_AFTER));

    assertTrue(candidate(parent, child).isEmpty());
  }
}

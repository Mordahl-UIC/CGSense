package cgsense.tester.agent;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Receives suite lifecycle events at the test runner boundary, before fork shutdown. */
public final class SuiteCompletionListener implements ClassFileTransformer {
  private static final String CALLBACK = "cgsense/tester/agent/SuiteCompletionListener";

  public static void started() {
    try {
      Dumper.suiteStarted();
    } catch (Throwable error) {
      System.err.println("[dyncg] suite-start checkpoint failed: " + error);
    }
  }

  public static void finished() {
    try {
      Dumper.suiteFinished();
    } catch (Throwable error) {
      System.err.println("[dyncg] suite-completion checkpoint failed: " + error);
    }
  }

  @Override
  public byte[] transform(
      ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] bytes) {
    if (name == null || redefined != null) {
      return null;
    }
    boolean surefire =
        name.equals("org/apache/maven/surefire/junitplatform/JUnitPlatformProvider")
            || name.equals("org/apache/maven/surefire/junit4/JUnit4Provider")
            || name.equals("org/apache/maven/surefire/junitcore/JUnitCoreProvider")
            || name.equals("org/apache/maven/surefire/junit/JUnit3Provider")
            || name.equals("org/apache/maven/surefire/testng/TestNGProvider");
    boolean gradle = name.equals("org/gradle/api/internal/tasks/testing/worker/TestWorker");
    if (!surefire && !gradle) {
      return null;
    }
    try {
      ClassReader reader = new ClassReader(bytes);
      ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
      reader.accept(
          new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                int access,
                String method,
                String descriptor,
                String signature,
                String[] exceptions) {
              MethodVisitor visitor =
                  super.visitMethod(access, method, descriptor, signature, exceptions);
              boolean matches =
                  surefire
                      ? method.equals("invoke") && descriptor.startsWith("(Ljava/lang/Object;)")
                      : method.equals("execute") && descriptor.endsWith("WorkerProcessContext;)V");
              if (!matches) {
                return visitor;
              }
              return new MethodVisitor(Opcodes.ASM9, visitor) {
                @Override
                public void visitCode() {
                  super.visitCode();
                  super.visitMethodInsn(Opcodes.INVOKESTATIC, CALLBACK, "started", "()V", false);
                }

                @Override
                public void visitInsn(int opcode) {
                  if (opcode == Opcodes.ARETURN || opcode == Opcodes.RETURN) {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, CALLBACK, "finished", "()V", false);
                  }
                  super.visitInsn(opcode);
                }
              };
            }
          },
          0);
      return writer.toByteArray();
    } catch (Throwable error) {
      System.err.println(
          "[dyncg] cannot attach suite completion listener to " + name + ": " + error);
      return null;
    }
  }
}

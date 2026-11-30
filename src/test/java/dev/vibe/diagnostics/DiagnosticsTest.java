package dev.vibe.diagnostics;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import jdk.jfr.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class DiagnosticsTest {
  @TempDir Path dir;
  static final Path JAVA = Path.of(System.getProperty("java.home"), "bin", "java");
  static final Path JCMD = Path.of(System.getProperty("java.home"), "bin", "jcmd");

  Diagnostics service() throws Exception {
    return new Diagnostics(new Diagnostics.Config(dir, JCMD, null, null, 2, 1024 * 1024 * 16));
  }

  @Test
  void rejectsUnboundedAndInvalidCaptures() throws Exception {
    try (var d = service()) {
      assertThrows(IllegalArgumentException.class, () -> d.start(-1, "jfr", "cpu", 3));
      assertThrows(
          IllegalArgumentException.class,
          () -> d.start(ProcessHandle.current().pid(), "jfr", "cpu", 301));
      assertThrows(
          IllegalArgumentException.class,
          () -> d.start(ProcessHandle.current().pid(), "shell", "cpu", 3));
      assertThrows(
          IllegalArgumentException.class,
          () -> d.start(ProcessHandle.current().pid(), "async-profiler", "bogus", 3));
      assertThrows(IllegalArgumentException.class, () -> d.status("../../etc/passwd"));
    }
  }

  @Test
  void runnerBoundsOutputAndTimesOut() throws Exception {
    var runner = new CommandRunner();
    assertThrows(
        java.io.IOException.class,
        () ->
            runner.run(
                List.of(
                    JAVA.toString(),
                    "-cp",
                    System.getProperty("java.class.path"),
                    Workload.class.getName()),
                Duration.ofMillis(200)));
    String output = runner.run(List.of(JAVA.toString(), "-version"), Duration.ofSeconds(5));
    assertTrue(output.contains("version"));
  }

  @Name("diagnostics.Sentinel")
  static class Sentinel extends Event {
    int value = 42;
  }

  @Test
  void analyzesRealRecordingWithEventCountsAndDurations() throws Exception {
    Path file = dir.resolve("fixture.jfr");
    try (var r = new Recording()) {
      r.enable(Sentinel.class);
      r.enable("jdk.ThreadSleep").withThreshold(Duration.ZERO);
      r.start();
      new Sentinel().commit();
      Thread.sleep(25);
      r.stop();
      r.dump(file);
    }
    var report = new JfrAnalyzer().analyze(file, "all");
    assertTrue(((Number) report.get("eventsRead")).longValue() >= 2);
    assertEquals(1L, ((Map<?, ?>) report.get("eventCounts")).get("diagnostics.Sentinel"));
    assertTrue(report.containsKey("limitations"));
    assertThrows(IllegalArgumentException.class, () -> new JfrAnalyzer().analyze(file, "guess"));
  }

  @Test
  @Timeout(60)
  void capturesRealJvmAndStopsOnlyOwnedRecording() throws Exception {
    Process child =
        new ProcessBuilder(
                JAVA.toString(),
                "-cp",
                System.getProperty("java.class.path"),
                Workload.class.getName())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    try (var d = service()) {
      Thread.sleep(400);
      assertTrue(
          d.listProcesses().stream()
              .anyMatch(p -> ((Number) p.get("pid")).longValue() == child.pid()));
      assertTrue(d.jvmInfo(child.pid()).containsKey("vmVersion"));
      var runner = new CommandRunner();
      runner.run(
          List.of(
              JCMD.toString(), "" + child.pid(), "JFR.start", "name=unrelated", "settings=default"),
          Duration.ofSeconds(10));
      var capture = d.start(child.pid(), "jfr", "cpu", 30);
      String id = (String) capture.get("id");
      assertThrows(IllegalStateException.class, () -> d.start(child.pid(), "jfr", "cpu", 1));
      await(d, id, "RUNNING");
      d.stop(id);
      var done = await(d, id, "COMPLETED");
      assertNotNull(done.get("completedAt"));
      assertTrue(Files.size(Path.of((String) d.artifact(id, "recording").get("path"))) > 0);
      assertTrue(d.analyze(id, "all").containsKey("eventCounts"));
      var artifact = d.artifact(id, "report");
      assertTrue(d.readResource((String) artifact.get("uri")).contains("eventsRead"));
      Files.writeString(Path.of((String) artifact.get("path")), "x".repeat(256 * 1024 + 1));
      assertThrows(
          IllegalArgumentException.class, () -> d.readResource((String) artifact.get("uri")));
      assertThrows(IllegalArgumentException.class, () -> d.readResource("file:///etc/passwd"));
      assertThrows(IllegalArgumentException.class, () -> d.artifact(id, "../recording"));
      assertEquals("COMPLETED", d.stop(id).get("state"));
      String check =
          runner.run(
              List.of(JCMD.toString(), "" + child.pid(), "JFR.check"), Duration.ofSeconds(10));
      assertTrue(check.contains("unrelated"), check);
      runner.run(
          List.of(JCMD.toString(), "" + child.pid(), "JFR.stop", "name=unrelated"),
          Duration.ofSeconds(10));
      String timed = (String) d.start(child.pid(), "jfr", "cpu", 1).get("id");
      await(d, timed, "COMPLETED");
    } finally {
      child.destroyForcibly().waitFor();
    }
  }

  @Test
  @Timeout(30)
  void closingServiceStopsItsRecording() throws Exception {
    Process child =
        new ProcessBuilder(
                JAVA.toString(),
                "-cp",
                System.getProperty("java.class.path"),
                Workload.class.getName())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    try {
      Thread.sleep(300);
      var d = service();
      String id = (String) d.start(child.pid(), "jfr", "cpu", 30).get("id");
      await(d, id, "RUNNING");
      d.close();
      assertEquals("COMPLETED", d.status(id).get("state"));
      assertThrows(IllegalStateException.class, () -> d.start(child.pid(), "jfr", "cpu", 1));
    } finally {
      child.destroyForcibly().waitFor();
    }
  }

  @Test
  @Timeout(45)
  void immediateCloseDoesNotLeakStartingCapture() throws Exception {
    Process child =
        new ProcessBuilder(
                JAVA.toString(),
                "-cp",
                System.getProperty("java.class.path"),
                Workload.class.getName())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    try {
      Thread.sleep(300);
      for (int i = 0; i < 4; i++) {
        var d = service();
        String id = (String) d.start(child.pid(), "jfr", "cpu", 30).get("id");
        d.close();
        assertEquals("COMPLETED", d.status(id).get("state"), d.status(id).toString());
      }
    } finally {
      child.destroyForcibly().waitFor();
    }
  }

  @Test
  void rejectsPathsThatWouldChangeProfilerArguments() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Diagnostics(
                new Diagnostics.Config(dir.resolve("bad,path"), JCMD, null, null, 2, 1024 * 1024)));
  }

  @Test
  @Timeout(30)
  void enforcesGlobalConcurrencyLimitAndRecoversSlot() throws Exception {
    Process one =
        new ProcessBuilder(
                JAVA.toString(),
                "-cp",
                System.getProperty("java.class.path"),
                Workload.class.getName())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    Process two =
        new ProcessBuilder(
                JAVA.toString(),
                "-cp",
                System.getProperty("java.class.path"),
                Workload.class.getName())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    try (var d =
        new Diagnostics(new Diagnostics.Config(dir, JCMD, null, null, 1, 1024 * 1024 * 16))) {
      Thread.sleep(300);
      String id = (String) d.start(one.pid(), "jfr", "cpu", 30).get("id");
      assertThrows(IllegalStateException.class, () -> d.start(two.pid(), "jfr", "cpu", 1));
      d.stop(id);
      await(d, id, "COMPLETED");
      String next = (String) d.start(two.pid(), "jfr", "cpu", 1).get("id");
      await(d, next, "COMPLETED");
    } finally {
      one.destroyForcibly().waitFor();
      two.destroyForcibly().waitFor();
    }
  }

  @Test
  void runnerDrainsLargeOutputWithoutDeadlock() throws Exception {
    String out =
        new CommandRunner()
            .run(
                List.of(
                    JAVA.toString(),
                    "-cp",
                    System.getProperty("java.class.path"),
                    Spam.class.getName()),
                Duration.ofSeconds(10));
    assertEquals(64 * 1024, out.length());
  }

  public static class Spam {
    public static void main(String[] args) {
      System.out.print("x".repeat(2 * 1024 * 1024));
    }
  }

  static Map<String, Object> await(Diagnostics d, String id, String state) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      var s = d.status(id);
      if (state.equals(s.get("state"))) return s;
      if ("FAILED".equals(s.get("state"))) fail(s.toString());
      Thread.sleep(100);
    }
    throw new AssertionError(d.status(id));
  }

  public static class Workload {
    public static void main(String[] args) throws Exception {
      while (true) {
        double v = 0;
        for (int i = 0; i < 100000; i++) v += Math.sqrt(i);
        if (v == 0) System.err.println(v);
        Thread.sleep(5);
      }
    }
  }
}

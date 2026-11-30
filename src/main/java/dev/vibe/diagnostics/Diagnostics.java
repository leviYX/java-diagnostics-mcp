package dev.vibe.diagnostics;

import io.modelcontextprotocol.json.McpJsonDefaults;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** Owns recordings for this server session. Lifecycle operations serialize per capture. */
final class Diagnostics implements AutoCloseable {
  record Config(
      Path output, Path jcmd, Path asprof, Path converter, int maxConcurrent, long maxBytes) {
    Config {
      if (maxConcurrent < 1
          || maxConcurrent > 8
          || maxBytes < 1024 * 1024
          || maxBytes > 1024L * 1024 * 1024)
        throw new IllegalArgumentException("Invalid concurrency or byte limit");
    }

    static Config environment() {
      return new Config(
          Path.of(env("DIAG_OUTPUT_DIR", "recordings")),
          Path.of(
              env("JCMD_PATH", Path.of(System.getProperty("java.home"), "bin", "jcmd").toString())),
          optional("ASPROF_PATH"),
          optional("JFR_CONVERTER_JAR"),
          Integer.parseInt(env("DIAG_MAX_CONCURRENT", "2")),
          Long.parseLong(env("DIAG_MAX_BYTES", "67108864")));
    }

    private static Path optional(String key) {
      String v = System.getenv(key);
      return v == null || v.isBlank() ? null : Path.of(v).toAbsolutePath();
    }

    private static String env(String key, String fallback) {
      String v = System.getenv(key);
      return v == null || v.isBlank() ? fallback : v;
    }
  }

  enum State {
    STARTING,
    RUNNING,
    STOPPING,
    COMPLETED,
    FAILED
  }

  private static final class Capture {
    final String id = UUID.randomUUID().toString(), recordingName = "mcp_" + id.replace("-", "");
    final long pid;
    final Instant processStart;
    final String engine, event;
    final int duration;
    final Instant createdAt = Instant.now();
    final Path directory;
    State state = State.STARTING;
    Instant startedAt, completedAt;
    String error = "", warning = "";
    boolean owned, stopRequested;
    ScheduledFuture<?> timer;

    Capture(long pid, Instant identity, String engine, String event, int duration, Path root) {
      this.pid = pid;
      this.processStart = identity;
      this.engine = engine;
      this.event = event;
      this.duration = duration;
      this.directory = root.resolve(id);
    }

    Path recording() {
      return directory.resolve("recording.jfr");
    }

    boolean active() {
      return state == State.STARTING || state == State.RUNNING || state == State.STOPPING;
    }
  }

  private final Config config;
  private final Path root;
  private final CommandRunner commands = new CommandRunner();
  private final Map<String, Capture> captures = new ConcurrentHashMap<>();
  private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            var t = new Thread(r, "capture-watchdog");
            t.setDaemon(true);
            return t;
          });
  private boolean closed;

  Diagnostics(Config config) throws IOException {
    this.config = config;
    String outputPath = config.output().toAbsolutePath().toString();
    if (outputPath.indexOf('%') >= 0
        || outputPath.indexOf(',') >= 0
        || outputPath.indexOf('\n') >= 0
        || outputPath.indexOf('\r') >= 0
        || outputPath.indexOf('"') >= 0)
      throw new IllegalArgumentException(
          "Output path cannot contain comma, percent, quote or line break");
    if (!Files.isExecutable(config.jcmd()))
      throw new IllegalArgumentException("jcmd is not executable: " + config.jcmd());
    Files.createDirectories(config.output());
    root = Files.createTempDirectory(config.output().toAbsolutePath(), "session-");
    try {
      Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
    } catch (UnsupportedOperationException ignored) {
    }
    scheduler.scheduleWithFixedDelay(this::watch, 1, 1, TimeUnit.SECONDS);
  }

  Map<String, Object> capabilities() {
    var result = new LinkedHashMap<String, Object>();
    result.put("javaVersion", System.getProperty("java.version"));
    result.put("os", System.getProperty("os.name"));
    result.put("arch", System.getProperty("os.arch"));
    result.put("jcmd", config.jcmd().toString());
    result.put(
        "asyncProfilerConfigured", config.asprof() != null && Files.isExecutable(config.asprof()));
    result.put(
        "flamegraphConverterConfigured",
        config.converter() != null && Files.isRegularFile(config.converter()));
    result.put("engines", List.of("jfr", "async-profiler"));
    result.put("asyncProfilerEvents", List.of("cpu", "wall", "alloc"));
    result.put(
        "limits",
        Map.of(
            "durationSeconds",
            "1–300",
            "maxConcurrent",
            config.maxConcurrent(),
            "maxArtifactBytes",
            config.maxBytes(),
            "maxSessionCaptures",
            100));
    result.put("outputDirectory", root.toString());
    result.put(
        "note",
        "Configured paths do not guarantee target permissions/event support. Target attach and"
            + " event availability are checked on capture; local same-user JVM only.");
    return result;
  }

  List<Map<String, Object>> listProcesses() throws Exception {
    var result = new ArrayList<Map<String, Object>>();
    for (String line :
        commands
            .run(List.of(config.jcmd().toString(), "-l"), Duration.ofSeconds(10))
            .split("\\R")) {
      var parts = line.trim().split("\\s+", 2);
      if (parts.length > 0 && parts[0].matches("[0-9]+"))
        result.add(
            Map.of(
                "pid", Long.parseLong(parts[0]), "displayName", parts.length > 1 ? parts[1] : ""));
    }
    return result;
  }

  Map<String, Object> jvmInfo(long pid) throws Exception {
    target(pid);
    return Map.of(
        "pid",
        pid,
        "vmVersion",
        jcmd(pid, "VM.version"),
        "vmFlags",
        jcmd(pid, "VM.flags"),
        "recordings",
        jcmd(pid, "JFR.check"));
  }

  synchronized Map<String, Object> start(long pid, String engine, String event, int duration)
      throws Exception {
    if (closed) throw new IllegalStateException("Server is closed");
    if (!Set.of("jfr", "async-profiler").contains(engine))
      throw new IllegalArgumentException("engine must be jfr or async-profiler");
    if (duration < 1 || duration > 300)
      throw new IllegalArgumentException("duration must be 1–300 seconds");
    if (!Set.of("cpu", "wall", "alloc").contains(event))
      throw new IllegalArgumentException("event must be cpu, wall or alloc");
    if (engine.equals("jfr") && !event.equals("cpu"))
      throw new IllegalArgumentException(
          "JFR uses profile settings; omit event or use cpu. For wall/alloc profiling use"
              + " async-profiler.");
    Instant identity = target(pid);
    if (engine.equals("async-profiler")
        && (config.asprof() == null || !Files.isExecutable(config.asprof())))
      throw new IllegalArgumentException(
          "async-profiler is unavailable; install it and set ASPROF_PATH");
    if (captures.size() >= 100)
      throw new IllegalStateException("Session limit of 100 captures reached; restart server");
    long active = 0;
    for (var c : captures.values())
      synchronized (c) {
        if (c.active()) {
          active++;
          if (c.pid == pid)
            throw new IllegalStateException("A capture is already active on this PID");
        }
      }
    if (active >= config.maxConcurrent())
      throw new IllegalStateException("Concurrent capture limit reached");
    var c = new Capture(pid, identity, engine, event, duration, root);
    Files.createDirectory(c.directory);
    captures.put(c.id, c);
    var result = snapshot(c);
    workers.submit(() -> begin(c));
    return result;
  }

  private void begin(Capture c) {
    synchronized (c) {
      if (c.state != State.STARTING) return;
      try {
        sameTarget(c);
        if (c.engine.equals("jfr")) {
          // duration and maxsize also constrain the JVM recording if the MCP process is killed.
          jcmd(
              c.pid,
              "JFR.start",
              "name=" + c.recordingName,
              "settings=profile",
              "duration=" + c.duration + "s",
              "maxsize=" + config.maxBytes(),
              "filename=" + quoteJcmd(c.recording()));
        } else {
          String status = asprof(c.pid, "status");
          if (!status.toLowerCase(Locale.ROOT).contains("not active"))
            throw new IOException("Another async-profiler session may be active: " + status);
          var args =
              new ArrayList<String>(
                  List.of(
                      "start",
                      "-e",
                      c.event,
                      "--timeout",
                      "" + c.duration,
                      "-o",
                      "jfr",
                      "-f",
                      c.recording().toString()));
          asprof(c.pid, args.toArray(String[]::new));
        }
        c.owned = true;
        c.startedAt = Instant.now();
        c.state = State.RUNNING;
        c.timer =
            scheduler.schedule(() -> workers.submit(() -> finish(c)), c.duration, TimeUnit.SECONDS);
      } catch (Exception e) {
        fail(c, e);
      }
    }
  }

  Map<String, Object> status(String id) {
    var c = capture(id);
    synchronized (c) {
      return snapshot(c);
    }
  }

  List<Map<String, Object>> listCaptures() {
    return captures.values().stream()
        .sorted(Comparator.comparing(c -> c.createdAt))
        .map(
            c -> {
              synchronized (c) {
                return snapshot(c);
              }
            })
        .toList();
  }

  Map<String, Object> stop(String id) {
    var c = capture(id);
    synchronized (c) {
      if (c.active() && !c.stopRequested) {
        c.stopRequested = true;
        workers.submit(() -> finish(c));
      }
      return snapshot(c);
    }
  }

  private void finish(Capture c) {
    synchronized (c) {
      if (c.state == State.STARTING) begin(c);
      if (!c.active()) return;
      c.state = State.STOPPING;
      if (c.timer != null) c.timer.cancel(false);
      try {
        if (c.owned) {
          sameTarget(c);
          if (c.engine.equals("jfr")) {
            String recordings = jcmd(c.pid, "JFR.check");
            if (recordings.contains("name=" + c.recordingName + " "))
              jcmd(
                  c.pid,
                  "JFR.stop",
                  "name=" + c.recordingName,
                  "filename=" + quoteJcmd(c.recording()));
          } else {
            String s = asprof(c.pid, "status");
            if (!s.toLowerCase(Locale.ROOT).contains("not active"))
              asprof(c.pid, "stop", "-o", "jfr", "-f", c.recording().toString());
          }
          c.owned = false;
        }
        if (!Files.isRegularFile(c.recording()) || Files.size(c.recording()) == 0)
          throw new IOException(
              "Recording was not produced; target may have exited or attach failed");
        if (Files.size(c.recording()) > config.maxBytes()) {
          Files.delete(c.recording());
          throw new IOException("Recording exceeded artifact size limit and was removed");
        }
        if (c.engine.equals("async-profiler") && config.converter() != null) {
          try {
            Path html = c.directory.resolve("flamegraph.html");
            commands.run(
                List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx256m",
                    "-jar",
                    config.converter().toString(),
                    "--" + c.event,
                    c.recording().toString(),
                    html.toString()),
                Duration.ofSeconds(30));
            if (Files.size(html) > config.maxBytes()) {
              Files.delete(html);
              throw new IOException("Flamegraph exceeded size limit");
            }
          } catch (Exception e) {
            c.warning = "Flamegraph conversion failed: " + e.getMessage();
          }
        }
        c.state = State.COMPLETED;
        c.completedAt = Instant.now();
      } catch (Exception e) {
        fail(c, e);
      }
    }
  }

  private void watch() {
    for (var c : captures.values()) {
      // Avoid blocking the timer thread on an attach operation.
      workersSubmitWatch(c);
    }
  }

  private void workersSubmitWatch(Capture c) {
    try {
      workers.submit(
          () -> {
            synchronized (c) {
              if (c.state != State.RUNNING) return;
              try {
                if (!ProcessHandle.of(c.pid).map(ProcessHandle::isAlive).orElse(false)) {
                  finish(c);
                  return;
                }
                if (Files.exists(c.recording()) && Files.size(c.recording()) > config.maxBytes()) {
                  c.warning = "Size limit triggered early stop";
                  finish(c);
                }
              } catch (Exception e) {
                fail(c, e);
              }
            }
          });
    } catch (RejectedExecutionException ignored) {
    }
  }

  Map<String, Object> analyze(String id, String focus) throws Exception {
    var c = capture(id);
    synchronized (c) {
      if (c.state != State.COMPLETED)
        throw new IllegalStateException("Capture must be COMPLETED before analysis");
      var report = new JfrAnalyzer().analyze(c.recording(), focus);
      report.put("captureId", c.id);
      report.put("engine", c.engine);
      report.put("event", c.engine.equals("jfr") ? "JFR profile settings" : c.event);
      String json = McpJsonDefaults.getMapper().writeValueAsString(report);
      Files.writeString(c.directory.resolve("report.json"), json);
      return report;
    }
  }

  Map<String, Object> artifact(String id, String kind) throws IOException {
    var c = capture(id);
    synchronized (c) {
      Path path = artifactPath(c, kind);
      if (c.state != State.COMPLETED || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        throw new IllegalArgumentException(
            "Artifact is unavailable; recording needs completion, report needs analysis, flamegraph"
                + " needs async-profiler and converter");
      return Map.of(
          "captureId",
          id,
          "kind",
          kind,
          "path",
          path.toString(),
          "uri",
          "diagnostics://captures/" + id + "/" + kind,
          "fileUri",
          path.toUri().toString(),
          "mimeType",
          mime(kind),
          "bytes",
          Files.size(path));
    }
  }

  String readResource(String uri) throws IOException {
    String prefix = "diagnostics://captures/";
    if (!uri.startsWith(prefix)) throw new IllegalArgumentException("Unknown resource URI");
    String[] parts = uri.substring(prefix.length()).split("/", -1);
    if (parts.length != 2) throw new IllegalArgumentException("Invalid resource URI");
    var info = artifact(parts[0], parts[1]);
    if (parts[1].equals("recording")) return McpJsonDefaults.getMapper().writeValueAsString(info);
    Path path = Path.of((String) info.get("path"));
    if (Files.size(path) > 256 * 1024)
      throw new IllegalArgumentException(
          "Resource exceeds 256 KiB inline limit; use get_artifact fileUri locally");
    return Files.readString(path);
  }

  private Path artifactPath(Capture c, String kind) {
    return c.directory.resolve(
        switch (kind) {
          case "recording" -> "recording.jfr";
          case "report" -> "report.json";
          case "flamegraph" -> "flamegraph.html";
          default ->
              throw new IllegalArgumentException("kind must be recording, report or flamegraph");
        });
  }

  static String mime(String kind) {
    return switch (kind) {
      case "flamegraph" -> "text/html";
      case "report" -> "application/json";
      default -> "application/octet-stream";
    };
  }

  private Capture capture(String id) {
    var c = captures.get(id);
    if (c == null) throw new IllegalArgumentException("Unknown capture ID");
    return c;
  }

  private Instant target(long pid) {
    if (pid <= 0 || pid == ProcessHandle.current().pid())
      throw new IllegalArgumentException(
          "PID must be a positive local target JVM other than this MCP server");
    var process =
        ProcessHandle.of(pid)
            .filter(ProcessHandle::isAlive)
            .orElseThrow(() -> new IllegalArgumentException("Target process is not alive"));
    return process
        .info()
        .startInstant()
        .orElseThrow(
            () -> new IllegalArgumentException("Cannot establish target process identity"));
  }

  private void sameTarget(Capture c) {
    if (!target(c.pid).equals(c.processStart))
      throw new IllegalStateException("Target process exited or PID was reused");
  }

  private String jcmd(long pid, String... args) throws Exception {
    var cmd = new ArrayList<String>(List.of(config.jcmd().toString(), "" + pid));
    cmd.addAll(List.of(args));
    String out = commands.run(cmd, Duration.ofSeconds(15));
    if (out.contains("Exception")
        || out.contains("Could not")
        || out.contains("Unknown diagnostic command")
        || out.contains("Error:")) throw new IOException(out);
    return out;
  }

  private String asprof(long pid, String... args) throws Exception {
    var cmd = new ArrayList<String>();
    cmd.add(config.asprof().toString());
    cmd.addAll(List.of(args));
    cmd.add("" + pid);
    return commands.run(cmd, Duration.ofSeconds(15));
  }

  private static String quoteJcmd(Path p) {
    String s = p.toString();
    if (s.contains("\n") || s.contains("\r") || s.contains("\""))
      throw new IllegalArgumentException("Unsupported recording path characters");
    return "\"" + s + "\"";
  }

  private void fail(Capture c, Exception e) {
    c.state = State.FAILED;
    c.error = e.getClass().getSimpleName() + ": " + e.getMessage();
    c.completedAt = Instant.now();
    if (c.timer != null) c.timer.cancel(false);
  }

  private Map<String, Object> snapshot(Capture c) {
    var m = new LinkedHashMap<String, Object>();
    m.put("id", c.id);
    m.put("pid", c.pid);
    m.put("engine", c.engine);
    m.put("event", c.event);
    m.put("durationSeconds", c.duration);
    m.put("state", c.state.toString());
    m.put("createdAt", c.createdAt.toString());
    if (c.startedAt != null) m.put("startedAt", c.startedAt.toString());
    if (c.completedAt != null) m.put("completedAt", c.completedAt.toString());
    if (!c.error.isEmpty()) m.put("error", c.error);
    if (!c.warning.isEmpty()) m.put("warning", c.warning);
    m.put("stopRequested", c.stopRequested);
    return m;
  }

  @Override
  public void close() {
    synchronized (this) {
      if (closed) return;
      closed = true;
    }
    for (var c : captures.values()) finish(c);
    scheduler.shutdownNow();
    workers.shutdown();
    try {
      if (!workers.awaitTermination(45, TimeUnit.SECONDS)) workers.shutdownNow();
    } catch (InterruptedException e) {
      workers.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }
}

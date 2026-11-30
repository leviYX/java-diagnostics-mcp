package dev.vibe.diagnostics;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.*;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.*;
import java.util.*;

/** MCP adapter. stdout belongs exclusively to the stdio transport. */
public final class Main {
  public static void main(String[] args) throws Exception {
    var diagnostics = new Diagnostics(Diagnostics.Config.environment());
    // EOF must release owned recordings just like a normal process shutdown.
    var input =
        new FilterInputStream(System.in) {
          @Override
          public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n < 0) diagnostics.close();
            return n;
          }
        };
    var transport =
        new StdioServerTransportProvider(McpJsonDefaults.getMapper(), input, System.out, 64 * 1024);
    var builder =
        McpServer.sync(transport)
            .serverInfo("java-diagnostics-mcp", "0.1.0")
            .instructions(
                "Local JVM diagnostics. Discover PID first. Start a bounded capture, poll status"
                    + " until COMPLETED, then analyze and get artifacts. Raw recordings stay local;"
                    + " reports are evidence, not proof of root cause.")
            .capabilities(
                McpSchema.ServerCapabilities.builder()
                    .tools(false)
                    .resources(false, false)
                    .build());
    add(
        builder,
        "get_capabilities",
        "Inspect local tools and capture limits",
        Map.of(),
        List.of(),
        a -> diagnostics.capabilities());
    add(
        builder,
        "list_java_processes",
        "Discover local Java PIDs (may include process arguments)",
        Map.of(),
        List.of(),
        a -> Map.of("processes", diagnostics.listProcesses()));
    add(
        builder,
        "get_jvm_info",
        "Inspect JVM version, flags and active JFR recordings",
        Map.of("pid", pid()),
        List.of("pid"),
        a -> diagnostics.jvmInfo(number(a, "pid", null)));
    add(
        builder,
        "start_capture",
        "Start asynchronous bounded capture. JFR uses profile settings; async-profiler supports"
            + " cpu/wall/alloc.",
        Map.of(
            "pid",
            pid(),
            "engine",
            choice("jfr", "async-profiler"),
            "event",
            choice("cpu", "wall", "alloc"),
            "duration",
            Map.of("type", "integer", "minimum", 1, "maximum", 300, "default", 30)),
        List.of("pid", "engine"),
        a ->
            diagnostics.start(
                number(a, "pid", null),
                string(a, "engine", null),
                string(a, "event", "cpu"),
                Math.toIntExact(number(a, "duration", 30L))));
    add(
        builder,
        "list_captures",
        "List captures created in this server session",
        Map.of(),
        List.of(),
        a -> Map.of("captures", diagnostics.listCaptures()));
    add(
        builder,
        "get_capture_status",
        "Get state and error details",
        Map.of("task_id", text()),
        List.of("task_id"),
        a -> diagnostics.status(string(a, "task_id", null)));
    add(
        builder,
        "stop_capture",
        "Request stop of this server's capture; poll until terminal state",
        Map.of("task_id", text()),
        List.of("task_id"),
        a -> diagnostics.stop(string(a, "task_id", null)));
    add(
        builder,
        "analyze_capture",
        "Summarize completed JFR or async-profiler recording; saves report.json",
        Map.of(
            "capture_id",
            text(),
            "focus",
            choice("all", "cpu", "wall", "alloc", "gc", "locks", "io")),
        List.of("capture_id"),
        a -> diagnostics.analyze(string(a, "capture_id", null), string(a, "focus", "all")));
    add(
        builder,
        "get_artifact",
        "Get artifact metadata and local file URI; recording/report/flamegraph",
        Map.of("capture_id", text(), "artifact_type", choice("recording", "report", "flamegraph")),
        List.of("capture_id", "artifact_type"),
        a -> diagnostics.artifact(string(a, "capture_id", null), string(a, "artifact_type", null)));
    builder.resourceTemplates(
        new McpServerFeatures.SyncResourceTemplateSpecification(
            McpSchema.ResourceTemplate.builder(
                    "diagnostics://captures/{captureId}/{kind}", "capture-artifact")
                .description(
                    "Known capture artifacts only. Binary recordings return JSON metadata; text"
                        + " limited to 256 KiB.")
                .build(),
            (exchange, request) -> {
              try {
                String uri = request.uri();
                String kind = uri.substring(uri.lastIndexOf('/') + 1);
                return new McpSchema.ReadResourceResult(
                    List.of(
                        new McpSchema.TextResourceContents(
                            uri,
                            kind.equals("recording") ? "application/json" : Diagnostics.mime(kind),
                            diagnostics.readResource(uri),
                            null)),
                    null);
              } catch (Exception e) {
                throw new IllegalArgumentException(e.getMessage(), e);
              }
            }));
    var server = builder.build();
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  diagnostics.close();
                  server.close();
                },
                "diagnostics-shutdown"));
  }

  @FunctionalInterface
  interface Handler {
    Map<String, Object> call(Map<String, Object> args) throws Exception;
  }

  private static void add(
      McpServer.SyncSpecification<?> builder,
      String name,
      String description,
      Map<String, Object> properties,
      List<String> required,
      Handler handler) {
    var schema =
        Map.<String, Object>of(
            "type",
            "object",
            "properties",
            properties,
            "required",
            required,
            "additionalProperties",
            false);
    builder.tools(
        new McpServerFeatures.SyncToolSpecification(
            McpSchema.Tool.builder(name, schema).description(description).build(),
            (exchange, request) -> {
              try {
                Map<String, Object> a =
                    request.arguments() == null ? Map.of() : request.arguments();
                if (!properties.keySet().containsAll(a.keySet()))
                  throw new IllegalArgumentException("Unknown arguments");
                var result = handler.call(a);
                return McpSchema.CallToolResult.builder()
                    .addTextContent(McpJsonDefaults.getMapper().writeValueAsString(result))
                    .structuredContent(result)
                    .isError(false)
                    .build();
              } catch (Exception e) {
                return McpSchema.CallToolResult.builder()
                    .addTextContent(e.getClass().getSimpleName() + ": " + e.getMessage())
                    .isError(true)
                    .build();
              }
            }));
  }

  static String string(Map<String, Object> a, String key, String fallback) {
    Object v = a.get(key);
    if (v == null && fallback != null) return fallback;
    if (!(v instanceof String s) || s.isBlank())
      throw new IllegalArgumentException(key + " must be a nonempty string");
    return (String) v;
  }

  static long number(Map<String, Object> a, String key, Long fallback) {
    Object v = a.get(key);
    if (v == null && fallback != null) return fallback;
    if (!(v instanceof Number n)
        || !Double.isFinite(n.doubleValue())
        || n.doubleValue() != n.longValue())
      throw new IllegalArgumentException(key + " must be an integer");
    return n.longValue();
  }

  private static Map<String, Object> text() {
    return Map.of("type", "string", "minLength", 1);
  }

  private static Map<String, Object> pid() {
    return Map.of("type", "integer", "minimum", 1);
  }

  private static Map<String, Object> choice(String... items) {
    return Map.of("type", "string", "enum", List.of(items));
  }
}

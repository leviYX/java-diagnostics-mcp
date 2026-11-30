package dev.vibe.diagnostics;

import java.io.IOException;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import jdk.jfr.consumer.*;

/** Streaming, bounded aggregation. No raw stack/event dump is sent to the model. */
final class JfrAnalyzer {
  static final Set<String> FOCUSES = Set.of("all", "cpu", "wall", "alloc", "gc", "locks", "io");
  private static final int MAX_KEYS = 10_000;
  private static final long MAX_EVENTS = 2_000_000;

  Map<String, Object> analyze(Path path, String focus) throws IOException {
    if (!FOCUSES.contains(focus))
      throw new IllegalArgumentException("focus must be one of " + FOCUSES);
    var counts = new TreeMap<String, Long>();
    var cpu = new HashMap<String, Long>();
    var wall = new HashMap<String, Long>();
    var alloc = new HashMap<String, Long>();
    var waits = new HashMap<String, Long>();
    long events = 0, gcCount = 0, gcNanos = 0, sampledBytes = 0;
    Instant first = null, last = null;
    boolean truncated = false;
    try (var file = new RecordingFile(path)) {
      while (file.hasMoreEvents()) {
        if (events >= MAX_EVENTS) {
          truncated = true;
          break;
        }
        var e = file.readEvent();
        events++;
        String name = e.getEventType().getName();
        add(counts, name, 1);
        if (first == null || e.getStartTime().isBefore(first)) first = e.getStartTime();
        if (last == null || e.getEndTime().isAfter(last)) last = e.getEndTime();
        if (name.equals("jdk.ExecutionSample") || name.equals("jdk.NativeMethodSample"))
          add(cpu, stack(e), 1);
        if (name.equals("profiler.WallClockSample"))
          add(wall, stack(e), e.hasField("samples") ? e.getLong("samples") : 1);
        if (name.equals("jdk.ObjectAllocationSample")) {
          long weight = e.hasField("weight") ? e.getLong("weight") : 0;
          sampledBytes += weight;
          add(alloc, stack(e), weight);
        }
        if (name.equals("jdk.ObjectAllocationInNewTLAB")
            || name.equals("jdk.ObjectAllocationOutsideTLAB")) {
          long bytes = e.hasField("tlabSize") ? e.getLong("tlabSize") : e.getLong("allocationSize");
          sampledBytes += bytes;
          add(alloc, stack(e), bytes);
        }
        if (name.equals("jdk.GarbageCollection")) {
          gcCount++;
          gcNanos += e.hasField("sumOfPauses") ? e.getDuration("sumOfPauses").toNanos() : 0;
        }
        if (Set.of(
                "jdk.JavaMonitorEnter",
                "jdk.JavaMonitorWait",
                "jdk.ThreadPark",
                "jdk.SocketRead",
                "jdk.SocketWrite",
                "jdk.FileRead",
                "jdk.FileWrite",
                "jdk.ThreadSleep")
            .contains(name)) add(waits, name, e.getDuration().toNanos());
      }
    }
    var report = new LinkedHashMap<String, Object>();
    report.put("focus", focus);
    report.put("eventsRead", events);
    report.put("truncated", truncated);
    report.put("eventCounts", counts);
    report.put(
        "observedSpanSeconds", first == null ? 0 : Duration.between(first, last).toNanos() / 1e9);
    if (focus.equals("all") || focus.equals("cpu")) report.put("cpuHotStacks", top(cpu, "samples"));
    if (focus.equals("all") || focus.equals("wall"))
      report.put("wallHotStacks", top(wall, "samples"));
    if (focus.equals("all") || focus.equals("alloc"))
      report.put(
          "allocation",
          Map.of("estimatedOrSampledBytes", sampledBytes, "hotStacks", top(alloc, "bytes")));
    if (focus.equals("all") || focus.equals("gc"))
      report.put("gc", Map.of("collections", gcCount, "sumOfPausesMs", gcNanos / 1e6));
    if (Set.of("all", "locks", "io", "wall").contains(focus))
      report.put("recordedWaits", top(waits, "nanoseconds"));
    report.put(
        "limitations",
        List.of(
            "Missing events mean not observed or not enabled, not absence of a problem.",
            "CPU counts are stack samples, not elapsed time or request latency; wall counts are"
                + " separate.",
            "Allocation weights/TLAB sizes estimate allocation pressure, not retained heap or exact"
                + " per-object totals.",
            "Wait durations sum across threads and may exceed wall time; GC sumOfPauses excludes"
                + " concurrent work.",
            "Top 20 stacks; at most 10000 distinct stacks per category (additional keys grouped as"
                + " [other]); 2000000-event analysis limit.",
            "Evidence summaries do not establish a business-level root cause."));
    return report;
  }

  private static void add(Map<String, Long> m, String key, long value) {
    if (!m.containsKey(key) && m.size() >= MAX_KEYS) key = "[other]";
    m.merge(key, value, Long::sum);
  }

  private static List<Map<String, Object>> top(Map<String, Long> values, String unit) {
    long total = values.values().stream().mapToLong(Long::longValue).sum();
    return values.entrySet().stream()
        .sorted(
            Map.Entry.<String, Long>comparingByValue()
                .reversed()
                .thenComparing(Map.Entry.comparingByKey()))
        .limit(20)
        .map(
            e ->
                Map.<String, Object>of(
                    "stackOrEvent",
                    e.getKey(),
                    "value",
                    e.getValue(),
                    "unit",
                    unit,
                    "percent",
                    total == 0 ? 0 : e.getValue() * 100.0 / total))
        .toList();
  }

  private static String stack(RecordedEvent event) {
    var trace = event.getStackTrace();
    if (trace == null) return "[no stack]";
    var names = new ArrayList<String>();
    for (var frame : trace.getFrames().stream().limit(48).toList()) {
      var m = frame.getMethod();
      names.add(
          m.getType().getName()
              + "."
              + m.getName()
              + (frame.getLineNumber() > 0 ? ":" + frame.getLineNumber() : ""));
    }
    return String.join(" ← ", names);
  }
}

package dev.vibe.diagnostics;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;

/** Executes argument vectors without a shell; drains output even after the response limit. */
final class CommandRunner {
  private static final int OUTPUT_LIMIT = 64 * 1024;

  String run(List<String> command, Duration timeout) throws IOException, InterruptedException {
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    var output = new ByteArrayOutputStream();
    Thread reader =
        Thread.ofVirtual()
            .start(
                () -> {
                  try (var stream = process.getInputStream()) {
                    byte[] buffer = new byte[4096];
                    int n;
                    while ((n = stream.read(buffer)) != -1) {
                      synchronized (output) {
                        output.write(
                            buffer, 0, Math.min(n, Math.max(0, OUTPUT_LIMIT - output.size())));
                      }
                    }
                  } catch (IOException ignored) {
                    /* Process termination closes the pipe. */
                  }
                });
    try {
      if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS))
        throw new IOException(
            "Command timed out after " + timeout.toSeconds() + "s: " + command.getFirst());
      reader.join(1000);
      String result;
      synchronized (output) {
        result = output.toString(StandardCharsets.UTF_8);
      }
      if (process.exitValue() != 0)
        throw new IOException("Command failed (exit " + process.exitValue() + "): " + result);
      return result;
    } finally {
      if (process.isAlive()) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
      }
      reader.interrupt();
    }
  }
}

import java.util.concurrent.locks.LockSupport;

/** Deliberately consumes CPU and allocates; profile this process, not a production service. */
public class DiagnosticWorkload {
  static volatile Object sink;
  static volatile double result;

  public static void main(String[] args) throws Exception {
    System.out.println("DiagnosticWorkload PID=" + ProcessHandle.current().pid());
    var cpu =
        new Thread(
            () -> {
              while (!Thread.currentThread().isInterrupted()) {
                double n = 0;
                for (int i = 0; i < 100000; i++) n += Math.sqrt(i);
                result = n;
              }
            },
            "demo-cpu");
    cpu.setDaemon(true);
    cpu.start();
    while (true) {
      sink = new byte[128 * 1024];
      LockSupport.parkNanos(2_000_000);
    }
  }
}

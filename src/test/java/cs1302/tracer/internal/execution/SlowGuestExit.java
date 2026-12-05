package cs1302.tracer.internal.execution;

/**
 * Guest source that exits slowly after its JVM posts VMDeath. HotSpot's exit waits at least 300 ms for threads still
 * in native code, such as this daemon blocked in {@code accept}, which is longer than the tracer's former 200 ms exit
 * wait (#73).
 */
public final class SlowGuestExit {

    private SlowGuestExit() {
    }

    /**
     * Returns a complete {@code Main} class whose {@code main} exits slowly.
     *
     * @param code Status passed to {@code System.exit}.
     * @return Java source.
     */
    public static String program(int code) {
        return """
                public class Main {
                    public static void main(String[] args) {
                        try {
                            var server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
                            Thread waiter = new Thread(() -> { try { server.accept(); } catch (Exception e) { } });
                            waiter.setDaemon(true);
                            waiter.start();
                            Thread.sleep(200);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                        System.exit(%d);
                    }
                }
                """.formatted(code);
    }
}

import java.io.*;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import javax.management.MBeanServer;
import javax.management.ObjectName;

/**
 * Test-only tap on synchronous console boundaries. Reads the game's existing
 * 100-long history via the JVM's platform MBeanServer. No instrumentation
 * API calls, bytecode edits, background sampler, JMX connector or open port.
 */
public final class TickWindow extends OutputStream {
    private final PrintStream downstream;
    private final MBeanServer beans = ManagementFactory.getPlatformMBeanServer();
    private final ObjectName server;
    private final byte[] line = new byte[16384];
    private final List<String> markers = new ArrayList<>();
    private final List<long[]> snapshots = new ArrayList<>();
    private int length;
    private Thread owner;
    private String failure;

    private TickWindow(PrintStream downstream) throws Exception {
        this.downstream = downstream;
        server = new ObjectName("net.minecraft.server:type=Server");
    }

    private void capture() {
        if (failure != null) return;
        String message = new String(line,0,length,StandardCharsets.ISO_8859_1);
        String marker;
        if (message.endsWith("FPU_TICKS_BEGIN")) marker = "begin";
        else if (message.endsWith("FPU_TICKS_SAMPLE")) marker = "sample";
        else if (message.endsWith("FPU_TICKS_END")) marker = "end";
        else return;
        if (owner == null) owner = Thread.currentThread();
        if (!"Server thread".equals(owner.getName()) || owner != Thread.currentThread()) {
            failure = "Asynchronous or changed logger thread";
            return;
        }
        try {
            if (!beans.isRegistered(server)) throw new IllegalStateException("No local Minecraft timing MBean");
            long[] ring = (long[])beans.getAttribute(server,"tickTimes");
            if (ring.length != 100) throw new IllegalStateException("Not a 100-tick history");
            snapshots.add(ring.clone());
            markers.add(marker);
        } catch (Exception e) {
            failure = e.toString();
        }
    }

    private void accept(int b) {
        if (b == '\n') {
            if (length > 0) capture();
            length = 0;
        } else if (b != '\r' && length < line.length) line[length++] = (byte)b;
    }
    @Override public synchronized void write(int b) {
        accept(b);
        downstream.write(b);
    }
    @Override public synchronized void write(byte[] data,int from,int count) {
        for (int i = from; i < from+count; i++) accept(data[i]&255);
        downstream.write(data,from,count);
    }
    @Override public synchronized void flush() { downstream.flush(); }

    private synchronized void save() {
        try (var file = Files.newBufferedWriter(Path.of("tick-window.csv"),StandardOpenOption.CREATE_NEW)) {
            if (failure != null) file.write("ERROR " + failure + "\n");
            for (int i = 0; i < snapshots.size(); i++) {
                file.write(markers.get(i));
                for (long nanos : snapshots.get(i)) file.write("," + nanos);
                file.write("\n");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
    public static void premain(String ignored) throws Exception {
        var window = new TickWindow(System.out);
        Runtime.getRuntime().addShutdownHook(new Thread(window::save,"FPU test window writer"));
        System.setOut(new PrintStream(window,true,java.nio.charset.Charset.defaultCharset()));
    }
}

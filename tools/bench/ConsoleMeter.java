import com.sun.management.ThreadMXBean;
import java.io.*;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Optional JVM-only diagnostics for the two independent controls in ports.mjs.
 * No class transformation. Forward the console unchanged and sample the thread
 * emitting the existing markers. No game/mod dependencies. Asynchronous
 * console logging is NOT accepted for a CPU or allocation comparison.
 */
public final class ConsoleMeter extends OutputStream {
    private final PrintStream console;
    private final ThreadMXBean threads;
    private final byte[] line = new byte[16384];
    private int length;
    private final StringBuilder events =
        new StringBuilder("marker,serverThread,threadId,elapsedNanos,cpuNanos,allocatedBytes\n");

    private ConsoleMeter(PrintStream console) {
        this.console=console;
        threads=(ThreadMXBean)ManagementFactory.getThreadMXBean();
        if (!threads.isCurrentThreadCpuTimeSupported() || !threads.isThreadAllocatedMemorySupported())
            throw new UnsupportedOperationException("Missing thread counters");
        if (!threads.isThreadCpuTimeEnabled()) threads.setThreadCpuTimeEnabled(true);
        if (!threads.isThreadAllocatedMemoryEnabled()) threads.setThreadAllocatedMemoryEnabled(true);
    }

    private void capture() {
        String text=new String(line,0,length,StandardCharsets.ISO_8859_1);
        String marker;
        if (text.endsWith("PORT_BEGIN")) marker="begin";
        else if (text.endsWith("PORT_END")) marker="end";
        else if (text.contains("The game is sprinting")) marker="sprint";
        else if (text.contains("Sprint completed with ")) marker="complete";
        else return;
        Thread current=Thread.currentThread();
        long wall=System.nanoTime();
        long cpu=threads.getCurrentThreadCpuTime();
        long allocated=threads.getCurrentThreadAllocatedBytes();
        events.append(marker).append(',').append("Server thread".equals(current.getName())).append(',')
            .append(current.getId()).append(',').append(wall).append(',').append(cpu).append(',')
            .append(allocated).append('\n');
    }

    private void accept(int b) {
        if (b=='\n') {
            if (length>0) capture();
            length=0;
        } else if (b!='\r' && length<line.length) {
            line[length++]=(byte)b;
        }
    }

    @Override public synchronized void write(int b) {
        accept(b);
        console.write(b);
    }
    @Override public synchronized void write(byte[] b,int off,int len) {
        for (int i=off;i<off+len;i++) accept(b[i]&255);
        console.write(b,off,len);
    }
    @Override public synchronized void flush() { console.flush(); }

    private synchronized void save() {
        try {
            Files.writeString(Path.of("thread-meter.csv"),events,StandardOpenOption.CREATE_NEW);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    public static void premain(String ignored) {
        var meter=new ConsoleMeter(System.out);
        Runtime.getRuntime().addShutdownHook(new Thread(meter::save,"Meter writer"));
        System.setOut(new PrintStream(meter,true,java.nio.charset.Charset.defaultCharset()));
    }
}

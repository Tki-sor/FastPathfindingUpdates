package dev.fpu;

import dev.fpu.index.IndexTest;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import static org.junit.Assert.*;

public final class VerificationTest {
    @Test public void replayThreeGrids() throws Exception {
        IndexTest.main(new String[0]);
    }
    @Test public void captureAndReplay() throws Exception {
        var rows = Files.readAllLines(Path.of("src/test/resources/geometry.csv"));
        assertEquals(new SnapshotReplay.Outcome(4,2,0),SnapshotReplay.replay(rows));
        assertEquals(new SnapshotReplay.Outcome(4,2,0),SnapshotReplay.replay(
                rows.stream().map(line -> line + (line.startsWith("tick,") ? ",compact" : ",true")).toList()));
        rows.set(2,rows.get(2).replace("false,-1","true,-1"));
        assertEquals("simulated missed hit",1,SnapshotReplay.replay(rows).differences());
        rows.set(3,rows.get(3).replace("true,1","true,0"));
        assertEquals("simulated stale ordinal",2,SnapshotReplay.replay(rows).differences());
    }
}

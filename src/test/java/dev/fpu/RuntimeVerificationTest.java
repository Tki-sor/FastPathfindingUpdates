package dev.fpu;

import java.net.URLClassLoader;
import java.net.URL;
import java.nio.file.*;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public final class RuntimeVerificationTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void installedWithoutFlagsFiltersWithoutLogging() {
        assertEquals(Config.Mode.ACTIVE, Config.MODE);
        assertTrue(Config.ENABLED && Config.INDEX);
        assertTrue(Config.BRAIN && Config.COLLISIONS);
        assertTrue(Config.PENDING && Config.SHAPES && Config.COLUMNS && Config.REQUIREMENTS);
        assertFalse(Config.STATS || Config.TRACE || Config.SPECIES);
    }

    @Test public void extendedFeaturesCanBeDisabledIndependently() throws Exception {
        URL folder = classes(Config.class).toUri().toURL();
        String[] features = {"brain","collisions","shapes","columns","requirements","pending"};
        for (String key : features) {
            String prop = "fpu." + key;
            String previous = System.setProperty(prop, "false");
            try (var loader = new URLClassLoader(new URL[]{folder}, null)) {
                Class<?> c = Class.forName("dev.fpu.Config", true, loader);
                for (String feature : features)
                    assertEquals(!key.equals(feature), c.getField(feature.toUpperCase(java.util.Locale.ROOT)).getBoolean(null));
                assertTrue(c.getField("INDEX").getBoolean(null));
                assertFalse(c.getField("STATS").getBoolean(null));
            } finally {
                if (previous == null) System.clearProperty(prop);
                else System.setProperty(prop, previous);
            }
        }
    }

    @Test public void classCountsAreQueryLocalAndKeepNavigationTypesSeparate() {
        var counts = new SpeciesCounts();
        assertEquals("",counts.toString());
        counts.check(String.class, Integer.class,true,true);
        counts.check(Object.class, Integer.class,false,false);
        counts.check(String.class, Integer.class,true,false);
        counts.check(String.class, Long.class,true,false);
        counts.check(String.class, Integer.class,false,false);
        assertEquals("java.lang.String@java.lang.Integer=3/2/1 java.lang.Object@java.lang.Integer=1/0/0 "
            + "java.lang.String@java.lang.Long=1/1/0", counts.toString());
        assertEquals("",new SpeciesCounts().toString());
    }

    @Test public void failedDiagnosticWritesDoNotInterruptTheGame() throws Exception {
        Path work = temp.getRoot().toPath();
        Files.writeString(work.resolve("logs"), "This is a regular file.");
        String java = Path.of(System.getProperty("java.home"),"bin","java").toString();
        String cp = classes(RuntimeVerificationTest.class) + System.getProperty("path.separator")
                + classes(Diagnostics.class);
        Process p = new ProcessBuilder(java, "-cp", cp, RuntimeVerificationTest.class.getName())
                .directory(work.toFile()).redirectErrorStream(true).start();
        String log = new String(p.getInputStream().readAllBytes());
        assertEquals(log, 0, p.waitFor());
        assertEquals(log, 1, log.lines().filter(s -> s.contains("disabling CSV diagnostics")).count());
        assertEquals("This is a regular file.",Files.readString(work.resolve("logs")));
    }
    private static Path classes(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }
    public static void main(String[] args) {
        Diagnostics.query("x",null);
        Diagnostics.tick(1,1);
        Diagnostics.query("x","trace");
    }

    @Test public void disablingModOverridesModeAndStatistics() throws Exception {
        String[] keys = {"fpu.enabled","fpu.mode","fpu.stats"};
        String[] values = {"false","active","true"};
        String[] old = new String[keys.length];
        for (int i=0;i<keys.length;i++) old[i]=System.setProperty(keys[i],values[i]);
        URL folder = classes(Config.class).toUri().toURL();
        try (var loader = new URLClassLoader(new URL[]{folder},null)) {
            Class<?> c=Class.forName("dev.fpu.Config",true,loader);
            assertEquals("OFF",c.getField("MODE").get(null).toString());
            assertEquals(false,c.getField("STATS").get(null));
        } finally {
            for (int i=0;i<keys.length;i++) {
                if (old[i]==null) System.clearProperty(keys[i]);
                else System.setProperty(keys[i],old[i]);
            }
        }
    }
}

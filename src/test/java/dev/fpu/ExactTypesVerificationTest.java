package dev.fpu;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public class ExactTypesVerificationTest {
    public static class Base {}
    public static class Audited extends Base {}
    public static class Unknown extends Audited {}

    @Test public void allowsOnlyListedExactImplementationsOfTheExpectedBase() {
        Base anonymous = new Base() {};
        Set<String> entries = new HashSet<>(Set.of(Audited.class.getName(),
                anonymous.getClass().getName(), ExactTypes.class.getName()));
        var allowed = new ExactTypes(Base.class, entries);
        entries.add(Unknown.class.getName());
        assertTrue(allowed.get(Audited.class));
        assertTrue(allowed.get(anonymous.getClass()));
        assertFalse(allowed.get(Base.class));
        assertFalse(allowed.get(Unknown.class));
        assertFalse(allowed.get(ExactTypes.class));
    }

    @Test public void sameNameFromDifferentDefiningLoaderIsNotTrusted() throws IOException {
        String name = Audited.class.getName();
        byte[] code;
        try (var in = Audited.class.getResourceAsStream("/" + name.replace('.','/') + ".class")) {
            assertNotNull(in);
            code = in.readAllBytes();
        }
        Class<?> duplicate = new ClassLoader(Audited.class.getClassLoader()) {
            Class<?> define() { return defineClass(name,code,0,code.length); }
        }.define();
        assertEquals(name,duplicate.getName());
        assertTrue(Base.class.isAssignableFrom(duplicate));
        var allowed = new ExactTypes(Base.class,Set.of(name));
        assertTrue(allowed.get(Audited.class));
        assertFalse(allowed.get(duplicate));
        assertTrue(allowed.get(Audited.class));
    }
}

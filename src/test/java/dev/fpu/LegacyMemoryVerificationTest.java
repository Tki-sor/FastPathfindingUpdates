package dev.fpu;

import dev.fpu.hot.LegacyJobSite;
import java.util.HashMap;
import java.util.Optional;
import org.junit.Test;
import static org.junit.Assert.*;

public class LegacyMemoryVerificationTest {
    private static final Object SITE = new Object();

    private static final class Memories extends HashMap<Object, Object> {
        int reads;
        @Override public Object get(Object key) {
            reads++;
            return super.get(key);
        }
    }

    @Test public void unregisteredThenLiveValue() {
        var map = new Memories();
        var cache = new LegacyJobSite();
        assertNull(cache.read(map, SITE));
        int[] ttl = {12};
        var wrapper = Optional.of(ttl);
        map.put(SITE, wrapper);
        assertSame(wrapper, cache.read(map, SITE));
        ttl[0]--;
        assertSame(wrapper, cache.read(map, SITE));
        assertEquals(11, ((int[]) ((Optional<?>) cache.read(map, SITE)).orElseThrow())[0]);
        assertEquals(2, map.reads);
    }

    @Test public void writeEraseAndClearAreImmediatelyVisible() {
        var cache = new LegacyJobSite();
        var map = new Memories();
        for (var value : new Optional<?>[]{Optional.of(1), Optional.empty(), Optional.of(2)}) {
            cache.invalidate();
            map.put(SITE, value);
            assertSame(value, cache.read(map, SITE));
            assertSame(value, cache.read(map, SITE));
        }
        cache.invalidate();
        map.clear();
        assertNull(cache.read(map, SITE));
        assertEquals(4, map.reads);
    }

    @Test public void escapedMapCanChangeAgainAfterAnyWrite() {
        for (boolean primed : new boolean[]{false, true}) {
            var cache = new LegacyJobSite();
            var map = new Memories();
            map.put(SITE, Optional.empty());
            if (primed) assertEquals(Optional.empty(), cache.read(map, SITE));
            cache.expose();
            for (int i = 1; i <= 64; i++) {
                if (i % 5 == 0) cache.invalidate();
                var wrapper = Optional.of(i);
                map.put(SITE, wrapper);
                assertSame(wrapper, cache.read(map, SITE));
            }
            assertEquals(primed ? 65 : 64, map.reads);
        }
    }
}

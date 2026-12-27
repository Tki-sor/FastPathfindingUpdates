package dev.fpu.mixin;

import org.junit.Test;
import static org.junit.Assert.*;

public class LevelStateVerificationTest {
    @Test public void untrackingDoesNotCreateOrReplaceWorldState() throws Exception {
        var level = new LevelMixin() {};
        var field = LevelMixin.class.getDeclaredField("fpu$state");
        field.setAccessible(true);
        level.fpu$onMobUntracked();
        assertNull(field.get(level));
        var state = level.fpu$state();
        level.fpu$onMobUntracked();
        assertSame(state, level.fpu$state());
    }
}

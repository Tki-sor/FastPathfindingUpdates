package dev.fpu.mixin;

import dev.fpu.WorldState;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import org.spongepowered.asm.mixin.*;

@Mixin(value = Path.class, remap = false)
abstract class PathMixin implements WorldState.Nodes {
    @Shadow @Final private List<Node> nodes;
    @Override public boolean fpu$plainNodes() {
        return nodes != null && nodes.getClass() == ArrayList.class;
    }
}

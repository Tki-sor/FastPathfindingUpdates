package dev.fpu;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;

/** Validate a subsequence of the one real pass, with no additional predicate calls. */
final class Shadow {
    private final List<Mob> plan;
    private final boolean compact, presentOnly, column;
    private final List<Mob> members = new ArrayList<>();
    private final List<PathNavigation> navigations = new ArrayList<>();
    private final BitSet hits = new BitSet();
    private int cursor;
    private boolean missing;

    Shadow(List<Mob> plan, boolean compact, boolean presentOnly, boolean column) {
        this.plan = plan;
        this.compact = compact;
        this.presentOnly = presentOnly;
        this.column = column;
    }
    private int ordinal(Mob mob) {
        for (int i=0; i<plan.size(); i++) if (plan.get(i) == mob) return i;
        return -1;
    }
    boolean see(Mob member, PathNavigation navigation, boolean hit) {
        boolean included = cursor < plan.size() && plan.get(cursor) == member;
        if (included) cursor++;
        else if (hit) missing = true;
        if (hit) hits.set(members.size());
        members.add(member);
        navigations.add(navigation);
        return included;
    }
    boolean valid() {
        // A real Set never yields the same member twice. Consuming the whole plan
        // proves membership, order and multiplicity, even for a shared navigation.
        return !missing && cursor == plan.size();
    }
    void dump(int world, long serial, int tick, BlockPos pos) {
        var path = Path.of("logs","fpu-mismatch-"+world+"-"+serial+"-"+System.currentTimeMillis()+".csv");
        System.err.println("[FPU] shadow mismatch; disabled world " + world + ", writing " + path);
        try {
            Files.createDirectories(path.getParent());
            try (var out = Files.newBufferedWriter(path,StandardOpenOption.CREATE_NEW)) {
                out.write("tick,query,grid,cap,x,y,z,member,nav,path,mx,my,mz,ex,ey,ez,remaining,hit,plannedOrdinal,compact,presentOnly,column\n");
                IdentityHashMap<Object,Integer> ids = new IdentityHashMap<>();
                for (int i=0; i<members.size(); i++) {
                    var mob = members.get(i);
                    var nav = navigations.get(i);
                    var route = nav.getPath();
                    var end = route == null ? null : route.getEndNode();
                    long r = route == null || route.isDone() || route.getNodeCount()==0 ? 0 :
                            (long)route.getNodeCount() - route.getNextNodeIndex();
                    if (r > Integer.MAX_VALUE || r < 0 || (r != 0 && end == null)) r = -1;
                    out.write(tick+","+serial+","+Config.GRID+","+Config.CAP+","+pos.getX()+","+pos.getY()+","+pos.getZ()
                            +","+i+","+ids.computeIfAbsent(nav,k->ids.size())+","+(route==null?-1:ids.computeIfAbsent(route,k->ids.size()))
                            +","+mob.getX()+","+mob.getY()+","+mob.getZ()+","+(end==null?"0,0,0":end.x+","+end.y+","+end.z)
                            +","+r+","+hits.get(i)+","+ordinal(mob)+","+compact+","+presentOnly+","+column+"\n");
                }
            }
        } catch (IOException e) {
            System.err.println("[FPU] failed to save first mismatch: " + e);
        }
    }
}

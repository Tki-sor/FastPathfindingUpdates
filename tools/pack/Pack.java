import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import org.objectweb.asm.tree.ClassNode;
import static org.objectweb.asm.Opcodes.*;

/** Link only the small shared API to the loader's production namespace. */
public final class Pack extends Remapper {
    private final Properties names = new Properties();
    private final Map<String,String> types = new HashMap<>();
    private final boolean mapped;
    private final boolean oldMemory;
    private Pack(String namespace, String game) throws IOException {
        super(ASM9);
        oldMemory = game.startsWith("1.");
        mapped = !namespace.equals("official");
        var official = new Properties();
        try (var stream = Files.newInputStream(Path.of("versions/official.properties"))) { official.load(stream); }
        try (var stream = Files.newInputStream(Path.of("versions/"+namespace+".properties"))) { names.load(stream); }
        official.forEach((type, name) -> types.put((String) name, (String) type));
        String register = oldMemory ? "addActivityAndRemoveMemoriesWhenStopped" : "addActivity";
        names.setProperty("Brain.register", names.getProperty("Brain." + register, register));
    }
    @Override public String map(String name) {
        if (!name.startsWith("net/minecraft/")) return name;
        if (!mapped) return name;
        return Objects.requireNonNull(names.getProperty(types.get(name)), name);
    }
    private String member(String owner, String name) {
        if (!mapped) return name;
        String type = types.get(owner);
        if (type == null) return name;
        if (type.equals("BlockPos")) type = "Vec3i";
        if (type.equals("Mob") && !name.equals("getNavigation")) type = "Entity";
        if (type.equals("MinecraftServer") && name.equals("isSameThread")) type = "BlockableEventLoop";
        if (type.equals("ServerLevel") && name.equals("getGameTime")) type = "Level";
        return Objects.requireNonNull(names.getProperty(type+"."+name), owner+"."+name);
    }
    @Override public String mapMethodName(String owner, String name, String descriptor) {
        if (owner.equals("dev/fpu/mixin/BrainMixin") && !name.startsWith("fpu$") && !name.startsWith("<"))
            return member(namesForBrain(), name);
        return member(owner, name);
    }
    private static String namesForBrain() { return "net/minecraft/world/entity/ai/Brain"; }
    @Override public String mapFieldName(String owner, String name, String descriptor) {
        if (owner.equals("dev/fpu/mixin/BrainMixin") && !name.startsWith("fpu$")) return member(namesForBrain(),name);
        if (owner.equals("dev/fpu/mixin/VoxelShapeMixin") && name.equals("shape"))
            return names.getProperty("VoxelShape.shape", name);
        if (owner.equals("dev/fpu/mixin/PathMixin") && name.equals("nodes"))
            return names.getProperty("Path.nodes", name);
        if (owner.equals("dev/fpu/mixin/NavigationMixin") && name.equals("mob"))
            return names.getProperty("PathNavigation.mob", name);
        return member(owner, name);
    }
    @Override public Object mapValue(Object value) {
        if ("addActivity".equals(value)) return names.getProperty("Brain.register");
        if (value instanceof String s) {
            if (Set.of("removeAllBehaviors","getMemories","clearMemories","getMemory","setMemoryInternal").contains(s))
                return names.getProperty("Brain." + s, s);
            if (s.startsWith("net.minecraft.") && types.containsKey(s.replace('.','/')))
                return map(s.replace('.','/')).replace('/','.');
        }
        if ("net.minecraft.server.level.ServerLevel$EntityCallbacks".equals(value))
            return Objects.requireNonNull(names.getProperty("ServerLevel$EntityCallbacks")).replace('/','.');
        if ("tickServer(Ljava/util/function/BooleanSupplier;)V".equals(value))
            return names.getProperty("MinecraftServer.tickServer","tickServer")+"(Ljava/util/function/BooleanSupplier;)V";
        return super.mapValue(value);
    }
    // A loader marker only. Behaviour lives entirely in common server mixins.
    private static byte[] entryPoint(String loader) {
        var c = new ClassWriter(0);
        c.visit(V17, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, "dev/fpu/FpuMod", null, "java/lang/Object", null);
        String platform = loader.equals("forge") ? "minecraftforge" : "neoforged";
        var a = c.visitAnnotation("Lnet/"+platform+"/fml/common/Mod;", true);
        a.visit("value", "fastpathfindingupdates");
        a.visitEnd();
        var m = c.visitMethod(ACC_PUBLIC,"<init>","()V",null,null);
        m.visitCode();
        m.visitVarInsn(ALOAD,0);
        m.visitMethodInsn(INVOKESPECIAL,"java/lang/Object","<init>","()V",false);
        m.visitInsn(RETURN);
        m.visitMaxs(1,1);
        m.visitEnd();
        c.visitEnd();
        return c.toByteArray();
    }
    public static void main(String[] args) throws IOException {
        Path source = Path.of(args[0]), out = Path.of(args[1]);
        var target = args[2].split("-",2);
        String loader=target[0], game=target[1], required=args[3], version=args[5];
        var linker = new Pack(args[4], game);
        if (Files.exists(out)) try (var files=Files.walk(out)) {
            for (var f: files.filter(Files::isRegularFile).toList()) Files.delete(f);
        }
        try (var files = Files.walk(source)) {
            for (var path: files.filter(p -> p.toString().endsWith(".class")).toList()) {
                String relative = source.relativize(path).toString().replace('\\', '/');
                if (!linker.oldMemory && (relative.equals("dev/fpu/mixin/LegacyMemoryMixin.class")
                        || relative.equals("dev/fpu/hot/LegacyJobSite.class"))) continue;
                var c = new ClassWriter(0);
                var reader = new ClassReader(Files.readAllBytes(path));
                var remapper = new ClassRemapper(c,linker);
                if (linker.oldMemory && relative.equals("dev/fpu/mixin/BrainMixin.class")) {
                    // 1.x stores replaceable Optionals. Do not link a single reference
                    // to the newer MemorySlot type in these production artifacts.
                    var brain = new ClassNode();
                    reader.accept(brain,0);
                    if (!brain.fields.removeIf(f -> f.name.equals("memories"))
                            || !brain.fields.removeIf(f -> f.name.equals("fpu$jobSite"))
                            || !brain.methods.removeIf(m -> m.name.equals("getMemorySlotIfPresent")))
                        throw new IllegalStateException("Unexpected Brain memory layout");
                    brain.accept(remapper);
                } else reader.accept(remapper,0);
                Path dest = out.resolve(source.relativize(path));
                Files.createDirectories(dest.getParent());
                Files.write(dest,c.toByteArray());
            }
        }
        var props = new StringBuilder("loader="+loader+"\ntarget="+args[2]+"\n");
        for (var key: new TreeSet<>(linker.names.stringPropertyNames()))
            props.append(key).append('=').append(linker.names.getProperty(key)).append('\n');
        Files.writeString(out.resolve("fpu-symbols.properties"),props);
        String suffix = args[4].endsWith("intermediary") ? "-fabric" : "";
        Path mobs = Path.of("versions/"+game+suffix+"-mobs.txt");
        Files.copy(mobs,out.resolve("fpu-mobs.txt"));
        Files.copy(Path.of("versions/"+game+suffix+"-navigations.txt"),out.resolve("fpu-navigations.txt"));
        Files.copy(Path.of("versions/"+game+suffix+"-passive-vehicles.txt"),out.resolve("fpu-passive-vehicles.txt"));
        // These are the only audited vanilla subclasses that reassign Mob.navigation.
        // Vanilla.java emits named and intermediary rows in corresponding order.
        String changing = game.startsWith("1.") ? "net.minecraft.world.entity.monster.Drowned"
                : "net.minecraft.world.entity.animal.happyghast.HappyGhast";
        var officialMobs = Files.readAllLines(Path.of("versions/"+game+"-mobs.txt"));
        var runtimeMobs = Files.readAllLines(mobs);
        int row = officialMobs.indexOf(changing);
        if (row == -1 || runtimeMobs.size() != officialMobs.size())
            throw new IllegalStateException("Missing navigation-switching mob in " + mobs);
        Files.writeString(out.resolve("fpu-unstable.txt"), runtimeMobs.get(row)+"\n");
        if (loader.equals("fabric")) {
            Files.writeString(out.resolve("fabric.mod.json"), """
                {
                  "schemaVersion": 1, "id": "fastpathfindingupdates", "version": "%s",
                  "name": "Fast Pathfinding Updates", "environment": "*",
                  "mixins": ["fastpathfindingupdates.mixins.json"],
                  "depends": {"fabricloader": ">=%s", "minecraft": "=%s"}
                }
                """.formatted(version,required,game));
        } else {
            boolean neo = loader.equals("neoforge");
            if (!neo) Files.writeString(out.resolve("pack.mcmeta"),
                "{\"pack\":{\"pack_format\":15,\"description\":\"Fast Pathfinding Updates\"}}\n");
            Files.write(out.resolve("dev/fpu/FpuMod.class"),entryPoint(loader));
            Files.createDirectories(out.resolve("META-INF"));
            Files.writeString(out.resolve(neo?"META-INF/neoforge.mods.toml":"META-INF/mods.toml"), """
                modLoader="javafml"
                loaderVersion="%s"
                license="All Rights Reserved"
                [[mods]]
                modId="fastpathfindingupdates"
                version="%s"
                displayName="Fast Pathfinding Updates"
                description="Server-side block update candidate filtering."
                %s
                [[dependencies.fastpathfindingupdates]]
                modId="minecraft"
                %s
                versionRange="[%s]"
                ordering="NONE"
                side="BOTH"
                [[dependencies.fastpathfindingupdates]]
                modId="%s"
                %s
                versionRange="[%s,)"
                ordering="NONE"
                side="BOTH"
                %s
                """.formatted(neo?"[4,)":"[47,)",version,neo?"":"displayTest=\"IGNORE_ALL_VERSION\"",
                    neo?"type=\"required\"":"mandatory=true",game,loader,neo?"type=\"required\"":"mandatory=true",
                    required,neo?"[[mixins]]\nconfig=\"fastpathfindingupdates.mixins.json\"":""));
        }
    }
}

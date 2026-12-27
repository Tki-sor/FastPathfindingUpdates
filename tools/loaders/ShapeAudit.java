import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipFile;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.ClassNode;
import static org.objectweb.asm.Opcodes.*;

/**
 * JDK 25, from the repository root after building the release jars:
 * java -Xmx320m -cp ".cache/deps/*" tools/loaders/ShapeAudit.java build/shape-audit.csv 0.6.0
 *
 * Compares the packaged helper against the installed game's NOT_SAME operation.
 * Each target gets its own loader. Only the VoxelShape accessor is simulated,
 * in memory. Signed Fabric 26.x classes stay untouched and use the grid test
 * only. This does not start the game or exercise the loader's Mixin lifecycle.
 */
class ShapeAudit {
    @SuppressWarnings("unchecked")
    private static List<Path> servers(String target) throws ReflectiveOperationException {
        // Same patched-jar precedence and intermediary cache as the linkage audit.
        var lookup = Audit.class.getDeclaredMethod("servers", String.class);
        lookup.setAccessible(true);
        return (List<Path>)lookup.invoke(null,target);
    }

    private static void addLibraries(List<Path> files, Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            files.addAll(paths.filter(p -> p.toString().endsWith(".jar")).sorted().toList());
        }
    }

    private static URL[] classpath(Path mod, String target) throws Exception {
        var files = new ArrayList<Path>();
        files.add(mod);
        files.addAll(servers(target));
        var home = Path.of(".servers",target);
        if (target.startsWith("fabric-")) {
            addLibraries(files,home.resolve("libs"));
            // A mapped jar can exist before the dedicated install has unpacked
            // its own libraries. Use a completed copy of the same game version.
            if (!Files.isDirectory(home.resolve("libraries"))) {
                String mc = target.substring("fabric-".length());
                String server = "versions/" + mc + "/server-" + mc + ".jar";
                try (var copies = Files.find(Path.of(".servers"),2,(p,a) -> a.isDirectory())) {
                    home = copies.filter(p -> Files.isRegularFile(p.resolve(server))
                            && Files.isDirectory(p.resolve("libraries")) && Files.isDirectory(p.resolve(".fabric")))
                            .sorted().findFirst().orElseThrow(() -> new IOException("Missing libraries for " + target));
                }
            }
        }
        addLibraries(files,home.resolve("libraries"));
        var urls = new ArrayList<URL>();
        for (var file : files) urls.add(file.toUri().toURL());
        return urls.toArray(URL[]::new);
    }

    private static final class Game extends URLClassLoader {
        final Properties names;
        final boolean gridOnly;

        Game(URL[] urls, Properties names, boolean gridOnly) {
            super(urls,ClassLoader.getPlatformClassLoader());
            this.names = names;
            this.gridOnly = gridOnly;
        }

        Class<?> type(String key) throws ClassNotFoundException {
            return loadClass(names.getProperty(key).replace('/','.'));
        }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            String shape = names.getProperty("VoxelShape");
            if (gridOnly || !name.replace('.','/').equals(shape)) return super.findClass(name);
            String mixin = "dev/fpu/mixin/VoxelShapeMixin";
            try (var base = findResource(shape + ".class").openStream();
                 var extra = findResource(mixin + ".class").openStream()) {
                var node = new ClassNode();
                var part = new ClassNode();
                new ClassReader(base).accept(node,0);
                new ClassReader(extra).accept(new ClassRemapper(part,
                        new SimpleRemapper(ASM9,Map.of(mixin,shape))),0);
                Audit.require(part.interfaces.equals(List.of("dev/fpu/hot/ShapeDifference$Access")), "grid interface");
                var field = part.fields.getFirst();
                Audit.require(node.fields.stream().anyMatch(f -> f.name.equals(field.name)
                        && f.desc.equals(field.desc) && (f.access & ACC_FINAL) != 0), "grid shadow");
                node.interfaces.addAll(part.interfaces);
                node.methods.add(part.methods.stream().filter(m -> m.name.equals("fpu$grid")
                        && m.desc.equals("()" + field.desc)).findFirst().orElseThrow());
                var writer = new ClassWriter(0);
                node.accept(writer);
                byte[] bytes = writer.toByteArray();
                return defineClass(name,bytes,0,bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name,e);
            }
        }
    }

    // Enumerate the 4 x 4 x 4 regular grids, with each axis in {1, 2, 4, 8}.
    private static int size(int grid, int axis) { return 1 << ((grid >> (2*axis)) & 3); }

    private static String check(String target, Path mod) throws Exception {
        var names = new Properties();
        try (var zip = new ZipFile(mod.toFile()); var in = zip.getInputStream(zip.getEntry("fpu-symbols.properties"))) {
            names.load(in);
        }
        Audit.require(target.equals(names.getProperty("target")), "wrong release jar for " + target);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(mod)));
        try (var game = new Game(classpath(mod,target),names,target.startsWith("fabric-26."))) {
            var grid = game.type("DiscreteVoxelShape");
            var bits = game.type("BitSetDiscreteVoxelShape");
            var cube = game.type("CubeVoxelShape");
            var shape = game.type("VoxelShape");
            var ops = game.type("BooleanOp");
            var shapes = game.type("Shapes");
            Audit.require(Modifier.isFinal(cube.getModifiers()) && Modifier.isFinal(bits.getModifiers()), "shape classes");
            var op = ops.getField(names.getProperty("BooleanOp.NOT_SAME","NOT_SAME")).get(null);
            var vanilla = shapes.getMethod(names.getProperty("Shapes.joinIsNotEmpty","joinIsNotEmpty"),shape,shape,ops);
            var helper = game.loadClass("dev.fpu.hot.ShapeDifference");
            var entry = helper.getMethod("test",shape,shape,ops);
            var compare = helper.getDeclaredMethod("compare",grid,grid);
            compare.setAccessible(true);
            var fills = Arrays.stream(grid.getDeclaredMethods()).filter(m -> m.getReturnType() == void.class
                    && Arrays.equals(m.getParameterTypes(),new Class<?>[]{int.class,int.class,int.class})
                    && Modifier.isAbstract(m.getModifiers())).toList();
            Audit.require(fills.size() == 1,"grid fill");
            var fill = fills.getFirst();
            var makeGrid = bits.getDeclaredConstructor(int.class,int.class,int.class);
            var makeCube = cube.getDeclaredConstructor(grid);
            makeGrid.setAccessible(true);
            makeCube.setAccessible(true);
            var random = new Random(20261226);
            Object[] grids = new Object[64], cubes = new Object[64];
            int pairs = 0, same = 0, different = 0, fallback = 0, entries = 0;
            for (int round = 0; round < 2; round++) {
                // Mutate the original grids while retaining the very same shape
                // instances, including pairs that differed in the first round.
                for (int i = 0; i < 64; i++) {
                    int x = size(i,0), y = size(i,1), z = size(i,2);
                    if (round == 0) grids[i] = makeGrid.newInstance(x,y,z);
                    for (int a=0; a<x; a++) for (int b=0; b<y; b++) for (int c=0; c<z; c++)
                        if (round == 1 || random.nextBoolean()) fill.invoke(grids[i],a,b,c);
                    if (round == 0) cubes[i] = makeCube.newInstance(grids[i]);
                }
                for (int i = 0; i < 64; i++) for (int j = 0; j < 64; j++) {
                    boolean expected = (boolean)vanilla.invoke(null,cubes[i],cubes[j],op);
                    int result = (int)compare.invoke(null,grids[i],grids[j]);
                    int volume = 1;
                    for (int axis = 0; axis < 3; axis++) volume *= Math.max(size(i,axis),size(j,axis));
                    int wanted = volume > 256 ? -1 : expected ? 1 : 0;
                    if (result != wanted) throw new AssertionError(target + " grid pair " + pairs
                            + " expected " + wanted + " got " + result);
                    if (result < 0) fallback++;
                    else if (result == 0) same++;
                    else different++;
                    if (!game.gridOnly) {
                        boolean actual = (boolean)entry.invoke(null,cubes[i],cubes[j],op);
                        if (actual != expected) throw new AssertionError(target + " entry pair " + pairs);
                        entries++;
                    }
                    pairs++;
                }
            }
            Audit.require(pairs == 8192 && fallback == 686 && same + different == 7506
                    && entries == (game.gridOnly ? 0 : pairs), "incomplete differential checks " + target);
            return String.join(",",target,sha,game.gridOnly ? "gridOnly" : "gridAndAccessor",
                    ""+pairs,""+same,""+different,""+fallback,""+entries);
        }
    }

    public static void main(String[] args) throws Exception {
        Path output = Path.of(args.length > 0 ? args[0] : "build/shape-audit.csv");
        String version = args.length > 1 ? args[1] : "0.6.0";
        var rows = new ArrayList<String>();
        rows.add("target,sha256,mode,pairs,gridSame,gridDifferent,gridFallback,entryChecks");
        for (var mc : List.of("1.20.1","1.21.1","26.1.2","26.4.1","26.4")) {
            for (var loader : List.of(mc.equals("1.20.1") ? "forge" : "neoforge","fabric")) {
                String target = loader + "-" + mc;
                Path mod = Path.of("build/libs/fastpathfindingupdates-" + target + "-" + version + ".jar");
                rows.add(check(target,mod));
                System.out.println(rows.getLast());
            }
        }
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.write(output,rows);
    }
}

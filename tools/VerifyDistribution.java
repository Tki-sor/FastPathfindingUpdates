// Run from a Git checkout with JDK 25. No extraction and no dependencies.
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.zip.ZipFile;

class VerifyDistribution {
    private static String sha256(InputStream in) throws IOException, NoSuchAlgorithmException {
        try (in) {
            var hash = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) != -1; ) hash.update(buf, 0, n);
            return HexFormat.of().formatHex(hash.digest());
        }
    }

    private static void require(boolean ok, String detail) throws IOException {
        if (!ok) throw new IOException(detail);
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 1, "Usage: java tools/VerifyDistribution.java <distribution.zip>");
        var git = new ProcessBuilder("git", "ls-files", "--cached", "-z").redirectError(
                ProcessBuilder.Redirect.INHERIT).start();
        String list = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        require(git.waitFor() == 0 && !list.isEmpty(), "Run at the root of the Git checkout");
        Set<String> expected = new HashSet<>(Arrays.asList(list.split("\0")));
        require(expected.contains("gradle/wrapper/gradle-wrapper.jar")
                && expected.contains("build.gradle"), "Unexpected checkout");
        int sources = expected.size();
        var hashes = Files.readAllLines(Path.of("evidence/build/SHA256SUMS"));
        require(hashes.size() == 10, "Expected ten mod artifacts");
        for (String line : hashes) {
            require(line.matches("[0-9a-f]{64}  fastpathfindingupdates-[a-z0-9.-]+\\.jar"),
                    "Malformed mod digest line");
            String file = "build/libs/" + line.substring(66);
            require(expected.add(file), "Repeated artifact " + file);
            require(sha256(Files.newInputStream(Path.of(file))).equals(line.substring(0, 64)),
                    "Unverified local artifact " + file);
        }
        Path path = Path.of(args[0]);
        try (var zip = new ZipFile(path.toFile())) {
            for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                var entry = entries.nextElement();
                String name = entry.getName();
                require(!name.startsWith("/") && !name.contains("\\") && !name.contains(":")
                        && !Arrays.asList(name.split("/")).contains(".."), "Invalid entry " + name);
                if (entry.isDirectory()) continue;
                require(expected.remove(name), "Unexpected or repeated entry " + name);
                Path original = Path.of(name);
                require(entry.getSize() == Files.size(original)
                        && sha256(zip.getInputStream(entry)).equals(sha256(Files.newInputStream(original))),
                        "Byte mismatch " + name);
            }
        }
        require(expected.isEmpty(), "Missing entries " + expected);
        System.out.printf("Verified %d tracked files and %d mod JARs.%n", sources, hashes.size());
        System.out.println(sha256(Files.newInputStream(path)) + "  " + path.getFileName());
    }
}

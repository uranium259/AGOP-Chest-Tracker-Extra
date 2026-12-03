import net.fabricmc.loader.impl.lib.mappingio.MappingReader;
import net.fabricmc.loader.impl.lib.mappingio.tree.MemoryMappingTree;
import net.fabricmc.loader.impl.lib.tinyremapper.InputTag;
import net.fabricmc.loader.impl.lib.tinyremapper.OutputConsumerPath;
import net.fabricmc.loader.impl.lib.tinyremapper.TinyRemapper;
import net.fabricmc.loader.impl.lib.tinyremapper.TinyUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Offline remapper used by the AGOP Container Index build.
 *
 * Uses the embedded tiny-remapper/mappingio that ship inside the local
 * fabric-loader jar, so the whole build works without network or Gradle.
 *
 * Usage:
 *   java RemapMinecraft <mappings.tiny> <input.jar> <output-dir> [classpath-dir ...]
 *
 * The mappings file is expected to be the "official -> intermediary" tiny v1
 * file extracted from the local intermediary-1.21.1.jar.
 */
public final class RemapMinecraft {
    public static void main(String[] args) throws IOException {
        if (args.length < 3) {
            System.err.println("Usage: RemapMinecraft <mappings.tiny> <input.jar> <output-dir> [classpath-dir ...]");
            System.exit(2);
        }

        Path mappingFile = Paths.get(args[0]);
        Path inputJar = Paths.get(args[1]);
        Path outputDir = Paths.get(args[2]);

        System.out.println("[remap] mappings   = " + mappingFile);
        System.out.println("[remap] input      = " + inputJar);
        System.out.println("[remap] output dir = " + outputDir);

        MemoryMappingTree mappings = new MemoryMappingTree();
        MappingReader.read(mappingFile, mappings);
        System.out.println("[remap] mapping source ns = " + mappings.getSrcNamespace()
                + ", dst ns = " + mappings.getDstNamespaces());

        TinyRemapper remapper = TinyRemapper.newRemapper((level, msg) -> {
            // Keep the build log quiet; only surface real problems.
            if (level != null && (level.name().equals("WARN") || level.name().equals("ERROR"))) {
                System.out.println("[remap/" + level + "] " + msg);
            }
        })
                .withMappings(TinyUtils.createMappingProvider(mappings, "official", "intermediary"))
                .build();

        List<Path> classpath = new ArrayList<>();
        for (int i = 3; i < args.length; i++) {
            Path cpRoot = Paths.get(args[i]);
            if (Files.isDirectory(cpRoot)) {
                try (Stream<Path> stream = Files.walk(cpRoot)) {
                    stream.filter(p -> p.toString().endsWith(".jar")).forEach(classpath::add);
                }
            } else if (Files.isRegularFile(cpRoot)) {
                classpath.add(cpRoot);
            }
        }
        System.out.println("[remap] classpath jars = " + classpath.size());

        InputTag tag = remapper.createInputTag();
        remapper.readInputsAsync(tag, inputJar).join();
        if (!classpath.isEmpty()) {
            remapper.readClassPathAsync(classpath.toArray(new Path[0])).join();
        }

        Files.createDirectories(outputDir);
        try (OutputConsumerPath consumer = new OutputConsumerPath.Builder(outputDir).build()) {
            remapper.apply(consumer, tag);
        }
        remapper.finish();

        System.out.println("[remap] done -> " + outputDir);
    }
}

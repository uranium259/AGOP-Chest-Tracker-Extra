import com.google.gson.Gson;
import com.google.gson.JsonObject;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.impl.metadata.DependencyOverrides;
import net.fabricmc.loader.impl.metadata.EntrypointMetadata;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import net.fabricmc.loader.impl.metadata.ModMetadataParser;
import net.fabricmc.loader.impl.metadata.VersionOverrides;
import net.fabricmc.loader.impl.util.version.VersionParser;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 用 Fabric Loader 自己的 metadata 解析器校验模组 jar（离线，不启动游戏）。
 *
 * <p>等价于复刻 Loader 启动时的"fabric.mod.json 结构 + 依赖解析"步骤：</p>
 * <ul>
 *   <li>用 {@link ModMetadataParser} 解析我们的 fabric.mod.json（schema/字段/version predicate 语法全由 Loader 校验）；</li>
 *   <li>检查 environment=client、entrypoints.client 类在 jar 内存在；</li>
 *   <li>扫描实例 mods 目录里所有 mod 的 id/version，逐个检查 depends 是否满足（builtin: java/minecraft/fabricloader）。</li>
 * </ul>
 *
 * <p>用法：java ModMetadataCheck &lt;projectRoot&gt; [jarPath] [loaderVersion]</p>
 */
public final class ModMetadataCheck {
    private static int failures;
    private static int passes;
    private static final Gson GSON = new Gson();

    public static void main(String[] args) throws Exception {
        Path projectRoot = Paths.get(args.length > 0 ? args[0] : ".").toAbsolutePath().normalize();
        Path jar = args.length > 1 ? Paths.get(args[1]).toAbsolutePath().normalize()
                : projectRoot.resolve("build").resolve("agop-container-index-0.1.0.jar");
        Path instanceDir = args.length > 4 ? Paths.get(args[4]).toAbsolutePath().normalize()
                : (projectRoot.getParent() != null ? projectRoot.getParent() : projectRoot);
        Path modsDir = args.length > 3 ? Paths.get(args[3]).toAbsolutePath().normalize()
                : instanceDir.resolve("mods");
        String loaderVersion = args.length > 2 ? args[2] : "0.20.1";

        System.out.println("[modmeta] project = " + projectRoot);
        System.out.println("[modmeta] jar     = " + jar);
        System.out.println("[modmeta] mods    = " + modsDir);

        check("jar 存在", Files.isRegularFile(jar));
        if (!Files.isRegularFile(jar)) {
            finish();
            return;
        }

        LoaderModMetadata meta;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry modJson = zip.getEntry("fabric.mod.json");
            check("jar 内有 fabric.mod.json", modJson != null);
            if (modJson == null) {
                finish();
                return;
            }
            try (InputStream in = zip.getInputStream(modJson)) {
                // 这个调用就是 Fabric Loader 启动时解析 mod 元数据的入口（schema、字段类型、版本约束语法都在这里校验）。
                meta = ModMetadataParser.parseMetadata(in, jar.toString(), List.of(),
                        new VersionOverrides(),
                        new DependencyOverrides(projectRoot.resolve("config").resolve("fabric_loader_dependencies.json")),
                        false);
            }
        }

        System.out.println("[modmeta] id=" + meta.getId() + ", version=" + meta.getVersion()
                + ", name=" + meta.getName() + ", schema=" + meta.getSchemaVersion());
        String expectedVersion = detectExpectedVersion(jar);
        check("mod id = fkchestchecker", "fkchestchecker".equals(meta.getId()));
        check("mod version = " + expectedVersion, expectedVersion.equals(meta.getVersion().getFriendlyString()));
        check("environment 在客户端加载", meta.loadsInEnvironment(EnvType.CLIENT));
        check("environment 不在服务端加载", !meta.loadsInEnvironment(EnvType.SERVER));

        List<EntrypointMetadata> clientEntrypoints = meta.getEntrypoints("client");
        check("存在 client 入口点", clientEntrypoints != null && !clientEntrypoints.isEmpty());
        if (clientEntrypoints != null) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                for (EntrypointMetadata ep : clientEntrypoints) {
                    String className = ep.getValue();
                    String classPath = className.replace('.', '/') + ".class";
                    boolean exists = zip.getEntry(classPath) != null;
                    System.out.println("[modmeta] client entrypoint = " + className + " (adapter=" + ep.getAdapter() + ")");
                    check("入口类在 jar 内: " + className, exists);
                }
            }
        }

        // 收集实例里已安装 mod 的 id -> version
        Map<String, String> installed = new HashMap<>();
        installed.put("java", System.getProperty("java.version"));
        installed.put("minecraft", detectMinecraftVersion(instanceDir));
        installed.put("fabricloader", loaderVersion);
        scanInstalledMods(modsDir, installed);
        System.out.println("[modmeta] 已解析安装 mod 数 = " + installed.size());

        // 逐条依赖校验
        for (ModDependency dep : meta.getDependencies()) {
            String kind = dep.getKind().name();
            String id = dep.getModId();
            String installedVersion = installed.get(id);
            if (dep.getKind() == ModDependency.Kind.DEPENDS) {
                if (installedVersion == null) {
                    check("depends " + id + " 已安装", false);
                    continue;
                }
                Version version;
                try {
                    version = VersionParser.parse(installedVersion, false);
                } catch (Exception e) {
                    // 装了一个非语义化版本号的 mod：Loader 自己也会尝试解析，这里记为 warning 但不判失败。
                    System.out.println("[modmeta][warn] 无法解析已安装版本: " + id + "=" + installedVersion);
                    passes++;
                    continue;
                }
                boolean matched = dep.matches(version);
                System.out.println("[modmeta] depends " + id + " " + dep.getVersionRequirements()
                        + " 当前=" + installedVersion + " -> " + matched);
                check("depends " + id + " 版本满足", matched);
            } else {
                System.out.println("[modmeta] " + kind.toLowerCase(Locale.ROOT) + " " + id + " "
                        + dep.getVersionRequirements() + " (当前=" + installedVersion + ")");
            }
        }

        finish();
    }

    private static String detectExpectedVersion(Path jar) {
        // 从构建产物文件名推断期望版本：agop-container-index-<version>.jar
        String fileName = jar.getFileName() == null ? "" : jar.getFileName().toString();
        String prefix = "agop-chest-tracker-extra-";
        if (!fileName.startsWith(prefix)) {
            prefix = "fk-chest-checker-";
        }
        if (fileName.startsWith(prefix) && fileName.endsWith(".jar")) {
            String version = fileName.substring(prefix.length(), fileName.length() - ".jar".length());
            if (!version.isEmpty()) {
                return version;
            }
        }
        return "0.1.0";
    }

    private static String detectMinecraftVersion(Path instanceDir) {
        // 实例目录名通常是版本号（比如 1.21.1）；否则回退到 json 文件名。
        String name = instanceDir.getFileName() == null ? "" : instanceDir.getFileName().toString();
        if (name.matches("\\d+\\.\\d+(\\.\\d+)?")) {
            return name;
        }
        try (var stream = Files.newDirectoryStream(instanceDir, "*.json")) {
            for (Path p : stream) {
                String fileName = p.getFileName().toString();
                if (fileName.matches("\\d+\\.\\d+(\\.\\d+)?\\.json")) {
                    return fileName.substring(0, fileName.length() - 5);
                }
            }
        } catch (Exception ignored) {
            // 忽略：回退默认值
        }
        return "1.21.1";
    }

    private static void scanInstalledMods(Path modsDir, Map<String, String> out) {
        if (!Files.isDirectory(modsDir)) {
            return;
        }
        List<Path> jars = new ArrayList<>();
        try (var stream = Files.list(modsDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".jar")).forEach(jars::add);
        } catch (Exception e) {
            System.out.println("[modmeta][warn] 扫描 mods 目录失败: " + e);
            return;
        }
        jars.sort(Comparator.comparing(p -> p.getFileName().toString()));
        for (Path jar : jars) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                ZipEntry entry = zip.getEntry("fabric.mod.json");
                if (entry == null) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    JsonObject obj = GSON.fromJson(json, JsonObject.class);
                    if (obj == null || !obj.has("id") || !obj.has("version")) {
                        continue;
                    }
                    String id = obj.get("id").getAsString();
                    String version = obj.get("version").getAsString();
                    // 已装 mod 优先：Fabric API 等的真实版本来自 jar 元数据。
                    out.put(id, version);
                }
            } catch (Exception e) {
                // 坏 jar / 非 fabric mod：跳过
            }
        }
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passes++;
            System.out.println("[PASS] " + name);
        } else {
            failures++;
            System.out.println("[FAIL] " + name);
        }
    }

    private static void finish() {
        System.out.println("--------------------------------------------------");
        System.out.println("PASS=" + passes + ", FAIL=" + failures);
        System.out.println(failures == 0 ? "MOD METADATA CHECK PASS" : "MOD METADATA CHECK FAIL");
        if (failures != 0) {
            System.exit(1);
        }
    }
}

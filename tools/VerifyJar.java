// ============================================================================
// VerifyJar - 手工构建 Fabric 模组 jar 的静态链接校验工具
//
// 用途：模拟 Fabric/Java 运行期链接检查。扫描目标 jar 里所有 class 的引用，
//       在"运行期参考 classpath"（MC intermediary 类目录 + mods 目录全部 jar +
//       Fabric API 模块 jar + .minecraft/libraries 全部 jar + JDK 模块）上逐条
//       解析：类是否存在、方法/字段能否沿父类/接口链找到。
//
// 重点打击本项目最高风险：intermediary 符号写错（method_XXXX / field_XXXX）或
//       漏依赖，进游戏才报 NoSuchMethodError / NoClassDefFoundError。
//
// 编译（离线，JDK 22 + ASM 9.10.1 + Gson 2.10.1）：
//   $asm  = (Get-ChildItem ...\libraries\org\ow2\asm -Recurse -Filter *.jar | % FullName) -join ';'
//   $gson = ...\libraries\com\google\code\gson\gson\2.10.1\gson-2.10.1.jar
//   & "C:\Program Files\Java\jdk-22\bin\javac.exe" -encoding UTF-8 --release 21 `
//       -cp "$asm;$gson" -d build\verify-tool tools\VerifyJar.java
//
// 运行：
//   & java -Xmx3g -cp "build\verify-tool;$asm;$gson" VerifyJar <目标.jar> `
//       --project-root <项目根> --report build\verify-report.txt
//
// 退出码：0 = 无 error；1 = 有 error；2 = 工具本身使用错误/内部错误。
// ============================================================================
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.RecordComponentVisitor;
import org.objectweb.asm.Type;
import org.objectweb.asm.TypePath;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

public final class VerifyJar {

    static final String TOOL_VERSION = "1.0";
    static final int CLASS_MAJOR_JAVA21 = 65;
    static final char SEP = '\u0001';
    static final String[] NO_STR = new String[0];

    // =====================================================================
    // 入口
    // =====================================================================
    public static void main(String[] args) {
        int code;
        try {
            code = new VerifyJar().run(args);
        } catch (Throwable t) {
            System.err.println("[VerifyJar] internal error: " + t);
            t.printStackTrace();
            code = 2;
        }
        System.out.flush();
        System.exit(code);
    }

    // =====================================================================
    // 选项
    // =====================================================================
    static final class Options {
        Path target;
        Path report;
        Path projectRoot;
        Path instanceDir;
        Path minecraftHome;
        final List<String> cpSpecs = new ArrayList<>();
        boolean noJdk;
        boolean dumpResolved;
        boolean help;
        int maxDetail = 400;

        static Options parse(String[] args) {
            Options o = new Options();
            List<String> positional = new ArrayList<>();
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                if (a.equals("--help") || a.equals("-h") || a.equals("-?")) {
                    o.help = true;
                } else if (a.equals("--no-jdk")) {
                    o.noJdk = true;
                } else if (a.equals("--dump-resolved")) {
                    o.dumpResolved = true;
                } else if (a.equals("--cp")) {
                    o.cpSpecs.add(need(args, ++i, "--cp"));
                } else if (a.startsWith("--cp=")) {
                    o.cpSpecs.add(a.substring("--cp=".length()));
                } else if (a.equals("--cp-file")) {
                    o.cpSpecs.add("file:" + need(args, ++i, "--cp-file"));
                } else if (a.startsWith("--cp-file=")) {
                    o.cpSpecs.add("file:" + a.substring("--cp-file=".length()));
                } else if (a.equals("--report")) {
                    o.report = Paths.get(need(args, ++i, "--report"));
                } else if (a.startsWith("--report=")) {
                    o.report = Paths.get(a.substring("--report=".length()));
                } else if (a.equals("--project-root")) {
                    o.projectRoot = Paths.get(need(args, ++i, "--project-root"));
                } else if (a.startsWith("--project-root=")) {
                    o.projectRoot = Paths.get(a.substring("--project-root=".length()));
                } else if (a.equals("--instance-dir")) {
                    o.instanceDir = Paths.get(need(args, ++i, "--instance-dir"));
                } else if (a.startsWith("--instance-dir=")) {
                    o.instanceDir = Paths.get(a.substring("--instance-dir=".length()));
                } else if (a.equals("--minecraft-home")) {
                    o.minecraftHome = Paths.get(need(args, ++i, "--minecraft-home"));
                } else if (a.startsWith("--minecraft-home=")) {
                    o.minecraftHome = Paths.get(a.substring("--minecraft-home=".length()));
                } else if (a.equals("--max-detail")) {
                    o.maxDetail = Integer.parseInt(need(args, ++i, "--max-detail"));
                } else if (a.startsWith("--max-detail=")) {
                    o.maxDetail = Integer.parseInt(a.substring("--max-detail=".length()));
                } else if (a.startsWith("--")) {
                    System.err.println("[VerifyJar] unknown option: " + a);
                    o.help = true;
                } else {
                    positional.add(a);
                }
            }
            if (!positional.isEmpty()) {
                o.target = Paths.get(positional.get(0));
                for (int i = 1; i < positional.size(); i++) {
                    o.cpSpecs.add(positional.get(i));
                }
            }
            if (o.projectRoot == null) {
                o.projectRoot = detectProjectRoot();
            }
            o.projectRoot = o.projectRoot.toAbsolutePath().normalize();
            if (o.instanceDir == null) {
                o.instanceDir = o.projectRoot.getParent() != null ? o.projectRoot.getParent() : o.projectRoot;
            }
            o.instanceDir = o.instanceDir.toAbsolutePath().normalize();
            if (o.minecraftHome == null) {
                Path p = o.instanceDir;
                if (p.getParent() != null && p.getParent().getParent() != null) {
                    o.minecraftHome = p.getParent().getParent();
                } else {
                    o.minecraftHome = o.instanceDir;
                }
            }
            o.minecraftHome = o.minecraftHome.toAbsolutePath().normalize();
            if (o.report == null) {
                o.report = o.projectRoot.resolve("build").resolve("verify-report.txt");
            }
            return o;
        }

        static Path detectProjectRoot() {
            Path cwd = Paths.get("").toAbsolutePath().normalize();
            if (Files.isRegularFile(cwd.resolve("build.ps1")) || Files.isDirectory(cwd.resolve("build/mc-intermediary"))) {
                return cwd;
            }
            Path child = cwd.resolve("agop-container-index");
            if (Files.isRegularFile(child.resolve("build.ps1")) || Files.isDirectory(child.resolve("build/mc-intermediary"))) {
                return child;
            }
            return cwd;
        }

        static String need(String[] args, int i, String opt) {
            if (i >= args.length) {
                throw new IllegalArgumentException("选项 " + opt + " 缺少参数");
            }
            return args[i];
        }
    }

    static void printUsage() {
        System.out.println("VerifyJar " + TOOL_VERSION + " - 手工构建 Fabric 模组 jar 的静态链接校验工具");
        System.out.println();
        System.out.println("用法: java -cp \"build\\verify-tool;<asm>;<gson>\" VerifyJar <目标.jar> [选项]");
        System.out.println();
        System.out.println("选项:");
        System.out.println("  --project-root <dir>     项目根（默认自动探测；内置参考 CP 相对它定位）");
        System.out.println("  --instance-dir <dir>     Minecraft 实例目录（默认 <项目根>/..，含 mods）");
        System.out.println("  --minecraft-home <dir>   .minecraft 目录（默认 <实例目录>/../..，含 libraries）");
        System.out.println("  --cp <spec>              追加参考 classpath 条目，可重复。spec 形式：");
        System.out.println("                             <path-to.jar> | <path-to-classes-dir> |");
        System.out.println("                             jars:<dir>（该目录所有 jar）| jarsr:<dir>（递归所有 jar）|");
        System.out.println("                             dir:<dir> | jar:<file> | file:<lst.txt>（每行一个 spec）|");
        System.out.println("                             <path>\\*（同 jars:）");
        System.out.println("  --cp-file <lst.txt>      从文本文件读取参考 classpath 条目（每行一个，# 注释）");
        System.out.println("  --no-jdk                 不索引 JDK 自带模块（java.* / sun.* 等将无法解析，慎用）");
        System.out.println("  --dump-resolved          在报告附录列出全部已解析引用（用于人工抽查/留证）");
        System.out.println("  --max-detail <n>         报告中每类明细最大条数（默认 400）");
        System.out.println("  --report <file>          报告输出路径（默认 <项目根>/build/verify-report.txt）");
        System.out.println("  --help                   显示帮助");
        System.out.println();
        System.out.println("默认参考 classpath（未给 --cp 时，全部相对项目根/实例目录自动生成）：");
        System.out.println("  <项目根>/build/mc-intermediary            MC intermediary 类目录");
        System.out.println("  <项目根>/build/fabric-api-modules/*.jar   Fabric API 模块");
        System.out.println("  <实例目录>/mods/*.jar                      全部模组运行期 jar");
        System.out.println("  <.minecraft>/libraries/**/*.jar            全部运行库 jar");
        System.out.println("  当前 JVM 的 JDK 模块（jrt:/）                java.* 等标准库符号");
        System.out.println();
        System.out.println("退出码: 0=无 error, 1=存在 error, 2=工具使用错误");
    }

    // =====================================================================
    // 工具主流程
    // =====================================================================
    final Options opt;
    final Index index = new Index();
    final ScanResult scan = new ScanResult();
    final List<String> cpWarnings = new ArrayList<>();
    final List<CpSource> cpSources = new ArrayList<>();
    Path targetJar;

    int refErrorCount;
    int refWarningCount;
    int refResolvedCount;
    int ignoredAnnotationCount;
    final Map<String, Integer> ignoredAnnotationTargets = new TreeMap<>();
    final Map<String, Integer> errorCategories = new TreeMap<>();
    final Map<String, Integer> errorTargets = new TreeMap<>();
    StructureResult structure;

    VerifyJar() {
        this(null);
    }

    VerifyJar(Options opt) {
        this.opt = opt;
    }

    int run(String[] args) throws Exception {
        if (args.length == 0) {
            printUsage();
            return 2;
        }
        Options o = Options.parse(args);
        if (o.help) {
            printUsage();
            return 0;
        }
        if (o.target == null) {
            System.err.println("[VerifyJar] 缺少目标 jar 参数。用 --help 查看用法。");
            return 2;
        }
        Path target = o.target.toAbsolutePath().normalize();
        if (!Files.isRegularFile(target)) {
            System.err.println("[VerifyJar] 目标 jar 不存在: " + target);
            return 2;
        }

        // 因 final 字段限制，用委托实例执行真正流程
        return new Runner(o, target).execute();
    }

    // ---------------------------------------------------------------------
    static final class Runner {
        final Options opt;
        final Path target;
        final VerifyJar v;

        Runner(Options opt, Path target) {
            this.opt = opt;
            this.target = target;
            this.v = new VerifyJar(opt);
        }

        int execute() throws Exception {
            long t0 = System.currentTimeMillis();
            v.targetJar = target;
            System.out.println("[VerifyJar] target = " + target);
            System.out.println("[VerifyJar] projectRoot = " + opt.projectRoot);
            System.out.println("[VerifyJar] instanceDir = " + opt.instanceDir);
            System.out.println("[VerifyJar] minecraftHome = " + opt.minecraftHome);

            // 1) 把目标 jar 自身也索引进去（内部类/方法引用要能解析）
            v.indexJar(target, "SELF:" + target, true);
            System.out.println("[VerifyJar] self classes indexed = " + v.index.classes.size());

            // 2) 参考 classpath
            List<CpSource> sources = v.buildCpSources();
            v.cpSources.addAll(sources);
            long idxStart = System.currentTimeMillis();
            for (CpSource src : sources) {
                try {
                    v.indexSource(src);
                } catch (Throwable t) {
                    v.cpWarnings.add("索引参考 CP 条目失败: " + src.label + " -> " + t);
                }
            }
            if (!opt.noJdk) {
                try {
                    v.indexJdk();
                } catch (Throwable t) {
                    v.cpWarnings.add("索引 JDK (jrt:/) 失败: " + t);
                }
            }
            System.out.println("[VerifyJar] reference classes indexed = " + v.index.classes.size()
                    + " (conflicts=" + v.index.conflicts.size() + ", cp warnings=" + v.cpWarnings.size() + ")");
            System.out.println("[VerifyJar] index time = " + (System.currentTimeMillis() - idxStart) + " ms");

            // 3) 扫描目标 jar 的引用
            long scanStart = System.currentTimeMillis();
            v.scanTargetJar(target);
            System.out.println("[VerifyJar] scanned classes = " + v.scan.classCount
                    + ", unique refs = " + v.scan.refs.size()
                    + ", raw refs = " + v.scan.rawRefs
                    + " (" + (System.currentTimeMillis() - scanStart) + " ms)");

            // 4) 逐条解析
            long resStart = System.currentTimeMillis();
            v.resolveAll();
            System.out.println("[VerifyJar] resolved = " + v.refResolvedCount
                    + ", ERROR = " + v.refErrorCount
                    + ", WARNING = " + v.refWarningCount
                    + ", ignored compile-only annotations = " + v.ignoredAnnotationCount
                    + " (" + (System.currentTimeMillis() - resStart) + " ms)");

            // 5) jar 结构检查
            EnvInfo env = v.loadEnv();
            v.structure = v.checkStructure(target, env);
            System.out.println("[VerifyJar] structure checks: ERROR = " + v.structure.errorCount
                    + ", WARNING = " + v.structure.warningCount);

            // 6) 输出报告
            int totalErrors = v.refErrorCount + v.structure.errorCount;
            String report = v.buildReport(env, System.currentTimeMillis() - t0);
            Path reportPath = opt.report.toAbsolutePath().normalize();
            try {
                if (reportPath.getParent() != null) {
                    Files.createDirectories(reportPath.getParent());
                }
                Files.writeString(reportPath, report, StandardCharsets.UTF_8);
            } catch (IOException e) {
                System.err.println("[VerifyJar] 写报告失败: " + reportPath + " -> " + e);
            }

            System.out.println();
            System.out.println("[VerifyJar] ================= RESULT =================");
            System.out.println("[VerifyJar] errors   = " + totalErrors + " (refs=" + v.refErrorCount + ", structure=" + v.structure.errorCount + ")");
            System.out.println("[VerifyJar] warnings = " + (v.refWarningCount + v.structure.warningCount)
                    + " (refs=" + v.refWarningCount + ", structure=" + v.structure.warningCount + ")");
            System.out.println("[VerifyJar] report   = " + reportPath);
            System.out.println("[VerifyJar] " + (totalErrors == 0 ? "PASS" : "FAIL"));
            return totalErrors == 0 ? 0 : 1;
        }
    }

    // =====================================================================
    // 参考 classpath 条目
    // =====================================================================
    static final class CpSource {
        final char kind; // 'J' = jar, 'D' = class 目录, 'K' = jdk
        final Path path;
        final String label;

        CpSource(char kind, Path path, String label) {
            this.kind = kind;
            this.path = path;
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    List<CpSource> buildCpSources() throws IOException {
        List<String> specs = new ArrayList<>(opt.cpSpecs);
        if (specs.isEmpty()) {
            Path build = opt.projectRoot.resolve("build");
            specs.add("dir:" + build.resolve("mc-intermediary"));
            specs.add("jars:" + build.resolve("fabric-api-modules"));
            specs.add("jars:" + opt.instanceDir.resolve("mods"));
            specs.add("jarsr:" + opt.minecraftHome.resolve("libraries"));
        }
        List<CpSource> out = new ArrayList<>();
        for (String spec : specs) {
            expandSpec(spec, out);
        }
        return out;
    }

    void expandSpec(String rawSpec, List<CpSource> out) throws IOException {
        String spec = rawSpec == null ? "" : rawSpec.trim();
        if (spec.isEmpty()) {
            return;
        }
        if (spec.startsWith("#")) {
            return;
        }
        if (spec.startsWith("file:")) {
            Path listFile = Paths.get(spec.substring("file:".length()));
            if (!Files.isRegularFile(listFile)) {
                cpWarnings.add("classpath 列表文件不存在: " + listFile);
                return;
            }
            for (String line : Files.readAllLines(listFile, StandardCharsets.UTF_8)) {
                String s = line.trim();
                if (s.startsWith("\uFEFF")) {
                    s = s.substring(1).trim(); // 去掉 UTF-8 BOM
                }
                if (!s.isEmpty() && !s.startsWith("#")) {
                    expandSpec(s, out);
                }
            }
            return;
        }
        if (spec.startsWith("jarsr:")) {
            Path dir = Paths.get(spec.substring("jarsr:".length()));
            if (!Files.isDirectory(dir)) {
                cpWarnings.add("参考 CP 目录不存在: " + dir);
                return;
            }
            List<Path> jars = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(p -> p.getFileName() != null
                        && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")
                        && Files.isRegularFile(p)).forEach(jars::add);
            }
            jars.sort(Comparator.comparing(p -> p.toString()));
            for (Path p : jars) {
                out.add(new CpSource('J', p, p.toString()));
            }
            return;
        }
        if (spec.startsWith("jars:")) {
            addJarsInDir(Paths.get(spec.substring("jars:".length())), out);
            return;
        }
        if (spec.startsWith("dir:")) {
            Path dir = Paths.get(spec.substring("dir:".length()));
            if (Files.isDirectory(dir)) {
                out.add(new CpSource('D', dir, dir.toString()));
            } else {
                cpWarnings.add("参考 CP 目录不存在: " + dir);
            }
            return;
        }
        if (spec.startsWith("jar:")) {
            Path jar = Paths.get(spec.substring("jar:".length()));
            if (Files.isRegularFile(jar)) {
                out.add(new CpSource('J', jar, jar.toString()));
            } else {
                cpWarnings.add("参考 CP jar 不存在: " + jar);
            }
            return;
        }
        // 通配符 / * 后缀
        String s = spec;
        if (s.endsWith("\\*") || s.endsWith("/*")) {
            addJarsInDir(Paths.get(s.substring(0, s.length() - 2)), out);
            return;
        }
        Path p;
        try {
            p = Paths.get(s);
        } catch (java.nio.file.InvalidPathException ipe) {
            cpWarnings.add("参考 CP 条目路径非法，已跳过: " + spec + " -> " + ipe.getMessage());
            return;
        }
        if (Files.isDirectory(p)) {
            out.add(new CpSource('D', p, p.toString()));
        } else if (Files.isRegularFile(p)) {
            out.add(new CpSource('J', p, p.toString()));
        } else if (s.indexOf('*') >= 0 || s.indexOf('?') >= 0) {
            Path parent = p.getParent();
            if (parent == null || !Files.isDirectory(parent)) {
                cpWarnings.add("参考 CP 通配路径无效: " + spec);
                return;
            }
            String pattern = p.getFileName() == null ? "*" : p.getFileName().toString();
            String regex = pattern.replace(".", "\\.").replace("*", ".*").replace("?", ".");
            Pattern re = Pattern.compile(regex);
            List<Path> matched = new ArrayList<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(parent)) {
                for (Path child : ds) {
                    Path fn = child.getFileName();
                    if (fn != null && re.matcher(fn.toString()).matches() && Files.isRegularFile(child)) {
                        matched.add(child);
                    }
                }
            }
            matched.sort(Comparator.comparing(x -> x.toString()));
            for (Path m : matched) {
                out.add(new CpSource('J', m, m.toString()));
            }
        } else {
            cpWarnings.add("参考 CP 条目不存在，已跳过: " + spec);
        }
    }

    void addJarsInDir(Path dir, List<CpSource> out) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            cpWarnings.add("参考 CP 目录不存在: " + dir);
            return;
        }
        List<Path> jars = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.jar")) {
            for (Path p : ds) {
                if (Files.isRegularFile(p)) {
                    jars.add(p);
                }
            }
        }
        jars.sort(Comparator.comparing(x -> x.getFileName().toString()));
        for (Path p : jars) {
            out.add(new CpSource('J', p, p.toString()));
        }
    }

    void indexSource(CpSource src) throws IOException {
        switch (src.kind) {
            case 'J':
                indexJar(src.path, src.label, false);
                break;
            case 'D':
                indexDirWalk(src.path, src.label, false);
                break;
            default:
                break;
        }
    }

    void indexJdk() throws IOException {
        FileSystem fs;
        try {
            fs = FileSystems.getFileSystem(URI.create("jrt:/"));
        } catch (FileSystemNotFoundException e) {
            fs = FileSystems.newFileSystem(URI.create("jrt:/"), Collections.emptyMap());
        }
        Path modules = fs.getPath("/modules");
        if (!Files.isDirectory(modules)) {
            cpWarnings.add("当前 JVM 不支持 jrt:/ 文件系统，跳过 JDK 符号索引");
            return;
        }
        List<Path> modDirs = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(modules)) {
            for (Path p : ds) {
                modDirs.add(p);
            }
        }
        modDirs.sort(Comparator.comparing(p -> p.getFileName().toString()));
        for (Path mod : modDirs) {
            String mn = mod.getFileName() == null ? "?" : mod.getFileName().toString();
            try {
                indexDirWalk(mod, "jdk:" + mn, false);
            } catch (Throwable t) {
                cpWarnings.add("索引 JDK 模块失败: " + mn + " -> " + t);
            }
        }
    }

    void indexJar(Path jar, String label, boolean self) throws IOException {
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            List<ZipEntry> entries = zipEntries(zf);
            entries.sort(Comparator.comparing(ZipEntry::getName));
            for (ZipEntry e : entries) {
                String n = e.getName();
                if (e.isDirectory() || !n.endsWith(".class")) {
                    continue;
                }
                if (n.startsWith("META-INF/") || n.equals("module-info.class") || n.endsWith("/module-info.class")) {
                    continue;
                }
                try (InputStream in = zf.getInputStream(e)) {
                    byte[] bytes = in.readAllBytes();
                    indexClassBytes(bytes, label + "!" + n, self);
                } catch (Throwable t) {
                    addLoadWarning(label + "!" + n + " -> " + t);
                }
            }
        } catch (ZipException ze) {
            addLoadWarning("无法作为 zip/jar 打开: " + label + " -> " + ze);
        }
    }

    void indexDirWalk(Path root, String label, boolean self) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            Iterator<Path> it = walk.iterator();
            while (it.hasNext()) {
                Path p = it.next();
                String fn = p.getFileName() == null ? "" : p.getFileName().toString();
                if (!fn.endsWith(".class") || fn.equals("module-info.class")) {
                    continue;
                }
                if (Files.isDirectory(p)) {
                    continue;
                }
                try {
                    byte[] bytes = Files.readAllBytes(p);
                    String rel = root.relativize(p).toString().replace('\\', '/');
                    indexClassBytes(bytes, label + "/" + rel, self);
                } catch (Throwable t) {
                    addLoadWarning(label + "/" + p.getFileName() + " -> " + t);
                }
            }
        }
    }

    // =====================================================================
    // 类索引
    // =====================================================================
    static final class AbortIndex extends RuntimeException {
        AbortIndex() {
            super(null, null, false, false);
        }
    }

    static final class ClassInfo {
        final String name;
        final String superName;
        final String[] interfaces;
        final int access;
        final String source;
        final int version;
        ArrayList<String> methodList = new ArrayList<>(10);
        ArrayList<String> fieldList = new ArrayList<>(4);
        String[] methods = NO_STR;
        String[] fields = NO_STR;

        ClassInfo(String name, String superName, String[] interfaces, int access, String source, int version) {
            this.name = name;
            this.superName = superName;
            this.interfaces = interfaces == null ? NO_STR : interfaces;
            this.access = access;
            this.source = source;
            this.version = version;
        }

        void finish() {
            methods = methodList.isEmpty() ? NO_STR : methodList.toArray(NO_STR);
            fields = fieldList.isEmpty() ? NO_STR : fieldList.toArray(NO_STR);
            methodList = null;
            fieldList = null;
        }

        boolean hasMethod(String name, String desc) {
            return memberMatches(methods, name, desc);
        }

        boolean hasField(String name, String desc) {
            return memberMatches(fields, name, desc);
        }

        void collectCandidates(String name, boolean isMethod, List<String> out) {
            String[] arr = isMethod ? methods : fields;
            String prefix = name + SEP;
            for (String key : arr) {
                if (key.startsWith(prefix)) {
                    String cand = key;
                    if (!out.contains(cand)) {
                        out.add(cand);
                    }
                    if (out.size() >= 6) {
                        return;
                    }
                }
            }
        }
    }

    static boolean memberMatches(String[] arr, String name, String desc) {
        int nlen = name.length();
        int dlen = desc.length();
        for (String key : arr) {
            if (key.length() != nlen + 1 + dlen) {
                continue;
            }
            if (!key.startsWith(name)) {
                continue;
            }
            if (key.charAt(nlen) != SEP) {
                continue;
            }
            boolean ok = true;
            for (int i = 0; i < dlen; i++) {
                if (key.charAt(nlen + 1 + i) != desc.charAt(i)) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return true;
            }
        }
        return false;
    }

    static final class Index {
        final Map<String, ClassInfo> classes = new HashMap<>(1 << 18);
        final List<String[]> conflicts = new ArrayList<>();
        final Map<String, String> pool = new HashMap<>(1 << 19);
        final List<String> loadWarnings = new ArrayList<>();
        final Map<String, Integer> sourceCounts = new LinkedHashMap<>();
        int totalClassFilesRead;

        String intern(String s) {
            String e = pool.get(s);
            if (e != null) {
                return e;
            }
            pool.put(s, s);
            return s;
        }

        boolean containsClass(String internalName) {
            return classes.containsKey(internalName);
        }

        ClassInfo get(String internalName) {
            return classes.get(internalName);
        }
    }

    void addLoadWarning(String msg) {
        if (index.loadWarnings.size() < 80) {
            index.loadWarnings.add(msg);
        }
    }

    void indexClassBytes(byte[] bytes, String where, boolean self) {
        index.totalClassFilesRead++;
        try {
            final ClassInfo[] holder = new ClassInfo[1];
            ClassReader cr = new ClassReader(bytes);
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                    ClassInfo old = index.classes.get(name);
                    if (old != null) {
                        if (index.conflicts.size() < 5000) {
                            index.conflicts.add(new String[]{name, old.source, where});
                        }
                        throw new AbortIndex();
                    }
                    ClassInfo ci = new ClassInfo(name, superName, interfaces, access, where, version & 0xFFFF);
                    index.classes.put(name, ci);
                    holder[0] = ci;                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                    ClassInfo ci = holder[0];
                    if (ci != null) {
                        ci.methodList.add(index.intern(name + SEP + descriptor));
                    }
                    return null;
                }

                @Override
                public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                    ClassInfo ci = holder[0];
                    if (ci != null) {
                        ci.fieldList.add(index.intern(name + SEP + descriptor));
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            ClassInfo ci = holder[0];
            if (ci != null) {
                ci.finish();
            }
        } catch (AbortIndex ignored) {
            // 重复类，先出现者为准
        } catch (Throwable t) {
            addLoadWarning("解析 class 失败: " + where + " -> " + t);
        }
    }

    // =====================================================================
    // 引用收集（扫描目标 jar）
    // =====================================================================
    enum Severity {
        ERROR, WARNING
    }

    static String severityName(Severity s) {
        return s == Severity.ERROR ? "ERROR" : "WARNING";
    }

    static final class Resolution {
        static final int RESOLVED = 0;
        static final int MISSING_CLASS = 1;
        static final int MISSING_MEMBER = 2;
        static final int INCOMPLETE_HIERARCHY = 3;
        int status;
        String foundIn;
        String missingAncestor;
        List<String> missingAncestors = new ArrayList<>();
        List<String> candidates = new ArrayList<>();
    }

    static final class Ref {
        final String selfClass;
        final String context;
        final char kind; // 'C' 类 / 'M' 方法 / 'F' 字段
        final int opcode;
        final String owner;
        final String name;
        final String desc;
        final Severity defaultSeverity;
        final String note;
        int line;
        int count = 1;
        boolean resolved;
        Severity severity;
        boolean ignored;
        String detail;
        String suggestion;
        Resolution resolution;

        Ref(String selfClass, String context, char kind, int opcode, String owner, String name, String desc,
            Severity defaultSeverity, String note) {
            this.selfClass = selfClass;
            this.context = context;
            this.kind = kind;
            this.opcode = opcode;
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.defaultSeverity = defaultSeverity;
            this.note = note;
        }

        String targetText() {
            if (kind == 'C') {
                return owner;
            }
            return owner + "." + name + desc;
        }
    }

    static final class ScanResult {
        final Map<String, Ref> refs = new LinkedHashMap<>();
        final Map<String, Integer> classMajor = new LinkedHashMap<>();
        final Map<String, String> sourceFiles = new HashMap<>();
        final List<String> scanWarnings = new ArrayList<>();
        int classCount;
        long rawRefs;
    }

    void scanTargetJar(Path jar) throws IOException {
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            List<ZipEntry> entries = zipEntries(zf);
            entries.sort(Comparator.comparing(ZipEntry::getName));
            for (ZipEntry e : entries) {
                String n = e.getName();
                if (e.isDirectory() || !n.endsWith(".class") || n.startsWith("META-INF/")) {
                    continue;
                }
                if (n.equals("module-info.class") || n.endsWith("/module-info.class")) {
                    continue;
                }
                try (InputStream in = zf.getInputStream(e)) {
                    byte[] bytes = in.readAllBytes();
                    scanClass(bytes);
                } catch (Throwable t) {
                    if (scan.scanWarnings.size() < 80) {
                        scan.scanWarnings.add("扫描 class 失败: " + n + " -> " + t);
                    }
                }
            }
        }
    }

    void addRef(String selfClass, String context, int line, char kind, int opcode,
                String owner, String name, String desc, Severity sev, String note) {
        if (owner == null || owner.isEmpty()) {
            return;
        }
        String key = selfClass + '|' + context + '|' + kind + '|' + owner + '|'
                + (name == null ? "" : name) + '|' + (desc == null ? "" : desc);
        Ref ref = scan.refs.get(key);
        scan.rawRefs++;
        if (ref == null) {
            ref = new Ref(selfClass, context, kind, opcode, owner, name, desc, sev, note);
            ref.line = line;
            scan.refs.put(key, ref);
        } else {
            ref.count++;
            if (line > 0 && (ref.line == 0 || line < ref.line)) {
                ref.line = line;
            }
        }
    }

    // ---- 类型/描述符 -> 类引用 ----
    void addTypeRef(String self, String ctx, int line, Type t, Severity sev, String note) {
        if (t == null) {
            return;
        }
        switch (t.getSort()) {
            case Type.OBJECT:
                addRef(self, ctx, line, 'C', 0, t.getInternalName(), null, null, sev, note);
                break;
            case Type.ARRAY:
                addTypeRef(self, ctx, line, t.getElementType(), sev, note);
                break;
            case Type.METHOD:
                addMethodDescRefs(self, ctx, line, t.getDescriptor(), sev, note);
                break;
            default:
                break;
        }
    }

    void addTypeDescRefs(String self, String ctx, int line, String desc, Severity sev, String note) {
        if (desc == null || desc.isEmpty()) {
            return;
        }
        try {
            addTypeRef(self, ctx, line, Type.getType(desc), sev, note);
        } catch (Throwable ignored) {
        }
    }

    void addMethodDescRefs(String self, String ctx, int line, String desc, Severity sev, String note) {
        if (desc == null || desc.isEmpty()) {
            return;
        }
        try {
            Type mt = Type.getMethodType(desc);
            for (Type arg : mt.getArgumentTypes()) {
                addTypeRef(self, ctx, line, arg, sev, note);
            }
            addTypeRef(self, ctx, line, mt.getReturnType(), sev, note);
        } catch (Throwable ignored) {
        }
    }

    static String classFromTypeOperand(String operand) {
        if (operand == null || operand.isEmpty()) {
            return null;
        }
        if (operand.charAt(0) == '[') {
            try {
                Type t = Type.getType(operand);
                Type el = t;
                while (el.getSort() == Type.ARRAY) {
                    el = el.getElementType();
                }
                return el.getSort() == Type.OBJECT ? el.getInternalName() : null;
            } catch (Throwable t) {
                return null;
            }
        }
        return operand;
    }

    static String normalizeMemberOwner(String owner) {
        if (owner != null && owner.startsWith("[")) {
            return "java/lang/Object";
        }
        return owner;
    }

    // ---- 常量 / Handle / invokedynamic ----
    void addHandleRef(String self, String ctx, int line, Handle h, String note) {
        if (h == null) {
            return;
        }
        int tag = h.getTag();
        boolean fieldHandle = tag == Opcodes.H_GETFIELD || tag == Opcodes.H_GETSTATIC
                || tag == Opcodes.H_PUTFIELD || tag == Opcodes.H_PUTSTATIC;
        addRef(self, ctx, line, fieldHandle ? 'F' : 'M', 0,
                normalizeMemberOwner(h.getOwner()), h.getName(), h.getDesc(), Severity.ERROR, note);
    }

    void addConstantArg(String self, String ctx, int line, Object value, String note) {
        if (value instanceof Type) {
            Type t = (Type) value;
            if (t.getSort() == Type.METHOD) {
                addMethodDescRefs(self, ctx, line, t.getDescriptor(), Severity.WARNING, note + ":method-type");
            } else {
                addTypeRef(self, ctx, line, t, Severity.ERROR, note + ":type");
            }
        } else if (value instanceof Handle) {
            addHandleRef(self, ctx, line, (Handle) value, note + ":handle");
        } else if (value instanceof ConstantDynamic) {
            addCondyRef(self, ctx, line, (ConstantDynamic) value, note + ":condy");
        }
    }

    void addCondyRef(String self, String ctx, int line, ConstantDynamic cd, String note) {
        if (cd == null) {
            return;
        }
        addTypeDescRefs(self, ctx, line, cd.getDescriptor(), Severity.ERROR, note + ":type");
        addHandleRef(self, ctx, line, cd.getBootstrapMethod(), note + ":bootstrap");
        for (int i = 0; i < cd.getBootstrapMethodArgumentCount(); i++) {
            addConstantArg(self, ctx, line, cd.getBootstrapMethodArgument(i), note + ":arg" + i);
        }
    }

    void addIndyRef(String self, String ctx, int line, String name, String descriptor, Handle bsm, Object[] args) {
        addHandleRef(self, ctx, line, bsm, "indy-bootstrap");
        addMethodDescRefs(self, ctx, line, descriptor, Severity.ERROR, "indy-descriptor");
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                addConstantArg(self, ctx, line, args[i], "indy-arg" + i);
            }
        }
    }

    // ---- 反射字符串启发式 ----
    static final Pattern FQCN = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+");
    static final String[] KNOWN_PKG_PREFIXES = {
            "net.minecraft.", "fi.dy.masa.", "net.fabricmc.", "com.mojang.", "world.agop.", "org.spongepowered.asm."
    };

    void checkReflectiveString(String self, String ctx, int line, String s) {
        if (s == null || s.length() < 8 || s.length() > 240 || !FQCN.matcher(s).matches()) {
            return;
        }
        int pos = s.lastIndexOf('.');
        String simple = s.substring(pos + 1);
        boolean looksClass = !simple.isEmpty()
                && (Character.isUpperCase(simple.charAt(0)) || simple.matches("class_[0-9]+"));
        if (!looksClass) {
            return;
        }
        String prefix = s.substring(0, pos + 1);
        boolean known = false;
        for (String p : KNOWN_PKG_PREFIXES) {
            if (prefix.startsWith(p)) {
                known = true;
                break;
            }
        }
        if (!known) {
            return;
        }
        addRef(self, ctx, line, 'C', 0, s.replace('.', '/'), null, null, Severity.WARNING,
                "字符串疑似类名（反射/配置用），无法静态确认是否为有效类引用");
    }

    // ---- 注解 ----
    void addAnnotationTypeRef(String self, String ctx, int line, String descriptor, Severity sev) {
        if (descriptor == null) {
            return;
        }
        addTypeDescRefs(self, ctx, line, descriptor, sev, "annotation-type");
    }

    final class RefAnnotationVisitor extends AnnotationVisitor {
        final String self;
        final String ctx;
        final int line;
        final Severity sev;

        RefAnnotationVisitor(String self, String ctx, int line, Severity sev) {
            super(Opcodes.ASM9);
            this.self = self;
            this.ctx = ctx;
            this.line = line;
            this.sev = sev;
        }

        @Override
        public void visit(String name, Object value) {
            if (value instanceof Type) {
                Type t = (Type) value;
                if (t.getSort() == Type.METHOD) {
                    addMethodDescRefs(self, ctx, line, t.getDescriptor(), sev, "annotation-value:method-type");
                } else {
                    addTypeRef(self, ctx, line, t, sev, "annotation-value:type");
                }
            } else if (value instanceof Type[]) {
                for (Type t : (Type[]) value) {
                    addTypeRef(self, ctx, line, t, sev, "annotation-value:type");
                }
            } else if (value instanceof Handle) {
                addHandleRef(self, ctx, line, (Handle) value, "annotation-value:handle");
            } else if (value instanceof ConstantDynamic) {
                addCondyRef(self, ctx, line, (ConstantDynamic) value, "annotation-value:condy");
            }
        }

        @Override
        public void visitEnum(String name, String descriptor, String value) {
            addTypeDescRefs(self, ctx, line, descriptor, sev, "annotation-enum:" + name);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String name, String descriptor) {
            addAnnotationTypeRef(self, ctx, line, descriptor, sev);
            return new RefAnnotationVisitor(self, ctx, line, sev);
        }

        @Override
        public AnnotationVisitor visitArray(String name) {
            return new RefAnnotationVisitor(self, ctx, line, sev);
        }
    }

    // ---- 泛型签名 ----
    void collectSignatureRefs(String signature, String self, String ctx, String kindNote) {
        if (signature == null || signature.isEmpty()) {
            return;
        }
        try {
            final List<String> found = new ArrayList<>();
            new SignatureReader(signature).accept(new SignatureVisitor(Opcodes.ASM9) {
                final Deque<String> stack = new ArrayDeque<>();

                @Override
                public void visitClassType(String name) {
                    found.add(name);
                    stack.push(name);
                }

                @Override
                public void visitInnerClassType(String name) {
                    String outer = stack.isEmpty() ? "" : stack.peek();
                    String full = outer.isEmpty() ? name : outer + "$" + name;
                    found.add(full);
                    stack.push(full);
                }

                @Override
                public void visitEnd() {
                    if (!stack.isEmpty()) {
                        stack.pop();
                    }
                }
            });
            for (String c : found) {
                addRef(self, ctx, 0, 'C', 0, c, null, null, Severity.WARNING, "generic signature(" + kindNote + ")");
            }
        } catch (Throwable ignored) {
        }
    }

    // ---- 扫描单个 class ----
    void scanClass(byte[] bytes) {
        final ClassReader cr;
        try {
            cr = new ClassReader(bytes);
        } catch (Throwable t) {
            if (scan.scanWarnings.size() < 80) {
                scan.scanWarnings.add("无法解析 class: " + t);
            }
            return;
        }
        final int major = cr.readUnsignedShort(6);
        scan.classCount++;

        final String[] selfHolder = new String[1];
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            String self;

            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                self = name;
                selfHolder[0] = name;
                scan.classMajor.put(name, version & 0xFFFF);
                if (superName != null) {
                    addRef(name, "<superclass>", 0, 'C', 0, superName, null, null, Severity.ERROR,
                            "superclass 必须在参考 CP 中存在");
                }
                if (interfaces != null) {
                    for (String itf : interfaces) {
                        addRef(name, "<interface>", 0, 'C', 0, itf, null, null, Severity.ERROR,
                                "interface 必须在参考 CP 中存在");
                    }
                }
                collectSignatureRefs(signature, name, "<class-signature>", "class");
            }

            @Override
            public void visitSource(String source, String debug) {
                if (source != null) {
                    scan.sourceFiles.put(self == null ? selfHolder[0] : self, source);
                }
            }

            @Override
            public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                addAnnotationTypeRef(self, "<class-annotation>", 0, descriptor, Severity.WARNING);
                return new RefAnnotationVisitor(self, "<class-annotation>", 0, Severity.WARNING);
            }

            @Override
            public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor, boolean visible) {
                addAnnotationTypeRef(self, "<class-type-annotation>", 0, descriptor, Severity.WARNING);
                return new RefAnnotationVisitor(self, "<class-type-annotation>", 0, Severity.WARNING);
            }

            @Override
            public void visitNestHost(String nestHost) {
                addRef(self, "<nest-host>", 0, 'C', 0, nestHost, null, null, Severity.WARNING, "nest host");
            }

            @Override
            public void visitNestMember(String nestMember) {
                addRef(self, "<nest-member>", 0, 'C', 0, nestMember, null, null, Severity.WARNING, "nest member");
            }

            @Override
            public void visitPermittedSubclass(String permittedSubclass) {
                addRef(self, "<permitted-subclass>", 0, 'C', 0, permittedSubclass, null, null, Severity.WARNING,
                        "sealed permitted subclass");
            }

            @Override
            public void visitOuterClass(String owner, String name, String descriptor) {
                addRef(self, "<outer-class>", 0, 'C', 0, owner, null, null, Severity.WARNING, "outer class");
            }

            @Override
            public void visitInnerClass(String name, String outerName, String innerName, int access) {
                addRef(self, "<inner-class>", 0, 'C', 0, name, null, null, Severity.WARNING, "inner class 元数据");
                if (outerName != null) {
                    addRef(self, "<inner-class>", 0, 'C', 0, outerName, null, null, Severity.WARNING,
                            "inner class 元数据(outer)");
                }
            }

            @Override
            public RecordComponentVisitor visitRecordComponent(String name, String descriptor, String signature) {
                addTypeDescRefs(self, "<record-component:" + name + ">", 0, descriptor, Severity.ERROR,
                        "record component 类型");
                collectSignatureRefs(signature, self, "<record-component:" + name + ">", "record-component");
                return new RecordComponentVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                        addAnnotationTypeRef(self, "<record-component:" + name + ">", 0, descriptor, Severity.WARNING);
                        return new RefAnnotationVisitor(self, "<record-component:" + name + ">", 0, Severity.WARNING);
                    }

                    @Override
                    public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor,
                                                                 boolean visible) {
                        addAnnotationTypeRef(self, "<record-component:" + name + ">", 0, descriptor, Severity.WARNING);
                        return new RefAnnotationVisitor(self, "<record-component:" + name + ">", 0, Severity.WARNING);
                    }
                };
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                final String ctx = "<field:" + name + ">";
                addTypeDescRefs(self, ctx, 0, descriptor, Severity.ERROR, "字段声明类型必须存在");
                collectSignatureRefs(signature, self, ctx, "field");
                return new FieldVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                        addAnnotationTypeRef(self, ctx, 0, descriptor, Severity.WARNING);
                        return new RefAnnotationVisitor(self, ctx, 0, Severity.WARNING);
                    }

                    @Override
                    public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor,
                                                                 boolean visible) {
                        addAnnotationTypeRef(self, ctx, 0, descriptor, Severity.WARNING);
                        return new RefAnnotationVisitor(self, ctx, 0, Severity.WARNING);
                    }
                };
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                final String ctx = name + descriptor;
                addMethodDescRefs(self, ctx, 0, descriptor, Severity.ERROR, "方法声明描述符类型必须存在");
                collectSignatureRefs(signature, self, ctx, "method");
                if (exceptions != null) {
                    for (String ex : exceptions) {
                        addRef(self, ctx, 0, 'C', 0, ex, null, null, Severity.WARNING, "throws 声明");
                    }
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    int line;

                    @Override
                    public void visitLineNumber(int l, Label start) {
                        this.line = l;
                    }

                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        String cls = classFromTypeOperand(type);
                        if (cls != null) {
                            addRef(self, ctx, line, 'C', opcode, cls, null, null, Severity.ERROR,
                                    "类型指令 " + opcodeName(opcode));
                        }
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                        addRef(self, ctx, line, 'M', opcode, normalizeMemberOwner(owner), name, descriptor,
                                Severity.ERROR, "方法调用 " + opcodeName(opcode));
                    }

                    @Override
                    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                        addRef(self, ctx, line, 'F', opcode, normalizeMemberOwner(owner), name, descriptor,
                                Severity.ERROR, "字段访问 " + opcodeName(opcode));
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        if (value instanceof Type) {
                            Type t = (Type) value;
                            if (t.getSort() == Type.METHOD) {
                                addMethodDescRefs(self, ctx, line, t.getDescriptor(), Severity.WARNING, "ldc:method-type");
                            } else {
                                addTypeRef(self, ctx, line, t, Severity.ERROR, "ldc:class 常量");
                            }
                        } else if (value instanceof Handle) {
                            addHandleRef(self, ctx, line, (Handle) value, "ldc:handle");
                        } else if (value instanceof ConstantDynamic) {
                            addCondyRef(self, ctx, line, (ConstantDynamic) value, "ldc:condy");
                        } else if (value instanceof String) {
                            checkReflectiveString(self, ctx, line, (String) value);
                        }
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String name, String descriptor, Handle bsm, Object... args) {
                        addIndyRef(self, ctx, line, name, descriptor, bsm, args);
                    }

                    @Override
                    public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
                        addTypeDescRefs(self, ctx, line, descriptor, Severity.ERROR, "multianewarray 元素类型");
                    }

                    @Override
                    public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                        if (type != null) {
                            addRef(self, ctx, line, 'C', 0, type, null, null, Severity.ERROR,
                                    "catch 异常类型（异常分派时解析）");
                        }
                    }

                    @Override
                    public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                        addAnnotationTypeRef(self, ctx, line, descriptor, Severity.WARNING);
                        return new RefAnnotationVisitor(self, ctx, line, Severity.WARNING);
                    }

                    @Override
                    public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor,
                                                                 boolean visible) {
                        addAnnotationTypeRef(self, ctx, line, descriptor, Severity.WARNING);
                        return new RefAnnotationVisitor(self, ctx, line, Severity.WARNING);
                    }

                    @Override
                    public AnnotationVisitor visitParameterAnnotation(int parameter, String descriptor, boolean visible) {
                        addAnnotationTypeRef(self, ctx, line, descriptor, Severity.WARNING);
                        return new RefAnnotationVisitor(self, ctx, line, Severity.WARNING);
                    }

                    @Override
                    public AnnotationVisitor visitAnnotationDefault() {
                        return new RefAnnotationVisitor(self, ctx, line, Severity.WARNING);
                    }

                    @Override
                    public AnnotationVisitor visitInsnAnnotation(int typeRef, TypePath typePath, String descriptor,
                                                                 boolean visible) {
                        addAnnotationTypeRef(self, ctx, line, descriptor, Severity.WARNING);
                        return new RefAnnotationVisitor(self, ctx, line, Severity.WARNING);
                    }

                    @Override
                    public AnnotationVisitor visitTryCatchAnnotation(int typeRef, TypePath typePath, String descriptor,
                                                                     boolean visible) {
                        addAnnotationTypeRef(self, ctx, line, descriptor, Severity.WARNING);
                        return new RefAnnotationVisitor(self, ctx, line, Severity.WARNING);
                    }

                    @Override
                    public AnnotationVisitor visitLocalVariableAnnotation(int typeRef, TypePath typePath, Label[] start,
                                                                          Label[] end, int[] index, String descriptor,
                                                                          boolean visible) {
                        addAnnotationTypeRef(self, ctx, line, descriptor, Severity.WARNING);
                        return new RefAnnotationVisitor(self, ctx, line, Severity.WARNING);
                    }
                };
            }
        }, 0);
        if (major > CLASS_MAJOR_JAVA21) {
            scan.scanWarnings.add("class major version 过高: " + selfHolder[0] + " major=" + major
                    + " (> Java 21 的 " + CLASS_MAJOR_JAVA21 + ")");
        }
    }

    static String opcodeName(int opcode) {
        switch (opcode) {
            case Opcodes.NEW: return "NEW";
            case Opcodes.ANEWARRAY: return "ANEWARRAY";
            case Opcodes.CHECKCAST: return "CHECKCAST";
            case Opcodes.INSTANCEOF: return "INSTANCEOF";
            case Opcodes.INVOKEVIRTUAL: return "invokevirtual";
            case Opcodes.INVOKESPECIAL: return "invokespecial";
            case Opcodes.INVOKESTATIC: return "invokestatic";
            case Opcodes.INVOKEINTERFACE: return "invokeinterface";
            case Opcodes.GETFIELD: return "getfield";
            case Opcodes.PUTFIELD: return "putfield";
            case Opcodes.GETSTATIC: return "getstatic";
            case Opcodes.PUTSTATIC: return "putstatic";
            default: return "opcode=" + opcode;
        }
    }

    // =====================================================================
    // 成员/类解析
    // =====================================================================
    Resolution resolveMember(String ownerRaw, String name, String desc, boolean isMethod) {
        String owner = normalizeMemberOwner(ownerRaw);
        Resolution res = new Resolution();
        ClassInfo start = index.get(owner);
        if (start == null) {
            res.status = Resolution.MISSING_CLASS;
            return res;
        }
        // JVM 签名多态方法：MethodHandle.invoke/invokeExact/invokeBasic、VarHandle 的全部访问模式
        // 由 JVM 在运行期按调用点描述符动态解析，class 文件中出现任意描述符都合法。
        if (isMethod && isSignaturePolymorphic(owner, name)) {
            res.status = Resolution.RESOLVED;
            res.foundIn = owner;
            return res;
        }
        boolean isCtor = isMethod && "<init>".equals(name);
        ArrayDeque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        List<String> missing = new ArrayList<>();
        queue.add(owner);
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            if (!seen.add(cur)) {
                continue;
            }
            ClassInfo ci = index.get(cur);
            if (ci == null) {
                if (missing.size() < 6) {
                    missing.add(cur);
                }
                continue;
            }
            if (isMethod ? ci.hasMethod(name, desc) : ci.hasField(name, desc)) {
                res.status = Resolution.RESOLVED;
                res.foundIn = cur;
                return res;
            }
            if (!isCtor) {
                ci.collectCandidates(name, isMethod, res.candidates);
                if (ci.superName != null) {
                    queue.add(ci.superName);
                }
                for (String itf : ci.interfaces) {
                    queue.add(itf);
                }
            }
        }
        res.missingAncestors = missing;
        if (!missing.isEmpty()) {
            res.status = Resolution.INCOMPLETE_HIERARCHY;
            res.missingAncestor = missing.get(0);
        } else {
            res.status = Resolution.MISSING_MEMBER;
        }
        return res;
    }

    static boolean isSignaturePolymorphic(String owner, String name) {
        if ("java/lang/invoke/MethodHandle".equals(owner)) {
            return "invoke".equals(name) || "invokeExact".equals(name) || "invokeBasic".equals(name);
        }
        if ("java/lang/invoke/VarHandle".equals(owner)) {
            // VarHandle 的访问模式方法（get/set/compareAndSet/...）全部签名多态
            return !"accessModeType".equals(name);
        }
        return false;
    }

    void resolveAll() {
        List<Ref> refList = new ArrayList<>(scan.refs.values());
        for (Ref ref : refList) {
            if (ref.kind == 'C') {
                if (index.containsClass(ref.owner)) {
                    ref.resolved = true;
                    refResolvedCount++;
                } else if (isCompileOnlyAnnotation(ref)) {
                    ref.ignored = true;
                    ignoredAnnotationCount++;
                    ignoredAnnotationTargets.merge(ref.targetText(), 1, Integer::sum);
                } else {
                    ref.severity = ref.defaultSeverity;
                    ref.detail = "类不存在：参考 classpath 中没有 " + ref.owner.replace('/', '.');
                    ref.suggestion = suggestionForMissingClass(ref.owner);
                }
            } else {
                Resolution res = resolveMember(ref.owner, ref.name, ref.desc, ref.kind == 'M');
                ref.resolution = res;
                if (res.status == Resolution.RESOLVED) {
                    ref.resolved = true;
                    refResolvedCount++;
                } else if (res.status == Resolution.MISSING_CLASS) {
                    ref.severity = ref.defaultSeverity;
                    ref.detail = "owner 类不存在：参考 classpath 中没有 " + ref.owner.replace('/', '.');
                    ref.suggestion = suggestionForMissingClass(ref.owner);
                } else if (res.status == Resolution.MISSING_MEMBER) {
                    ref.severity = ref.defaultSeverity;
                    ref.detail = "成员不存在：在 " + ref.owner.replace('/', '.') + " 及其父类/接口链中找不到 "
                            + (ref.kind == 'M' ? "方法" : "字段") + " " + ref.name + ref.desc;
                    ref.suggestion = suggestionForMember(ref);
                } else {
                    // 继承链不完整：无法确认（可能是可选依赖 / 未加载的 jar）
                    ref.severity = Severity.WARNING;
                    ref.detail = "无法确认：解析 " + ref.owner.replace('/', '.') + " 的继承链时，参考 CP 缺少 "
                            + (res.missingAncestor == null ? "?" : res.missingAncestor.replace('/', '.'))
                            + "（继承链不完整），不能断定该成员不存在";
                    ref.suggestion = suggestionForMember(ref);
                }
            }
            if (!ref.resolved && !ref.ignored) {
                if (ref.severity == Severity.ERROR) {
                    refErrorCount++;
                } else {
                    refWarningCount++;
                }
                String cat = errorCategory(ref);
                errorCategories.merge(cat, 1, Integer::sum);
                if (ref.severity == Severity.ERROR) {
                    errorTargets.merge(ref.targetText(), 1, Integer::sum);
                }
            }
        }
    }

    static final String[] COMPILE_ONLY_ANNOTATION_PREFIXES = {
            "javax/annotation/", "org/jetbrains/annotations/", "androidx/annotation/",
            "org/intellij/lang/annotations/", "com/google/errorprone/annotations/",
            "com/llamalad7/mixinextras/sugar/", "io/github/llamalad7/mixinextras/sugar/",
            "lombok/", "org/jspecify/annotations/"
    };

    static boolean isCompileOnlyAnnotation(Ref ref) {
        // 编译期/IDE 专用注解（CLASS retention）不在运行期 CP 上是正常的，
        // 其派生引用（注解类型、InnerClasses 元数据等）都是 WARNING 级软引用。
        if (ref.kind != 'C' || ref.defaultSeverity != Severity.WARNING) {
            return false;
        }
        for (String p : COMPILE_ONLY_ANNOTATION_PREFIXES) {
            if (ref.owner.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    static String errorCategory(Ref ref) {
        if (ref.resolved) {
            return "";
        }
        boolean error = ref.severity == Severity.ERROR;
        if (ref.kind == 'C') {
            return error ? "类缺失" : "类引用告警(软)";
        }
        if (ref.resolution != null && ref.resolution.status == Resolution.INCOMPLETE_HIERARCHY) {
            return "继承链不完整(无法判定)";
        }
        if (ref.resolution != null && ref.resolution.status == Resolution.MISSING_CLASS) {
            return "owner 类缺失";
        }
        if (ref.kind == 'M') {
            return error ? "方法未解析" : "方法引用告警(软)";
        }
        return error ? "字段未解析" : "字段引用告警(软)";
    }

    String suggestionForMissingClass(String internalName) {
        String dotted = internalName.replace('/', '.');
        StringBuilder sb = new StringBuilder();
        if (dotted.startsWith("net.minecraft.")) {
            sb.append("MC 符号必须使用 intermediary 名（net.minecraft.class_XXXX）。请核对 class_XXXX 编号是否正确：");
            sb.append("`javap -p -cp build\\mc-intermediary ").append(dotted).append("`；");
            sb.append("或在 build\\mappings.tiny 中搜索对应 official 名（Select-String -Path build\\mappings.tiny -Pattern '")
                    .append(dotted.substring(dotted.lastIndexOf('.') + 1)).append("'）。");
        } else if (dotted.startsWith("fi.dy.masa.")) {
            sb.append("确认 litematica/malilib jar 已包含在参考 CP（mods 目录）且版本提供该类：");
            sb.append("`javap -p -cp \"mods\\[...litematica....jar\" ").append(dotted).append("`。");
        } else if (dotted.startsWith("net.fabricmc.fabric.")) {
            sb.append("Fabric API 类来自 build\\fabric-api-modules\\*.jar；确认对应模块 jar 存在且 API 版本匹配。");
        } else {
            sb.append("确认该依赖 jar 是否在运行期 classpath 中（mods 或 .minecraft\\libraries），以及类名/命名空间是否正确。");
        }
        String similar = similarSimpleName(internalName);
        if (similar != null) {
            sb.append(" 参考 CP 中存在同名简单名的类: ").append(similar).append("。");
        }
        return sb.toString();
    }

    String similarSimpleName(String internalName) {
        int slash = internalName.lastIndexOf('/');
        String simple = slash >= 0 ? internalName.substring(slash + 1) : internalName;
        if (simple.length() < 3) {
            return null;
        }
        String suffix = "/" + simple;
        List<String> found = new ArrayList<>();
        for (String n : index.classes.keySet()) {
            if (n.endsWith(suffix)) {
                found.add(n.replace('/', '.'));
                if (found.size() >= 5) {
                    break;
                }
            }
        }
        return found.isEmpty() ? null : String.join(", ", found);
    }

    String suggestionForMember(Ref ref) {
        StringBuilder sb = new StringBuilder();
        if (ref.kind == 'M') {
            sb.append("核对 intermediary 方法名 method_XXXX 与完整描述符（参数/返回类型必须逐字节一致，")
                    .append("例如 class_1657 与 class_1656 写错也会 NoSuchMethodError）。");
        } else {
            sb.append("核对 intermediary 字段名 field_XXXX 与描述符（字段类型必须一致）。");
        }
        if (ref.resolution != null && !ref.resolution.candidates.isEmpty()) {
            sb.append(" 参考 CP 中同名的成员: ");
            List<String> shown = new ArrayList<>();
            for (String c : ref.resolution.candidates) {
                shown.add(c.replace(SEP, ' '));
                if (shown.size() >= 6) {
                    break;
                }
            }
            sb.append(String.join("; ", shown)).append("。");
        }
        ClassInfo ci = index.get(normalizeMemberOwner(ref.owner));
        if (ci != null) {
            String dottedOwner = ref.owner.replace('/', '.');
            if (ref.owner.startsWith("net/minecraft/") || ref.owner.startsWith("com/mojang/")) {
                sb.append(" 检查真实签名: `javap -p -s -cp \"build\\mc-intermediary\" ")
                        .append(dottedOwner).append("`。");
            } else if (!ci.source.startsWith("jdk:")) {
                String src = ci.source;
                int bang = src.lastIndexOf('!');
                String cpPath = bang > 0 ? src.substring(0, bang) : src;
                sb.append(" 检查真实签名: `javap -p -s -cp \"").append(cpPath).append("\" ")
                        .append(dottedOwner).append("`。");
            }
        }
        return sb.toString();
    }

    // =====================================================================
    // 环境信息 / mods 元数据
    // =====================================================================
    static final class ModInfo {
        String id;
        String version;
        String file;

        ModInfo(String id, String version, String file) {
            this.id = id;
            this.version = version;
            this.file = file;
        }
    }

    static final class EnvInfo {
        String mcVersion = "unknown";
        String loaderVersion = "unknown";
        final Map<String, ModInfo> mods = new LinkedHashMap<>();
        final List<String> notes = new ArrayList<>();
    }

    EnvInfo loadEnv() {
        EnvInfo env = new EnvInfo();
        // MC 版本：实例目录名 或 1.21.1.json 的 id
        String dirName = opt.instanceDir.getFileName() == null ? "unknown" : opt.instanceDir.getFileName().toString();
        env.mcVersion = dirName;
        Path verJson = opt.instanceDir.resolve(dirName + ".json");
        if (Files.isRegularFile(verJson)) {
            try {
                JsonElement je = JsonParser.parseString(Files.readString(verJson, StandardCharsets.UTF_8));
                if (je.isJsonObject() && je.getAsJsonObject().has("id")) {
                    String id = je.getAsJsonObject().get("id").getAsString();
                    if (id != null && !id.isEmpty()) {
                        env.mcVersion = id;
                    }
                }
            } catch (Throwable t) {
                env.notes.add("解析版本 json 失败: " + verJson + " -> " + t);
            }
        }
        // mods 目录 id/version 映射
        Path modsDir = opt.instanceDir.resolve("mods");
        if (Files.isDirectory(modsDir)) {
            List<Path> jars = new ArrayList<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(modsDir, "*.jar")) {
                for (Path p : ds) {
                    if (Files.isRegularFile(p)) {
                        jars.add(p);
                    }
                }
            } catch (IOException e) {
                env.notes.add("读取 mods 目录失败: " + e);
            }
            jars.sort(Comparator.comparing(x -> x.getFileName().toString()));
            for (Path jar : jars) {
                scanModJar(jar, env, 0);
            }
        } else {
            env.notes.add("mods 目录不存在: " + modsDir);
        }
        // Fabric Loader 版本：libraries 里的 fabric-loader-*.jar 的 fabric.mod.json
        Path loaderJar = findLoaderJar();
        if (loaderJar != null) {
            JsonObject obj = readFabricModJson(loaderJar);
            if (obj != null && obj.has("version")) {
                env.loaderVersion = obj.get("version").getAsString();
            } else {
                String fn = loaderJar.getFileName().toString();
                int idx = fn.indexOf("fabric-loader-");
                if (idx >= 0) {
                    String rest = fn.substring(idx + "fabric-loader-".length());
                    int end = rest.indexOf(".jar");
                    if (end > 0) {
                        env.loaderVersion = rest.substring(0, end);
                    }
                }
            }
        } else {
            env.notes.add("未找到 fabric-loader jar，无法确定 loader 版本");
        }
        return env;
    }

    Path findLoaderJar() {
        Path libs = opt.minecraftHome.resolve("libraries");
        if (Files.isDirectory(libs)) {
            try (Stream<Path> walk = Files.walk(libs, 8)) {
                return walk.filter(p -> p.getFileName() != null
                                && p.getFileName().toString().startsWith("fabric-loader-")
                                && p.getFileName().toString().endsWith(".jar")
                                && Files.isRegularFile(p))
                        .sorted(Comparator.comparing(Path::toString))
                        .findFirst().orElse(null);
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    void scanModJar(Path jar, EnvInfo env, int depth) {
        if (depth > 2) {
            return;
        }
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            ZipEntry fm = zf.getEntry("fabric.mod.json");
            if (fm != null) {
                try (InputStream in = zf.getInputStream(fm)) {
                    byte[] bytes = in.readAllBytes();
                    JsonObject obj = parseJsonObject(decodeText(bytes));
                    if (obj != null) {
                        String id = optString(obj, "id");
                        String version = optString(obj, "version");
                        if (id != null) {
                            String fileName = jar.getFileName().toString();
                            if (!env.mods.containsKey(id)) {
                                env.mods.put(id, new ModInfo(id, version == null ? "?" : version, fileName));
                            } else {
                                env.notes.add("mods 目录中存在重复 mod id: " + id + "（" + fileName + " 与 "
                                        + env.mods.get(id).file + "，先出现者为准）");
                            }
                        }
                    }
                }
            }
            // 嵌套 jar（Fabric API bundle 的 META-INF/jars/*.jar 等）
            if (depth < 2) {
                List<? extends ZipEntry> entries = zipEntries(zf);
                for (ZipEntry e : entries) {
                    String n = e.getName();
                    if (!n.startsWith("META-INF/jars/") || !n.endsWith(".jar") || e.isDirectory()) {
                        continue;
                    }
                    long size = e.getSize();
                    if (size > 64L * 1024 * 1024) {
                        continue;
                    }
                    byte[] nested;
                    try (InputStream in = zf.getInputStream(e)) {
                        nested = in.readAllBytes();
                    }
                    scanNestedModJar(nested, jar.getFileName().toString() + "!" + n, env, depth + 1);
                }
            }
        } catch (Throwable t) {
            if (env.notes.size() < 40) {
                env.notes.add("读取 mod jar 失败: " + jar.getFileName() + " -> " + t);
            }
        }
    }

    void scanNestedModJar(byte[] jarBytes, String label, EnvInfo env, int depth) {
        // 无法直接用 ZipFile 打开内存数据，改用 ZipInputStream
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(new ByteArrayInputStream(jarBytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (!e.getName().equals("fabric.mod.json")) {
                    continue;
                }
                byte[] data = readAll(zis);
                JsonObject obj = parseJsonObject(decodeText(data));
                if (obj != null) {
                    String id = optString(obj, "id");
                    String version = optString(obj, "version");
                    if (id != null && !env.mods.containsKey(id)) {
                        env.mods.put(id, new ModInfo(id, version == null ? "?" : version, label));
                    }
                }
                break;
            }
        } catch (Throwable t) {
            if (env.notes.size() < 40) {
                env.notes.add("读取内嵌 mod jar 元数据失败: " + label + " -> " + t);
            }
        }
    }

    static List<ZipEntry> zipEntries(ZipFile zf) {
        List<ZipEntry> list = new ArrayList<>();
        Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
            list.add(en.nextElement());
        }
        return list;
    }

    static byte[] readAll(InputStream in) throws IOException {
        return in.readAllBytes();
    }

    static JsonObject readFabricModJson(Path jar) {
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            ZipEntry fm = zf.getEntry("fabric.mod.json");
            if (fm == null) {
                return null;
            }
            try (InputStream in = zf.getInputStream(fm)) {
                return parseJsonObject(decodeText(in.readAllBytes()));
            }
        } catch (Throwable t) {
            return null;
        }
    }

    static JsonObject parseJsonObject(String text) {
        if (text == null) {
            return null;
        }
        try {
            JsonElement je = JsonParser.parseString(text);
            return je.isJsonObject() ? je.getAsJsonObject() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    static String optString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) {
            return null;
        }
        JsonElement e = obj.get(key);
        if (e.isJsonPrimitive()) {
            return e.getAsString();
        }
        return null;
    }

    static String decodeText(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (Throwable t) {
            try {
                return new String(bytes, Charset.forName("GBK"));
            } catch (Throwable t2) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
        }
    }

    // =====================================================================
    // jar 结构检查
    // =====================================================================
    static final class StructureResult {
        final List<String> okLines = new ArrayList<>();
        final List<String> warningLines = new ArrayList<>();
        final List<String> errorLines = new ArrayList<>();
        int errorCount;
        int warningCount;
        int entryCount;
        int classCount;
        int maxMajor;
        final List<String> tooNewClasses = new ArrayList<>();
        final List<String> duplicateEntries = new ArrayList<>();

        void ok(String msg) {
            okLines.add("[OK] " + msg);
        }

        void warn(String msg) {
            warningLines.add("[WARNING] " + msg);
            warningCount++;
        }

        void error(String msg) {
            errorLines.add("[ERROR] " + msg);
            errorCount++;
        }
    }

    StructureResult checkStructure(Path jar, EnvInfo env) {
        StructureResult sr = new StructureResult();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            List<ZipEntry> entries = zipEntries(zf);
            sr.entryCount = entries.size();
            Map<String, Integer> seenNames = new HashMap<>();
            for (ZipEntry e : entries) {
                if (e.isDirectory()) {
                    continue;
                }
                int c = seenNames.merge(e.getName(), 1, Integer::sum);
                if (c == 2) {
                    sr.duplicateEntries.add(e.getName());
                }
                if (e.getName().endsWith(".class")) {
                    sr.classCount++;
                    try (InputStream in = zf.getInputStream(e)) {
                        byte[] head = in.readNBytes(8);
                        if (head.length >= 8) {
                            int major = ((head[6] & 0xFF) << 8) | (head[7] & 0xFF);
                            if (major > sr.maxMajor) {
                                sr.maxMajor = major;
                            }
                            if (major > CLASS_MAJOR_JAVA21 && sr.tooNewClasses.size() < 40) {
                                sr.tooNewClasses.add(e.getName() + " (major=" + major + ")");
                            }
                        }
                    } catch (Throwable t) {
                        sr.warn("读取 class 头失败: " + e.getName() + " -> " + t);
                    }
                }
            }
            if (sr.classCount == 0) {
                sr.error("jar 中没有任何 .class 条目");
            }
            if (!sr.duplicateEntries.isEmpty()) {
                sr.warn("jar 中存在重复 entry " + sr.duplicateEntries.size() + " 个，前几个: "
                        + String.join(", ", sr.duplicateEntries.subList(0, Math.min(5, sr.duplicateEntries.size()))));
            }
            if (!sr.tooNewClasses.isEmpty()) {
                sr.error("存在 class 文件 major version > " + CLASS_MAJOR_JAVA21 + "（Java 21），游戏端会 UnsupportedClassVersionError: "
                        + String.join(", ", sr.tooNewClasses.subList(0, Math.min(5, sr.tooNewClasses.size()))));
            } else if (sr.classCount > 0) {
                sr.ok("class 文件版本检查通过（最高 major=" + sr.maxMajor + "，要求 ≤ " + CLASS_MAJOR_JAVA21 + "）");
            }

            // fabric.mod.json
            ZipEntry fm = zf.getEntry("fabric.mod.json");
            if (fm == null) {
                sr.error("jar 根目录缺少 fabric.mod.json");
            } else {
                byte[] raw;
                try (InputStream in = zf.getInputStream(fm)) {
                    raw = in.readAllBytes();
                }
                String text = decodeText(raw);
                JsonObject mod = parseJsonObject(text);
                if (mod == null) {
                    sr.error("fabric.mod.json 不是合法 JSON（无法解析）");
                } else {
                    String id = optString(mod, "id");
                    String version = optString(mod, "version");
                    String environment = optString(mod, "environment");
                    if (id == null || id.isEmpty()) {
                        sr.error("fabric.mod.json 缺少 id");
                    }
                    if (version == null || version.isEmpty()) {
                        sr.warn("fabric.mod.json 缺少 version");
                    }
                    sr.ok("fabric.mod.json 可解析: id=" + id + ", version=" + version + ", environment=" + environment);
                    checkEntrypoints(zf, mod, sr);
                    checkMixinsAndAw(zf, mod, sr);
                    checkJars(zf, mod, sr);
                    checkDepends(mod, env, sr);
                }
            }
            sr.ok("jar 条目数 = " + sr.entryCount + "，class 文件数 = " + sr.classCount);
        } catch (ZipException ze) {
            sr.error("无法作为 zip/jar 打开: " + ze);
        } catch (IOException ioe) {
            sr.error("读取 jar 失败: " + ioe);
        }
        return sr;
    }

    void checkEntrypoints(ZipFile zf, JsonObject mod, StructureResult sr) {
        JsonObject eps = mod.has("entrypoints") && mod.get("entrypoints").isJsonObject()
                ? mod.getAsJsonObject("entrypoints") : null;
        if (eps == null || eps.size() == 0) {
            sr.warn("fabric.mod.json 没有 entrypoints（Fabric 不会加载任何入口类）");
            return;
        }
        boolean anyStandard = false;
        for (Map.Entry<String, JsonElement> en : eps.entrySet()) {
            String key = en.getKey();
            boolean standard = key.equals("client") || key.equals("main") || key.equals("server");
            List<String> classNames = entrypointClassNames(en.getValue());
            if (classNames.isEmpty()) {
                sr.warn("entrypoints." + key + " 格式无法识别（非字符串/非 value 对象）");
                continue;
            }
            if (standard) {
                anyStandard = true;
            }
            for (String cls : classNames) {
                String path = cls.replace('.', '/') + ".class";
                boolean found = zf.getEntry(path) != null;
                if (found) {
                    sr.ok("entrypoints." + key + " 类存在: " + cls);
                } else if (standard) {
                    sr.error("entrypoints." + key + " 类在 jar 中不存在: " + cls + "（缺 " + path + "）");
                } else {
                    sr.warn("entrypoints." + key + " 类在 jar 中不存在: " + cls
                            + "（非标准入口 " + key + "，仅告警）");
                }
            }
        }
        if (!anyStandard) {
            sr.warn("fabric.mod.json 没有 main/client/server 标准入口");
        }
    }

    static List<String> entrypointClassNames(JsonElement value) {
        List<String> out = new ArrayList<>();
        if (value == null) {
            return out;
        }
        if (value.isJsonPrimitive()) {
            out.add(value.getAsString());
        } else if (value.isJsonArray()) {
            for (JsonElement e : value.getAsJsonArray()) {
                out.addAll(entrypointClassNames(e));
            }
        } else if (value.isJsonObject()) {
            JsonObject o = value.getAsJsonObject();
            if (o.has("value")) {
                out.addAll(entrypointClassNames(o.get("value")));
            }
        }
        return out;
    }

    void checkMixinsAndAw(ZipFile zf, JsonObject mod, StructureResult sr) {
        List<String> mixinFiles = new ArrayList<>();
        if (mod.has("mixins")) {
            collectResourceNames(mod.get("mixins"), mixinFiles);
        }
        for (String m : mixinFiles) {
            boolean found = zf.getEntry(m) != null
                    || zf.getEntry(m.replace('.', '/') + ".json") != null
                    || zf.getEntry(m + ".json") != null;
            if (!found) {
                sr.warn("fabric.mod.json 声明的 mixin 配置在 jar 中不存在: " + m);
            }
        }
        List<String> awFiles = new ArrayList<>();
        if (mod.has("accessWidener")) {
            collectResourceNames(mod.get("accessWidener"), awFiles);
        }
        for (String aw : awFiles) {
            boolean found = zf.getEntry(aw) != null || zf.getEntry(aw.replace('.', '/') + ".accesswidener") != null;
            if (!found) {
                sr.warn("fabric.mod.json 声明的 accessWidener 文件在 jar 中不存在: " + aw);
            }
        }
    }

    static void collectResourceNames(JsonElement e, List<String> out) {
        if (e == null) {
            return;
        }
        if (e.isJsonPrimitive()) {
            out.add(e.getAsString());
        } else if (e.isJsonArray()) {
            for (JsonElement c : e.getAsJsonArray()) {
                collectResourceNames(c, out);
            }
        } else if (e.isJsonObject()) {
            for (Map.Entry<String, JsonElement> en : e.getAsJsonObject().entrySet()) {
                collectResourceNames(en.getValue(), out);
            }
        }
    }

    void checkJars(ZipFile zf, JsonObject mod, StructureResult sr) {
        if (!mod.has("jars") || !mod.get("jars").isJsonArray()) {
            return;
        }
        JsonArray jars = mod.getAsJsonArray("jars");
        for (JsonElement e : jars) {
            if (!e.isJsonObject()) {
                continue;
            }
            String file = optString(e.getAsJsonObject(), "file");
            if (file == null) {
                continue;
            }
            if (zf.getEntry(file) == null) {
                sr.warn("fabric.mod.json 声明的内嵌 jar 不存在: " + file);
            }
        }
    }

    void checkDepends(JsonObject mod, EnvInfo env, StructureResult sr) {
        if (!mod.has("depends") || !mod.get("depends").isJsonObject()) {
            sr.warn("fabric.mod.json 没有 depends 段（无法检查依赖）");
            return;
        }
        JsonObject deps = mod.getAsJsonObject("depends");
        for (Map.Entry<String, JsonElement> en : deps.entrySet()) {
            String id = en.getKey();
            String constraint = dependencyConstraint(en.getValue());
            if (constraint == null) {
                sr.warn("依赖 " + id + " 的版本约束格式无法识别，跳过检查");
                continue;
            }
            if (id.equals("minecraft")) {
                checkVersionDependency("minecraft", env.mcVersion, constraint, sr);
            } else if (id.equals("fabricloader")) {
                checkVersionDependency("fabricloader", env.loaderVersion, constraint, sr);
            } else if (id.equals("java")) {
                String javaVersion = System.getProperty("java.version", "?");
                int feature = Runtime.version().feature();
                if (satisfiesConstraint(String.valueOf(feature), constraint)) {
                    sr.ok("依赖 java " + feature + "（当前 JVM " + javaVersion + "）满足 " + constraint);
                } else {
                    sr.warn("依赖 java 版本可能不满足: 需要 " + constraint + "，当前 JVM feature=" + feature);
                }
            } else {
                ModInfo mi = env.mods.get(id);
                if (mi == null) {
                    sr.error("depends 缺少必需依赖 mod: " + id
                            + "（mods 目录及其内嵌 jar 中都没有 id=" + id + " 的 fabric.mod.json；运行时 Fabric 会拒绝加载本 mod）");
                } else if (satisfiesConstraint(mi.version, constraint)) {
                    sr.ok("依赖 " + id + " " + mi.version + " 满足 " + constraint + "（mods/" + mi.file + "）");
                } else {
                    sr.warn("依赖版本可能不满足: " + id + " 需要 " + constraint + "，已安装 " + mi.version
                            + "（mods/" + mi.file + "）。简单版本比较可能误判，请人工确认");
                }
            }
        }
    }

    static String dependencyConstraint(JsonElement e) {
        if (e == null) {
            return "*";
        }
        if (e.isJsonPrimitive()) {
            return e.getAsString();
        }
        if (e.isJsonArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonElement c : e.getAsJsonArray()) {
                if (c.isJsonPrimitive()) {
                    if (sb.length() > 0) {
                        sb.append(' ');
                    }
                    sb.append(c.getAsString());
                }
            }
            return sb.length() == 0 ? null : sb.toString();
        }
        return null;
    }

    void checkVersionDependency(String name, String actual, String constraint, StructureResult sr) {
        if (!isSimpleConstraint(constraint)) {
            sr.warn("依赖 " + name + " 的版本约束无法简单判断，跳过: \"" + constraint + "\"（实际 " + actual + "）");
            return;
        }
        if (satisfiesConstraint(actual, constraint)) {
            sr.ok("依赖 " + name + " " + actual + " 满足 " + constraint);
        } else {
            sr.warn("依赖 " + name + " 版本可能不满足: 需要 " + constraint + "，实际 " + actual
                    + "（简单版本比较，可能误判，请人工确认）");
        }
    }

    static final Pattern SIMPLE_CONSTRAINT = Pattern.compile(
            "^(\\*|[<>=~^]{0,2}[0-9][A-Za-z0-9.\\-+_]*)(\\s+(\\*|[<>=~^]{0,2}[0-9][A-Za-z0-9.\\-+_]*))*$");

    static boolean isSimpleConstraint(String c) {
        if (c == null) {
            return false;
        }
        String s = c.trim();
        return s.isEmpty() || SIMPLE_CONSTRAINT.matcher(s).matches();
    }

    static boolean satisfiesConstraint(String actual, String constraint) {
        if (constraint == null) {
            return true;
        }
        String c = constraint.trim();
        if (c.isEmpty() || c.equals("*")) {
            return true;
        }
        for (String part : c.split("\\s+")) {
            if (part.isEmpty() || part.equals("*")) {
                continue;
            }
            String op = "";
            String ver = part;
            String[] ops = {">=", "<=", ">", "<", "=", "~", "^"};
            for (String o : ops) {
                if (part.startsWith(o)) {
                    op = o;
                    ver = part.substring(o.length());
                    break;
                }
            }
            if (ver.endsWith(".*") || ver.endsWith(".x")) {
                String prefix = ver.substring(0, ver.length() - 2);
                String a = normalizeVersion(actual);
                if (!a.equals(prefix) && !a.startsWith(prefix + ".")) {
                    return false;
                }
                continue;
            }
            if (ver.endsWith("-") && ver.length() > 1) {
                ver = ver.substring(0, ver.length() - 1);
            }
            int cmp = compareVersions(actual, ver);
            switch (op) {
                case ">=":
                    if (cmp < 0) {
                        return false;
                    }
                    break;
                case "<=":
                    if (cmp > 0) {
                        return false;
                    }
                    break;
                case ">":
                    if (cmp <= 0) {
                        return false;
                    }
                    break;
                case "<":
                    if (cmp >= 0) {
                        return false;
                    }
                    break;
                case "~":
                case "^":
                    if (cmp != 0 && cmp < 0) {
                        return false;
                    }
                    break;
                default:
                    if (cmp != 0) {
                        return false;
                    }
                    break;
            }
        }
        return true;
    }

    static String normalizeVersion(String v) {
        String s = v == null ? "" : v.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '.' || ch == '-' || ch == '+') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    static List<String> versionTokens(String v) {
        List<String> tokens = new ArrayList<>();
        String s = normalizeVersion(v).toLowerCase(Locale.ROOT);
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isDigit(ch)) {
                if (cur.length() > 0 && !Character.isDigit(cur.charAt(cur.length() - 1))) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                }
                cur.append(ch);
            } else if (ch == '.' || ch == '-' || ch == '+') {
                if (cur.length() > 0) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                if (cur.length() > 0 && Character.isDigit(cur.charAt(cur.length() - 1))) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                }
                cur.append(ch);
            }
        }
        if (cur.length() > 0) {
            tokens.add(cur.toString());
        }
        return tokens;
    }

    static int compareVersions(String a, String b) {
        List<String> ta = versionTokens(a);
        List<String> tb = versionTokens(b);
        int n = Math.max(ta.size(), tb.size());
        for (int i = 0; i < n; i++) {
            String x = i < ta.size() ? ta.get(i) : "0";
            String y = i < tb.size() ? tb.get(i) : "0";
            boolean xn = isDigits(x);
            boolean yn = isDigits(y);
            int cmp;
            if (xn && yn) {
                String xs = stripLeadingZeros(x);
                String ys = stripLeadingZeros(y);
                if (xs.length() != ys.length()) {
                    cmp = xs.length() < ys.length() ? -1 : 1;
                } else {
                    cmp = xs.compareTo(ys);
                }
                if (cmp != 0) {
                    return Integer.signum(cmp);
                }
            } else {
                cmp = x.compareTo(y);
                if (cmp != 0) {
                    return Integer.signum(cmp);
                }
            }
        }
        return 0;
    }

    static boolean isDigits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    static String stripLeadingZeros(String s) {
        int i = 0;
        while (i < s.length() - 1 && s.charAt(i) == '0') {
            i++;
        }
        return s.substring(i);
    }

    // =====================================================================
    // 报告
    // =====================================================================
    String buildReport(EnvInfo env, long elapsedMs) {
        StringBuilder sb = new StringBuilder(64 * 1024);
        int structErr = structure == null ? 0 : structure.errorCount;
        int structWarn = structure == null ? 0 : structure.warningCount;
        int totalErr = refErrorCount + structErr;
        int totalWarn = refWarningCount + structWarn;

        sb.append("=====================================================================\n");
        sb.append(" AGOP Container Index — 静态链接校验报告 (VerifyJar v").append(TOOL_VERSION).append(")\n");
        sb.append("=====================================================================\n");
        sb.append("目标 jar      : ").append(targetJar).append('\n');
        sb.append("生成时间      : ").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append('\n');
        sb.append("项目根        : ").append(opt.projectRoot).append('\n');
        sb.append("实例目录      : ").append(opt.instanceDir).append('\n');
        sb.append("MC 版本       : ").append(env.mcVersion).append("   Fabric Loader: ").append(env.loaderVersion).append('\n');
        sb.append("耗时          : ").append(elapsedMs).append(" ms\n");
        sb.append('\n');
        sb.append("结果: ").append(totalErr == 0 ? "PASS（无 error）" : "FAIL（存在 error）").append('\n');
        sb.append("  ERROR  : ").append(totalErr)
                .append("（引用解析 ").append(refErrorCount).append(" + jar 结构 ").append(structErr).append("）\n");
        sb.append("  WARNING: ").append(totalWarn)
                .append("（引用解析 ").append(refWarningCount).append(" + jar 结构 ").append(structWarn).append("）\n");
        sb.append('\n');

        sb.append("------------------------------- 统计 -------------------------------\n");
        sb.append("目标 jar 扫描类        : ").append(scan.classCount).append('\n');
        sb.append("指令/声明级引用（原始）: ").append(scan.rawRefs).append('\n');
        sb.append("指令/声明级引用（去重）: ").append(scan.refs.size()).append('\n');
        sb.append("  已解析               : ").append(refResolvedCount).append('\n');
        sb.append("  未解析 ERROR         : ").append(refErrorCount).append('\n');
        sb.append("  未解析 WARNING       : ").append(refWarningCount).append('\n');
        sb.append("  已忽略(编译期注解)   : ").append(ignoredAnnotationCount)
                .append("（javax.annotation/jetbrains 等运行期无需存在的注解类型，不计入 warning）\n");
        sb.append("参考 classpath 条目    : ").append(cpSources.size()).append("（另有 JDK 模块")
                .append(opt.noJdk ? "未索引" : "已索引").append("）\n");
        sb.append("参考 classpath 索引类  : ").append(index.classes.size())
                .append("（读入 class 文件 ").append(index.totalClassFilesRead)
                .append(" 个，同名冲突跳过 ").append(index.conflicts.size()).append(" 个）\n");
        sb.append("ERROR 分类             : ");
        if (errorCategories.isEmpty()) {
            sb.append("（无）");
        } else {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, Integer> e : errorCategories.entrySet()) {
                parts.add(e.getKey() + "=" + e.getValue());
            }
            sb.append(String.join(", ", parts));
        }
        sb.append('\n');
        sb.append('\n');

        // 结构检查
        sb.append("--------------------------- jar 结构检查 ---------------------------\n");
        if (structure == null) {
            sb.append("（未执行）\n");
        } else {
            for (String line : structure.errorLines) {
                sb.append(line).append('\n');
            }
            for (String line : structure.warningLines) {
                sb.append(line).append('\n');
            }
            for (String line : structure.okLines) {
                sb.append(line).append('\n');
            }
        }
        sb.append('\n');

        // ERROR 明细
        List<Ref> errors = collectRefs(true);
        sb.append("--------------------------- ERROR 明细 -----------------------------\n");
        if (errors.isEmpty()) {
            sb.append("（无）\n");
        } else {
            sb.append("共 ").append(errors.size()).append(" 条去重引用位置（同一位置只列一次，count 为出现次数）\n");
            if (errors.size() > opt.maxDetail) {
                sb.append("只列前 ").append(opt.maxDetail).append(" 条（--max-detail 可调整）\n");
            }
            int n = 0;
            for (Ref ref : errors) {
                if (n >= opt.maxDetail) {
                    sb.append("... 其余 ").append(errors.size() - n).append(" 条省略 ...\n");
                    break;
                }
                n++;
                appendRefDetail(sb, n, ref, env);
            }
        }
        sb.append('\n');

        // WARNING 明细
        List<Ref> warnings = collectRefs(false);
        sb.append("-------------------------- WARNING 明细 ----------------------------\n");
        if (warnings.isEmpty()) {
            sb.append("（无）\n");
        } else {
            sb.append("共 ").append(warnings.size()).append(" 条去重引用位置\n");
            if (warnings.size() > opt.maxDetail) {
                sb.append("只列前 ").append(opt.maxDetail).append(" 条（--max-detail 可调整）\n");
            }
            int n = 0;
            for (Ref ref : warnings) {
                if (n >= opt.maxDetail) {
                    sb.append("... 其余 ").append(warnings.size() - n).append(" 条省略 ...\n");
                    break;
                }
                n++;
                appendRefDetail(sb, n, ref, env);
            }
        }
        sb.append('\n');

        // 已忽略的编译期注解
        if (ignoredAnnotationCount > 0) {
            sb.append("----------------- 已忽略的编译期注解（运行期无害） -------------------\n");
            sb.append("共 ").append(ignoredAnnotationCount)
                    .append(" 条引用位置；这些注解类型只用于编译期/IDE（CLASS retention），jar 中保留其描述符不影响运行：\n");
            int c = 0;
            for (Map.Entry<String, Integer> e : ignoredAnnotationTargets.entrySet()) {
                if (c++ >= 20) {
                    sb.append("  ... 其余省略 ...\n");
                    break;
                }
                sb.append("  ×").append(e.getValue()).append("  ").append(e.getKey()).append('\n');
            }
            sb.append('\n');
        }

        // 未解析目标汇总
        if (!errorTargets.isEmpty()) {
            sb.append("-------------------- ERROR 目标汇总（Top 20）-----------------------\n");
            List<Map.Entry<String, Integer>> t = new ArrayList<>(errorTargets.entrySet());
            t.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            int shown = 0;
            for (Map.Entry<String, Integer> e : t) {
                if (shown++ >= 20) {
                    break;
                }
                sb.append("  ×").append(e.getValue()).append("  ").append(e.getKey()).append('\n');
            }
            sb.append('\n');
        }

        // classpath 摘要
        sb.append("------------------------ 参考 classpath 摘要 ------------------------\n");
        for (CpSource src : cpSources) {
            sb.append("  [").append(src.kind).append("] ").append(src.label).append('\n');
        }
        if (!opt.noJdk) {
            sb.append("  [K] 当前 JVM JDK 模块（jrt:/modules，java.* / sun.* 等）\n");
        }
        if (!cpWarnings.isEmpty()) {
            sb.append("  参考 CP 加载告警:\n");
            int c = 0;
            for (String w : cpWarnings) {
                if (c++ >= 30) {
                    sb.append("    ... 其余省略 ...\n");
                    break;
                }
                sb.append("    - ").append(w).append('\n');
            }
        }
        if (!index.loadWarnings.isEmpty()) {
            sb.append("  class 索引告警（损坏/无法解析的 class，通常可忽略）:\n");
            int c = 0;
            for (String w : index.loadWarnings) {
                if (c++ >= 20) {
                    sb.append("    ... 其余省略 ...\n");
                    break;
                }
                sb.append("    - ").append(w).append('\n');
            }
        }
        if (!scan.scanWarnings.isEmpty()) {
            sb.append("  目标 jar 扫描告警:\n");
            for (String w : scan.scanWarnings) {
                sb.append("    - ").append(w).append('\n');
            }
        }
        sb.append('\n');

        // 同名类冲突
        sb.append("---------------------- 参考 classpath 同名类冲突 --------------------\n");
        if (index.conflicts.isEmpty()) {
            sb.append("（无）\n");
        } else {
            sb.append("共 ").append(index.conflicts.size())
                    .append(" 个重复类（以先出现者为准；只要冲突 jar 都在运行期 CP 上，通常不影响解析）\n");
            int c = 0;
            for (String[] conflict : index.conflicts) {
                if (c++ >= 20) {
                    sb.append("  ... 其余省略 ...\n");
                    break;
                }
                sb.append("  ").append(conflict[0])
                        .append("\n      先: ").append(conflict[1])
                        .append("\n      后: ").append(conflict[2]).append('\n');
            }
        }
        sb.append('\n');

        // 环境注记
        if (!env.notes.isEmpty()) {
            sb.append("--------------------------- 环境检查注记 ----------------------------\n");
            for (String n : env.notes) {
                sb.append("  - ").append(n).append('\n');
            }
            sb.append('\n');
        }

        // 已解析引用清单附录（--dump-resolved）
        if (opt.dumpResolved) {
            appendResolvedRefs(sb);
        }

        // 说明
        sb.append("------------------------------ 说明 --------------------------------\n");        sb.append("  1. ERROR = 从目标 jar 的 class 文件里能静态确定的缺失类/方法/字段，运行期极可能\n");
        sb.append("     NoClassDefFoundError / NoSuchMethodError，必须修复。\n");
        sb.append("  2. WARNING = 无法静态确定或软引用（泛型签名、注解、反射字符串、可选依赖、继承链\n");
        sb.append("     不完整等），不一定导致崩溃，但建议人工确认。\n");
        sb.append("  3. 方法/字段解析会沿 owner 的父类链与接口链（含递归 superinterface）查找；\n");
        sb.append("     成员是否真正可用还取决于运行期实际 jar 版本，本工具以本地 CP 为准。\n");
        sb.append("  4. 反射（Class.forName / getDeclaredField 等）无法完全静态验证；本工具只对疑似类名\n");
        sb.append("     字符串做启发式告警。\n");
        sb.append("  5. 参考 CP 由本地 mods 目录 + libraries + build/mc-intermediary + JDK 构成，\n");
        sb.append("     与游戏运行期 classpath 基本一致（MC 已重映射为 intermediary）。\n");
        sb.append("=====================================================================\n");
        return sb.toString();
    }

    List<Ref> collectRefs(boolean errors) {
        List<Ref> list = new ArrayList<>();
        for (Ref ref : scan.refs.values()) {
            if (ref.resolved || ref.ignored) {
                continue;
            }
            if (errors == (ref.severity == Severity.ERROR)) {
                list.add(ref);
            }
        }
        list.sort(Comparator
                .comparing((Ref r) -> r.kind)
                .thenComparing(r -> r.selfClass)
                .thenComparing(r -> r.context)
                .thenComparing(Ref::targetText));
        return list;
    }

    void appendRefDetail(StringBuilder sb, int no, Ref ref, EnvInfo env) {
        sb.append('[').append(severityName(ref.severity)).append(" #").append(no).append("] ")
                .append(kindLabel(ref.kind)).append(": ").append(ref.targetText()).append('\n');
        String sourceFile = scan.sourceFiles.get(ref.selfClass);
        sb.append("    引用位置: ").append(ref.selfClass.replace('/', '.'));
        if (ref.context != null && !ref.context.isEmpty()) {
            sb.append('#').append(ref.context);
        }
        if (sourceFile != null) {
            sb.append("  [").append(sourceFile);
            if (ref.line > 0) {
                sb.append(':').append(ref.line);
            }
            sb.append(']');
        }
        if (ref.count > 1) {
            sb.append("  ×").append(ref.count);
        }
        if (ref.note != null && !ref.note.isEmpty()) {
            sb.append("  (").append(ref.note).append(")");
        }
        sb.append('\n');
        if (ref.detail != null && !ref.detail.isEmpty()) {
            sb.append("    结论: ").append(ref.detail).append('\n');
        }
        if (ref.resolution != null && !ref.resolution.candidates.isEmpty()) {
            sb.append("    候选: ");
            List<String> shown = new ArrayList<>();
            for (String c : ref.resolution.candidates) {
                shown.add(c.replace(SEP, ' '));
                if (shown.size() >= 6) {
                    break;
                }
            }
            sb.append(String.join("; ", shown)).append('\n');
        }
        if (ref.kind == 'C' && ref.severity == Severity.ERROR) {
            String simple = ref.owner.substring(ref.owner.lastIndexOf('/') + 1);
            if (simple.startsWith("class_")) {
                sb.append("    提示: 可用 `Select-String -Path build\\mappings.tiny -Pattern '").append(simple)
                        .append("'` 查映射；intermediary 目录: build\\mc-intermediary\n");
            }
        }
        if (ref.suggestion != null && !ref.suggestion.isEmpty()) {
            sb.append("    建议: ").append(ref.suggestion).append('\n');
        }
        sb.append('\n');
    }

    void appendResolvedRefs(StringBuilder sb) {
        sb.append("------------------ 附录：已解析引用清单（--dump-resolved）------------------\n");
        List<Ref> list = new ArrayList<>();
        for (Ref ref : scan.refs.values()) {
            if (ref.resolved) {
                list.add(ref);
            }
        }
        list.sort(Comparator
                .comparing((Ref r) -> r.kind)
                .thenComparing(r -> r.selfClass)
                .thenComparing(r -> r.context)
                .thenComparing(Ref::targetText));
        sb.append("共 ").append(list.size()).append(" 条去重引用位置（全部已解析）\n");
        for (Ref ref : list) {
            sb.append("[OK] ").append(kindLabel(ref.kind)).append(' ').append(ref.targetText())
                    .append("  <- ").append(ref.selfClass).append('#').append(ref.context);
            if (ref.count > 1) {
                sb.append(" ×").append(ref.count);
            }
            sb.append('\n');
        }
        sb.append('\n');
    }

    static String kindLabel(char kind) {
        switch (kind) {
            case 'C': return "类";
            case 'M': return "方法";
            case 'F': return "字段";
            default: return String.valueOf(kind);
        }
    }
}

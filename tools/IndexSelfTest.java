import world.agop.containerindex.index.ContainerEntry;
import world.agop.containerindex.index.DimensionIndex;
import world.agop.containerindex.index.IndexStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * 纯 Java 自测入口（默认包，无 Minecraft / JUnit 依赖）。
 *
 * <p>覆盖：模型 upsert/equals/搜索、JSON 保存-读取一致性、原子写入、文件名安全化、
 * 损坏 JSON 容错、旧格式兼容、搜索上限等。直接运行 {@code java IndexSelfTest}，
 * 全部通过输出 {@code SELFTEST PASS} 并以退出码 0 结束，否则输出 {@code SELFTEST FAIL}
 * 并以退出码 1 结束。</p>
 */
public final class IndexSelfTest {

    private static final long FIXED_TIME = 1_700_000_000_000L;

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("agop-index-selftest");
            System.out.println("临时目录: " + tempDir);
            runModelTests();
            runStoreTests(tempDir);
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL  未捕获异常: " + t);
            t.printStackTrace(System.out);
        } finally {
            deleteRecursively(tempDir);
        }
        System.out.println();
        System.out.println("断言统计: PASS=" + passed + ", FAIL=" + failed);
        System.out.println(failed == 0 ? "SELFTEST PASS" : "SELFTEST FAIL");
        if (failed != 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // 模型测试
    // ------------------------------------------------------------------

    private static void runModelTests() {
        System.out.println("== 模型测试 ==");

        ContainerEntry c1 = new ContainerEntry("minecraft:overworld", 10, 64, 20, "minecraft:chest", FIXED_TIME);
        c1.addItem("minecraft:oak_log", 64);
        c1.addItem("minecraft:oak_log", 0); // 0 数量应为 no-op
        c1.addItem("minecraft:stick", 32);
        c1.addItem("minecraft:stone", 10);
        checkEquals("posKey 格式固定为 x,y,z", "10,64,20", c1.posKey());
        checkEquals("item 累加", 64, c1.getItemCount("minecraft:oak_log"));
        checkEquals("容器物品种类", 3, c1.itemTypeCount());
        checkEquals("容器物品总数", 106L, c1.totalItemCount());
        checkEquals("记录风格访问器 dimension()", "minecraft:overworld", c1.dimension());
        checkEquals("记录风格访问器 x()", 10, c1.x());
        checkEquals("记录风格访问器 y()", 64, c1.y());
        checkEquals("记录风格访问器 z()", 20, c1.z());
        checkEquals("记录风格访问器 blockId()", "minecraft:chest", c1.blockId());
        checkEquals("记录风格访问器 items()", 3, c1.items().size());
        checkEquals("记录风格访问器 updatedAt()", FIXED_TIME, c1.updatedAt());
        c1.addItem("minecraft:stick", -32);
        checkEquals("数量降到 0 时移除物品", 0, c1.getItemCount("minecraft:stick"));
        checkEquals("移除后物品种类", 2, c1.itemTypeCount());
        c1.addItem("minecraft:stick", 32); // 恢复，便于后续测试

        ContainerEntry samePos = new ContainerEntry("minecraft:overworld", 10, 64, 20, "minecraft:barrel", FIXED_TIME + 5);
        samePos.addItem("minecraft:dirt", 1);
        check("equals/hashCode 只按 (dimension,x,y,z)",
                c1.equals(samePos) && c1.hashCode() == samePos.hashCode());
        check("不同坐标不相等", !c1.equals(new ContainerEntry("minecraft:overworld", 10, 64, 21, "minecraft:chest", FIXED_TIME)));
        check("不同维度不相等", !c1.equals(new ContainerEntry("minecraft:the_nether", 10, 64, 20, "minecraft:chest", FIXED_TIME)));
        checkUnsupported("getItems() 返回只读视图", () -> c1.getItems().put("minecraft:dirt", 1));

        // ---- DimensionIndex 基础 ----
        DimensionIndex overworld = new DimensionIndex("minecraft:overworld", FIXED_TIME);
        ContainerEntry c2 = new ContainerEntry("minecraft:overworld", 11, 64, 20, "minecraft:barrel", FIXED_TIME);
        c2.addItem("minecraft:oak_log", 12);
        c2.addItem("minecraft:iron_ingot", 5);
        ContainerEntry c3 = new ContainerEntry("minecraft:overworld", -5, 30, 7, "minecraft:chest", FIXED_TIME);
        c3.addItem("minecraft:diamond", 3);
        overworld.upsert(c1);
        overworld.upsert(c2);
        overworld.upsert(c3);
        checkEquals("容器按坐标去重", 3, overworld.containerCount());
        checkEquals("维度物品种类（跨容器去重）", 5, overworld.itemTypeCount());
        checkEquals("维度物品总数", 126L, overworld.totalItemCount());
        checkEquals("默认 version", 1, overworld.getVersion());
        checkEquals("记录风格访问器 version()", 1, overworld.version());
        checkEquals("记录风格访问器 dimension()", "minecraft:overworld", overworld.dimension());
        check("记录风格访问器 updatedAt()", overworld.updatedAt() > 0L);

        // ---- 重复扫描同位置应整体覆盖 ----
        ContainerEntry c2v2 = new ContainerEntry("minecraft:overworld", 11, 64, 20, "minecraft:barrel", FIXED_TIME + 1);
        c2v2.addItem("minecraft:oak_log", 7);
        ContainerEntry previous = overworld.upsert(c2v2);
        check("upsert 返回被覆盖旧条目", previous != null && previous.getItemCount("minecraft:oak_log") == 12);
        checkEquals("覆盖后容器数不变", 3, overworld.containerCount());
        checkEquals("覆盖后物品数量更新", 7, overworld.get(11, 64, 20).getItemCount("minecraft:oak_log"));
        checkEquals("覆盖后旧物品消失", 0, overworld.get(11, 64, 20).getItemCount("minecraft:iron_ingot"));

        // ---- find（返回容器条目列表，可直接按距离再排序） ----
        List<ContainerEntry> oak = overworld.find("oak_log");
        checkEquals("find(oak_log) 命中容器数", 2, oak.size());
        checkEquals("find 按命中总数量降序", "10,64,20", oak.get(0).posKey());
        check("find 返回的是容器条目", oak.get(0).equals(c1));

        List<DimensionIndex.SearchHit> oakHit = overworld.search("oak_log");
        checkEquals("search(oak_log) 命中记录数", 2, oakHit.size());
        checkEquals("SearchHit.matchedTypes", 1, oakHit.get(0).matchedTypes());
        checkEquals("SearchHit.maxItemCount", 64, oakHit.get(0).maxItemCount());
        checkEquals("SearchHit.totalItemCount", 64L, oakHit.get(0).totalItemCount());
        check("SearchHit.blockMatched=false（物品命中）", !oakHit.get(0).blockMatched());
        check("SearchHit 能取到容器", oakHit.get(0).container().equals(c1));

        List<ContainerEntry> upper = overworld.find("OAK_LOG");
        checkEquals("find 大小写不敏感（数量）", oak.size(), upper.size());
        checkEquals("find 大小写不敏感（顺序）", oak.get(0).posKey(), upper.get(0).posKey());

        List<ContainerEntry> mine = overworld.find("mine");
        checkEquals("find(mine) 命中所有容器", 3, mine.size());
        checkEquals("find(mine) 首位为 106 件容器", "10,64,20", mine.get(0).posKey());
        // find 返回可变列表：调用方会按玩家距离重新排序
        List<ContainerEntry> sortable = overworld.find("mine");
        sortable.sort(Comparator.comparingDouble(e -> e.y()));
        check("find 结果可再次排序（可变列表）", sortable.size() == 3);
        List<ContainerEntry> emptyResult = overworld.find("nothing_at_all");
        emptyResult.add(c1);
        checkEquals("空结果同样是可变列表", 1, emptyResult.size());

        List<DimensionIndex.SearchHit> chestBlock = overworld.search("MINECRAFT:CHEST");
        checkEquals("search 也可匹配容器 blockId", 2, chestBlock.size());
        boolean allBlockMatched = true;
        for (DimensionIndex.SearchHit hit : chestBlock) {
            allBlockMatched = allBlockMatched && hit.blockMatched();
        }
        check("blockId 命中标记正确", allBlockMatched);
        checkEquals("find 也能按 blockId 命中", 2, overworld.find("MINECRAFT:CHEST").size());

        checkEquals("find(diamond) 命中数", 1, overworld.find("diamond").size());
        checkEquals("空字符串查询返回空列表", 0, overworld.find("").size());
        checkEquals("null 查询返回空列表", 0, overworld.find(null).size());
        checkEquals("空白查询返回空列表", 0, overworld.find("   ").size());
        checkEquals("无匹配查询返回空列表", 0, overworld.find("nothing_here_xyz").size());
        checkEquals("find(query,limit) 限制生效", 2, overworld.find("mine", 2).size());
        checkEquals("find(query,0) 使用默认上限", 3, overworld.find("mine", 0).size());
        checkEquals("findEntries 便捷方法", 2, overworld.findEntries("oak_log").size());
        checkUnsupported("entries() 返回只读视图", () -> overworld.entries().add(c1));

        // ---- remove ----
        ContainerEntry removed = overworld.remove(11, 64, 20);
        check("remove 返回被删条目", removed != null && removed.getX() == 11);
        checkEquals("remove 后容器数", 2, overworld.containerCount());
        overworld.upsert(c2v2);
        checkEquals("重新 upsert 恢复容器数", 3, overworld.containerCount());

        // ---- 搜索数量上限 50 ----
        DimensionIndex big = new DimensionIndex("minecraft:overworld");
        for (int i = 0; i < 60; i++) {
            ContainerEntry e = new ContainerEntry("minecraft:overworld", i, 0, 0, "minecraft:chest", FIXED_TIME);
            e.addItem("minecraft:stone", i + 1);
            big.upsert(e);
        }
        checkEquals("find 默认最多返回 50 个", 50, big.find("stone").size());
        checkEquals("MAX_SEARCH_RESULTS 常量", 50, DimensionIndex.MAX_SEARCH_RESULTS);
    }

    // ------------------------------------------------------------------
    // 持久化测试
    // ------------------------------------------------------------------

    private static void runStoreTests(Path tempRoot) throws Exception {
        System.out.println("== 持久化测试 ==");
        Path baseDir = tempRoot.resolve("index-data");
        IndexStore store = new IndexStore(baseDir);
        String serverKey = "localhost:25565";

        checkEquals("未指定 serverKey 时路径回退 default",
                baseDir.resolve("default").resolve("minecraft_overworld.json"),
                store.pathFor(null, "minecraft:overworld"));
        checkEquals("sanitize 冒号替换", "localhost_25565", IndexStore.sanitize("localhost:25565"));
        checkEquals("sanitize 斜杠替换", "A_B", IndexStore.sanitize("A/B"));
        checkEquals("sanitize null -> _", "_", IndexStore.sanitize(null));
        checkEquals("sanitize 阻止 .. 路径穿越", "_..", IndexStore.sanitize(".."));

        DimensionIndex overworld = buildOverworld();
        DimensionIndex nether = buildNether();

        check("save(serverKey, overworld) 成功", store.save(serverKey, overworld));
        check("save(serverKey, nether) 成功", store.save(serverKey, nether));
        Path serverDir = baseDir.resolve("localhost_25565");
        Path overworldFile = serverDir.resolve("minecraft_overworld.json");
        Path netherFile = serverDir.resolve("minecraft_the_nether.json");
        check("overworld 索引文件已创建", Files.isRegularFile(overworldFile));
        check("nether 索引文件已创建", Files.isRegularFile(netherFile));
        String json = Files.readString(overworldFile, StandardCharsets.UTF_8);
        check("JSON 含 version=1", json.contains("\"version\": 1"));
        check("JSON 含原始 dimension id", json.contains("\"dimension\": \"minecraft:overworld\""));
        check("JSON 含物品 id", json.contains("minecraft:oak_log"));
        check("JSON 为 Gson pretty 格式", json.contains("\n") && json.contains("  \"version\""));
        try (Stream<Path> files = Files.list(serverDir)) {
            check("保存后无 .tmp 残留", files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }

        // ---- load 一致性 ----
        DimensionIndex loaded = store.load(serverKey, "minecraft:overworld");
        checkEquals("load 维度", "minecraft:overworld", loaded.getDimension());
        checkEquals("load version", 1, loaded.getVersion());
        checkEquals("load 容器数量", 3, loaded.containerCount());
        checkEquals("load updatedAt 保留", overworld.getUpdatedAt(), loaded.getUpdatedAt());
        checkEquals("load 物品总数", 126L, loaded.totalItemCount());
        ContainerEntry loadedC1 = loaded.get(10, 64, 20);
        check("load 条目存在", loadedC1 != null);
        checkEquals("load blockId", "minecraft:chest", loadedC1.getBlockId());
        checkEquals("load 单个物品数量", 64, loadedC1.getItemCount("minecraft:oak_log"));
        checkEquals("load 物品种类", 3, loadedC1.itemTypeCount());
        checkEquals("load 物品顺序保持（LinkedHashMap）",
                List.of("minecraft:oak_log", "minecraft:stick", "minecraft:stone"),
                List.copyOf(loadedC1.getItems().keySet()));
        checkEquals("load 后 find 正常", 2, loaded.find("oak_log").size());

        // ---- 覆盖保存（同容器重复扫描后保存） ----
        DimensionIndex loadedAndEdited = store.load(serverKey, "minecraft:overworld");
        ContainerEntry edited = new ContainerEntry("minecraft:overworld", 10, 64, 20, "minecraft:chest", FIXED_TIME + 100);
        edited.addItem("minecraft:spruce_log", 48);
        loadedAndEdited.upsert(edited);
        check("编辑后覆盖 save 成功", store.save(serverKey, loadedAndEdited));
        DimensionIndex reloaded = store.load(serverKey, "minecraft:overworld");
        checkEquals("覆盖保存后物品被替换", 48, reloaded.get(10, 64, 20).getItemCount("minecraft:spruce_log"));
        checkEquals("覆盖保存后旧物品消失", 0, reloaded.get(10, 64, 20).getItemCount("minecraft:oak_log"));
        // 恢复原始数据，供后续断言
        check("恢复原始 overworld 索引", store.save(serverKey, buildOverworld()));

        // ---- list / loadAll ----
        List<String> dimensions = store.listDimensions(serverKey);
        checkEquals("listDimensions 数量", 2, dimensions.size());
        check("listDimensions 返回原始维度 id",
                dimensions.contains("minecraft:overworld") && dimensions.contains("minecraft:the_nether"));
        Map<String, DimensionIndex> all = store.loadAll(serverKey);
        checkEquals("loadAll 维度数量", 2, all.size());
        checkEquals("loadAll 容器数量", 3, all.get("minecraft:overworld").containerCount());

        // ---- save(DimensionIndex) 便捷重载：使用最近 load 的 serverKey ----
        DimensionIndex theEnd = new DimensionIndex("minecraft:the_end");
        ContainerEntry endChest = new ContainerEntry("minecraft:the_end", 0, 0, 0, "minecraft:ender_chest", FIXED_TIME);
        endChest.addItem("minecraft:ender_pearl", 16);
        theEnd.upsert(endChest);
        check("save(index) 便捷重载成功", store.save(theEnd));
        check("便捷重载使用最近 load 的 serverKey",
                Files.isRegularFile(serverDir.resolve("minecraft_the_end.json")));

        // ---- 构造器显式默认 serverKey ----
        IndexStore explicitStore = new IndexStore(baseDir, "srv-explicit");
        check("构造器显式 serverKey 保存成功", explicitStore.save(loaded));
        check("显式 serverKey 路径正确",
                Files.isRegularFile(baseDir.resolve("srv-explicit").resolve("minecraft_overworld.json")));

        // ---- 完全未指定 serverKey 时回退 default（有 warning） ----
        IndexStore fallbackStore = new IndexStore(baseDir.resolve("fallback"));
        check("未指定 serverKey 时回退 default 保存", fallbackStore.save(nether));
        check("default 目录路径正确",
                Files.isRegularFile(baseDir.resolve("fallback").resolve("default").resolve("minecraft_the_nether.json")));

        // ---- 未指定 serverKey、但 baseDir 下只有一个 server 目录时自动识别 ----
        // 场景：/ci clear 直接 save(empty)，此前没有 load 记录 serverKey
        Path autoBase = tempRoot.resolve("auto-detect");
        IndexStore seedStore = new IndexStore(autoBase, "solo:25565");
        check("自动识别前置保存", seedStore.save(buildOverworld()));
        IndexStore autoStore = new IndexStore(autoBase);
        check("唯一 server 目录时 save(index) 自动识别 serverKey", autoStore.save(buildNether()));
        check("自动识别后写入正确目录",
                Files.isRegularFile(autoBase.resolve("solo_25565").resolve("minecraft_the_nether.json")));

        // ---- 不存在的文件 ----
        DimensionIndex missing = store.load(serverKey, "minecraft:missing");
        checkEquals("不存在维度返回空索引", 0, missing.containerCount());
        checkEquals("不存在维度已设置 dimension", "minecraft:missing", missing.getDimension());
        check("不存在的文件 exists()=false", !store.exists(serverKey, "minecraft:missing"));

        // ---- 特殊字符维度名 -> 文件名安全化 ----
        DimensionIndex weird = new DimensionIndex("Custom/Dim:1");
        weird.upsert(entry("Custom/Dim:1", 1, 2, 3, "minecraft:chest", "minecraft:dirt", 4));
        check("特殊字符维度保存成功", store.save(serverKey, weird));
        check("特殊维度文件名已安全化", Files.isRegularFile(serverDir.resolve("Custom_Dim_1.json")));
        DimensionIndex weirdLoaded = store.load(serverKey, "Custom/Dim:1");
        checkEquals("特殊字符维度 roundtrip", "Custom/Dim:1", weirdLoaded.getDimension());
        checkEquals("特殊字符维度容器数", 1, weirdLoaded.containerCount());

        // ---- 损坏 JSON 容错 ----
        Path corruptFile = serverDir.resolve("minecraft_broken.json");
        Files.writeString(corruptFile, "这不是 JSON {{{", StandardCharsets.UTF_8);
        DimensionIndex broken = store.load(serverKey, "minecraft:broken");
        check("损坏 JSON 返回非 null 索引", broken != null);
        checkEquals("损坏 JSON 得到空容器索引", 0, broken.containerCount());
        checkEquals("损坏 JSON 维度回填", "minecraft:broken", broken.getDimension());

        Files.writeString(overworldFile, "{broken", StandardCharsets.UTF_8);
        DimensionIndex corruptedOverworld = store.load(serverKey, "minecraft:overworld");
        checkEquals("已存在文件损坏时 load 得到空索引", 0, corruptedOverworld.containerCount());
        check("损坏文件可被覆盖保存", store.save(serverKey, buildOverworld()));
        checkEquals("覆盖恢复后可正常读取", 3, store.load(serverKey, "minecraft:overworld").containerCount());

        // ---- 旧格式兼容：containers 数组、无 version ----
        Path legacyArrayFile = serverDir.resolve("minecraft_legacy_array.json");
        Files.writeString(legacyArrayFile,
                "{\"dimension\":\"minecraft:legacy_array\",\"updatedAt\":123,"
                        + "\"containers\":[{\"x\":1,\"y\":2,\"z\":3,\"blockId\":\"minecraft:chest\","
                        + "\"items\":{\"minecraft:dirt\":7},\"updatedAt\":111}]}",
                StandardCharsets.UTF_8);
        DimensionIndex legacyArray = store.load(serverKey, "minecraft:legacy_array");
        checkEquals("旧格式(containers 数组)恢复容器数", 1, legacyArray.containerCount());
        checkEquals("旧格式(containers 数组)恢复物品", 7,
                legacyArray.get(1, 2, 3).getItemCount("minecraft:dirt"));
        checkEquals("旧格式 version 归一到 1", 1, legacyArray.getVersion());

        // ---- 旧格式兼容：entries 字段 ----
        Path legacyEntriesFile = serverDir.resolve("minecraft_legacy_entries.json");
        Files.writeString(legacyEntriesFile,
                "{\"dimension\":\"minecraft:legacy_entries\","
                        + "\"entries\":[{\"x\":4,\"y\":5,\"z\":6,\"blockId\":\"minecraft:barrel\","
                        + "\"items\":{\"minecraft:apple\":2}}]}",
                StandardCharsets.UTF_8);
        DimensionIndex legacyEntries = store.load(serverKey, "minecraft:legacy_entries");
        checkEquals("旧格式(entries 字段)恢复容器数", 1, legacyEntries.containerCount());

        // ---- 旧格式兼容：containers 对象但缺 version ----
        Path legacyObjectFile = serverDir.resolve("minecraft_legacy_object.json");
        Files.writeString(legacyObjectFile,
                "{\"dimension\":\"minecraft:legacy_object\","
                        + "\"containers\":{\"8,8,8\":{\"x\":8,\"y\":8,\"z\":8,"
                        + "\"blockId\":\"minecraft:chest\",\"items\":{\"minecraft:coal\":9}}}}",
                StandardCharsets.UTF_8);
        DimensionIndex legacyObject = store.load(serverKey, "minecraft:legacy_object");
        checkEquals("旧格式(无 version 的 containers 对象)恢复容器数", 1, legacyObject.containerCount());
        checkEquals("旧格式(无 version) version 归一到 1", 1, legacyObject.getVersion());

        // ---- 混合坏条目：坏条目跳过、好条目保留 ----
        Path mixedFile = serverDir.resolve("minecraft_mixed.json");
        Files.writeString(mixedFile,
                "{\"dimension\":\"minecraft:mixed\",\"containers\":{"
                        + "\"1,2,3\":{\"x\":1,\"y\":2,\"z\":3,\"blockId\":\"minecraft:chest\","
                        + "\"items\":{\"minecraft:dirt\":7}},"
                        + "\"9,9,9\":{\"x\":9,\"y\":9,\"z\":9,\"items\":[1,2]}}}",
                StandardCharsets.UTF_8);
        DimensionIndex mixed = store.load(serverKey, "minecraft:mixed");
        checkEquals("坏条目跳过后保留正常条目", 1, mixed.containerCount());

        // ---- 参数校验 ----
        check("dimension 为空的索引拒绝保存", !store.save(serverKey, new DimensionIndex(null)));
        check("null 索引拒绝保存", !store.save(serverKey, (DimensionIndex) null));
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private static DimensionIndex buildOverworld() {
        DimensionIndex index = new DimensionIndex("minecraft:overworld", FIXED_TIME);
        ContainerEntry chest = new ContainerEntry("minecraft:overworld", 10, 64, 20, "minecraft:chest", FIXED_TIME);
        chest.addItem("minecraft:oak_log", 64);
        chest.addItem("minecraft:stick", 32);
        chest.addItem("minecraft:stone", 10);
        ContainerEntry barrel = new ContainerEntry("minecraft:overworld", 11, 64, 20, "minecraft:barrel", FIXED_TIME);
        barrel.addItem("minecraft:oak_log", 12);
        barrel.addItem("minecraft:iron_ingot", 5);
        ContainerEntry diamondChest = new ContainerEntry("minecraft:overworld", -5, 30, 7, "minecraft:chest", FIXED_TIME);
        diamondChest.addItem("minecraft:diamond", 3);
        index.upsert(chest);
        index.upsert(barrel);
        index.upsert(diamondChest);
        return index;
    }

    private static DimensionIndex buildNether() {
        DimensionIndex index = new DimensionIndex("minecraft:the_nether", FIXED_TIME);
        ContainerEntry chest = new ContainerEntry("minecraft:the_nether", 0, 50, 0, "minecraft:chest", FIXED_TIME);
        chest.addItem("minecraft:netherrack", 100);
        index.upsert(chest);
        return index;
    }

    private static ContainerEntry entry(String dimension, int x, int y, int z,
                                        String blockId, String itemId, int count) {
        ContainerEntry entry = new ContainerEntry(dimension, x, y, z, blockId, FIXED_TIME);
        entry.addItem(itemId, count);
        return entry;
    }

    private static void check(String label, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("PASS  " + label);
        } else {
            failed++;
            System.out.println("FAIL  " + label);
        }
    }

    private static void checkEquals(String label, Object expected, Object actual) {
        boolean ok = Objects.equals(expected, actual);
        if (ok) {
            passed++;
            System.out.println("PASS  " + label);
        } else {
            failed++;
            System.out.println("FAIL  " + label + "（期望=" + expected + "，实际=" + actual + "）");
        }
    }

    private static void checkUnsupported(String label, Runnable action) {
        try {
            action.run();
            check(label, false);
        } catch (UnsupportedOperationException expected) {
            check(label, true);
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 清理临时目录失败不影响自测结论
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }
}

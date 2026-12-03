import net.minecraft.class_2487;
import net.minecraft.class_2499;
import world.agop.containerindex.ContainerNbt;
import world.agop.containerindex.index.ContainerEntry;
import world.agop.containerindex.index.DimensionIndex;
import world.agop.containerindex.index.IndexStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 离线冒烟测试：不启动游戏，只验证"容器 NBT -> 物品表 -> 索引 -> JSON 持久化"链路。
 *
 * <p>运行方式见项目 README 或 build 日志；需要 classpath 含 build\classes、
 * build\mc-intermediary、gson、slf4j（libraries 全量最省事）。</p>
 */
public final class NbtSmokeTest {
    private static int pass;
    private static int fail;

    public static void main(String[] args) throws Exception {
        testChestItems();
        testEmptyChest();
        testNonContainer();
        testNestedShulkerItem();
        testNestedBundleItem();
        testIndexRoundTrip();
        System.out.println("--------------------------------------------------");
        System.out.println("PASS=" + pass + ", FAIL=" + fail);
        System.out.println(fail == 0 ? "NBT SMOKE TEST PASS" : "NBT SMOKE TEST FAIL");
        if (fail != 0) {
            System.exit(1);
        }
    }

    /** 箱子里的潜影盒物品内部还有下界合金块：应同时记录潜影盒(1)和内层下界合金块(8)。 */
    private static void testNestedShulkerItem() {
        class_2487 chest = new class_2487();
        chest.method_10582("id", "minecraft:chest");
        class_2499 items = new class_2499();
        class_2487 shulkerItem = new class_2487();
        shulkerItem.method_10582("id", "minecraft:shulker_box");
        shulkerItem.method_10569("count", 1);
        class_2487 components = new class_2487();
        class_2499 container = new class_2499();
        class_2487 slotEntry = new class_2487();
        slotEntry.method_10569("slot", 0);
        class_2487 innerItem = new class_2487();
        innerItem.method_10582("id", "minecraft:netherite_block");
        innerItem.method_10569("count", 8);
        slotEntry.method_10566("item", innerItem);
        container.add(slotEntry);
        components.method_10566("minecraft:container", container);
        shulkerItem.method_10566("components", components);
        items.add(shulkerItem);
        chest.method_10566("Items", items);

        Map<String, Integer> parsed = ContainerNbt.readItems(chest);
        check("nested: shulker_box counted 1", Integer.valueOf(1).equals(parsed.get("minecraft:shulker_box")));
        check("nested: inner netherite_block counted 8",
                Integer.valueOf(8).equals(parsed.get("minecraft:netherite_block")));
    }

    /** 收纳袋里的物品也要展开。 */
    private static void testNestedBundleItem() {
        class_2487 barrel = new class_2487();
        barrel.method_10582("id", "minecraft:barrel");
        class_2499 items = new class_2499();
        class_2487 bundle = new class_2487();
        bundle.method_10582("id", "minecraft:bundle");
        bundle.method_10569("count", 1);
        class_2487 components = new class_2487();
        class_2499 contents = new class_2499();
        class_2487 inner = new class_2487();
        inner.method_10582("id", "minecraft:diamond");
        inner.method_10569("count", 3);
        contents.add(inner);
        components.method_10566("minecraft:bundle_contents", contents);
        bundle.method_10566("components", components);
        items.add(bundle);
        barrel.method_10566("Items", items);

        Map<String, Integer> parsed = ContainerNbt.readItems(barrel);
        check("bundle: inner diamond counted 3", Integer.valueOf(3).equals(parsed.get("minecraft:diamond")));
    }

    private static void testChestItems() {
        class_2487 chest = new class_2487();
        chest.method_10582("id", "minecraft:chest");
        chest.method_10569("x", 10);
        chest.method_10569("y", 64);
        chest.method_10569("z", -20);
        class_2499 items = new class_2499();
        items.add(item("minecraft:diamond", 5));
        items.add(item("minecraft:oak_log", 64));
        items.add(item("minecraft:diamond", 3));
        chest.method_10566("Items", items);

        check("chest isContainerNbt", ContainerNbt.isContainerNbt(chest));
        Map<String, Integer> parsed = ContainerNbt.readItems(chest);
        check("chest item types == 2", parsed.size() == 2);
        check("diamond merged 5+3=8", Integer.valueOf(8).equals(parsed.get("minecraft:diamond")));
        check("oak_log == 64", Integer.valueOf(64).equals(parsed.get("minecraft:oak_log")));
        check("blockId read", "minecraft:chest".equals(chest.method_10558("id")));
    }

    private static void testEmptyChest() {
        class_2487 chest = new class_2487();
        chest.method_10582("id", "minecraft:chest");
        chest.method_10566("Items", new class_2499());
        check("empty chest isContainerNbt", ContainerNbt.isContainerNbt(chest));
        check("empty chest items empty", ContainerNbt.readItems(chest).isEmpty());
    }

    private static void testNonContainer() {
        class_2487 sign = new class_2487();
        sign.method_10582("id", "minecraft:sign");
        sign.method_10582("Text1", "hello");
        check("sign is not container", !ContainerNbt.isContainerNbt(sign));
        check("sign known-container false", !ContainerNbt.isKnownContainerBlock("minecraft:sign"));
        check("barrel known-container true", ContainerNbt.isKnownContainerBlock("minecraft:barrel"));
    }

    private static void testIndexRoundTrip() throws Exception {
        DimensionIndex index = new DimensionIndex("minecraft:overworld");
        Map<String, Integer> items = Map.of("minecraft:diamond", 8, "minecraft:oak_log", 64);
        index.upsert(new ContainerEntry("minecraft:overworld", 10, 64, -20, "minecraft:chest", items,
                System.currentTimeMillis()));
        index.upsert(new ContainerEntry("minecraft:overworld", 20, 64, -20, "minecraft:barrel",
                Map.of("minecraft:diamond", 1), System.currentTimeMillis()));
        check("index containerCount == 2", index.containerCount() == 2);
        check("index itemTypeCount == 2", index.itemTypeCount() == 2);
        check("index totalItemCount == 73", index.totalItemCount() == 73L);
        List<ContainerEntry> hits = index.find("diamond");
        check("find diamond hits 2", hits.size() == 2);

        Path tmp = Files.createTempDirectory("agop-index-selftest");
        try {
            IndexStore store = new IndexStore(tmp);
            boolean saved = store.save("mc.agop.world", index);
            check("store save", saved);
            DimensionIndex loaded = store.load("mc.agop.world", "minecraft:overworld");
            check("store load containerCount == 2", loaded.containerCount() == 2);
            check("store load find diamond == 2", loaded.find("diamond").size() == 2);
        } finally {
            // 清理临时目录（递归删除，忽略失败）
            try (var stream = Files.walk(tmp)) {
                stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    private static class_2487 item(String id, int count) {
        class_2487 tag = new class_2487();
        tag.method_10582("id", id);
        tag.method_10569("count", count);
        return tag;
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}

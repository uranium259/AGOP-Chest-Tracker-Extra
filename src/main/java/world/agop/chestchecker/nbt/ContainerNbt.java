package world.agop.chestchecker.nbt;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.class_1799;
import net.minecraft.class_2487;
import net.minecraft.class_2499;
import net.minecraft.class_7225;

import world.agop.chestchecker.mc.McApi;

/**
 * 方块实体 NBT → 槽位 ItemStack（1.21.1）。
 *
 * <p>Servux 返回的 {@code Items} 每项形如
 * {@code {Slot:0b, id:"minecraft:shulker_box", count:1, components:{...}}}；
 * 1.21.1 的 ItemStack NBT 需要 {@code id/count/components}，因此复制并去掉 {@code Slot}
 * 后再用 {@link class_1799#method_57359} 解码。</p>
 */
public final class ContainerNbt {

    private ContainerNbt() {
    }

    public record SlotItem(int slot, class_1799 stack) {
    }

    /** 方块实体 NBT 是否是容器（有 Items，或方块名像已知容器）。 */
    public static boolean isContainerNbt(class_2487 nbt) {
        if (nbt == null) {
            return false;
        }
        if (McApi.nbtContains(nbt, "Items") && McApi.nbtList(nbt, "Items") != null) {
            return true;
        }
        String id = McApi.nbtString(nbt, "id");
        return id != null && (id.contains("chest") || id.contains("barrel") || id.contains("shulker")
                || id.contains("hopper") || id.contains("furnace") || id.contains("dispenser")
                || id.contains("dropper") || id.contains("brewing") || id.contains("crafter")
                || id.contains("pot") || id.contains("bookshelf"));
    }

    /**
     * 读取容器内所有非空 ItemStack（保持槽位顺序）。
     *
     * @param registries 当前世界的注册表（{@code world.method_30349()}）
     */
    public static List<SlotItem> readSlots(class_2487 nbt, class_7225.class_7874 registries) {
        List<SlotItem> result = new ArrayList<>();
        if (nbt == null) {
            return result;
        }
        class_2499 list = McApi.nbtList(nbt, "Items");
        if (list == null) {
            return result;
        }
        int size = McApi.listSize(list);
        for (int i = 0; i < size; i++) {
            class_2487 entry = McApi.listCompound(list, i);
            if (entry == null) {
                continue;
            }
            int slot = McApi.nbtContains(entry, "Slot") ? McApi.nbtInt(entry, "Slot") : i;
            String id = McApi.nbtString(entry, "id");
            int count = McApi.nbtInt(entry, "count");
            if (id == null || id.isEmpty() || "minecraft:air".equals(id) || count <= 0) {
                continue;
            }
            class_1799 stack = decode(entry, registries);
            if (stack != null && !stack.method_7960()) {
                result.add(new SlotItem(slot, stack));
            }
        }
        return result;
    }

    /** 仅取物品列表（写入 ChestTracker 用）。 */
    public static List<class_1799> readItemStacks(class_2487 nbt, class_7225.class_7874 registries) {
        List<class_1799> result = new ArrayList<>();
        for (SlotItem item : readSlots(nbt, registries)) {
            result.add(item.stack());
        }
        return result;
    }

    private static class_1799 decode(class_2487 entry, class_7225.class_7874 registries) {
        try {
            class_2487 copy = entry.method_10553();
            copy.method_10551("Slot");
            return class_1799.method_57359(registries, copy);
        } catch (Throwable t) {
            return null;
        }
    }
}

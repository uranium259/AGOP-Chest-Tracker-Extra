package world.agop.chestchecker.chesttracker;

import java.util.List;
import java.util.Optional;

import net.minecraft.class_1799;
import net.minecraft.class_2248;
import net.minecraft.class_2338;
import net.minecraft.class_2960;
import net.minecraft.class_7923;

import red.jackf.chesttracker.api.memory.Memory;
import red.jackf.chesttracker.api.memory.MemoryBank;
import red.jackf.chesttracker.api.memory.MemoryBankAccess;
import red.jackf.chesttracker.api.providers.MemoryBuilder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把扫描结果写入 ChestTracker 的 MemoryBank（不重复实现索引/搜索/高亮）。
 */
public final class ChestTrackerBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("chest-checker");

    private ChestTrackerBridge() {
    }

    /** 当前是否已有加载的 MemoryBank（ChestTracker 是否处于可用状态）。 */
    public static boolean hasLoadedBank() {
        try {
            return MemoryBankAccess.INSTANCE.getLoaded().isPresent();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 写入一个容器的 Memory。
     *
     * @return true 写入成功；false 表示 ChestTracker 尚未加载 bank 或写入异常
     */
    public static boolean write(String dimensionId, int x, int y, int z,
                                class_2248 containerBlock, List<class_1799> items) {
        if (dimensionId == null || dimensionId.isEmpty() || items == null) {
            return false;
        }
        try {
            Optional<MemoryBank> bank = MemoryBankAccess.INSTANCE.getLoaded();
            if (bank.isEmpty()) {
                return false;
            }
            class_2960 dimension = class_2960.method_60654(dimensionId);
            class_2338 pos = new class_2338(x, y, z);

            MemoryBuilder builder = MemoryBuilder.create(items);
            if (containerBlock != null) {
                builder = builder.inContainer(containerBlock);
            }
            Memory memory = builder.build();
            bank.get().addMemory(dimension, pos, memory);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[FK] 写入 ChestTracker Memory 失败 @" + x + "," + y + "," + z + ": " + t);
            return false;
        }
    }

    /** 方块 id（"minecraft:chest"）→ Block；未知返回 null。 */
    public static class_2248 blockOf(String blockId) {
        if (blockId == null || blockId.isEmpty()) {
            return null;
        }
        try {
            class_2960 id = class_2960.method_60654(blockId);
            return class_7923.field_41175.method_10223(id);
        } catch (Throwable t) {
            return null;
        }
    }
}

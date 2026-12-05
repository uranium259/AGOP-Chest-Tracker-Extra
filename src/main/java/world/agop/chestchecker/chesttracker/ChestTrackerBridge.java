package world.agop.chestchecker.chesttracker;

import java.util.List;
import java.util.Optional;

import net.minecraft.class_1799;
import net.minecraft.class_310;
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

import world.agop.chestchecker.mc.McApi;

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
     * 确保 ChestTracker 已加载当前服务器的记忆库；没有则按 ChestTracker 的命名规则创建一个。
     *
     * <p>ChestTracker 只在玩家第一次保存记忆/打开界面时才创建库，导致新服务器上自动扫描
     * 永远等不到“已加载”的库。这里按 {@code multiplayer/<服务器地址>} 或
     * {@code singleplayer/<存档>} 的规则主动创建。</p>
     */
    public static boolean ensureBank() {
        try {
            if (MemoryBankAccess.INSTANCE.getLoaded().isPresent()) {
                return true;
            }
            class_310 client = McApi.client();
            if (client == null || !McApi.inWorld()) {
                return false;
            }
            boolean multiplayer = client.method_1558() != null;
            String key = McApi.serverKeySafe();
            String id = (multiplayer ? "multiplayer/" : "singleplayer/") + key;
            String name = multiplayer ? McApi.serverKey() : "singleplayer";
            boolean ok = MemoryBankAccess.INSTANCE.loadOrCreate(id, name);
            LOGGER.info("[CTE] 已创建/加载 ChestTracker 记忆库: {} (ok={})", id, ok);
            return ok && MemoryBankAccess.INSTANCE.getLoaded().isPresent();
        } catch (Throwable t) {
            LOGGER.warn("[CTE] 创建 ChestTracker 记忆库失败", t);
            return false;
        }
    }

    /**
     * 主动把当前记忆库落盘一次。
     *
     * <p>ChestTracker 的 {@code addMemory/removeMemory} 只改内存，落盘只发生在打开容器界面、
     * loadOrCreate、unload 等少数时机；扫描完成后不落盘的话，崩溃/退出会丢掉整轮扫描结果。
     * 优先调用实现类的 save()（同步、无 UI 副作用），失败再退回 API 的 unload+reload。</p>
     *
     * @return 是否成功触发落盘
     */
    public static boolean save() {
        try {
            Class<?> impl = Class.forName("red.jackf.chesttracker.impl.memory.MemoryBankAccessImpl");
            Object instance = impl.getField("INSTANCE").get(null);
            impl.getMethod("save").invoke(instance);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[CTE] 直接保存记忆库失败，尝试 unload+reload: " + t);
        }
        try {
            if (MemoryBankAccess.INSTANCE.getLoaded().isEmpty()) {
                return false;
            }
            boolean unloaded = MemoryBankAccess.INSTANCE.unload();
            return ensureBank() && unloaded;
        } catch (Throwable t) {
            LOGGER.warn("[CTE] 回退保存记忆库失败", t);
            return false;
        }
    }

    /**
     * 写入一条 Memory（会覆盖同坐标旧记录）。
     *
     * @param otherPositions 双箱另一半等“连接位置”；无则传空列表
     */
    public static boolean write(String dimensionId, int x, int y, int z,
                                class_2248 containerBlock, List<class_1799> items,
                                List<class_2338> otherPositions) {
        if (dimensionId == null || dimensionId.isEmpty() || items == null) {
            return false;
        }
        try {
            if (MemoryBankAccess.INSTANCE.getLoaded().isEmpty() && !ensureBank()) {
                return false;
            }
            Optional<MemoryBank> bank = MemoryBankAccess.INSTANCE.getLoaded();
            class_2960 dimension = class_2960.method_60654(dimensionId);
            class_2338 pos = new class_2338(x, y, z);

            MemoryBuilder builder = MemoryBuilder.create(items);
            if (containerBlock != null) {
                builder = builder.inContainer(containerBlock);
            }
            if (otherPositions != null && !otherPositions.isEmpty()) {
                builder = builder.otherPositions(otherPositions);
            }
            Memory memory = builder.build();
            bank.get().addMemory(dimension, pos, memory);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[CTE] 写入 ChestTracker Memory 失败 @" + x + "," + y + "," + z + ": " + t);
            return false;
        }
    }

    /** 删除指定坐标的 Memory（同时会清掉它的 otherPositions 连接）。 */
    public static boolean remove(String dimensionId, int x, int y, int z) {
        if (dimensionId == null || dimensionId.isEmpty()) {
            return false;
        }
        try {
            if (MemoryBankAccess.INSTANCE.getLoaded().isEmpty() && !ensureBank()) {
                return false;
            }
            Optional<MemoryBank> bank = MemoryBankAccess.INSTANCE.getLoaded();
            bank.get().removeMemory(class_2960.method_60654(dimensionId), new class_2338(x, y, z));
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[CTE] 删除 ChestTracker Memory 失败 @" + x + "," + y + "," + z + ": " + t);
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

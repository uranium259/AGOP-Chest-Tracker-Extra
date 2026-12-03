import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentHashMap;

import fi.dy.masa.litematica.data.EntitiesDataStorage;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.class_1297;
import net.minecraft.class_1923;
import net.minecraft.class_1937;
import net.minecraft.class_2338;
import net.minecraft.class_2487;
import net.minecraft.class_2499;
import net.minecraft.class_2586;
import net.minecraft.class_304;
import net.minecraft.class_310;
import net.minecraft.class_638;
import org.apache.commons.lang3.tuple.Pair;
import org.lwjgl.glfw.GLFW;

import world.agop.containerindex.mc.McApi;

/**
 * 编译期符号探针 / 用法示例（不参与正式模组源码，仅 Lead 参考写法）。
 *
 * <p>这里演示的都是 AGOP Container Index 实际要用的真实写法：</p>
 * <ul>
 *   <li>Fabric 按键注册（KeyBindingHelper + InputUtil.Type.KEYSYM）与 wasPressed；</li>
 *   <li>ClientTickEvents.END_CLIENT_TICK 的 lambda；</li>
 *   <li>ClientCommandRegistrationCallback + ClientCommandManager + FabricClientCommandSource；</li>
 *   <li>Litematica EntitiesDataStorage 的 Servux 服务端数据同步 API；</li>
 *   <li>用反射读取 EntitiesDataStorage 私有缓存 blockEntityCache / entityCache；</li>
 *   <li>通过 McApi 读取 NBT（Items / id / count / Slot）的典型容器扫描代码。</li>
 * </ul>
 *
 * <p>编译方式见 SYMBOLS.md。本文件不在游戏内运行，只保证 javac 零错误。</p>
 */
public final class SymbolProbe {

    /** 示例按键：H 键。 */
    private static class_304 openKey;

    /** 示例命令根字面量。 */
    public static final String COMMAND_ROOT = "agopindex";

    private SymbolProbe() {
    }

    /**
     * 客户端初始化入口示例：等价于 ClientModInitializer#onInitializeClient() 里要做的事。
     * 主逻辑里请把这四段分别接到自己的初始化方法中。
     */
    public static void register() {
        // 1) 按键：KeyBindingHelper.registerKeyBinding(new KeyBinding(...KEYSYM...))
        openKey = McApi.registerKeyBinding(
                "key.agop_container_index.open",
                GLFW.GLFW_KEY_H,                       // 72；GLFW 常量来自 lwjgl-glfw-3.3.3.jar
                "category.agop_container_index");

        // 2) 客户端 tick：ClientTickEvents.END_CLIENT_TICK.register(client -> ...)
        McApi.onEndClientTick(() -> {
            if (McApi.inWorld() && McApi.consumeKeyPress(openKey)) {
                McApi.chat("[AGOP] H 键按下：dim=" + McApi.dimensionId()
                        + " pos=" + McApi.playerBlockPos());
            }
        });

        // 3) 客户端命令：ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> ...)
        McApi.registerClientCommands(dispatcher -> dispatcher.register(
                McApi.literal(COMMAND_ROOT)
                        .executes(context -> {
                            FabricClientCommandSource source = context.getSource();
                            McApi.sendCommandFeedback(source, "[AGOP] 用法: /" + COMMAND_ROOT + " here | nbt | servux");
                            return 1;
                        })
                        .then(McApi.literal("here").executes(context -> {
                            FabricClientCommandSource source = context.getSource();
                            class_2338 pos = McApi.playerBlockPos();
                            class_1923 chunk = McApi.chunkPosOf(pos);
                            McApi.sendCommandFeedback(source, String.format(
                                    "[AGOP] dim=%s serverKey=%s pos=(%d,%d,%d) chunk=(%d,%d)",
                                    McApi.dimensionId(),
                                    McApi.serverKey(),
                                    McApi.blockX(pos), McApi.blockY(pos), McApi.blockZ(pos),
                                    McApi.chunkX(chunk), McApi.chunkZ(chunk)));
                            return 1;
                        }))
                        .then(McApi.literal("servux").executes(context -> {
                            FabricClientCommandSource source = context.getSource();
                            class_1923 chunk = McApi.chunkPosOf(McApi.playerBlockPos());
                            EntitiesDataStorage storage = EntitiesDataStorage.getInstance();
                            if (!storage.hasServuxServer()) {
                                McApi.sendCommandFeedback(source, "[AGOP] 服务器未安装 Servux，无法同步容器数据");
                                return 0;
                            }
                            storage.requestServuxBulkEntityData(chunk, -64, 320);
                            McApi.sendCommandFeedback(source, String.format(
                                    "[AGOP] chunk=(%d,%d) pending=%s completed=%s blockEntityCache=%d",
                                    McApi.chunkX(chunk), McApi.chunkZ(chunk),
                                    storage.hasPendingChunk(chunk),
                                    storage.hasCompletedChunk(chunk),
                                    storage.getBlockEntityCacheCount()));
                            return 1;
                        }))));
    }

    // ------------------------------------------------------------------
    // Litematica Servux 数据同步（fi.dy.masa.litematica.data.EntitiesDataStorage）
    // ------------------------------------------------------------------

    /** 查询 Litematica 缓存的方块实体 NBT（Servux 同步结果）。 */
    public static class_2487 cachedBlockEntityNbt(class_2338 pos) {
        EntitiesDataStorage storage = EntitiesDataStorage.getInstance();
        return storage.getFromBlockEntityCacheNbt(pos); // class_2487 NbtCompound
    }

    /** Litematica 的世界/客户端世界 getter（都是 public）。 */
    public static void worldGetters() {
        EntitiesDataStorage storage = EntitiesDataStorage.getInstance();
        class_1937 world = storage.getWorld();            // class_1937 World
        class_638 clientWorld = storage.getClientWorld(); // class_638 ClientWorld
        boolean servux = storage.hasServuxServer();
        int count = storage.getBlockEntityCacheCount();
        boolean pending = storage.hasPendingChunk(McApi.chunkPos(0, 0));
        boolean completed = storage.hasCompletedChunk(McApi.chunkPos(0, 0));
        storage.requestServuxBulkEntityData(McApi.chunkPos(0, 0), -64, 320);
        if (world == null || clientWorld == null || !servux || count < 0 || pending || completed) {
            McApi.logInfo("litematica symbol probe ok");
        }
    }

    /**
     * 反射读取 EntitiesDataStorage 私有缓存：
     * {@code private final ConcurrentHashMap<class_2338, Pair<Long, Pair<class_2586, class_2487>>> blockEntityCache;}
     *
     * <p>值 = Pair&lt;缓存时间戳(ms), Pair&lt;BlockEntity, 服务端 NBT&gt;&gt;。
     * 注意要 {@code setAccessible(true)}；Fabric Loader 默认允许反射模组类。</p>
     */
    @SuppressWarnings("unchecked")
    public static ConcurrentHashMap<class_2338, Pair<Long, Pair<class_2586, class_2487>>> blockEntityCache()
            throws ReflectiveOperationException {
        Field field = EntitiesDataStorage.class.getDeclaredField("blockEntityCache");
        field.setAccessible(true);
        Object raw = field.get(EntitiesDataStorage.getInstance());
        return (ConcurrentHashMap<class_2338, Pair<Long, Pair<class_2586, class_2487>>>) raw;
    }

    /**
     * 反射读取实体缓存：
     * {@code private final ConcurrentHashMap<Integer, Pair<Long, Pair<class_1297, class_2487>>> entityCache;}
     */
    @SuppressWarnings("unchecked")
    public static ConcurrentHashMap<Integer, Pair<Long, Pair<class_1297, class_2487>>> entityCache()
            throws ReflectiveOperationException {
        Field field = EntitiesDataStorage.class.getDeclaredField("entityCache");
        field.setAccessible(true);
        Object raw = field.get(EntitiesDataStorage.getInstance());
        return (ConcurrentHashMap<Integer, Pair<Long, Pair<class_1297, class_2487>>>) raw;
    }

    // ------------------------------------------------------------------
    // 典型容器 NBT 解析（给 Lead 的扫描逻辑参考）
    // ------------------------------------------------------------------

    /**
     * 解析原版容器 NBT 的 Items 列表（箱子/木桶/潜影盒等）：
     * Items -> [ {id:"minecraft:...", count:1, Slot:0}, ... ]。
     */
    public static void scanItems(class_2487 beNbt) {
        if (beNbt == null || !McApi.nbtContains(beNbt, "Items")) {
            return;
        }
        class_2499 items = McApi.nbtList(beNbt, "Items");
        int size = McApi.listSize(items);
        for (int i = 0; i < size; i++) {
            class_2487 item = McApi.listCompound(items, i);
            String itemId = McApi.nbtString(item, "id");     // "minecraft:stone"
            int count = McApi.nbtInt(item, "count");         // 1.20.5+ 用 count；旧版为 Count
            int slot = McApi.nbtInt(item, "Slot");
            McApi.logInfo("item[" + slot + "] " + itemId + " x" + count);
        }
    }

    // ------------------------------------------------------------------
    // javac 冒烟 main（不启动游戏，仅用于确认符号链接可用）
    // ------------------------------------------------------------------

    public static void main(String[] args) {
        System.out.println("[SymbolProbe] compile-time symbol check");
        System.out.println("client class     = " + class_310.class.getName());
        System.out.println("world class      = " + class_638.class.getName());
        System.out.println("blockentity      = " + class_2586.class.getName());
        System.out.println("keyH glfw code   = " + GLFW.GLFW_KEY_H);
        System.out.println("fileSafe example = " + McApi.fileSafe("play.example.com:25565"));
        System.out.println("serverKey()      = " + McApi.serverKey());
        System.out.println("dimensionId()    = " + McApi.dimensionId());
        System.out.println("command root     = " + COMMAND_ROOT);
        try {
            register();
            System.out.println("register() ok");
        } catch (Throwable t) {
            System.out.println("register() needs a running client: " + t);
        }
    }
}

package world.agop.chestchecker.mc;

import java.nio.file.Path;
import java.util.function.Consumer;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.class_1657;
import net.minecraft.class_1792;
import net.minecraft.class_1799;
import net.minecraft.class_1923;
import net.minecraft.class_2338;
import net.minecraft.class_2487;
import net.minecraft.class_2499;
import net.minecraft.class_2520;
import net.minecraft.class_2561;
import net.minecraft.class_2960;
import net.minecraft.class_304;
import net.minecraft.class_310;
import net.minecraft.class_329;
import net.minecraft.class_338;
import net.minecraft.class_3675;
import net.minecraft.class_638;
import net.minecraft.class_642;
import net.minecraft.class_746;
import net.minecraft.class_7923;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Minecraft 1.21.1 / Fabric {@code intermediary} 命名空间符号封装。
 *
 * <p>本模组是离线手工构建（无 Gradle / 无网络），玩家运行时所有 jar 都是
 * intermediary 映射（{@code net.minecraft.class_XXXX} / {@code method_XXXX} /
 * {@code field_XXXX}），因此源码只允许使用 intermediary 符号，禁止 Yarn/official
 * 名字。此类集中封装所有需要直接触碰 MC 内部符号的调用，主逻辑（扫描/索引/命令）
 * 只通过本类访问 MC，方便以后统一排查映射问题。</p>
 *
 * <p>本文件里的每个符号都经过 {@code javap -p -c} 反编译核对（见仓库根目录
 * SYMBOLS.md），McApi 中不存在未验证符号。</p>
 *
 * <p>注意：本类只允许在客户端使用（大量符号是 Client 侧类，例如 class_310 /
 * class_638 / class_329），不要放入服务端公共入口。</p>
 *
 * <p>编译命令见 SYMBOLS.md 的“编译验证命令”一节。</p>
 */
public final class McApi {

    /** 模组日志名；与 fabric.mod.json / 构建脚本中的 mod id 保持一致。 */
    private static final String MOD_ID = "fkchestchecker";

    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private McApi() {
        // 静态工具类
    }

    // ------------------------------------------------------------------
    // 客户端 / 玩家 / 世界
    // ------------------------------------------------------------------

    /** {@code MinecraftClient.getInstance()} -> class_310.method_1551()。 */
    public static class_310 client() {
        return class_310.method_1551();
    }

    /**
     * 客户端玩家（ClientPlayerEntity，class_746；声明为父类 class_1657）。
     * 未进世界时为 null。
     */
    public static class_1657 player() {
        class_310 client = client();
        return client == null ? null : client.field_1724; // field_1724: class_746 player
    }

    /** 客户端玩家原始类型（class_746），需要 ClientPlayerEntity 专有方法时使用。 */
    public static class_746 clientPlayer() {
        class_310 client = client();
        return client == null ? null : client.field_1724;
    }

    /** 客户端世界（ClientWorld，class_638）。未进世界时为 null。 */
    public static class_638 world() {
        class_310 client = client();
        return client == null ? null : client.field_1687; // field_1687: class_638 world
    }

    /** player != null && world != null。 */
    public static boolean inWorld() {
        return player() != null && world() != null;
    }

    /** 玩家脚下方块坐标（Entity.getBlockPos -> method_24515）。 */
    public static class_2338 playerBlockPos() {
        class_1657 p = player();
        return p == null ? null : p.method_24515();
    }

    /** 玩家精确 X（Entity.getX -> method_23317，返回 double）。 */
    public static double playerX() {
        class_1657 p = player();
        return p == null ? 0.0D : p.method_23317();
    }

    /** 玩家精确 Y（Entity.getY -> method_23318，返回 double）。 */
    public static double playerY() {
        class_1657 p = player();
        return p == null ? 0.0D : p.method_23318();
    }

    /**
     * 玩家精确 Z（Entity.getZ -> <b>method_23321</b>）。
     *
     * <p>坑：method_23319 不是 getZ（它是 getRandomBodyY 一类的方法），
     * getZ 是 class_1297.method_23321()，务必不要写错。</p>
     */
    public static double playerZ() {
        class_1657 p = player();
        return p == null ? 0.0D : p.method_23321();
    }

    /**
     * 当前维度 id，例如 {@code "minecraft:overworld"}。
     *
     * <p>链路：class_638 (ClientWorld) -> class_1937.method_27983() 得到
     * class_5321 (RegistryKey) -> method_29177() 得到 class_2960 (Identifier)
     * -> toString()。未进世界时返回 {@code "unknown"}。</p>
     */
    public static String dimensionId() {
        class_638 w = world();
        return w == null ? "unknown" : w.method_27983().method_29177().toString();
    }

    /**
     * 索引持久化用的“服务器 key”：
     * <ul>
     *   <li>多人游戏：当前服务器地址（ServerInfo.address -> class_642.field_3761，
     *       通常形如 {@code "play.example.com"} 或 {@code "host:port"}）；</li>
     *   <li>单人 / 尚未连接服务器：{@code "singleplayer"}。</li>
     * </ul>
     * 文件名安全化由调用方决定（可用 {@link #fileSafe(String)}）。
     */
    public static String serverKey() {
        class_310 client = client();
        if (client == null) {
            return "singleplayer";
        }
        class_642 server = client.method_1558(); // getCurrentServerEntry()
        if (server != null && server.field_3761 != null && !server.field_3761.isEmpty()) {
            return server.field_3761; // field_3761: String address
        }
        return "singleplayer";
    }

    /** serverKey 的文件名安全版（只保留 [A-Za-z0-9._-]，其余替换为 '_'）。 */
    public static String serverKeySafe() {
        return fileSafe(serverKey());
    }

    // ------------------------------------------------------------------
    // 聊天栏 / 文本
    // ------------------------------------------------------------------

    /** 往客户端聊天栏（ChatHud）打印一条消息；玩家为空时静默。 */
    public static void chat(String message) {
        chat(text(message));
    }

    /** 往客户端聊天栏（ChatHud）打印一条文本组件；玩家为空时静默。 */
    public static void chat(class_2561 message) {
        class_310 client = client();
        if (client == null || message == null) {
            return;
        }
        // field_1705: class_329 inGameHud
        // class_329.method_1743(): class_338 getChatHud()
        // class_338.method_1812(class_2561): addMessage(Text)
        class_329 hud = client.field_1705;
        if (hud == null) {
            return;
        }
        class_338 chatHud = hud.method_1743();
        if (chatHud != null) {
            chatHud.method_1812(message);
        }
    }

    /** 构造普通文本组件（Text.literal -> class_2561.method_43470，返回 class_5250）。 */
    public static class_2561 text(String literal) {
        return class_2561.method_43470(literal == null ? "" : literal);
    }

    // ------------------------------------------------------------------
    // 坐标：ChunkPos(class_1923) / BlockPos(class_2338)
    // ------------------------------------------------------------------

    /** 由区块坐标构造 class_1923（ChunkPos）。 */
    public static class_1923 chunkPos(int chunkX, int chunkZ) {
        return new class_1923(chunkX, chunkZ);
    }

    /** 由方块坐标构造 class_1923（new ChunkPos(BlockPos)，内部 >> 4）。 */
    public static class_1923 chunkPosOf(class_2338 blockPos) {
        return blockPos == null ? null : new class_1923(blockPos);
    }

    /** ChunkPos.x（field_9181）。 */
    public static int chunkX(class_1923 chunkPos) {
        return chunkPos.field_9181;
    }

    /** ChunkPos.z（field_9180）。 */
    public static int chunkZ(class_1923 chunkPos) {
        return chunkPos.field_9180;
    }

    /**
     * BlockPos.getX -> 继承自 class_2382 (Vec3i) 的 <b>method_10263</b>。
     * （Vec3i.toString() 中 "x" 对应 method_10263，已反编译核对。）
     */
    public static int blockX(class_2338 blockPos) {
        return blockPos.method_10263();
    }

    /**
     * BlockPos.getY -> class_2382 的 <b>method_10264</b>。
     * 坑：Y 不是 method_10260（method_10260 是 Z），这是 intermediary 里最容易写反的一组。
     */
    public static int blockY(class_2338 blockPos) {
        return blockPos.method_10264();
    }

    /** BlockPos.getZ -> class_2382 的 <b>method_10260</b>。 */
    public static int blockZ(class_2338 blockPos) {
        return blockPos.method_10260();
    }

    // ------------------------------------------------------------------
    // NBT（class_2487 NbtCompound / class_2499 NbtList / class_2520 NbtElement）
    // ------------------------------------------------------------------

    /** NbtCompound.contains(String) -> method_10545。 */
    public static boolean nbtContains(class_2487 nbt, String key) {
        return nbt != null && nbt.method_10545(key);
    }

    /** NbtCompound.getString(String) -> method_10558（类型不符返回 ""）。 */
    public static String nbtString(class_2487 nbt, String key) {
        return nbt == null ? "" : nbt.method_10558(key);
    }

    /** NbtCompound.getInt(String) -> method_10550（类型不符返回 0）。 */
    public static int nbtInt(class_2487 nbt, String key) {
        return nbt == null ? 0 : nbt.method_10550(key);
    }

    /**
     * NbtCompound.getList(String) 的等价封装：先 method_10580 (get) 取
     * class_2520，再 instanceof class_2499。找不到 / 类型不符返回 null。
     */
    public static class_2499 nbtList(class_2487 nbt, String key) {
        if (nbt == null) {
            return null;
        }
        class_2520 element = nbt.method_10580(key); // NbtCompound.get(String)
        return element instanceof class_2499 ? (class_2499) element : null;
    }

    /** NbtList.size()（继承自 AbstractList，直接调用 size()）。 */
    public static int listSize(class_2499 list) {
        return list == null ? 0 : list.size();
    }

    /** NbtList.getCompound(int) -> method_10602。 */
    public static class_2487 listCompound(class_2499 list, int index) {
        return list == null ? null : list.method_10602(index);
    }

    /** NbtCompound.getCompound(String) -> method_10562（不存在时返回空 compound）。 */
    public static class_2487 nbtCompound(class_2487 nbt, String key) {
        return nbt == null ? null : nbt.method_10562(key);
    }

    // ------------------------------------------------------------------
    // 按键（Fabric KeyBindingHelper + InputUtil.Type.KEYSYM）
    // ------------------------------------------------------------------

    /**
     * 注册一个 GLFW 键盘按键绑定。
     *
     * @param translationKey i18n key，如 {@code "key.agop_container_index.open"}
     * @param glfwKeyCode    GLFW 键值，如 {@code org.lwjgl.glfw.GLFW.GLFW_KEY_H}
     * @param category       i18n key，如 {@code "category.agop_container_index"}
     * @return 已注册的 class_304（KeyBinding），可用于 {@link #consumeKeyPress(class_304)}
     */
    public static class_304 registerKeyBinding(String translationKey, int glfwKeyCode, String category) {
        // class_304(String translationKey, InputUtil.Type type, int code, String category)
        // class_3675$class_307.field_1668 == InputUtil.Type.KEYSYM（javap -c 核对）
        class_304 keyBinding = new class_304(
                translationKey,
                class_3675.class_307.field_1668,
                glfwKeyCode,
                category);
        return KeyBindingHelper.registerKeyBinding(keyBinding);
    }

    /**
     * 消费一次“本 tick 按下”事件（KeyBinding.wasPressed -> class_304.method_1436）。
     *
     * <p>method_1436 的字节码语义：timesPressed 计数器为 0 返回 false，否则减 1
     * 并返回 true，即标准的 wasPressed()。不要用 method_1434（那是 isPressed()，
     * 按住会一直为 true）。</p>
     */
    public static boolean consumeKeyPress(class_304 keyBinding) {
        return keyBinding != null && keyBinding.method_1436();
    }

    // ------------------------------------------------------------------
    // 客户端 tick / 客户端命令
    // ------------------------------------------------------------------

    /** 注册“客户端 tick 末尾”回调（Fabric ClientTickEvents.END_CLIENT_TICK）。 */
    public static void onEndClientTick(Runnable action) {
        ClientTickEvents.END_CLIENT_TICK.register(client -> action.run());
    }

    /**
     * 注册客户端命令（Fabric ClientCommandRegistrationCallback）。
     *
     * <p>用法：
     * <pre>{@code
     * McApi.registerClientCommands(dispatcher -> {
     *     dispatcher.register(ClientCommandManager.literal("agopindex")
     *             .executes(ctx -> {
     *                 ctx.getSource().sendFeedback(McApi.text("hello"));
     *                 return 1;
     *             }));
     * });
     * }</pre>
     */
    public static void registerClientCommands(
            Consumer<CommandDispatcher<FabricClientCommandSource>> consumer) {
        // ClientCommandRegistrationCallback.register(CommandDispatcher<FabricClientCommandSource>, class_7157)
        ClientCommandRegistrationCallback.EVENT.register(
                (dispatcher, registryAccess) -> consumer.accept(dispatcher));
    }

    /** {@code ClientCommandManager.literal(name)}（客户端命令字面量节点）。 */
    public static LiteralArgumentBuilder<FabricClientCommandSource> literal(String name) {
        return ClientCommandManager.literal(name);
    }

    /** {@code ClientCommandManager.argument(name, type)}（客户端命令参数节点）。 */
    public static <T> RequiredArgumentBuilder<FabricClientCommandSource, T> argument(
            String name, ArgumentType<T> type) {
        return ClientCommandManager.argument(name, type);
    }

    /** 客户端命令反馈（FabricClientCommandSource.sendFeedback(Text)）。 */
    public static void sendCommandFeedback(FabricClientCommandSource source, String message) {
        sendCommandFeedback(source, text(message));
    }

    /** 客户端命令反馈（Text 重载）。 */
    public static void sendCommandFeedback(FabricClientCommandSource source, class_2561 message) {
        if (source != null && message != null) {
            source.sendFeedback(message);
        }
    }

    // ------------------------------------------------------------------
    // 物品栈（GUI / 渲染用）
    // ------------------------------------------------------------------

    /**
     * 物品 id（如 {@code minecraft:netherite_block}）→ 默认 ItemStack（用于 GUI/世界渲染原版图标）。
     *
     * <p>解析失败（非法 id / 未注册物品）返回 null；不会回退成 air。</p>
     */
    public static class_1799 itemStack(String itemId) {
        if (itemId == null) {
            return null;
        }
        String id = itemId.trim();
        if (id.isEmpty()) {
            return null;
        }
        try {
            class_2960 identifier = class_2960.method_60654(id); // Identifier.of(String)
            if (identifier == null) {
                return null;
            }
            class_1792 item = class_7923.field_41178.method_10223(identifier); // Registries.ITEM.get(id)
            if (item == null) {
                return null;
            }
            class_2960 actualId = class_7923.field_41178.method_10221(item); // Registry.getId(item)
            if (!identifier.equals(actualId)) {
                return null; // 未注册物品（defaulted registry 会回退为 air）
            }
            return item.method_7854(); // Item.getDefaultStack()
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 配置目录 / 日志 / 文件名安全化
    // ------------------------------------------------------------------

    /** Fabric 配置目录：{@code FabricLoader.getInstance().getConfigDir()}。 */
    public static Path configDir() {
        return FabricLoader.getInstance().getConfigDir();
    }

    /** SLF4J Logger（mod id 为 logger 名）。 */
    public static Logger logger() {
        return LOGGER;
    }

    public static void logInfo(String message) {
        LOGGER.info(message);
    }

    public static void logWarn(String message) {
        LOGGER.warn(message);
    }

    public static void logError(String message) {
        LOGGER.error(message);
    }

    public static void logError(String message, Throwable throwable) {
        LOGGER.error(message, throwable);
    }

    /**
     * 文件名/目录名安全化：非 {@code [A-Za-z0-9._-]} 的字符替换为 '_'；
     * null/空串返回 {@code "_"}。供 IndexStore 的 serverKey / dimension 文件使用。
     */
    public static String fileSafe(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "_";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            sb.append(safe ? c : '_');
        }
        return sb.toString();
    }
}

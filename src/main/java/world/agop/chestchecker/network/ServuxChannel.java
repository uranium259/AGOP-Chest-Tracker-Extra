package world.agop.chestchecker.network;

import java.util.function.Consumer;

import io.netty.buffer.Unpooled;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl;
import net.fabricmc.fabric.impl.networking.client.ClientNetworkingImpl;
import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.class_2960;
import net.minecraft.class_5455;
import net.minecraft.class_638;
import net.minecraft.class_8710;
import net.minecraft.class_9129;
import net.minecraft.class_9139;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import world.agop.chestchecker.mc.McApi;

/**
 * {@code servux:litematics} 通道的共享层，让本模组与 Litematica 共用同一个 Servux 通道。
 *
 * <ul>
 *   <li>payload 类型：装 Litematica 时由它注册 codec，本模组只借用该 codec 做原始字节编解码；
 *       没装 Litematica 时注册本模组的 {@link ServuxPayload}。</li>
 *   <li>receiver：本模组常驻一个分发 receiver；Litematica 的注册/注销被
 *       {@code GlobalReceiverRegistryMixin} 转为“挂上/摘下下游”，不会再触发 Fabric 向服务端发送
 *       {@code minecraft:unregister}（否则 Servux 会停止发包）。</li>
 *   <li>每个收到的包先交给本模组解析，再原样转给 Litematica。</li>
 * </ul>
 */
public final class ServuxChannel {

    private static final Logger LOGGER = LoggerFactory.getLogger("chest-tracker-extra");

    public static final class_2960 CHANNEL = ServuxPayload.ID.comp_2242();

    /** Mixin 回调：不拦截，按 Fabric 原逻辑执行。 */
    public static final Object PASS = new Object();

    private static final class_8710.class_9154<class_8710> ANY_TYPE = new class_8710.class_9154<>(CHANNEL);

    private static final ClientPlayNetworking.PlayPayloadHandler<class_8710> DISPATCHER = ServuxChannel::dispatch;

    private static volatile ClientPlayNetworking.PlayPayloadHandler<?> downstream;
    private static volatile Consumer<byte[]> tap;
    private static volatile boolean downstreamFailureLogged;

    private ServuxChannel() {
    }

    public static boolean litematicaLoaded() {
        return FabricLoader.getInstance().isModLoaded("litematica");
    }

    public static void setTap(Consumer<byte[]> consumer) {
        tap = consumer;
    }

    public static boolean hasDownstream() {
        return downstream != null;
    }

    /**
     * 注册 payload 类型。装 Litematica 时跳过：它会在游戏初始化后期注册自己的 codec，
     * 若本模组抢先注册，它的 handler 会收到不认识的 payload 类型。
     */
    public static void registerPayloadTypes(boolean allowWithLitematica) {
        if (litematicaLoaded() && !allowWithLitematica) {
            LOGGER.info("[CTE] 检测到 Litematica：借用其 servux:litematics codec，不注册自有 payload 类型");
            return;
        }
        try {
            if (PayloadTypeRegistryImpl.PLAY_S2C.get(CHANNEL) == null) {
                PayloadTypeRegistry.playS2C().register(ServuxPayload.ID, ServuxPayload.CODEC);
                LOGGER.info("[CTE] 已注册自有 S2C payload 类型 {}", CHANNEL);
            }
            if (PayloadTypeRegistryImpl.PLAY_C2S.get(CHANNEL) == null) {
                PayloadTypeRegistry.playC2S().register(ServuxPayload.ID, ServuxPayload.CODEC);
                LOGGER.info("[CTE] 已注册自有 C2S payload 类型 {}", CHANNEL);
            }
        } catch (Throwable t) {
            LOGGER.error("[CTE] 注册 Servux payload 类型失败", t);
        }
    }

    /**
     * 确保分发 receiver 已挂在 Fabric 全局 receiver 表上；返回是否就绪。
     *
     * @param allowFallback 进服后仍没有任何 codec 时（例如 Litematica 初始化失败）允许注册自有 payload 类型；
     *                      客户端初始化阶段必须为 false，否则会抢在 Litematica 之前注册。
     */
    public static boolean install(boolean allowFallback) {
        if (PayloadTypeRegistryImpl.PLAY_S2C.get(CHANNEL) == null) {
            if (!allowFallback) {
                return false;
            }
            registerPayloadTypes(true);
            if (PayloadTypeRegistryImpl.PLAY_S2C.get(CHANNEL) == null) {
                return false;
            }
        }
        Object current = ClientNetworkingImpl.PLAY.getHandler(CHANNEL);
        if (current == DISPATCHER) {
            return true;
        }
        if (current != null) {
            ClientNetworkingImpl.PLAY.unregisterGlobalReceiver(CHANNEL);
            downstream = (ClientPlayNetworking.PlayPayloadHandler<?>) current;
            LOGGER.info("[CTE] 已接管已有的 servux:litematics receiver 作为下游：{}", current.getClass().getName());
        }
        boolean registered = ClientPlayNetworking.registerGlobalReceiver(ANY_TYPE, DISPATCHER);
        if (registered) {
            LOGGER.info("[CTE] servux:litematics 分发 receiver 已就绪（下游={}）", downstream != null);
        }
        return registered || ClientNetworkingImpl.PLAY.getHandler(CHANNEL) == DISPATCHER;
    }

    public static boolean installed() {
        return ClientNetworkingImpl.PLAY.getHandler(CHANNEL) == DISPATCHER;
    }

    // ------------------------------------------------------------------
    // GlobalReceiverRegistryMixin 回调
    // ------------------------------------------------------------------

    /** 拦截其它模组对本通道的注册；返回 null 表示不拦截。 */
    public static Boolean onRegister(Object registry, class_2960 channel, Object handler) {
        if (registry != ClientNetworkingImpl.PLAY || handler == DISPATCHER || !CHANNEL.equals(channel)) {
            return null;
        }
        if (!(handler instanceof ClientPlayNetworking.PlayPayloadHandler<?> playHandler)) {
            return null;
        }
        downstream = playHandler;
        downstreamFailureLogged = false;
        LOGGER.info("[CTE] 已挂上 servux:litematics 下游 receiver：{}", handler.getClass().getName());
        try {
            install(false);
        } catch (Throwable t) {
            LOGGER.warn("[CTE] 安装分发 receiver 失败: {}", t.toString());
        }
        return true;
    }

    /** 拦截其它模组对本通道的注销：只摘下游，分发 receiver 保留；返回 {@link #PASS} 表示不拦截。 */
    public static Object onUnregister(Object registry, class_2960 channel) {
        if (registry != ClientNetworkingImpl.PLAY || !CHANNEL.equals(channel)) {
            return PASS;
        }
        if (ClientNetworkingImpl.PLAY.getHandler(CHANNEL) != DISPATCHER) {
            return PASS;
        }
        ClientPlayNetworking.PlayPayloadHandler<?> removed = downstream;
        downstream = null;
        if (removed != null) {
            LOGGER.info("[CTE] 已摘下 servux:litematics 下游 receiver（分发 receiver 保留）");
        }
        return removed;
    }

    // ------------------------------------------------------------------
    // 收发
    // ------------------------------------------------------------------

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void dispatch(class_8710 payload, ClientPlayNetworking.Context context) {
        Consumer<byte[]> consumer = tap;
        if (consumer != null) {
            try {
                byte[] raw = toBytes(payload);
                if (raw != null) {
                    consumer.accept(raw);
                }
            } catch (Throwable t) {
                LOGGER.error("[CTE] Servux payload 处理异常", t);
            }
        }
        ClientPlayNetworking.PlayPayloadHandler handler = downstream;
        if (handler != null) {
            try {
                handler.receive(payload, context);
            } catch (Throwable t) {
                if (!downstreamFailureLogged) {
                    downstreamFailureLogged = true;
                    LOGGER.warn("[CTE] 转发 servux:litematics 给下游失败（仅提示一次）", t);
                }
            }
        }
    }

    /** 把收到的 payload 还原为通道原始字节（第一个 varint 是包类型）。 */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static byte[] toBytes(class_8710 payload) {
        if (payload instanceof ServuxPayload own) {
            return own.data();
        }
        class_8710.class_9155<class_9129, ? extends class_8710> type = PayloadTypeRegistryImpl.PLAY_S2C.get(CHANNEL);
        if (type == null) {
            return null;
        }
        class_9129 buffer = new class_9129(Unpooled.buffer(), registries());
        ((class_9139) type.comp_2244()).encode(buffer, payload);
        byte[] bytes = new byte[buffer.readableBytes()];
        buffer.readBytes(bytes);
        return bytes;
    }

    /** 用当前注册的 C2S codec 把原始字节构造成可发送的 payload。 */
    static class_8710 fromBytes(byte[] body) {
        class_8710.class_9155<class_9129, ? extends class_8710> type = PayloadTypeRegistryImpl.PLAY_C2S.get(CHANNEL);
        if (type == null) {
            return null;
        }
        class_9129 buffer = new class_9129(Unpooled.wrappedBuffer(body), registries());
        return type.comp_2244().decode(buffer);
    }

    /** 发送原始字节；通道未就绪返回 false。 */
    static boolean send(byte[] body) {
        try {
            if (!ClientPlayNetworking.canSend(CHANNEL)) {
                return false;
            }
            class_8710 payload = fromBytes(body);
            if (payload == null) {
                return false;
            }
            ClientPlayNetworking.send(payload);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[CTE] Servux 发送失败: " + t);
            return false;
        }
    }

    private static class_5455 registries() {
        class_638 world = McApi.world();
        return world != null ? world.method_30349() : class_5455.field_40585;
    }
}

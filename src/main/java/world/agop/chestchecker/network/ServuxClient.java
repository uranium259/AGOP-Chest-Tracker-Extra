package world.agop.chestchecker.network;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.netty.buffer.Unpooled;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;

import net.minecraft.class_1923;
import net.minecraft.class_2487;
import net.minecraft.class_2499;
import net.minecraft.class_2505;
import net.minecraft.class_2520;
import net.minecraft.class_2540;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import world.agop.chestchecker.mc.McApi;

/**
 * 直连 Servux 协议客户端（0.1 起的唯一数据通道）。
 *
 * <p>0.2.0 明确不做 Litematica 共存：只注册本模组自己的 payload 类型。
 * 与 Litematica 同时安装时的失败原因见 docs/LITEMATICA-INCOMPATIBILITY.md。</p>
 *
 * <p>协议：{@code servux:litematics}，body 第一个 varint 是包类型。</p>
 */
public final class ServuxClient {

    private static final Logger LOGGER = LoggerFactory.getLogger("chest-tracker-extra");

    private static final int PROTOCOL_VERSION = 1;

    private static final int C2S_METADATA_REQUEST = 2;
    private static final int C2S_BULK_ENTITY_REQUEST = 7;

    private static final int S2C_METADATA = 1;
    private static final int S2C_BULK_DATA = 11;

    private static final long METADATA_RETRY_MS = 3_000L;
    private static final int METADATA_MAX_ATTEMPTS = 60;

    /** 最大单次重组大小，避免异常服务端数据把内存打爆。 */
    private static final int MAX_REASSEMBLED = 64 * 1024 * 1024;

    private static final Pattern CHUNK_POS_PATTERN =
            Pattern.compile("\\[\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*\\]");

    /** 某个区块收到方块实体数据时的回调（主线程）。 */
    public interface ChunkDataListener {
        void onChunkData(class_1923 chunkPos, List<class_2487> blockEntities);
    }

    private static volatile ChunkDataListener listener;

    private static volatile boolean available;
    private static volatile String servuxVersion = "";
    private static volatile int metadataAttempts;
    private static volatile long metadataLastAttemptAt;
    private static volatile boolean receiverRegistered;

    /** 已发送、等待回包的区块：chunkKey -> 发送时间。 */
    private static final Map<Long, Long> PENDING = Collections.synchronizedMap(new HashMap<>());

    /** 服务端通过聊天报错（权限/区块未加载）的区块，由扫描会话取走。 */
    private static final Set<Long> FAILED_CHUNK_KEYS = Collections.synchronizedSet(new HashSet<>());

    /** 分片重组状态（主线程访问）。 */
    private static int expectedSize = -1;
    private static ByteArrayOutputStream splitBuffer;

    private static boolean initialized;

    private ServuxClient() {
    }

    public static void init() {
        if (initialized) {
            return;
        }
        initialized = true;

        try {
            PayloadTypeRegistry.playS2C().register(ServuxPayload.ID, ServuxPayload.CODEC);
            PayloadTypeRegistry.playC2S().register(ServuxPayload.ID, ServuxPayload.CODEC);
        } catch (Throwable t) {
            LOGGER.error("[CTE] 注册 Servux payload 类型失败", t);
        }
        ensureReceiver();

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            resetState();
            available = false;
            servuxVersion = "";
            metadataAttempts = 0;
            metadataLastAttemptAt = 0L;
            ensureReceiver();
            sendMetadata();
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            receiverRegistered = false;
            resetState();
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (!McApi.inWorld()) {
                return;
            }
            if (!receiverRegistered) {
                ensureReceiver();
            }
            if (available || metadataAttempts >= METADATA_MAX_ATTEMPTS) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - metadataLastAttemptAt >= METADATA_RETRY_MS) {
                sendMetadata();
            }
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay && message != null) {
                handleServuxChat(message.getString());
            }
        });

        LOGGER.info("[CTE] ServuxClient 已初始化：channel=servux:litematics（直连，自有 payload 类型）");
    }

    private static void ensureReceiver() {
        try {
            if (receiverRegistered()) {
                receiverRegistered = true;
                return;
            }
            receiverRegistered = ClientPlayNetworking.registerGlobalReceiver(ServuxPayload.ID,
                    (payload, context) -> {
                        try {
                            handlePayload(payload.data());
                        } catch (Throwable t) {
                            LOGGER.error("[CTE] Servux payload 处理异常", t);
                        }
                    });
        } catch (Throwable t) {
            // 标题界面/未进服时可能不允许注册，下一次 tick 或进服后再试。
            // 注意：重复注册会抛异常，但全局 receiver 仍存在，不能据此把状态判死。
            receiverRegistered = receiverRegistered();
            LOGGER.debug("[CTE] 暂时无法注册 Servux receiver: {}", t.toString());
        }
    }

    public static void setListener(ChunkDataListener newListener) {
        listener = newListener;
    }

    public static boolean isAvailable() {
        return available && receiverRegistered();
    }

    public static String servuxVersion() {
        return servuxVersion == null ? "" : servuxVersion;
    }

    public static boolean receiverRegistered() {
        try {
            return ClientPlayNetworking.getGlobalReceivers().contains(ServuxPayload.ID.comp_2242());
        } catch (Throwable t) {
            return receiverRegistered;
        }
    }

    public static int metadataAttempts() {
        return metadataAttempts;
    }

    public static int pendingRequestCount() {
        return PENDING.size();
    }

    /** 主动重新握手（连接后/扫描时调用）。 */
    public static void handshakeNow() {
        if (!McApi.inWorld()) {
            return;
        }
        metadataAttempts = 0;
        metadataLastAttemptAt = 0L;
        sendMetadata();
    }

    /** 请求某区块的方块实体 NBT；成功排队返回 true。 */
    public static boolean requestChunkData(class_1923 chunkPos, int minY, int maxY) {
        if (chunkPos == null) {
            return false;
        }
        try {
            class_2487 request = new class_2487();
            request.method_10582("Task", "BulkEntityRequest");
            request.method_10569("minY", minY);
            request.method_10569("maxY", maxY);

            class_2540 buffer = ServuxPayload.newBuffer();
            buffer.method_10804(C2S_BULK_ENTITY_REQUEST);
            buffer.writeLong(chunkPos.method_8324());
            buffer.method_10794(request);
            if (!send(ServuxPayload.of(buffer))) {
                return false;
            }
            PENDING.put(chunkKey(chunkPos.field_9181, chunkPos.field_9180), System.currentTimeMillis());
            return true;
        } catch (Throwable t) {
            LOGGER.error("[CTE] 发送区块请求失败: " + chunkPos, t);
            return false;
        }
    }

    private static void sendMetadata() {
        metadataLastAttemptAt = System.currentTimeMillis();
        metadataAttempts++;
        try {
            class_2487 nbt = new class_2487();
            nbt.method_10582("version", "agop-chest-tracker-extra/0.2.0");
            nbt.method_10582("name", "AGOP-Chest-Tracker-Extra");
            class_2540 buffer = ServuxPayload.newBuffer();
            buffer.method_10804(C2S_METADATA_REQUEST);
            buffer.method_10794(nbt);
            boolean sent = send(ServuxPayload.of(buffer));
            LOGGER.info("[CTE] Servux 元数据请求（第 {} 次，{}）", metadataAttempts,
                    sent ? "已发送" : "通道未就绪");
        } catch (Throwable t) {
            LOGGER.error("[CTE] 发送 Servux 元数据请求失败", t);
        }
    }

    private static boolean send(ServuxPayload payload) {
        try {
            if (!ClientPlayNetworking.canSend(ServuxPayload.ID)) {
                return false;
            }
            ClientPlayNetworking.send(payload);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[CTE] Servux 发送失败: " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 收包
    // ------------------------------------------------------------------

    private static void handlePayload(byte[] body) {
        if (body == null || body.length == 0) {
            return;
        }
        class_2540 buffer = new class_2540(Unpooled.wrappedBuffer(body));
        int type = buffer.method_10816();
        if (type == S2C_METADATA) {
            handleMetadataNbt(buffer.method_10798());
            return;
        }
        if (type == S2C_BULK_DATA) {
            if (buffer.readableBytes() <= 0) {
                return;
            }
            // 注意：S2C 11 的 payload body = 分片字节；第一片开头是 varint 总长度。
            // transactionId 在重组后的数据开头（parseAndDispatch 里读取），这里不能先读一个 varint。
            byte[] fragment = new byte[buffer.readableBytes()];
            buffer.readBytes(fragment);
            onFragment(fragment);
        }
    }

    private static void handleMetadataNbt(class_2487 nbt) {
        if (nbt == null) {
            return;
        }
        int version = nbt.method_10550("version");
        String versionString = nbt.method_10558("servux");
        if (version >= PROTOCOL_VERSION) {
            servuxVersion = versionString == null ? "" : versionString;
            available = true;
            LOGGER.info("[CTE] Servux 握手成功：protocolVersion={}，服务端={}", version, servuxVersion);
        } else {
            LOGGER.warn("[CTE] Servux 协议版本不兼容：{}（需要 {}）", version, PROTOCOL_VERSION);
        }
    }

    /** Servux 分片：第一片开头是 varint 总长度，之后是数据；收满后解析。 */
    private static void onFragment(byte[] fragment) {
        if (expectedSize < 0) {
            class_2540 head = new class_2540(Unpooled.wrappedBuffer(fragment));
            int total = head.method_10816();
            if (total < 0 || total > MAX_REASSEMBLED) {
                LOGGER.warn("[CTE] Servux 分片总长度异常: {}", total);
                resetSplit();
                return;
            }
            expectedSize = total;
            splitBuffer = new ByteArrayOutputStream(Math.min(total, 1 << 20));
            int rest = head.readableBytes();
            if (rest > 0) {
                byte[] bytes = new byte[rest];
                head.readBytes(bytes);
                splitBuffer.write(bytes, 0, bytes.length);
            }
        } else {
            if (splitBuffer == null) {
                splitBuffer = new ByteArrayOutputStream();
            }
            splitBuffer.write(fragment, 0, fragment.length);
        }

        if (splitBuffer != null && splitBuffer.size() >= expectedSize) {
            byte[] assembled = splitBuffer.toByteArray();
            resetSplit();
            parseAndDispatch(assembled);
        }
    }

    private static void resetSplit() {
        expectedSize = -1;
        splitBuffer = null;
    }

    private static void parseAndDispatch(byte[] assembled) {
        try {
            class_2540 buffer = new class_2540(Unpooled.wrappedBuffer(assembled));
            buffer.method_10816(); // transactionId
            class_2520 element = buffer.method_30616(class_2505.method_53898());
            if (!(element instanceof class_2487 nbt)) {
                return;
            }
            if (!"BulkEntityReply".equals(nbt.method_10558("Task"))) {
                return;
            }
            int chunkX = nbt.method_10550("chunkX");
            int chunkZ = nbt.method_10550("chunkZ");
            class_2499 tileEntities = nbt.method_10554("TileEntities", 10);
            List<class_2487> blockEntities = new ArrayList<>(tileEntities.size());
            for (int i = 0; i < tileEntities.size(); i++) {
                class_2487 entry = tileEntities.method_10602(i);
                if (entry != null) {
                    blockEntities.add(entry);
                }
            }

            long key = chunkKey(chunkX, chunkZ);
            Long sentAt = PENDING.remove(key);
            if (sentAt == null) {
                return;
            }
            class_1923 chunkPos = new class_1923(chunkX, chunkZ);
            LOGGER.info("[CTE] 收到区块 ({}, {}) 的方块实体数据：{} 个（耗时 {} ms）",
                    chunkX, chunkZ, blockEntities.size(), System.currentTimeMillis() - sentAt);
            ChunkDataListener current = listener;
            if (current != null) {
                current.onChunkData(chunkPos, blockEntities);
            }
        } catch (Throwable t) {
            LOGGER.error("[CTE] 解析 Servux bulk 回复失败", t);
        }
    }

    private static void resetState() {
        available = false;
        servuxVersion = "";
        metadataAttempts = 0;
        metadataLastAttemptAt = 0L;
        PENDING.clear();
        FAILED_CHUNK_KEYS.clear();
        resetSplit();
    }

    /** 取走服务端聊天报错标记的失败区块（扫描会话调用）。 */
    public static Set<Long> drainFailedChunkKeys() {
        synchronized (FAILED_CHUNK_KEYS) {
            if (FAILED_CHUNK_KEYS.isEmpty()) {
                return Collections.emptySet();
            }
            Set<Long> copy = new HashSet<>(FAILED_CHUNK_KEYS);
            FAILED_CHUNK_KEYS.clear();
            return copy;
        }
    }

    private static void handleServuxChat(String text) {
        if (text == null || text.isEmpty() || !text.contains("Servux")) {
            return;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        boolean permissionDenied = lower.contains("permission") || lower.contains("denied")
                || lower.contains("insufficient") || lower.contains("not allowed")
                || text.contains("权限") || text.contains("无权");
        if (permissionDenied) {
            available = false;
            PENDING.clear();
            LOGGER.warn("[CTE] Servux 拒绝访问（权限不足）：{}", text);
            return;
        }
        boolean chunkError = lower.contains("chunk") || lower.contains("not loaded")
                || lower.contains("error loading") || text.contains("区块") || text.contains("加载");
        if (!chunkError) {
            return;
        }
        Matcher matcher = CHUNK_POS_PATTERN.matcher(text);
        while (matcher.find()) {
            try {
                int x = Integer.parseInt(matcher.group(1));
                int z = Integer.parseInt(matcher.group(2));
                long key = chunkKey(x, z);
                if (PENDING.remove(key) != null) {
                    FAILED_CHUNK_KEYS.add(key);
                }
            } catch (NumberFormatException ignored) {
                // 忽略
            }
        }
    }

    static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkZ << 32) | (chunkX & 0xFFFFFFFFL);
    }
}

package world.agop.chestchecker.scan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;

import net.minecraft.class_1799;
import net.minecraft.class_1923;
import net.minecraft.class_2248;
import net.minecraft.class_2281;
import net.minecraft.class_2338;
import net.minecraft.class_2350;
import net.minecraft.class_2487;
import net.minecraft.class_2680;
import net.minecraft.class_2745;
import net.minecraft.class_2818;
import net.minecraft.class_638;
import net.minecraft.class_2960;

import red.jackf.chesttracker.api.memory.Memory;
import red.jackf.chesttracker.api.memory.MemoryBank;
import red.jackf.chesttracker.api.memory.MemoryBankAccess;
import red.jackf.chesttracker.api.memory.MemoryKey;

import world.agop.chestchecker.ChestTrackerExtraMod;
import world.agop.chestchecker.ModConfig;
import world.agop.chestchecker.chesttracker.ChestTrackerBridge;
import world.agop.chestchecker.mc.McApi;
import world.agop.chestchecker.nbt.ContainerNbt;
import world.agop.chestchecker.network.ServuxClient;

/**
 * 直连 Servux 扫描 → ChestTracker Memory 写入。
 *
 * <p>0.1.1 起：</p>
 * <ul>
 *   <li>扫描结束后解析出的容器先汇总，再统一写入；</li>
 *   <li>双箱/陷阱箱按方块状态 left/right + facing 配对，合并成一条 Memory（otherPositions）；</li>
 *   <li>对“本次干净回包、半径内、客户端已加载”的区块做失效清理：
 *       若坐标方块已不是该 Memory 记录的容器，则 removeMemory（治幽灵高亮/重复计数）；</li>
 *   <li>进服/换维度、MemoryBank 加载完成后自动扫描一次。</li>
 * </ul>
 */
public final class ScanManager {

    public static final ScanManager INSTANCE = new ScanManager();

    private static final int MIN_Y = -64;
    private static final int MAX_Y = 320;
    private static final int SERVUX_WAIT_TICKS = 100;
    private static final int AUTO_SCAN_DELAY_TICKS = 40;

    private ModConfig config;
    private Session session;
    private int pendingServuxTicks;

    private boolean autoScanArmed;
    private String autoScanDimension = "";
    private int autoScanTicks;

    private volatile String lastResult = "尚未扫描";

    private ScanManager() {
    }

    public void init() {
        this.config = ModConfig.load();
        try {
            ServuxClient.init();
            ServuxClient.setListener((chunkPos, blockEntities) -> {
                Session current = session;
                if (current != null) {
                    current.onChunkData(chunkPos, blockEntities);
                }
            });
        } catch (Throwable t) {
            McApi.logError("初始化 Servux 直连客户端失败", t);
        }
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            autoScanArmed = config != null && config.autoScan;
            autoScanDimension = "";
            autoScanTicks = 0;
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            autoScanArmed = false;
            autoScanTicks = 0;
            autoScanDimension = "";
        });
        McApi.logInfo("[CTE] 扫描管理器已初始化（直连 Servux → ChestTracker，双箱合并 + 失效清理）");
    }

    public ModConfig config() {
        return config;
    }

    public boolean isScanning() {
        return session != null;
    }

    public String lastResult() {
        return lastResult;
    }

    public void tick() {
        Session current = session;
        if (current != null) {
            current.tick();
            return;
        }
        if (pendingServuxTicks > 0) {
            pendingServuxTicks--;
            if (ServuxClient.isAvailable()) {
                pendingServuxTicks = 0;
                beginScan();
            } else if (pendingServuxTicks <= 0) {
                pendingServuxTicks = 0;
                McApi.chat("§c[CTE] Servux 直连握手超时：服务器未启用 Servux 或权限不足。");
            }
            return;
        }
        maybeAutoScan();
    }

    private void maybeAutoScan() {
        if (config == null || !config.autoScan || !autoScanArmed) {
            return;
        }
        if (!McApi.inWorld()) {
            autoScanTicks = 0;
            return;
        }
        if (!ServuxClient.isAvailable()) {
            autoScanTicks = 0;
            return;
        }
        if (!ChestTrackerBridge.ensureBank()) {
            autoScanTicks = 0;
            return;
        }
        String dimension = McApi.dimensionId();
        if (dimension == null || dimension.equals(autoScanDimension)) {
            autoScanTicks = 0;
            return;
        }
        autoScanTicks++;
        if (autoScanTicks >= AUTO_SCAN_DELAY_TICKS) {
            autoScanTicks = 0;
            autoScanDimension = dimension;
            McApi.logInfo("[CTE] 自动扫描：" + dimension);
            beginScan();
        }
    }

    public void triggerScan() {
        if (session != null) {
            McApi.chat("§e[CTE] 正在扫描中（" + session.progressText() + "）…");
            return;
        }
        if (pendingServuxTicks > 0) {
            McApi.chat("§e[CTE] 正在等待 Servux 握手…（" + (pendingServuxTicks / 20 + 1) + " 秒内）");
            return;
        }
        if (!McApi.inWorld()) {
            McApi.chat("§c[CTE] 请先进入世界。");
            return;
        }
        if (!ChestTrackerBridge.ensureBank()) {
            McApi.chat("§e[CTE] ChestTracker 记忆库尚未加载：请先打开一次 ChestTracker 界面（默认快捷键），再扫描。");
            return;
        }
        if (!ServuxClient.isAvailable()) {
            ServuxClient.handshakeNow();
            pendingServuxTicks = SERVUX_WAIT_TICKS;
            McApi.chat("§e[CTE] 正在建立 Servux 直连握手…（最多 5 秒）");
            return;
        }
        beginScan();
    }

    private void beginScan() {
        if (config == null) {
            return;
        }
        int radius = config.clampedRadius();
        int timeoutTicks = Math.max(3, config.timeoutSeconds) * 20;
        session = new Session(radius, timeoutTicks);
        autoScanDimension = McApi.dimensionId();
        session.start();
        McApi.logInfo("[CTE] 开始扫描: radius=" + radius + ", chunks=" + session.chunks.size()
                + ", direct=true");
    }

    public void debug() {
        McApi.chat("§6[CTE] 调试信息（" + ChestTrackerExtraMod.VERSION + "）");
        McApi.chat(" §7服务器: §f" + McApi.serverKey() + " §7维度: §f" + McApi.dimensionId());
        class_2338 pos = McApi.playerBlockPos();
        if (pos != null) {
            McApi.chat(" §7坐标: §f" + McApi.blockX(pos) + " " + McApi.blockY(pos) + " " + McApi.blockZ(pos));
        }
        McApi.chat(" §7架构: §f直连 Servux → ChestTracker（无投影依赖）");
        McApi.chat(" §7ChestTracker 记忆库: §f" + (ChestTrackerBridge.hasLoadedBank() ? "已加载" : "未加载"));
        McApi.chat(" §7直连 Servux: §f" + ServuxClient.isAvailable()
                + " §7receiver=§f" + ServuxClient.receiverRegistered()
                + " §7Litematica下游=§f" + world.agop.chestchecker.network.ServuxChannel.hasDownstream()
                + " §7握手尝试=§f" + ServuxClient.metadataAttempts()
                + " §7待回包=§f" + ServuxClient.pendingRequestCount()
                + " §7服务端版本=§f" + ServuxClient.servuxVersion());
        if (config != null) {
            McApi.chat(" §7配置: 半径 §f" + config.clampedRadius() + " §7超时 §f" + config.timeoutSeconds
                    + "s §7自动扫描 §f" + config.autoScan);
        }
        McApi.chat(" §7扫描状态: §f" + (session == null ? "空闲" : session.progressText()));
        McApi.chat(" §7最近结果: §f" + lastResult);
    }

    // ------------------------------------------------------------------ 会话

    private record ParsedContainer(class_2338 pos, String blockId, class_2248 block,
                                   List<class_1799> items,
                                   String chestType, class_2350 facing) {
    }

    private record Group(class_2338 base, List<class_1799> items, class_2248 block,
                         List<class_2338> others) {
    }

    private final class Session {
        private final int radius;
        private final int timeoutTicks;
        private final double centerX;
        private final double centerY;
        private final double centerZ;
        private final List<class_1923> chunks = new ArrayList<>();
        private final Set<class_1923> finished = new HashSet<>();
        private final Set<class_1923> cleanChunks = new HashSet<>();
        private final Set<class_1923> requestFailed = new HashSet<>();
        private final Map<Long, Long> sentAt = new HashMap<>();
        private final Map<Long, ParsedContainer> parsed = new LinkedHashMap<>();

        private int containers;
        private int emptyContainers;
        private int written;
        private int writeFailed;
        private int noData;
        private int blockEntities;
        private int paired;
        private int partialChests;
        private int removedStale;
        private long maxTickNanos;
        private long finishNanos;
        private long writeNanos;
        private long cleanNanos;
        private boolean performanceLogged;
        private final long startedAt = System.currentTimeMillis();

        private Session(int radius, int timeoutTicks) {
            this.radius = radius;
            this.timeoutTicks = timeoutTicks;
            class_2338 center = McApi.playerBlockPos();
            this.centerX = McApi.blockX(center) + 0.5;
            this.centerY = McApi.blockY(center) + 0.5;
            this.centerZ = McApi.blockZ(center) + 0.5;
        }

        private String progressText() {
            return finished.size() + "/" + chunks.size() + " 区块";
        }

        private void start() {
            int minChunkX = (int) Math.floor((centerX - radius) / 16.0);
            int maxChunkX = (int) Math.floor((centerX + radius) / 16.0);
            int minChunkZ = (int) Math.floor((centerZ - radius) / 16.0);
            int maxChunkZ = (int) Math.floor((centerZ + radius) / 16.0);
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                    class_1923 chunk = McApi.chunkPos(cx, cz);
                    chunks.add(chunk);
                    if (ServuxClient.requestChunkData(chunk, MIN_Y, MAX_Y)) {
                        sentAt.put(chunkKey(cx, cz), System.currentTimeMillis());
                    } else {
                        requestFailed.add(chunk);
                    }
                }
            }
            if (chunks.isEmpty()) {
                abort("附近没有区块。");
                return;
            }
            McApi.chat("§a[CTE] 开始扫描 §e" + chunks.size() + "§a 个区块（半径 §e" + radius
                    + "§a 格，直连 Servux）…");
        }

        private void tick() {
            long tickStarted = System.nanoTime();
            if (!McApi.inWorld()) {
                abort("已离开世界，本次扫描取消");
                return;
            }
            long now = System.currentTimeMillis();
            long timeoutMs = Math.max(3000L, (long) timeoutTicks * 50L);

            Set<Long> failed = ServuxClient.drainFailedChunkKeys();
            for (class_1923 chunk : chunks) {
                if (finished.contains(chunk)) {
                    continue;
                }
                long key = chunkKey(McApi.chunkX(chunk), McApi.chunkZ(chunk));
                if (requestFailed.contains(chunk) || failed.contains(key)) {
                    finished.add(chunk);
                    noData++;
                    sentAt.remove(key);
                    continue;
                }
                Long at = sentAt.get(key);
                if (at == null) {
                    finished.add(chunk);
                    noData++;
                } else if (now - at > timeoutMs) {
                    finished.add(chunk);
                    noData++;
                }
            }
            if (finished.size() >= chunks.size()) {
                finish();
            }
            long spent = System.nanoTime() - tickStarted;
            if (spent > maxTickNanos) {
                maxTickNanos = spent;
            }
            if (finishNanos > 0L && !performanceLogged) {
                performanceLogged = true;
                McApi.logInfo("[CTE] 性能: maxTick=" + (maxTickNanos / 1_000_000.0) + "ms（含 finish）");
            }
        }

        private void onChunkData(class_1923 chunk, List<class_2487> tileEntities) {
            if (finished.contains(chunk)) {
                return;
            }
            finished.add(chunk);
            cleanChunks.add(chunk);
            sentAt.remove(chunkKey(McApi.chunkX(chunk), McApi.chunkZ(chunk)));
            if (tileEntities == null || tileEntities.isEmpty()) {
                noData++;
                return;
            }
            for (class_2487 nbt : tileEntities) {
                blockEntities++;
                if (nbt == null || !ContainerNbt.isContainerNbt(nbt)) {
                    continue;
                }
                int x = McApi.nbtInt(nbt, "x");
                int y = McApi.nbtInt(nbt, "y");
                int z = McApi.nbtInt(nbt, "z");
                class_2338 pos = new class_2338(x, y, z);
                double dx = x + 0.5 - centerX;
                double dy = y + 0.5 - centerY;
                double dz = z + 0.5 - centerZ;
                if (dx * dx + dy * dy + dz * dz > (double) radius * radius) {
                    continue;
                }
                String blockId = McApi.nbtString(nbt, "id");
                List<class_1799> stacks = ContainerNbt.readItemStacks(nbt, McApi.world().method_30349());
                containers++;
                if (stacks.isEmpty()) {
                    emptyContainers++;
                }
                String ctype = chestTypeOf(pos);
                class_2350 cfacing = facingOf(pos);
                McApi.logInfo("容器 @" + pos + " id=" + blockId + " type=" + ctype + " facing=" + cfacing);
                parsed.put(pos.method_10063(), new ParsedContainer(pos, blockId,
                        ChestTrackerBridge.blockOf(blockId), stacks, ctype, cfacing));
            }
        }

        private void finish() {
            long finishStarted = System.nanoTime();
            long writeStarted = System.nanoTime();
            List<Group> groups = groupDoubleChests();
            writeGroups(groups);
            writeNanos = System.nanoTime() - writeStarted;
            long cleanStarted = System.nanoTime();
            removedStale = cleanStaleMemories(groups);
            cleanNanos = System.nanoTime() - cleanStarted;
            long saveStarted = System.currentTimeMillis();
            boolean saved = ChestTrackerBridge.save();
            long saveMs = System.currentTimeMillis() - saveStarted;
            finishNanos = System.nanoTime() - finishStarted;
            if (saveMs > 50L) {
                McApi.logInfo("[CTE] 记忆库保存耗时 " + saveMs + "ms（超过 50ms，后续可优化为异步/批量）");
            }
            McApi.logInfo("[CTE] 性能: finish=" + (finishNanos / 1_000_000.0) + "ms, write="
                    + (writeNanos / 1_000_000.0) + "ms, clean=" + (cleanNanos / 1_000_000.0)
                    + "ms, save=" + saveMs + "ms");
            long elapsed = System.currentTimeMillis() - startedAt;
            session = null;
            lastResult = "容器 " + containers + "（空 " + emptyContainers + "，双箱合并 " + paired
                    + (partialChests > 0 ? "，半箱缺失 " + partialChests : "")
                    + "），写入 " + written + "，失败 " + writeFailed + "，清理 " + removedStale
                    + "，无数据区块 " + noData + "，方块实体 " + blockEntities
                    + "，保存 " + (saved ? "成功" : "失败") + "（" + saveMs + "ms）"
                    + "，用时 " + (elapsed / 1000.0) + "s";
            McApi.chat("§a[CTE] 扫描完成：§f" + containers + "§a 个容器（空 §f" + emptyContainers
                    + "§a，双箱合并 §f" + paired
                    + (partialChests > 0 ? "§a，半箱缺失 §c" + partialChests : "")
                    + "§a），写入 §f" + written + "§a 条"
                    + (writeFailed > 0 ? "§c（失败 " + writeFailed + "）" : "")
                    + (removedStale > 0 ? "，清理失效 §f" + removedStale + "§a 条" : "")
                    + "，保存 " + (saved ? "§a成功" : "§c失败")
                    + "，用时 §f" + (elapsed / 1000.0) + "§a 秒。");
            McApi.logInfo("[CTE] 扫描完成: " + lastResult);
        }

        private List<Group> groupDoubleChests() {
            List<Group> groups = new ArrayList<>();
            Set<Long> used = new HashSet<>();
            for (ParsedContainer container : parsed.values()) {
                if (used.contains(container.pos().method_10063())) {
                    continue;
                }
                ParsedContainer other = findPair(container);
                if (other != null) {
                    used.add(container.pos().method_10063());
                    used.add(other.pos().method_10063());
                    class_2338 base = container.pos().method_10063() <= other.pos().method_10063()
                            ? container.pos() : other.pos();
                    class_2338 partner = base.equals(container.pos()) ? other.pos() : container.pos();
                    ParsedContainer first = base.equals(container.pos()) ? container : other;
                    ParsedContainer second = base.equals(container.pos()) ? other : container;
                    List<class_1799> items = new ArrayList<>(first.items());
                    items.addAll(second.items());
                    groups.add(new Group(base, items, first.block(), List.of(partner)));
                    paired++;
                } else {
                    used.add(container.pos().method_10063());
                    if (isHalfChest(container)) {
                        // 双箱只解析到一半时，绝不能把半箱当成完整容器写入：
                        // 否则数量会少一半，且搜索/高亮会给出错误结果。
                        partialChests++;
                        McApi.logInfo("[CTE] 半箱配对缺失，跳过写入 @" + container.pos()
                                + " type=" + container.chestType());
                        continue;
                    }
                    groups.add(new Group(container.pos(), container.items(), container.block(), List.of()));
                }
            }
            return groups;
        }

        /** 只按方块状态配对：同方块、同 facing、left/right 互补、相邻轴正确。 */
        private boolean isHalfChest(ParsedContainer container) {
            return "left".equals(container.chestType()) || "right".equals(container.chestType());
        }

        private ParsedContainer findPair(ParsedContainer container) {
            if (container.chestType() == null || container.facing() == null) {
                return null;
            }
            boolean left = "left".equals(container.chestType());
            boolean right = "right".equals(container.chestType());
            if (!left && !right) {
                return null;
            }
            // facing 是"箱子正面"；双箱的两半沿与 facing 垂直的轴排列：
            // facing 轴为 Z（north/south）→ 两半在 X 方向；facing 轴为 X（east/west）→ Z 方向。
            String axis = container.facing().method_10166().method_10174();
            int[][] offsets = "z".equalsIgnoreCase(axis)
                    ? new int[][]{{1, 0}, {-1, 0}}
                    : new int[][]{{0, 1}, {0, -1}};
            for (int[] offset : offsets) {
                class_2338 candidate = new class_2338(
                        container.pos().method_10263() + offset[0],
                        container.pos().method_10264(),
                        container.pos().method_10260() + offset[1]);
                ParsedContainer other = parsed.get(candidate.method_10063());
                if (other == null || other.chestType() == null || other.facing() == null) {
                    continue;
                }
                boolean otherLeft = "left".equals(other.chestType());
                boolean otherRight = "right".equals(other.chestType());
                if (container.block() == other.block()
                        && container.facing() == other.facing()
                        && ((left && otherRight) || (right && otherLeft))) {
                    return other;
                }
            }
            return null;
        }

        private void writeGroups(List<Group> groups) {
            String dimension = McApi.dimensionId();
            for (Group group : groups) {
                // 先清掉连接位置的旧 Memory，避免双箱换主位置后残留
                for (class_2338 other : group.others()) {
                    ChestTrackerBridge.remove(dimension, other.method_10263(), other.method_10264(), other.method_10260());
                }
                boolean ok = ChestTrackerBridge.write(dimension,
                        group.base().method_10263(), group.base().method_10264(), group.base().method_10260(),
                        group.block(), group.items(), group.others());
                if (ok) {
                    written++;
                } else {
                    writeFailed++;
                }
            }
        }

        /**
         * Q7 A：只对干净回包、半径内、客户端已加载的区块做失效清理。
         * 通过客户端方块状态确认“该坐标已不是 Memory 记录的容器”才删。
         */
        private int cleanStaleMemories(List<Group> groups) {
            String dimension = McApi.dimensionId();
            class_638 world = McApi.world();
            if (world == null) {
                return 0;
            }
            MemoryBankAccess access = MemoryBankAccess.INSTANCE;
            Optional<MemoryBank> bankOpt = access.getLoaded();
            if (bankOpt.isEmpty()) {
                return 0;
            }
            class_2960 dimensionKey;
            try {
                dimensionKey = class_2960.method_60654(dimension);
            } catch (Throwable t) {
                return 0;
            }
            MemoryBank bank = bankOpt.get();
            Optional<MemoryKey> keyOpt = bank.getKey(dimensionKey);
            if (keyOpt.isEmpty()) {
                return 0;
            }
            Map<class_2338, Memory> memories = keyOpt.get().getMemories();
            List<class_2338> stale = new ArrayList<>();
            for (Map.Entry<class_2338, Memory> entry : memories.entrySet()) {
                class_2338 pos = entry.getKey();
                if (parsed.containsKey(pos.method_10063())) {
                    continue;
                }
                if (!insideRadius(pos)) {
                    continue;
                }
                class_1923 chunk = McApi.chunkPosOf(pos);
                if (!cleanChunks.contains(chunk)) {
                    continue;
                }
                class_2818 clientChunk = world.method_8497(chunk.field_9181, chunk.field_9180);
                if (clientChunk == null || clientChunk.method_12223()) {
                    continue;
                }
                class_2680 state = world.method_8320(pos);
                class_2248 expected = entry.getValue().container().orElse(null);
                if (expected == null) {
                    continue;
                }
                if (state.method_26204() != expected) {
                    stale.add(pos);
                }
            }
            for (class_2338 pos : stale) {
                ChestTrackerBridge.remove(dimension, pos.method_10263(), pos.method_10264(), pos.method_10260());
            }
            return stale.size();
        }

        private boolean insideRadius(class_2338 pos) {
            double dx = pos.method_10263() + 0.5 - centerX;
            double dy = pos.method_10264() + 0.5 - centerY;
            double dz = pos.method_10260() + 0.5 - centerZ;
            return dx * dx + dy * dy + dz * dz <= (double) radius * radius;
        }

        private void abort(String reason) {
            session = null;
            McApi.chat("§e[CTE] " + reason);
        }
    }

    // ------------------------------------------------------------------ 方块状态辅助

    private static String chestTypeOf(class_2338 pos) {
        class_2680 state = McApi.world() == null ? null : McApi.world().method_8320(pos);
        if (state == null || !(state.method_26204() instanceof class_2281)) {
            return null;
        }
        try {
            class_2745 type = state.method_11654(class_2281.field_10770);
            return type.method_15434();
        } catch (Throwable t) {
            return null;
        }
    }

    private static class_2350 facingOf(class_2338 pos) {
        class_2680 state = McApi.world() == null ? null : McApi.world().method_8320(pos);
        if (state == null || !(state.method_26204() instanceof class_2281)) {
            return null;
        }
        try {
            return state.method_11654(class_2281.field_10768);
        } catch (Throwable t) {
            return null;
        }
    }

    private static long chunkKey(int x, int z) {
        return ((long) z << 32) | (x & 0xFFFFFFFFL);
    }
}

package world.agop.chestchecker.scan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.class_1799;
import net.minecraft.class_1923;
import net.minecraft.class_2338;
import net.minecraft.class_2487;
import net.minecraft.class_638;

import world.agop.chestchecker.ContainerIndexMod;
import world.agop.chestchecker.ModConfig;
import world.agop.chestchecker.chesttracker.ChestTrackerBridge;
import world.agop.chestchecker.mc.McApi;
import world.agop.chestchecker.nbt.ContainerNbt;
import world.agop.chestchecker.network.ServuxClient;

/**
 * 直连 Servux 扫描 → ChestTracker Memory 写入。
 *
 * <p>不再维护自研索引/GUI：扫描到的每个容器直接成为 ChestTracker 的一条记忆，
 * 搜索、列表、高亮、潜影盒预览全部由 ChestTracker 提供。</p>
 */
public final class ScanManager {

    public static final ScanManager INSTANCE = new ScanManager();

    private static final int MIN_Y = -64;
    private static final int MAX_Y = 320;
    /** 按 F7 时如果握手还没好，最多等 5 秒。 */
    private static final int SERVUX_WAIT_TICKS = 100;

    private ModConfig config;
    private Session session;
    private int pendingServuxTicks;

    /** 最近一次扫描统计（/fk debug）。 */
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
        McApi.logInfo("[FK] 扫描管理器已初始化（直连 Servux → ChestTracker）");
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
                McApi.chat("§c[FK] Servux 直连握手超时：服务器未启用 Servux 或权限不足。");
            }
        }
    }

    public void triggerScan() {
        if (session != null) {
            McApi.chat("§e[FK] 正在扫描中（" + session.progressText() + "）…");
            return;
        }
        if (pendingServuxTicks > 0) {
            McApi.chat("§e[FK] 正在等待 Servux 握手…（" + (pendingServuxTicks / 20 + 1) + " 秒内）");
            return;
        }
        if (!McApi.inWorld()) {
            McApi.chat("§c[FK] 请先进入世界。");
            return;
        }
        if (!ChestTrackerBridge.hasLoadedBank()) {
            McApi.chat("§e[FK] ChestTracker 记忆库尚未加载：请先打开一次 ChestTracker 界面（默认快捷键），再扫描。");
            // 仍然继续：bank 稍后加载时，用户可以重扫；这里不静默失败。
        }
        if (!ServuxClient.isAvailable()) {
            ServuxClient.handshakeNow();
            pendingServuxTicks = SERVUX_WAIT_TICKS;
            McApi.chat("§e[FK] 正在建立 Servux 直连握手…（最多 5 秒）");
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
        session.start();
        McApi.logInfo("[FK] 开始扫描: radius=" + radius + ", chunks=" + session.chunks.size()
                + ", direct=true");
    }

    public void debug() {
        McApi.chat("§6[FK] 调试信息（" + ContainerIndexMod.VERSION + "）");
        McApi.chat(" §7服务器: §f" + McApi.serverKey() + " §7维度: §f" + McApi.dimensionId());
        class_2338 pos = McApi.playerBlockPos();
        if (pos != null) {
            McApi.chat(" §7坐标: §f" + McApi.blockX(pos) + " " + McApi.blockY(pos) + " " + McApi.blockZ(pos));
        }
        McApi.chat(" §7架构: §f直连 Servux → ChestTracker（无投影依赖）");
        McApi.chat(" §7ChestTracker 记忆库: §f" + (ChestTrackerBridge.hasLoadedBank() ? "已加载" : "未加载"));
        McApi.chat(" §7直连 Servux: §f" + ServuxClient.isAvailable()
                + " §7receiver=§f" + ServuxClient.receiverRegistered()
                + " §7握手尝试=§f" + ServuxClient.metadataAttempts()
                + " §7待回包=§f" + ServuxClient.pendingRequestCount()
                + " §7服务端版本=§f" + ServuxClient.servuxVersion());
        if (config != null) {
            McApi.chat(" §7配置: 半径 §f" + config.clampedRadius() + " §7超时 §f" + config.timeoutSeconds + "s");
        }
        McApi.chat(" §7扫描状态: §f" + (session == null ? "空闲" : session.progressText()));
        McApi.chat(" §7最近结果: §f" + lastResult);
    }

    // ------------------------------------------------------------------ 会话

    private final class Session {
        private final int radius;
        private final int timeoutTicks;
        private final double centerX;
        private final double centerY;
        private final double centerZ;
        private final List<class_1923> chunks = new ArrayList<>();
        private final Set<class_1923> finished = new HashSet<>();
        private final Set<class_1923> requestFailed = new HashSet<>();
        private final Map<Long, Long> sentAt = new HashMap<>();

        private int containers;
        private int emptyContainers;
        private int written;
        private int writeFailed;
        private int noData;
        private int blockEntities;
        private long startedAt = System.currentTimeMillis();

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
            McApi.chat("§a[FK] 开始扫描 §e" + chunks.size() + "§a 个区块（半径 §e" + radius
                    + "§a 格，直连 Servux）…");
        }

        private void tick() {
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
        }

        private void onChunkData(class_1923 chunk, List<class_2487> tileEntities) {
            if (finished.contains(chunk)) {
                return;
            }
            finished.add(chunk);
            sentAt.remove(chunkKey(McApi.chunkX(chunk), McApi.chunkZ(chunk)));
            if (tileEntities == null || tileEntities.isEmpty()) {
                noData++;
                return;
            }
            class_638 world = McApi.world();
            if (world == null) {
                return;
            }
            class_1923 centerChunk = McApi.chunkPosOf(McApi.playerBlockPos());
            for (class_2487 nbt : tileEntities) {
                blockEntities++;
                if (nbt == null || !ContainerNbt.isContainerNbt(nbt)) {
                    continue;
                }
                int x = McApi.nbtInt(nbt, "x");
                int y = McApi.nbtInt(nbt, "y");
                int z = McApi.nbtInt(nbt, "z");
                double dx = x + 0.5 - centerX;
                double dy = y + 0.5 - centerY;
                double dz = z + 0.5 - centerZ;
                if (dx * dx + dy * dy + dz * dz > (double) radius * radius) {
                    continue;
                }
                List<ContainerNbt.SlotItem> slots = ContainerNbt.readSlots(nbt, world.method_30349());
                List<class_1799> stacks = new ArrayList<>(slots.size());
                for (ContainerNbt.SlotItem slot : slots) {
                    stacks.add(slot.stack());
                }
                containers++;
                if (stacks.isEmpty()) {
                    emptyContainers++;
                }
                String blockId = McApi.nbtString(nbt, "id");
                boolean ok = ChestTrackerBridge.write(McApi.dimensionId(), x, y, z,
                        ChestTrackerBridge.blockOf(blockId), stacks);
                if (ok) {
                    written++;
                } else {
                    writeFailed++;
                }
            }
            if (centerChunk != null && chunk.equals(centerChunk)) {
                // 只用于日志区分，不做事
            }
        }

        private void finish() {
            long elapsed = System.currentTimeMillis() - startedAt;
            session = null;
            lastResult = "容器 " + containers + "（空 " + emptyContainers + "），写入 " + written
                    + " 条，写入失败 " + writeFailed + "，无数据区块 " + noData + "，方块实体 " + blockEntities
                    + "，用时 " + (elapsed / 1000.0) + "s";
            McApi.chat("§a[FK] 扫描完成：§f" + containers + "§a 个容器（空 §f" + emptyContainers
                    + "§a），写入 ChestTracker §f" + written + "§a 条"
                    + (writeFailed > 0 ? "§c（失败 " + writeFailed + " 条）" : "")
                    + "，用时 §f" + (elapsed / 1000.0) + "§a 秒。");
            if (writeFailed > 0) {
                McApi.chat(" §7若 ChestTracker 记忆库未加载，请打开一次 ChestTracker 界面后重新扫描。");
            }
            McApi.logInfo("[FK] 扫描完成: " + lastResult);
        }

        private void abort(String reason) {
            session = null;
            McApi.chat("§e[FK] " + reason);
        }
    }

    private static long chunkKey(int x, int z) {
        return ((long) z << 32) | (x & 0xFFFFFFFFL);
    }
}

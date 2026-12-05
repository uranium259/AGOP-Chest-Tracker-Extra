package world.agop.chestchecker;

import net.fabricmc.api.ClientModInitializer;
import net.minecraft.class_304;
import org.lwjgl.glfw.GLFW;

import world.agop.chestchecker.command.CteCommand;
import world.agop.chestchecker.mc.McApi;
import world.agop.chestchecker.scan.ScanManager;

/**
 * AGOP-Chest-Tracker-Extra 客户端入口：直连 Servux 扫描，写入 ChestTracker 记忆库。
 *
 * <p>0.3.0 起与 Litematica 共用 {@code servux:litematics} 通道（见 docs/LITEMATICA-INCOMPATIBILITY.md）。</p>
 */
public final class ChestTrackerExtraMod implements ClientModInitializer {
    /** 模组 id 保持不变，避免升级时丢配置/键位；显示名从 0.2.0 起改为 AGOP-Chest-Tracker-Extra。 */
    public static final String MOD_ID = "fkchestchecker";
    public static final String VERSION = "0.3.1";

    private static class_304 scanKey;

    public static class_304 scanKey() {
        return scanKey;
    }

    @Override
    public void onInitializeClient() {
        try {
            ScanManager.INSTANCE.init();
            scanKey = McApi.registerKeyBinding(
                    "key.fkchestchecker.scan",
                    GLFW.GLFW_KEY_F7,
                    "key.categories.fkchestchecker");
            McApi.onEndClientTick(() -> {
                try {
                    if (scanKey != null && McApi.consumeKeyPress(scanKey)) {
                        ScanManager.INSTANCE.triggerScan();
                    }
                    ScanManager.INSTANCE.tick();
                } catch (Throwable t) {
                    McApi.logError("客户端 tick 异常", t);
                }
            });
            CteCommand.register();
            McApi.logInfo("AGOP-Chest-Tracker-Extra " + VERSION
                    + " 已加载：F7 / /cte scan（直连 Servux → ChestTracker；可与 Litematica 共存）");
        } catch (Throwable t) {
            McApi.logError("AGOP-Chest-Tracker-Extra 初始化失败", t);
        }
    }
}

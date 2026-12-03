package world.agop.chestchecker;

import net.fabricmc.api.ClientModInitializer;
import net.minecraft.class_304;
import org.lwjgl.glfw.GLFW;

import world.agop.chestchecker.command.FkCommand;
import world.agop.chestchecker.mc.McApi;
import world.agop.chestchecker.scan.ScanManager;

/**
 * FK Chest Checker 客户端入口：直连 Servux 扫描 → 写入 ChestTracker 记忆库。
 */
public final class ContainerIndexMod implements ClientModInitializer {
    public static final String MOD_ID = "fkchestchecker";
    public static final String VERSION = "0.1.0";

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
            FkCommand.register();
            McApi.logInfo("FK Chest Checker 0.1.0 已加载：F7 / /fk scan（直连 Servux → ChestTracker）");
        } catch (Throwable t) {
            McApi.logError("FK Chest Checker 初始化失败", t);
        }
    }
}

package world.agop.chestchecker.command;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;

import world.agop.chestchecker.mc.McApi;
import world.agop.chestchecker.scan.ScanManager;

/** 客户端命令 {@code /fk}。 */
public final class FkCommand {

    private FkCommand() {
    }

    public static void register() {
        try {
            McApi.registerClientCommands(dispatcher -> dispatcher.register(
                    ClientCommandManager.literal("fk")
                            .executes(ctx -> help())
                            .then(ClientCommandManager.literal("scan")
                                    .executes(ctx -> run(() -> ScanManager.INSTANCE.triggerScan())))
                            .then(ClientCommandManager.literal("debug")
                                    .executes(ctx -> run(() -> ScanManager.INSTANCE.debug())))
                            .then(ClientCommandManager.literal("save")
                                    .executes(ctx -> run(FkCommand::saveBank)))));
        } catch (Throwable t) {
            McApi.logError("注册 /fk 命令失败", t);
        }
    }

    private static int help() {
        McApi.chat("§6[FK] 命令：");
        McApi.chat(" §e/fk scan §7- 扫描附近容器并写入 ChestTracker（热键 F7）");
        McApi.chat(" §e/fk debug §7- 直连握手/扫描/写入诊断");
        return 1;
    }

    private static void saveBank() {
        try {
            boolean saved = red.jackf.chesttracker.api.memory.MemoryBankAccess.INSTANCE.unload();
            McApi.chat(saved ? "§a[FK] 已保存并卸载 ChestTracker 记忆库。" : "§e[FK] 当前没有加载的 ChestTracker 记忆库。");
        } catch (Throwable t) {
            McApi.chat("§c[FK] 保存失败: " + t);
        }
    }

    private static int run(Runnable action) {
        try {
            action.run();
            return 1;
        } catch (Throwable t) {
            McApi.chat("§c[FK] 命令执行失败: " + t);
            McApi.logError("命令执行失败", t);
            return 0;
        }
    }
}

package world.agop.chestchecker;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 模组配置（JSON）：{@code config/agop-container-index/config.json}。
 *
 * <p>MVP 阶段目前只有扫描半径/超时；范围可调是后续迭代点。</p>
 */
public final class ModConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String DIR_NAME = "agop-container-index";
    private static final String FILE_NAME = "config.json";

    /** 扫描半径（格），默认 32。 */
    public int radius = 32;

    /** 等待单个区块数据返回的超时秒数。 */
    public int timeoutSeconds = 20;

    /** 是否一次批量发出所有区块请求（服务器权限宽松时推荐 true）。 */
    public boolean batch = true;

    public static Path baseDir() {
        return FabricLoader.getInstance().getConfigDir().resolve(DIR_NAME);
    }

    public static ModConfig load() {
        ModConfig config = new ModConfig();
        Path file = baseDir().resolve(FILE_NAME);
        if (Files.isRegularFile(file)) {
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                ModConfig loaded = GSON.fromJson(reader, ModConfig.class);
                if (loaded != null) {
                    config = loaded;
                }
            } catch (Exception e) {
                System.err.println("[agopcontainerindex] 读取配置失败，使用默认值: " + e);
            }
        }
        config.radius = config.clampedRadius();
        config.timeoutSeconds = Math.max(3, Math.min(120, config.timeoutSeconds));
        return config;
    }

    public void save() {
        Path dir = baseDir();
        Path file = dir.resolve(FILE_NAME);
        try {
            Files.createDirectories(dir);
            try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                GSON.toJson(this, writer);
            }
        } catch (IOException e) {
            System.err.println("[agopcontainerindex] 保存配置失败: " + e);
        }
    }

    public int clampedRadius() {
        return Math.max(8, Math.min(128, radius));
    }
}

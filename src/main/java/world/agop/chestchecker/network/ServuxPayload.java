package world.agop.chestchecker.network;

import io.netty.buffer.Unpooled;

import net.minecraft.class_2540;
import net.minecraft.class_2960;
import net.minecraft.class_8710;
import net.minecraft.class_9139;

/**
 * 原始 Servux payload：通道 {@code servux:litematics}，body 是协议自定义字节流。
 *
 * <p>这是本模组自己的 payload 类型（不依赖 Litematica 的 Payload）。</p>
 */
public record ServuxPayload(byte[] data) implements class_8710 {

    public static final class_8710.class_9154<ServuxPayload> ID =
            new class_8710.class_9154<>(class_2960.method_60654("servux:litematics"));

    public static final class_9139<class_2540, ServuxPayload> CODEC =
            class_8710.method_56484(ServuxPayload::encode, ServuxPayload::decode);

    public static ServuxPayload of(byte[] body) {
        return new ServuxPayload(body);
    }

    public static ServuxPayload of(class_2540 buffer) {
        byte[] body = new byte[buffer.readableBytes()];
        buffer.readBytes(body);
        return new ServuxPayload(body);
    }

    private static void encode(ServuxPayload payload, class_2540 buffer) {
        buffer.writeBytes(payload.data);
    }

    private static ServuxPayload decode(class_2540 buffer) {
        return of(buffer);
    }

    @Override
    public class_8710.class_9154<? extends class_8710> method_56479() {
        return ID;
    }

    /** 便于构造空 buffer 的工具。 */
    public static class_2540 newBuffer() {
        return new class_2540(Unpooled.buffer());
    }
}

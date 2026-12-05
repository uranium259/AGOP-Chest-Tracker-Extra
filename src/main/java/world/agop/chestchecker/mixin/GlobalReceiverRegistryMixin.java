package world.agop.chestchecker.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.fabricmc.fabric.impl.networking.GlobalReceiverRegistry;

import net.minecraft.class_2960;

import world.agop.chestchecker.network.ServuxChannel;

/**
 * 只针对客户端 PLAY 阶段的 {@code servux:litematics}：其它模组的注册/注销改为挂上/摘下
 * {@link ServuxChannel} 的下游，避免 Litematica 注销 receiver 时连带删除本模组的 receiver。
 */
@Mixin(value = GlobalReceiverRegistry.class, remap = false)
public abstract class GlobalReceiverRegistryMixin {

    @Inject(method = "registerGlobalReceiver", at = @At("HEAD"), cancellable = true)
    private void cte$onRegister(class_2960 channelName, Object handler, CallbackInfoReturnable<Boolean> cir) {
        Boolean result = ServuxChannel.onRegister(this, channelName, handler);
        if (result != null) {
            cir.setReturnValue(result);
        }
    }

    @Inject(method = "unregisterGlobalReceiver", at = @At("HEAD"), cancellable = true)
    private void cte$onUnregister(class_2960 channelName, CallbackInfoReturnable<Object> cir) {
        Object result = ServuxChannel.onUnregister(this, channelName);
        if (result != ServuxChannel.PASS) {
            cir.setReturnValue(result);
        }
    }
}

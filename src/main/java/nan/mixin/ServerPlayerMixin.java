package nan.mixin;

import nan.NanPlayer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Nan never really die: no death message, no animation, no drops. They just vanish. */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {
    @Inject(method = "die", at = @At("HEAD"), cancellable = true)
    private void nan$vanishInsteadOfDie(DamageSource source, CallbackInfo ci) {
        if ((Object) this instanceof NanPlayer nan) {
            nan.onDeath();
            ci.cancel();
        }
    }
}

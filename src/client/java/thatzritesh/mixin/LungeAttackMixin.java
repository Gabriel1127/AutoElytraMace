package thatzritesh.mixin;

import thatzritesh.feature.Coordinator;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
@Mixin(Minecraft.class)
public class LungeAttackMixin {
    @Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
    private void onStartAttack(CallbackInfoReturnable<Boolean> cir) {
        Minecraft client = (Minecraft)(Object) this;
        if (client.player != null) {
            // Spear Reach Swap takes over the click, so cancel the original (it would be a miss
            // and reset the attack cooldown right before the mace hit).
            if (Coordinator.onAttack(client.player)) {
                cir.setReturnValue(false);
            }
        }
    }
}

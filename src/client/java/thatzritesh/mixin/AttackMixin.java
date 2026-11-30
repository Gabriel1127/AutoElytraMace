package thatzritesh.mixin;

import thatzritesh.feature.Coordinator;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
@Mixin(MultiPlayerGameMode.class)
public class AttackMixin {
    @Inject(method = "attack", at = @At("HEAD"), cancellable = true)
    private void onAttack(Player player, Entity target, CallbackInfo ci) {
        if (player instanceof LocalPlayer clientPlayer) {
            // Spear Reach Swap (when ON) routes every hit through spear -> mace, so cancel the original
            if (Coordinator.interceptHit(clientPlayer, target)) {
                ci.cancel();
                return;
            }
            Coordinator.onHit(clientPlayer, target);
        }
    }
}

package thatzritesh;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.EntityHitResult;
import thatzritesh.mixin.InventoryAccessor;
import thatzritesh.config.ModConfig;
import me.shedaniel.autoconfig.AutoConfig;
import me.shedaniel.autoconfig.serializer.GsonConfigSerializer;

public class BettermaceswapClient implements ClientModInitializer {
    private KeyMapping toggle;
    private Entity target;
    private LocalPlayer owner;
    private boolean held;
    private boolean jumpHeld;
    private int age, phase, wait;
    private void message(Minecraft c, String s) {
        if (c.player != null) c.gui.hud.setOverlayMessage(Component.literal("AutoMace: " + s), false);
    }
    @Override public void onInitializeClient() {
        AutoConfig.register(ModConfig.class, GsonConfigSerializer::new);
        ModConfig cfg = ModConfig.get();
        cfg.autoBreachSwapEnabled = false;
        cfg.autoStunSlamEnabled = false;
        cfg.spearReachSwapEnabled = false;
        cfg.doublePopEnabled = false;
        cfg.lungeSwapEnabled = false;
        cfg.aimAssistEnabled = false;
        cfg.triggerBotEnabled = false;
        cfg.autoChestplateOnTrigger = false;
        toggle = KeyMappingHelper.registerKeyMapping(new KeyMapping("Auto Elytra Mace - Ligar/Desligar",
            InputConstants.Type.KEYBOARD, 345,
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath("bettermaceswap", "automace"))));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }
    private void stop(Minecraft c, String reason) {
        target = null; owner = null;
        if (jumpHeld) c.options.keyJump.setDown(false);
        jumpHeld = false;
        message(c, reason);
    }
    private int find(LocalPlayer p, Item item) {
        for (int i=0;i<36;i++) if (p.getInventory().getItem(i).is(item)) return i;
        return -1;
    }
    private boolean select(Minecraft c, Item item) {
        LocalPlayer p=c.player;
        int i=find(p,item);
        if(i<0) return false;
        if(i>=9) {
            c.gameMode.handleContainerInput(p.inventoryMenu.containerId,i,8,ContainerInput.SWAP,p);
            i=8;
        }
        ((InventoryAccessor)p.getInventory()).setSelectedSlot(i);
        return true;
    }
    private boolean equip(Minecraft c, Item item) {
        LocalPlayer p=c.player;
        if(p.getItemBySlot(EquipmentSlot.CHEST).is(item)) return true;
        int i=find(p,item);
        if(i<0) return false;
        int id=p.inventoryMenu.containerId;
        if(i<9) c.gameMode.handleContainerInput(id,6,i,ContainerInput.SWAP,p);
        else {
            c.gameMode.handleContainerInput(id,i,0,ContainerInput.PICKUP,p);
            c.gameMode.handleContainerInput(id,6,0,ContainerInput.PICKUP,p);
            c.gameMode.handleContainerInput(id,i,0,ContainerInput.PICKUP,p);
        }
        return p.getItemBySlot(EquipmentSlot.CHEST).is(item);
    }
    private void rotate(Minecraft c,float yaw,float pitch) {
        LocalPlayer p=c.player;
        p.setYRot(yaw); p.setXRot(pitch);
        if(c.getConnection()!=null) c.getConnection().send(new ServerboundMovePlayerPacket.Rot(yaw,pitch,p.onGround(),false));
    }
    private void aim(Minecraft c, boolean climb) {
        LocalPlayer p=c.player;
        double x=target.getX()-p.getX(), z=target.getZ()-p.getZ();
        double y=target.getY()+target.getBbHeight()*0.5-p.getEyeY();
        rotate(c,(float)Math.toDegrees(Math.atan2(-x,z)),climb?-65f:(float)-Math.toDegrees(Math.atan2(y,Math.hypot(x,z))));
    }
    private void tick(Minecraft c) {
        boolean down=toggle.isDown();
        boolean press=down&&!held; held=down;
        if(jumpHeld){c.options.keyJump.setDown(false);jumpHeld=false;}
        LocalPlayer p=c.player;
        if(p==null||c.gameMode==null||c.level==null){target=null;owner=null;return;}
        if(press&&target!=null){stop(c,"DESLIGADO");return;}
        if(c.gui.screen()!=null){if(target!=null)stop(c,"Menu aberto");return;}
        if(press){
            if(!(c.hitResult instanceof EntityHitResult hit)||!(hit.getEntity() instanceof Player||hit.getEntity() instanceof Mob)){message(c,"Mire em um jogador ou mob");return;}
            target=hit.getEntity();owner=p;phase=0;age=0;wait=0;message(c,"LIGADO");
        }
        if(target==null)return;
        if(owner!=p||!p.isAlive()||!target.isAlive()||target.isSpectator()||p.distanceToSqr(target)>3600||p.containerMenu!=p.inventoryMenu||p.getHealth()<=6){stop(c,"Cancelado: alvo, vida ou inventario");return;}
        if(++age>240){stop(c,"Tempo limite do combo");return;}
        if(wait>0){wait--;return;}
        if(find(p,Items.MACE)<0){stop(c,"Sem clava");return;}
        switch(phase){
            case 0 -> {
                if(!equip(c,Items.ELYTRA)){stop(c,"Sem elytra");return;}
                if(p.isFallFlying()){phase=2;return;}
                if(p.onGround()){
                    if(!select(c,Items.WIND_CHARGE)){stop(c,"Sem carga de vento");return;}
                    rotate(c,p.getYRot(),90);p.jumpFromGround();
                    c.gameMode.useItem(p,InteractionHand.MAIN_HAND);wait=4;
                }
                phase=1;
            }
            case 1 -> {
                if(p.isFallFlying()){phase=2;return;}
                if(p.onGround()){phase=0;wait=5;return;}
                c.options.keyJump.setDown(true);jumpHeld=true;wait=2;
            }
            case 2 -> {
                aim(c,true);
                if(!select(c,Items.FIREWORK_ROCKET)){stop(c,"Sem foguetes");return;}
                c.gameMode.useItem(p,InteractionHand.MAIN_HAND);phase=3;wait=8;
            }
            case 3 -> {
                if(p.getY()-target.getY()>=16){phase=4;return;}
                if(p.onGround()){phase=0;return;}
                aim(c,true);
                if(p.getDeltaMovement().y<0.1){phase=2;wait=8;}
            }
            case 4 -> {
                aim(c,false);
                if(p.onGround()){phase=0;return;}
                if(p.distanceToSqr(target)<36){
                    if(!equip(c,Items.NETHERITE_CHESTPLATE)){stop(c,"Sem peitoral de netherita");return;}
                    if(!select(c,Items.MACE)){stop(c,"Sem clava");return;}
                    phase=5;
                }
            }
            case 5 -> {
                aim(c,false);
                if(!p.onGround()&&p.getDeltaMovement().y<0&&c.hitResult instanceof EntityHitResult hit&&hit.getEntity()==target&&p.distanceToSqr(target)<16){
                    c.gameMode.attack(p,target);p.swing(InteractionHand.MAIN_HAND,SwingAnimation.DEFAULT,true);phase=6;wait=2;
                }else if(p.onGround()){phase=0;}
            }
            case 6 -> {age=0;phase=0;}
        }
    }
}

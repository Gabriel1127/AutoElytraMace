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
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.HitResult;
import me.shedaniel.clothconfig2.api.ConfigBuilder;
import java.util.*;
import java.nio.file.*;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.component.SwingAnimation;
import thatzritesh.mixin.InventoryAccessor;
import thatzritesh.config.ModConfig;
import me.shedaniel.autoconfig.AutoConfig;
import me.shedaniel.autoconfig.serializer.GsonConfigSerializer;

public class BettermaceswapClient implements ClientModInitializer {
    private KeyMapping toggle, menu;
    private final Set<String> friends = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    private boolean players=true, monsters=true, animals=false, misc=false;
    private final Path settings=FabricLoader.getInstance().getConfigDir().resolve("automace-v3.properties");
    private void loadSettings(){
        Properties p=new Properties();
        try(var in=Files.newInputStream(settings)){p.load(in);}catch(java.io.IOException ignored){}
        players=Boolean.parseBoolean(p.getProperty("players","true"));
        monsters=Boolean.parseBoolean(p.getProperty("monsters","true"));
        animals=Boolean.parseBoolean(p.getProperty("animals","false"));
        misc=Boolean.parseBoolean(p.getProperty("misc","false"));
        for(String n:p.getProperty("friends", "").split(","))if(!n.isBlank())friends.add(n);
    }
    private void saveSettings(){
        Properties p=new Properties();p.setProperty("players", ""+players);p.setProperty("monsters", ""+monsters);
        p.setProperty("animals", ""+animals);p.setProperty("misc", ""+misc);p.setProperty("friends",String.join(",",friends));
        try{Files.createDirectories(settings.getParent());try(var out=Files.newOutputStream(settings)){p.store(out,"AutoMace V5");}}catch(java.io.IOException e){message(Minecraft.getInstance(),"Erro ao salvar configuracao");}
    }
    private void openMenu(Minecraft c){
        var b=ConfigBuilder.create().setParentScreen(c.gui.screen()).setTitle(Component.literal("Auto Elytra Mace V5"));
        var eb=b.entryBuilder();
        var f=b.getOrCreateCategory(Component.literal("Amigos"));
        Set<String> names=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);names.addAll(friends);
        if(c.getConnection()!=null)for(var info:c.getConnection().getOnlinePlayers())names.add(info.getProfile().name());
        names.remove(c.player.getName().getString());
        for(String n:names)f.addEntry(eb.startBooleanToggle(Component.literal(n+" - amigo"),friends.contains(n)).setSaveConsumer(v->{if(v)friends.add(n);else friends.remove(n);}).build());
        var t=b.getOrCreateCategory(Component.literal("Alvos"));
        t.addEntry(eb.startBooleanToggle(Component.literal("Jogadores"),players).setSaveConsumer(v->players=v).build());
        t.addEntry(eb.startBooleanToggle(Component.literal("Monstros"),monsters).setSaveConsumer(v->monsters=v).build());
        t.addEntry(eb.startBooleanToggle(Component.literal("Animais"),animals).setSaveConsumer(v->animals=v).build());
        t.addEntry(eb.startBooleanToggle(Component.literal("Misc"),misc).setSaveConsumer(v->misc=v).build());
        b.setSavingRunnable(this::saveSettings);c.gui.setScreen(b.build());
    }
    private boolean allowed(Entity e){
        if(e instanceof Player)return players&&!friends.contains(e.getName().getString());
        if(e instanceof Monster)return monsters;
        if(e instanceof Animal)return animals;
        return misc&&e instanceof Mob;
    }
    private double ground(Minecraft c,LocalPlayer p){
        Vec3 start=new Vec3(p.getX(),p.getY()+0.1,p.getZ());
        var hit=c.level.clip(new ClipContext(start,start.add(0,-32,0),ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,p));
        return hit.getType()==HitResult.Type.MISS?32:Math.max(0,p.getY()-hit.getLocation().y);
    }
    private Entity target;
    private LocalPlayer owner;
    private boolean held;
    private boolean jumpHeld;
    private int age, phase, wait, healTicks, healCooldown, rocketCooldown, strikeTicks;
    private static final double PREP_RANGE = 5.5;
    private static final double HIT_RANGE = 3.0;
    private boolean useHeld;
    private static final double RANGE = 40.0;
    private Entity nearest(Minecraft c, LocalPlayer p) {
        Entity player = null, mob = null;
        double pd = RANGE*RANGE, md = pd;
        for (Entity e : c.level.entitiesForRendering()) {
            if(e==p || !e.isAlive() || e.isSpectator() || !allowed(e)) continue;
            double d=p.distanceToSqr(e);
            if(e instanceof Player && d<=pd){player=e;pd=d;}
            else if(e instanceof Mob && d<=md){mob=e;md=d;}
        }
        return player!=null?player:mob;
    }
    private boolean heal(Minecraft c, LocalPlayer p) {
        if(healCooldown>0) healCooldown--;
        if(healTicks>0){
            if(!p.onGround()){
                if(!p.isFallFlying() || ground(c,p)<Math.max(5,-p.getDeltaMovement().y*8)){
                    c.options.keyUse.setDown(false);useHeld=false;healTicks=0;healCooldown=20;phase=7;return false;
                }
                rotate(c,p.getYRot(),-10f);
            }
            if(--healTicks==0){c.options.keyUse.setDown(false);useHeld=false;healCooldown=40;phase=p.onGround()?0:7;}
            return true;
        }
        if(p.getHealth()>12 || healCooldown>0 || phase==4 || phase==5) return false;
        if(!p.onGround() && (!p.isFallFlying() || ground(c,p)<Math.max(8,-p.getDeltaMovement().y*40))) return false;
        Item[] foods={Items.ENCHANTED_GOLDEN_APPLE,Items.GOLDEN_APPLE,Items.COOKED_BEEF,Items.COOKED_PORKCHOP,Items.BREAD};
        for(Item food:foods){
            if(food!=Items.GOLDEN_APPLE && food!=Items.ENCHANTED_GOLDEN_APPLE && p.getFoodData().getFoodLevel()>=20) continue;
            if(select(c,food)){
                if(!p.onGround())rotate(c,p.getYRot(),-10f);
                c.gameMode.useItem(p,InteractionHand.MAIN_HAND);
                c.options.keyUse.setDown(true);useHeld=true;healTicks=36;
                message(c,"Recuperando vida");return true;
            }
        }
        healCooldown=40;return false;
    }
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
        loadSettings();
        menu=KeyMappingHelper.registerKeyMapping(new KeyMapping("Auto Elytra Mace - Menu",InputConstants.Type.KEYBOARD,297,KeyMapping.Category.register(Identifier.fromNamespaceAndPath("bettermaceswap","automace_menu"))));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }
    private void stop(Minecraft c, String reason) {
        target = null; owner = null;
        if (jumpHeld) c.options.keyJump.setDown(false);
        jumpHeld = false;
        if(useHeld)c.options.keyUse.setDown(false);
        useHeld=false;healTicks=0;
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
        rotate(c,(float)Math.toDegrees(Math.atan2(-x,z)),climb?-45f:(float)-Math.toDegrees(Math.atan2(y,Math.hypot(x,z))));
    }
    private Vec3 strikePoint(LocalPlayer p) {
        Vec3 eyes=p.getEyePosition();
        var box=target.getBoundingBox();
        return new Vec3(
            Math.max(box.minX,Math.min(box.maxX,eyes.x)),
            Math.max(box.minY,Math.min(box.maxY,eyes.y)),
            Math.max(box.minZ,Math.min(box.maxZ,eyes.z)));
    }
    private double strikeDistance(LocalPlayer p) {
        Vec3 eyes=p.getEyePosition(), point=strikePoint(p);
        double x=eyes.x-point.x,y=eyes.y-point.y,z=eyes.z-point.z;
        return Math.sqrt(x*x+y*y+z*z);
    }
    private boolean clearStrike(Minecraft c,LocalPlayer p) {
        Vec3 eyes=p.getEyePosition();
        return c.level.clip(new ClipContext(eyes,strikePoint(p),ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,p)).getType()==HitResult.Type.MISS;
    }
    private void recover(Minecraft c,String reason) {
        phase=7;strikeTicks=0;message(c,"Recuperando voo: "+reason);
    }
    private void tick(Minecraft c) {
        boolean down=toggle.isDown();
        boolean press=down&&!held; held=down;
        if(jumpHeld){c.options.keyJump.setDown(false);jumpHeld=false;}
        LocalPlayer p=c.player;
        if(p==null||c.gameMode==null||c.level==null){stop(c,"Desconectado");return;}
        if(menu.consumeClick()){if(target!=null)stop(c,"Menu aberto");openMenu(c);return;}
        if(press&&target!=null){stop(c,"DESLIGADO");return;}
        if(c.gui.screen()!=null){if(target!=null)stop(c,"Menu aberto");return;}
        if(press){
            target=nearest(c,p);
            if(target==null){message(c,"Nenhum alvo em 40 blocos");return;}
            owner=p;phase=0;age=0;wait=0;healTicks=0;healCooldown=0;rocketCooldown=0;strikeTicks=0;
            message(c,"LIGADO: "+target.getName().getString());
        }
        if(target==null)return;
        if(owner!=p||!p.isAlive()||!target.isAlive()||!allowed(target)||target.isSpectator()||p.distanceToSqr(target)>3600||p.containerMenu!=p.inventoryMenu){stop(c,"Cancelado: alvo, vida ou inventario");return;}
        if(heal(c,p))return;
        if(rocketCooldown>0)rocketCooldown--;
        if(++age>600){stop(c,"Tempo limite do combo");return;}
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
                c.gameMode.useItem(p,InteractionHand.MAIN_HAND);rocketCooldown=25;phase=3;wait=8;
            }
            case 3 -> {
                double horizontal=Math.hypot(target.getX()-p.getX(),target.getZ()-p.getZ());
                if(p.getY()-target.getY()>=16 && horizontal<=18){phase=4;return;}
                if(p.getY()-target.getY()>=16){
                    double x=target.getX()-p.getX(),z=target.getZ()-p.getZ();
                    rotate(c,(float)Math.toDegrees(Math.atan2(-x,z)),0f);
                    if(rocketCooldown==0 && horizontal>18 && select(c,Items.FIREWORK_ROCKET)){
                        c.gameMode.useItem(p,InteractionHand.MAIN_HAND);rocketCooldown=30;
                    }
                    return;
                }
                if(p.onGround()){phase=0;return;}
                aim(c,true);
                if(rocketCooldown==0 && p.getDeltaMovement().y<0.1){phase=2;wait=8;}
            }
            case 4 -> {
                if(p.onGround()){phase=0;return;}
                aim(c,false);
                double distance=strikeDistance(p);
                double vertical=p.getDeltaMovement().y;
                // Prepare the weapon before entering melee range. Do not depend on a cached crosshair hit.
                if(vertical<0 && distance<=PREP_RANGE && clearStrike(c,p)){
                    if(!p.getMainHandItem().is(Items.MACE) && !select(c,Items.MACE)){
                        recover(c,"clava indisponivel");return;
                    }
                    if(!p.getMainHandItem().is(Items.MACE))return;
                    // Swap early enough for the game to leave fall-flying before impact.
                    if(!equip(c,Items.NETHERITE_CHESTPLATE)){
                        recover(c,"falha ao equipar peitoral");return;
                    }
                    strikeTicks=0;phase=5;
                    message(c,"Peitoral equipado - preparando golpe");
                    return;
                }
                // Recovery is lower priority than preparing an imminent strike.
                if(vertical<0 && ground(c,p)<Math.max(2.0,-vertical*2.0)){
                    recover(c,"alvo fora da janela de ataque");return;
                }
            }
            case 5 -> {
                aim(c,false);
                strikeTicks++;
                if(!allowed(target)||!target.isAlive()){stop(c,"Alvo indisponivel");return;}
                if(!p.getMainHandItem().is(Items.MACE)){
                    select(c,Items.MACE);
                }
                if(!p.getItemBySlot(EquipmentSlot.CHEST).is(Items.NETHERITE_CHESTPLATE)){
                    equip(c,Items.NETHERITE_CHESTPLATE);
                }
                double distance=strikeDistance(p);
                double vertical=p.getDeltaMovement().y;
                boolean armed=p.getMainHandItem().is(Items.MACE)
                    &&p.getItemBySlot(EquipmentSlot.CHEST).is(Items.NETHERITE_CHESTPLATE);
                // The target is locked and within normal melee reach; the cached hitResult
                // is not reliable immediately after a programmatic camera rotation.
                if(armed && !p.onGround() && vertical<0 && !p.isFallFlying()
                    && distance<=HIT_RANGE && clearStrike(c,p)){
                    c.gameMode.attack(p,target);
                    p.swing(InteractionHand.MAIN_HAND,SwingAnimation.DEFAULT,true);
                    phase=6;wait=1;message(c,"Golpe enviado com clava");return;
                }
                if(p.onGround()){message(c,"Pousou antes do golpe");phase=0;wait=2;return;}
                // Wait through the equipment/flight transition rather than aborting on the next tick.
                if(strikeTicks<=2)return;
                if(strikeTicks>=12 || distance>PREP_RANGE+2.0
                    || (ground(c,p)<Math.max(1.0,-vertical*1.5) && distance>HIT_RANGE)){
                    recover(c,!armed?"equipamento nao confirmado":p.isFallFlying()?"voo ainda ativo":"janela de golpe perdida");
                }
            }
            case 6 -> {age=0;phase=p.onGround()?0:7;}
            case 7 -> {
                if(p.onGround()){phase=0;wait=4;return;}
                if(!equip(c,Items.ELYTRA)){stop(c,"Sem elytra para recuperar voo");return;}
                rotate(c,p.getYRot(),-35f);
                if(!p.isFallFlying()){c.options.keyJump.setDown(true);jumpHeld=true;return;}
                if(rocketCooldown==0&&select(c,Items.FIREWORK_ROCKET)){c.gameMode.useItem(p,InteractionHand.MAIN_HAND);rocketCooldown=25;}
                if(p.getDeltaMovement().y>=0){phase=3;}
            }
        }
    }
}

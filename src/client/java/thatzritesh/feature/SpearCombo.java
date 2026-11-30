package thatzritesh.feature;

import net.minecraft.world.item.component.SwingAnimation;
import thatzritesh.config.ModConfig;
import thatzritesh.mixin.InventoryAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Spear Reach Swap and Double Pop.
 *
 * Both features are the same small state machine:
 *
 *   IDLE -> (SPEAR_OUT | STRIKE_WAIT) -> RETURN_WAIT -> IDLE
 *
 * Reach Swap:  a click on a target in spear reach selects the spear and engages it right away (SPEAR_OUT),
 *              waits spearReachSwapDelay ticks, then selects the mace and hits.
 * Double Pop:  while falling with the spear in hand, a target inside spear reach starts STRIKE_WAIT,
 *              then the mace hits. Its timings are fixed (tuned in-game), see the constants below.
 *
 * Every phase drops back to IDLE (and restores the slot) if the target dies, leaves range, or the
 * mace is gone, so the mod can never get stuck on the wrong slot.
 */
public class SpearCombo {

    // Double Pop values, tuned in-game and no longer configurable.
    /** Ticks between the double pop trigger and the mace hit. */
    private static final int DOUBLE_POP_MACE_DELAY = 0;
    /** How far off the crosshair (blocks) the target can be and still count. */
    private static final double DOUBLE_POP_AIM_TOLERANCE = 0.0;
    /** Ticks before Double Pop can fire again, so it can trigger more than once per fall without spamming. */
    private static final int DOUBLE_POP_COOLDOWN = 20;

    // Fixed spear reach window (blocks): 2.9 minimum, 4.5 maximum (vanilla Java spear max).
    private static final double SPEAR_MIN_REACH = 0.0;
    private static final double SPEAR_MAX_REACH = 4.5;

    private enum Phase { IDLE, SPEAR_OUT, STRIKE_WAIT, RETURN_WAIT }

    private static Phase phase = Phase.IDLE;
    private static int counter = 0;
    private static LivingEntity target = null;
    private static int returnSlot = -1;
    private static boolean striking = false;
    // How far past spear max reach the target may drift before the strike is aborted.
    // Falling is fast (several blocks per tick), so Double Pop needs a lot more slack than a reach swap.
    private static double strikeSlack = 0.5;
    // True while we are holding the use key down to put the spear in its engaged (charging) state
    private static boolean engaging = false;

    // Auto-engage safety: ticks our held use key has NOT turned into an actual spear use, and a lockout after that
    private static int engageIdleTicks = 0;
    private static int engageLockout = 0;

    // Double pop tracking
    private static int spearHeldTicks = 0;
    private static int doublePopCooldown = 0;

    // Ticks the wind charge features stay quiet after a combo / engage, so they never read our own
    // synthetic right-click (startEngage/stopEngage flip the use key) as a real one.
    private static final int WIND_QUIET_TICKS = 3;
    private static int windQuietTicks = 0;

    // ---------------------------------------------------------------- public API

    /** True while we are the ones calling attackEntity, so Combat.onHit ignores our own hit. */
    public static boolean isStriking() {
        return striking;
    }

    /**
     * True when Spear Reach Swap is ON and a valid target is under the crosshair anywhere inside spear
     * reach (0 to max reach). Lunge swap uses this so it stays out of the way instead of grabbing the click.
     */
    public static boolean hasTargetInSpearRange(LocalPlayer p) {
        ModConfig cfg = ModConfig.get();
        if (!cfg.spearReachSwapEnabled) return false;
        return findTargetInRay(p, 0.0, maxReach(cfg), cfg, 0.0) != null;
    }

    /** True if a valid target is at the crosshair (with some aim slack) within maxRange blocks. Ignores config toggles. */
    public static boolean hasTargetNearCrosshair(LocalPlayer p, double maxRange, double aimTolerance) {
        return findTargetInRay(p, 0.0, maxRange, ModConfig.get(), aimTolerance) != null;
    }

    /** True while a combo is running; other swap features should stay out of the way. */
    public static boolean isBusy() {
        return phase != Phase.IDLE;
    }

    /**
     * True while Spear Reach Swap / Double Pop is running, is holding the use key down itself, or just
     * finished. The wind charge features check this so they don't fire off the mod's own right-click.
     */
    public static boolean suppressWind() {
        return phase != Phase.IDLE || engaging || windQuietTicks > 0;
    }

    /**
     * Called from the doAttack hook (before the click is processed).
     * Returns true if we took over the click, so the original click must be cancelled.
     */
    public static boolean onAttack(LocalPlayer p) {
        ModConfig cfg = ModConfig.get();
        if (!cfg.spearReachSwapEnabled || phase != Phase.IDLE) return false;

        Minecraft client = Minecraft.getInstance();
        if (client.getConnection() == null || client.gameMode == null) return false;

        // A target inside normal reach is a normal hit, handled by the regular attribute swap.
        if (client.crosshairPickEntity != null
                || client.hitResult instanceof net.minecraft.world.phys.EntityHitResult) {
            return false;
        }

        ItemStack held = p.getMainHandItem();
        if (Combat.isSpear(held)) return false;
        boolean isWeapon = Combat.isSword(held) || Combat.isAxe(held) || held.is(net.minecraft.world.item.Items.MACE);
        boolean allowedByMode = isWeapon || cfg.attributeSwapMode == ModConfig.AttributeSwapMode.ALL;
        if (!allowedByMode) return false;

        int spearSlot = Combat.findSpear(p);
        if (spearSlot == -1) return false;
        if (findMace(p, cfg) == -1) return false;

        LivingEntity t = findTargetInRay(p, minReach(cfg), maxReach(cfg), cfg, 0.0);
        if (t == null) return false;

        startReachSwap(client, p, cfg, spearSlot, t, 0.5);
        return true;
    }

    /**
     * Called from the attackEntity hook for a normal hit (target already in vanilla reach).
     * With Spear Reach Swap ON, every hit goes spear -> mace instead of the plain attribute swap.
     * Returns true if we took over the hit, so the original attack must be cancelled.
     */
    public static boolean onHit(LocalPlayer p, Entity hit) {
        ModConfig cfg = ModConfig.get();
        if (!cfg.spearReachSwapEnabled || phase != Phase.IDLE || striking) return false;
        if (!(hit instanceof LivingEntity t) || !t.isAlive()) return false;
        if (StunSlam.isInSlamCombo() || StunSlam.isAttacking() || Misc.isLungeSwapPending()) return false;

        Minecraft client = Minecraft.getInstance();
        if (client.getConnection() == null || client.gameMode == null) return false;

        boolean isPlayer = t instanceof Player;
        boolean isMob = t instanceof Mob || t instanceof Animal;
        if (isPlayer && !cfg.combatTargetPlayers) return false;
        if (isMob && !cfg.combatTargetMobs) return false;

        // Let the stun slam combo handle blocking targets
        if (cfg.autoStunSlamEnabled && t.isBlocking() && p.distanceTo(t) <= 3.0) return false;

        ItemStack held = p.getMainHandItem();
        if (Combat.isSpear(held)) return false;
        boolean isWeapon = Combat.isSword(held) || Combat.isAxe(held) || held.is(net.minecraft.world.item.Items.MACE);
        boolean allowedByMode = isWeapon || cfg.attributeSwapMode == ModConfig.AttributeSwapMode.ALL;
        if (!allowedByMode) return false;

        int spearSlot = Combat.findSpear(p);
        if (spearSlot == -1) return false;
        if (findMace(p, cfg) == -1) return false;

        startReachSwap(client, p, cfg, spearSlot, t, 3.0);
        return true;
    }

    public static void tick(Minecraft client) {
        LocalPlayer p = client.player;
        if (p == null || client.getConnection() == null || client.gameMode == null) return;
        ModConfig cfg = ModConfig.get();

        if (phase != Phase.IDLE || engaging) windQuietTicks = WIND_QUIET_TICKS;
        else if (windQuietTicks > 0) windQuietTicks--;

        switch (phase) {
            case SPEAR_OUT, STRIKE_WAIT -> {
                if (counter > 0) {
                    counter--;
                    return;
                }
                strike(client, p, cfg);
            }
            case RETURN_WAIT -> {
                releaseUseKey(client);
                if (counter > 0) {
                    counter--;
                    return;
                }
                restoreSlot(client, p);
                finish();
            }
            case IDLE -> tickDoublePop(client, p, cfg);
        }
    }

    public static void reset() {
        finish();
        spearHeldTicks = 0;
        doublePopCooldown = 0;
        engageIdleTicks = 0;
        engageLockout = 0;
        windQuietTicks = 0;
        striking = false;
    }

    // ---------------------------------------------------------------- reach swap

    /** Selects the spear, engages it right away (holds use), then waits spearReachSwapDelay ticks. */
    private static void startReachSwap(Minecraft client, LocalPlayer p, ModConfig cfg,
            int spearSlot, LivingEntity t, double slack) {
        InventoryAccessor inv = (InventoryAccessor) p.getInventory();
        returnSlot = inv.getSelectedSlot();
        target = t;
        strikeSlack = slack;
        selectSlot(client, p, spearSlot);
        startEngage(client);
        phase = Phase.SPEAR_OUT;
        counter = cfg.spearReachSwapDelay;
    }

    // ---------------------------------------------------------------- double pop

    private static void tickDoublePop(Minecraft client, LocalPlayer p, ModConfig cfg) {
        if (doublePopCooldown > 0) doublePopCooldown--;

        boolean holdingSpear = Combat.isSpear(p.getMainHandItem());
        if (!cfg.doublePopEnabled || !holdingSpear) {
            spearHeldTicks = 0;
            engageIdleTicks = 0;
            stopEngage(client);
            return;
        }
        // Lunge Swap holds the spear for a couple of ticks and then puts you back on your previous slot. Engaging
        // here would leave right-click held on that slot (e.g. a wind charge) and throw it.
        if (Misc.isLungeSwapPending()) {
            stopEngage(client);
            return;
        }
        if (spearHeldTicks < Integer.MAX_VALUE) spearHeldTicks++;

        boolean falling = !p.onGround() && p.getDeltaMovement().y <= -0.1;

        // Every time you fall with the spear in hand, engage it (not only the first time).
        // If YOU are already holding right-click, leave your key alone: we only ever release a hold we started.
        boolean engagedByPlayer = p.isUsingItem() && !engaging;

        // Holding the use key while the spear refuses to be used (right after a lunge it is on cooldown) makes
        // vanilla fall through to the OFF HAND item on every retry, which throws a wind charge sitting there.
        // So: never press while the spear is cooling down, and if our held key is not turning into a real spear
        // use within a couple of ticks, let go and stay off it for a bit.
        boolean spearReady = !p.getCooldowns().isOnCooldown(p.getMainHandItem());
        if (engaging && !p.isUsingItem()) engageIdleTicks++;
        else engageIdleTicks = 0;
        if (engageIdleTicks >= 2) {
            engageLockout = 10;
            engageIdleTicks = 0;
            stopEngage(client);
        }
        if (engageLockout > 0) engageLockout--;

        if (falling && cfg.spearAutoEngage && !engagedByPlayer && spearReady && engageLockout == 0) startEngage(client);
        else stopEngage(client);

        // Triggers whether the spear was engaged by the mod or by you.
        boolean armed = falling && doublePopCooldown == 0;
        if (!armed) {
            return;
        }

        int maceSlot = findMace(p, cfg);
        if (maceSlot == -1) {
            return;
        }

        // Falling is fast (several blocks per tick), so look ahead by the current speed instead of only
        // checking the exact spear reach window, which a fast fall can skip over in a single tick.
        double lookahead = Math.min(p.getDeltaMovement().length(), 4.0);
        LivingEntity t = findTargetInRay(p, 0.0, maxReach(cfg) + lookahead, cfg, DOUBLE_POP_AIM_TOLERANCE);
        if (t == null) {
            return;
        }

        InventoryAccessor inv = (InventoryAccessor) p.getInventory();
        returnSlot = inv.getSelectedSlot(); // the spear slot
        target = t;
        strikeSlack = 3.0 + lookahead;
        doublePopCooldown = DOUBLE_POP_COOLDOWN;
        phase = Phase.STRIKE_WAIT;
        counter = DOUBLE_POP_MACE_DELAY;
    }

    // ---------------------------------------------------------------- shared strike

    private static void strike(Minecraft client, LocalPlayer p, ModConfig cfg) {
        stopEngage(client);
        releaseUseKey(client);
        LivingEntity t = target;
        int maceSlot = findMace(p, cfg);

        boolean valid = t != null && t.isAlive() && maceSlot != -1
                && distanceToBox(p, t) <= maxReach(cfg) + strikeSlack;
        if (!valid) {
            // Abort cleanly: put the player back where they started.
            restoreSlot(client, p);
            finish();
            return;
        }

        // Shield up and inside normal hit range: stun it with the axe first, then slam with the mace (same as the
        // regular stun slam). A plain mace hit would just be blocked. InteractionHand off to StunSlam for the mace hit and
        // the swap back to the spear slot.
        int axeSlot = Combat.findItem(p, "_axe");
        if (cfg.autoStunSlamEnabled && t.isBlocking() && axeSlot != -1 && p.distanceTo(t) <= 3.0) {
            selectSlot(client, p, axeSlot);
            striking = true;
            try {
                client.gameMode.attack(p, t);
                p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
            } finally {
                striking = false;
            }
            StunSlam.queueMaceSlam(t, maceSlot, returnSlot, cfg.stunSlamSpeed);
            finish();
            return;
        }

        selectSlot(client, p, maceSlot);
        striking = true;
        try {
            client.gameMode.attack(p, t);
            p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
        } finally {
            striking = false;
        }

        phase = Phase.RETURN_WAIT;
        counter = cfg.breachSwapBackTicks;
    }

    private static void restoreSlot(Minecraft client, LocalPlayer p) {
        if (returnSlot != -1) {
            selectSlot(client, p, returnSlot);
        }
    }

    private static void finish() {
        stopEngage(Minecraft.getInstance());
        phase = Phase.IDLE;
        counter = 0;
        target = null;
        returnSlot = -1;
        strikeSlack = 0.5;
    }

    /**
     * Holds the use key so the spear goes into its engaged (charge) state while it is selected.
     * Same as you holding right-click yourself; released again right before the mace hit.
     */
    private static void startEngage(Minecraft client) {
        if (client.options == null) return;
        client.options.keyUse.setDown(true);
        engaging = true;
    }

    /**
     * Force the use key up, even if it is the player's own hold. A held use key with the mace out makes vanilla
     * try the main hand (the mace does nothing, so it passes) and then fall through to the OFF HAND item, which
     * throws a wind charge sitting there.
     */
    private static void releaseUseKey(Minecraft client) {
        if (client != null && client.options != null) client.options.keyUse.setDown(false);
    }

    /**
     * Lets go of the use key if WE are the ones holding it. Call this right when the held slot is changed away
     * from the spear by another feature, so the held key is never applied to whatever item is selected next.
     */
    public static void releaseEngageKey() {
        stopEngage(Minecraft.getInstance());
    }
    private static void stopEngage(Minecraft client) {
        if (!engaging) return;
        engaging = false;
        if (client != null && client.options != null) {
            client.options.keyUse.setDown(false);
        }
    }
    private static void selectSlot(Minecraft client, LocalPlayer p, int slot) {
        ((InventoryAccessor) p.getInventory()).setSelectedSlot(slot);
        client.getConnection().send(new ServerboundSetCarriedItemPacket(slot));
    }

    // ---------------------------------------------------------------- helpers

    private static double minReach(ModConfig cfg) {
        return SPEAR_MIN_REACH;
    }

    private static double maxReach(ModConfig cfg) {
        return SPEAR_MAX_REACH;
    }

    /** Same mace choice as the normal attribute swap. */
    private static int findMace(LocalPlayer p, ModConfig cfg) {
        boolean wantDensity;
        if (cfg.smartSwitchEnabled) {
            wantDensity = !p.onGround() && p.getDeltaMovement().y < -0.3;
        } else {
            wantDensity = cfg.maceMode == ModConfig.MaceEnchantMode.DENSITY;
        }
        return Combat.findBestMace(p, wantDensity);
    }

    private static double distanceToBox(LocalPlayer p, LivingEntity e) {
        Vec3 eye = p.getEyePosition();
        AABB b = e.getBoundingBox();
        double x = Math.max(b.minX, Math.min(eye.x, b.maxX));
        double y = Math.max(b.minY, Math.min(eye.y, b.maxY));
        double z = Math.max(b.minZ, Math.min(eye.z, b.maxZ));
        return eye.distanceTo(new Vec3(x, y, z));
    }

    /** Segment/AABB intersection using the slab method (compatible with 26.1 mappings). */
    private static boolean intersectsSegment(AABB box, Vec3 start, Vec3 end) {
        double dx = end.x - start.x;
        double dy = end.y - start.y;
        double dz = end.z - start.z;
        double[] interval = {0.0, 1.0};
        return clipAxis(start.x, dx, box.minX, box.maxX, interval)
                && clipAxis(start.y, dy, box.minY, box.maxY, interval)
                && clipAxis(start.z, dz, box.minZ, box.maxZ, interval);
    }

    private static boolean clipAxis(double origin, double direction, double min, double max, double[] interval) {
        if (Math.abs(direction) < 1.0E-9) {
            return origin >= min && origin <= max;
        }
        double t1 = (min - origin) / direction;
        double t2 = (max - origin) / direction;
        if (t1 > t2) {
            double swap = t1;
            t1 = t2;
            t2 = swap;
        }
        interval[0] = Math.max(interval[0], t1);
        interval[1] = Math.min(interval[1], t2);
        return interval[0] <= interval[1];
    }

    /** Closest valid living entity near the crosshair (widened by aimTolerance) between minRange and maxRange blocks. */
    private static LivingEntity findTargetInRay(LocalPlayer p, double minRange, double maxRange,
            ModConfig cfg, double aimTolerance) {
        Minecraft client = Minecraft.getInstance();
        if (client.level == null) return null;

        Vec3 eye = p.getEyePosition();
        Vec3 look = p.getViewVector(1.0F);
        Vec3 end = eye.add(look.scale(maxRange));
        AABB search = p.getBoundingBox().expandTowards(look.scale(maxRange)).inflate(1.0);

        LivingEntity best = null;
        double bestDist = Double.MAX_VALUE;
        for (LivingEntity e : client.level.getEntitiesOfClass(LivingEntity.class, search,
                x -> x != p && x.isAlive() && !x.isSpectator())) {
            boolean isPlayer = e instanceof Player;
            boolean isMob = e instanceof Mob || e instanceof Animal;
            if (isPlayer && !cfg.combatTargetPlayers) continue;
            if (isMob && !cfg.combatTargetMobs) continue;

            // aimTolerance widens the hitbox so the crosshair does not have to be dead centre on the target
            AABB box = e.getBoundingBox().inflate(e.getPickRadius() + aimTolerance);
            if (!intersectsSegment(box, eye, end)) continue;

            // range is measured to the real hitbox, not to the widened one
            double d = distanceToBox(p, e);
            if (d < minRange || d > maxRange) continue;
            if (!p.hasLineOfSight(e)) continue;

            if (d < bestDist) {
                bestDist = d;
                best = e;
            }
        }
        return best;
    }
}

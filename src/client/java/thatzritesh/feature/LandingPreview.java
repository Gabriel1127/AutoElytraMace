package thatzritesh.feature;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import thatzritesh.config.ModConfig;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.ARGB;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Matrix4f;

/**
 * Landing preview (Misc: "Highlight Pearl" and "Highlight Landing" are separate toggles).
 * Pearl block (default pink): where an opponent's pearl will hit.
 * Landing block (default orange): where an airborne opponent will land.
 * Both colours are picked in the ModMenu config (Misc tab).
 * Everything is recalculated every 2 ticks and drawn every frame.
 * The landing block disappears the moment the opponent lands, and plain jumps never show one (only drops of
 * about 2+ blocks, or launches like a wind charge). The pearl block stays for 3 seconds after the pearl hits.
 */
public class LandingPreview {
    private static final int UPDATE_INTERVAL_TICKS = 2;
    private static final int MAX_SIM_TICKS = 150;
    private static final float LINE_WIDTH = 2.0f;
    private static final double MAX_OPPONENT_DISTANCE_SQ = 64.0 * 64.0;
    private static final int MAX_OPPONENT_SIMS = 8;

    private static volatile List<BlockPos> opponentPearlBlocks = List.of();
    private static volatile List<BlockPos> opponentLandingBlocks = List.of();
    private static int tickCounter = 0;
    private static long nowTick = 0;

    private static final int LINGER_TICKS = 60; // 3 seconds
    // A plain jump rises ~1.25 blocks and lands back where it started; anything that drops less than this is a jump
    private static final double JUMP_DROP_LIMIT = 1.6;

    // A highlighted block. expiry < 0 means still active (opponent / pearl still in the air)
    private static final class Sticky {
        BlockPos pos;
        long expiry = -1;
        Sticky(BlockPos pos) { this.pos = pos; }
    }
    private static final Map<Integer, Sticky> pearlStickies = new HashMap<>();   // key: pearl entity id
    private static final Map<Integer, Sticky> landingStickies = new HashMap<>(); // key: player entity id

    // Last tick position of every other player, used to estimate their velocity
    private static final Map<Integer, Vec3> prevPositions = new HashMap<>();
    private static final Map<Integer, Vec3> velocities = new HashMap<>();

    // Called every game tick from Coordinator.tick
    public static void tick(Minecraft client) {
        LocalPlayer p = client.player;
        ModConfig cfg = ModConfig.get();
        boolean showPearl = cfg.highlightPearlEnabled;
        boolean showLanding = cfg.highlightLandingEnabled;
        if (p == null || client.level == null || (!showPearl && !showLanding)) {
            reset();
            return;
        }

        // Velocity of other players is not reliable on the client, so track it ourselves (every tick)
        if (showLanding) {
            trackOpponents(client, p);
            // every tick, so the block goes away right when he lands instead of up to 2 ticks later
            if (dropLandedOpponents(client, p)) opponentLandingBlocks = collect(landingStickies);
        }

        nowTick++;
        if (tickCounter++ % UPDATE_INTERVAL_TICKS != 0) return;

        if (showPearl) updateOpponentPearls(client, p); else pearlStickies.clear();
        if (showLanding) updateOpponentLandings(client, p); else landingStickies.clear();
        opponentPearlBlocks = collect(pearlStickies);
        opponentLandingBlocks = collect(landingStickies);
    }

    public static void reset() {
        opponentPearlBlocks = List.of();
        opponentLandingBlocks = List.of();
        prevPositions.clear();
        velocities.clear();
        pearlStickies.clear();
        landingStickies.clear();
        tickCounter = 0;
        nowTick = 0;
    }

    // Drops expired entries and returns the blocks that should currently be drawn
    private static List<BlockPos> collect(Map<Integer, Sticky> map) {
        map.values().removeIf(st -> st.expiry >= 0 && st.expiry <= nowTick);
        List<BlockPos> out = new ArrayList<>(map.size());
        for (Sticky st : map.values()) out.add(st.pos);
        return out;
    }

    private static void startLinger(Sticky st) {
        if (st.expiry < 0) st.expiry = nowTick + LINGER_TICKS;
    }

    private static boolean isAirborne(Player p) {
        return !p.onGround()
                && !p.isFallFlying()
                && !p.isInWater()
                && !p.onClimbable()
                && !p.isSpectator()
                && !p.getAbilities().flying;
    }

    private static void trackOpponents(Minecraft client, LocalPlayer me) {
        Map<Integer, Vec3> seen = new HashMap<>();
        for (Player other : client.level.players()) {
            if (other == me) continue;
            Vec3 now = new Vec3(other.getX(), other.getY(), other.getZ());
            Vec3 before = prevPositions.get(other.getId());
            if (before != null) velocities.put(other.getId(), now.subtract(before));
            seen.put(other.getId(), now);
        }
        prevPositions.clear();
        prevPositions.putAll(seen);
        velocities.keySet().retainAll(seen.keySet());
    }

    // ---- Opponent pearls (pink) ----

    private static void updateOpponentPearls(Minecraft client, LocalPlayer me) {
        java.util.Set<Integer> alive = new java.util.HashSet<>();
        int sims = 0;
        for (Entity e : client.level.entitiesForRendering()) {
            if (sims >= MAX_OPPONENT_SIMS) break;
            if (e.getType() != EntityTypes.ENDER_PEARL || !(e instanceof Projectile pearl)) continue;
            Entity owner = pearl.getOwner();
            if (!(owner instanceof Player) || owner == me) continue;
            if (me.distanceToSqr(pearl) > MAX_OPPONENT_DISTANCE_SQ) continue;
            sims++;
            BlockPos hit = simulatePearl(client, pearl);
            if (hit == null) continue;
            alive.add(pearl.getId());
            Sticky st = pearlStickies.get(pearl.getId());
            if (st == null) pearlStickies.put(pearl.getId(), new Sticky(hit));
            else { st.pos = hit; st.expiry = -1; }
        }
        // pearl is gone (it hit something): keep the block for 3 more seconds
        for (Map.Entry<Integer, Sticky> en : pearlStickies.entrySet()) {
            if (!alive.contains(en.getKey())) startLinger(en.getValue());
        }
    }

    private static BlockPos simulatePearl(Minecraft client, Projectile mine) {
        Vec3 pos = new Vec3(mine.getX(), mine.getY(), mine.getZ());
        Vec3 vel = mine.getDeltaMovement();
        int minY = client.level.getMinY() - 16;

        for (int i = 0; i < MAX_SIM_TICKS; i++) {
            Vec3 next = pos.add(vel);
            BlockHitResult hit = client.level.clip(new ClipContext(
                    pos, next,
                    ClipContext.Block.COLLIDER,
                    ClipContext.Fluid.NONE, mine));
            if (hit.getType() != HitResult.Type.MISS) return hit.getBlockPos();
            pos = next;
            // vanilla thrown projectile: drag first, then gravity
            vel = vel.scale(0.99).add(0.0, -0.03, 0.0);
            if (pos.y < minY) return null;
        }
        return null;
    }

    // ---- Opponent landing (orange) ----

    /** Removes the landing block of every opponent who is no longer airborne. Returns true if any was removed. */
    private static boolean dropLandedOpponents(Minecraft client, LocalPlayer me) {
        if (landingStickies.isEmpty()) return false;
        boolean changed = false;
        for (Player other : client.level.players()) {
            if (other == me) continue;
            if (!isAirborne(other) && landingStickies.remove(other.getId()) != null) changed = true;
        }
        return changed;
    }

    /** How far the opponent still rises before gravity turns him around (vanilla: y += vy, vy = (vy - 0.08) * 0.98). */
    private static double remainingRise(double vy) {
        double rise = 0.0;
        double v = vy;
        for (int i = 0; i < 80 && v > 0.0; i++) {
            rise += v;
            v = (v - 0.08) * 0.98;
        }
        return rise;
    }

    private static void updateOpponentLandings(Minecraft client, LocalPlayer me) {
        java.util.Set<Integer> airborneNow = new java.util.HashSet<>();
        int sims = 0;
        for (Player other : client.level.players()) {
            if (other == me) continue;
            int id = other.getId();
            Sticky st = landingStickies.get(id);

            if (isAirborne(other)) {
                if (sims >= MAX_OPPONENT_SIMS) continue;
                if (me.distanceToSqr(other) > MAX_OPPONENT_DISTANCE_SQ) continue;
                Vec3 vel = velocities.get(id);
                if (vel == null) continue;
                sims++;
                BlockPos land = simulateLanding(client, other, other.getBoundingBox(), vel);
                if (land == null) {
                    landingStickies.remove(id); // nowhere to land (void etc.)
                    continue;
                }
                // Jump filter: highest point of this flight vs where he lands. A jump lands back at its own level
                // (~1.25 down from the peak), a real fall or launch comes down much further.
                double peakFeetY = other.getY() + remainingRise(vel.y);
                if (peakFeetY - (land.getY() + 1.0) <= JUMP_DROP_LIMIT) {
                    landingStickies.remove(id);
                    continue;
                }
                airborneNow.add(id);
                if (st == null) landingStickies.put(id, new Sticky(land));
                else { st.pos = land; st.expiry = -1; }
            } else if (st != null) {
                landingStickies.remove(id); // landed: gone immediately
            }
        }
        // players who left the area / world
        landingStickies.entrySet().removeIf(en -> !airborneNow.contains(en.getKey())
                && client.level.getEntity(en.getKey()) == null);
    }

    private static BlockPos simulateLanding(Minecraft client, Entity p, AABB box, Vec3 vel) {

        for (int i = 0; i < MAX_SIM_TICKS; i++) {
            double dx = vel.x;
            double dy = vel.y;
            double dz = vel.z;

            // vertical first, like vanilla
            double ay = collide(client, p, box, Direction.Axis.Y, dy);
            box = box.move(0.0, ay, 0.0);
            if (dy < 0.0 && ay > dy + 1.0E-7) {
                return blockUnder(client, box);
            }
            if (dy > 0.0 && ay < dy - 1.0E-7) dy = 0.0;

            // horizontal, larger axis first
            double ax;
            double az;
            if (Math.abs(dx) >= Math.abs(dz)) {
                ax = collide(client, p, box, Direction.Axis.X, dx);
                box = box.move(ax, 0.0, 0.0);
                az = collide(client, p, box, Direction.Axis.Z, dz);
                box = box.move(0.0, 0.0, az);
            } else {
                az = collide(client, p, box, Direction.Axis.Z, dz);
                box = box.move(0.0, 0.0, az);
                ax = collide(client, p, box, Direction.Axis.X, dx);
                box = box.move(ax, 0.0, 0.0);
            }
            if (Math.abs(ax - dx) > 1.0E-7) dx = 0.0;
            if (Math.abs(az - dz) > 1.0E-7) dz = 0.0;

            // vanilla air physics: gravity 0.08, vertical drag 0.98, horizontal drag 0.91
            vel = new Vec3(dx * 0.91, (dy - 0.08) * 0.98, dz * 0.91);

            if (box.minY < client.level.getMinY() - 16) return null;
        }
        return null;
    }

    private static double collide(Minecraft client, Entity e, AABB box, Direction.Axis axis, double d) {
        if (d == 0.0) return 0.0;
        AABB sweep = switch (axis) {
            case X -> box.expandTowards(d, 0.0, 0.0);
            case Y -> box.expandTowards(0.0, d, 0.0);
            case Z -> box.expandTowards(0.0, 0.0, d);
        };
        Iterable<VoxelShape> shapes = client.level.getBlockCollisions(e, sweep);
        return Shapes.collide(axis, box, shapes, d);
    }

    // The block you are standing on once the box has come to rest
    private static BlockPos blockUnder(Minecraft client, AABB box) {
        double y = box.minY - 1.0E-3;
        double eps = 1.0E-4;
        double cx = (box.minX + box.maxX) / 2.0;
        double cz = (box.minZ + box.maxZ) / 2.0;

        BlockPos center = BlockPos.containing(cx, y, cz);
        if (hasCollision(client, center)) return center;

        double[] xs = { box.minX + eps, box.maxX - eps };
        double[] zs = { box.minZ + eps, box.maxZ - eps };
        for (double x : xs) {
            for (double z : zs) {
                BlockPos bp = BlockPos.containing(x, y, z);
                if (hasCollision(client, bp)) return bp;
            }
        }
        return center;
    }

    private static boolean hasCollision(Minecraft client, BlockPos pos) {
        BlockState state = client.level.getBlockState(pos);
        return !state.getCollisionShape(client.level, pos).isEmpty();
    }

    // ---- Rendering (every frame, uses the cached positions) ----

    public static void render(LevelRenderContext context) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || (!ModConfig.get().highlightPearlEnabled && !ModConfig.get().highlightLandingEnabled)) return;

        List<BlockPos> pink = opponentPearlBlocks;
        List<BlockPos> orange = opponentLandingBlocks;
        if (pink.isEmpty() && orange.isEmpty()) return;

        PoseStack poseStack = context.poseStack();
        Vec3 cam = context.levelState().cameraRenderState.pos;

        poseStack.pushPose();
        poseStack.translate(-cam.x, -cam.y, -cam.z);
        ModConfig cfg = ModConfig.get();
        int pc = cfg.highlightPearlColor & 0xFFFFFF;
        int lc = cfg.highlightLandingColor & 0xFFFFFF;
        float pr = ((pc >> 16) & 0xFF) / 255.0f, pg = ((pc >> 8) & 0xFF) / 255.0f, pb = (pc & 0xFF) / 255.0f;
        float lr = ((lc >> 16) & 0xFF) / 255.0f, lg = ((lc >> 8) & 0xFF) / 255.0f, lb = (lc & 0xFF) / 255.0f;
        context.submitNodeCollector().submitCustomGeometry(poseStack, RenderTypes.debugFilledBox(), (pose, buffer) -> {
            for (BlockPos bp : pink) drawBlock(pose.pose(), buffer, bp, pr, pg, pb, 0.003);
            for (BlockPos bp : orange) drawBlock(pose.pose(), buffer, bp, lr, lg, lb, 0.005);
        });
        poseStack.popPose();
    }

    // Translucent fill plus a solid outline. Both are filled boxes (the outline is 12 thin boxes), so one
    // render type does everything.
    private static void drawBlock(Matrix4f m, VertexConsumer c, BlockPos pos,
                                  float r, float g, float b, double grow) {
        float x1 = (float) (pos.getX() - grow);
        float y1 = (float) (pos.getY() - grow);
        float z1 = (float) (pos.getZ() - grow);
        float x2 = (float) (pos.getX() + 1.0 + grow);
        float y2 = (float) (pos.getY() + 1.0 + grow);
        float z2 = (float) (pos.getZ() + 1.0 + grow);

        fillBox(m, c, x1, y1, z1, x2, y2, z2, ARGB.colorFromFloat(0.35f, r, g, b));
        outlineBox(m, c, x1, y1, z1, x2, y2, z2, ARGB.colorFromFloat(1.0f, r, g, b));
    }

    private static void quad(VertexConsumer c, Matrix4f m,
                             float ax, float ay, float az, float bx, float by, float bz,
                             float cx, float cy, float cz, float dx, float dy, float dz, int argb) {
        c.addVertex(m, ax, ay, az).setColor(argb);
        c.addVertex(m, bx, by, bz).setColor(argb);
        c.addVertex(m, cx, cy, cz).setColor(argb);
        c.addVertex(m, dx, dy, dz).setColor(argb);
    }

    private static void fillBox(Matrix4f m, VertexConsumer c,
                                float x1, float y1, float z1, float x2, float y2, float z2, int argb) {
        quad(c, m, x1, y1, z1, x1, y1, z2, x1, y2, z2, x1, y2, z1, argb); // -X
        quad(c, m, x2, y1, z1, x2, y2, z1, x2, y2, z2, x2, y1, z2, argb); // +X
        quad(c, m, x1, y1, z1, x2, y1, z1, x2, y1, z2, x1, y1, z2, argb); // -Y
        quad(c, m, x1, y2, z2, x2, y2, z2, x2, y2, z1, x1, y2, z1, argb); // +Y
        quad(c, m, x2, y1, z2, x2, y2, z2, x1, y2, z2, x1, y1, z2, argb); // +Z
        quad(c, m, x1, y1, z1, x1, y2, z1, x2, y2, z1, x2, y1, z1, argb); // -Z
    }

    private static final float EDGE = 0.02f;

    private static void outlineBox(Matrix4f m, VertexConsumer c,
                                   float x1, float y1, float z1, float x2, float y2, float z2, int argb) {
        // 4 edges along X, 4 along Y, 4 along Z
        for (int yi = 0; yi < 2; yi++) {
            for (int zi = 0; zi < 2; zi++) {
                float y = yi == 0 ? y1 : y2 - EDGE;
                float z = zi == 0 ? z1 : z2 - EDGE;
                fillBox(m, c, x1, y, z, x2, y + EDGE, z + EDGE, argb);
            }
        }
        for (int xi = 0; xi < 2; xi++) {
            for (int zi = 0; zi < 2; zi++) {
                float x = xi == 0 ? x1 : x2 - EDGE;
                float z = zi == 0 ? z1 : z2 - EDGE;
                fillBox(m, c, x, y1, z, x + EDGE, y2, z + EDGE, argb);
            }
        }
        for (int xi = 0; xi < 2; xi++) {
            for (int yi = 0; yi < 2; yi++) {
                float x = xi == 0 ? x1 : x2 - EDGE;
                float y = yi == 0 ? y1 : y2 - EDGE;
                fillBox(m, c, x, y, z1, x + EDGE, y + EDGE, z2, argb);
            }
        }
    }
}

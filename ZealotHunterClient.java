package de.example.zealothunter;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingContext;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.monster.EnderMan;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.util.*;

/**
 * ZealotHunter: Taste J schaltet die automatische Jagd auf Zealots an/aus.
 * Special Zealots (halten einen End Portal Frame) werden bevorzugt.
 */
public class ZealotHunterClient implements ClientModInitializer {

    private static final double SEARCH_RADIUS = 48;
    private static final double ATTACK_RANGE = 3.0;
    private static final int MAX_NODES = 3000;

    private static boolean enabled = false;
    private static List<BlockPos> path = new ArrayList<>();
    private static int repathTimer = 0;
    private static KeyMapping toggleKey;

    @Override
    public void onInitializeClient() {
        toggleKey = new KeyMapping("key.zealothunter.toggle", GLFW.GLFW_KEY_J, KeyMapping.Category.MISC);
        KeyMappingHelper.registerKeyMapping(toggleKey, KeyMappingContext.IN_GAME);
        ClientTickEvents.END_CLIENT_TICK.register(ZealotHunterClient::tick);
    }

    private static void tick(Minecraft mc) {
        while (toggleKey.consumeClick()) {
            enabled = !enabled;
            path.clear();
            releaseKeys(mc);
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.literal("ZealotHunter: " + (enabled ? "AN" : "AUS")), true);
            }
        }
        if (!enabled || mc.player == null || mc.level == null || mc.gameMode == null) return;

        LocalPlayer player = mc.player;
        Level level = mc.level;

        EnderMan target = findTarget(level, player);
        if (target == null) {
            releaseKeys(mc);
            return;
        }

        double dist = player.position().distanceTo(target.position());
        if (dist <= ATTACK_RANGE && player.hasLineOfSight(target)) {
            releaseKeys(mc);
            lookAt(player, target.position().add(0, target.getBbHeight() * 0.6, 0));
            if (player.getAttackStrengthScale(0.5f) >= 1.0f) {
                mc.gameMode.attack(player, target);
                player.swing(InteractionHand.MAIN_HAND);
            }
            return;
        }

        if (--repathTimer <= 0 || path.isEmpty()) {
            path = findPath(level, player.blockPosition(), target.blockPosition());
            repathTimer = 10;
        }
        followPath(mc, player);
    }

    // ---------- Zielauswahl ----------

    private static EnderMan findTarget(Level level, LocalPlayer player) {
        List<EnderMan> list = level.getEntitiesOfClass(EnderMan.class,
                player.getBoundingBox().inflate(SEARCH_RADIUS),
                e -> e.isAlive() && isZealot(level, e));
        return list.stream().min(Comparator
                .comparingInt((EnderMan e) -> isSpecial(e) ? 0 : 1)
                .thenComparingDouble(e -> e.distanceToSqr(player))).orElse(null);
    }

    /** Name am Enderman selbst oder auf einem Armorstand direkt darüber (Skyblock-Stil). */
    private static boolean isZealot(Level level, EnderMan e) {
        if (e.hasCustomName() && e.getCustomName().getString().contains("Zealot")) return true;
        AABB box = e.getBoundingBox().inflate(0.6, 2.2, 0.6);
        return !level.getEntitiesOfClass(ArmorStand.class, box,
                a -> a.hasCustomName() && a.getCustomName().getString().contains("Zealot")).isEmpty();
    }

    /** Special Zealots halten einen End Portal Frame (oder heißen "Special ..."). */
    private static boolean isSpecial(EnderMan e) {
        BlockState carried = e.getCarriedBlock();
        if (carried != null && carried.is(Blocks.END_PORTAL_FRAME)) return true;
        return e.hasCustomName() && e.getCustomName().getString().contains("Special");
    }

    // ---------- Bewegung ----------

    private static void followPath(Minecraft mc, LocalPlayer player) {
        while (path.size() > 1 && horizontalDist(player.position(), center(path.get(0))) < 0.6
                && Math.abs(player.getY() - path.get(0).getY()) < 1.5) {
            path.remove(0);
        }
        if (path.isEmpty()) {
            releaseKeys(mc);
            return;
        }
        BlockPos next = path.get(0);
        Vec3 c = center(next);
        lookAt(player, new Vec3(c.x, player.getEyeY(), c.z));
        mc.options.keyUp.setDown(true);
        mc.options.keySprint.setDown(true);
        mc.options.keyJump.setDown(next.getY() > player.getY() + 0.1 && player.onGround());
    }

    private static void releaseKeys(Minecraft mc) {
        if (mc.options == null) return;
        mc.options.keyUp.setDown(false);
        mc.options.keySprint.setDown(false);
        mc.options.keyJump.setDown(false);
    }

    private static void lookAt(LocalPlayer p, Vec3 t) {
        Vec3 d = t.subtract(p.getEyePosition());
        double flat = Math.sqrt(d.x * d.x + d.z * d.z);
        p.setYRot((float) (Math.toDegrees(Math.atan2(d.z, d.x)) - 90));
        p.setXRot((float) -Math.toDegrees(Math.atan2(d.y, flat)));
    }

    private static Vec3 center(BlockPos p) {
        return new Vec3(p.getX() + 0.5, p.getY(), p.getZ() + 0.5);
    }

    private static double horizontalDist(Vec3 a, Vec3 b) {
        return Math.hypot(a.x - b.x, a.z - b.z);
    }

    // ---------- A* ----------

    private record Node(BlockPos pos, double g, double f, Node parent) {}

    private static List<BlockPos> findPath(Level level, BlockPos start, BlockPos goal) {
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::f));
        Map<BlockPos, Double> best = new HashMap<>();
        open.add(new Node(start, 0, h(start, goal), null));
        best.put(start, 0.0);
        int expanded = 0;

        while (!open.isEmpty() && expanded++ < MAX_NODES) {
            Node cur = open.poll();
            if (Math.abs(cur.pos.getX() - goal.getX()) <= 1
                    && Math.abs(cur.pos.getZ() - goal.getZ()) <= 1
                    && Math.abs(cur.pos.getY() - goal.getY()) <= 2) {
                return rebuild(cur);
            }
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos side = cur.pos.relative(dir);
                for (int dy : new int[]{0, 1, -1, -2, -3}) {
                    BlockPos cand = side.above(dy);
                    if (!standable(level, cand)) continue;
                    if (dy == 1 && !passable(level, cur.pos.above(2))) continue;
                    double g = cur.g + 1 + (dy != 0 ? 0.5 : 0);
                    if (g < best.getOrDefault(cand, Double.MAX_VALUE)) {
                        best.put(cand, g);
                        open.add(new Node(cand, g, g + h(cand, goal), cur));
                    }
                    break;
                }
            }
        }
        return new ArrayList<>();
    }

    private static double h(BlockPos a, BlockPos b) {
        return Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ()) + Math.abs(a.getY() - b.getY());
    }

    private static List<BlockPos> rebuild(Node n) {
        LinkedList<BlockPos> out = new LinkedList<>();
        for (; n != null; n = n.parent) out.addFirst(n.pos);
        return out;
    }

    private static boolean passable(Level level, BlockPos p) {
        return level.getBlockState(p).getCollisionShape(level, p).isEmpty() && level.getFluidState(p).isEmpty();
    }

    private static boolean standable(Level level, BlockPos p) {
        BlockPos below = p.below();
        return passable(level, p) && passable(level, p.above())
                && level.getBlockState(below).isFaceSturdy(level, below, Direction.UP);
    }
}

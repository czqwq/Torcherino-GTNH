package com.czqwq.Torcherino.util;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.WeakHashMap;

import net.minecraft.block.Block;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;

import com.czqwq.Torcherino.Config;
import com.czqwq.Torcherino.api.interfaces.ITileEntityTickAcceleration;
import com.czqwq.Torcherino.api.interfaces.ITorcherinoTile;

/**
 * Shared acceleration logic used by all Torcherino tile entities.
 * Provides tick budget control, overlap detection, and unified acceleration behavior.
 */
public final class AccelerationHelper {

    /** Shared Random instance to avoid allocation in hot loop. */
    private static final Random SHARED_RANDOM = new Random();

    /** Per-world tracking of accelerated positions to prevent overlap. */
    private static final Map<World, TickTracker> worldTrackers = new WeakHashMap<>();

    private AccelerationHelper() {}

    /**
     * Returns the {@link System#nanoTime()} deadline for a single torch tick, or
     * {@link #NO_DEADLINE} when the time budget is disabled.
     * <p>
     * This must be called <b>once per torch tick</b> (not per position): the budget
     * documented in {@link Config#tickBudgetNanos} is a per-torch-tick cap, and creating
     * it per position meant one torch covering a 9×3×9 area could legitimately spend
     * 243 × tickBudgetNanos in a single tick. A cutoff also lets the caller stop walking
     * its area entirely once the budget is spent, instead of starting futile work on every
     * remaining position.
     */
    public static long newTickDeadline() {
        return Config.enableTickBudget ? System.nanoTime() + Config.tickBudgetNanos : NO_DEADLINE;
    }

    /**
     * Deadline value meaning "no time budget".
     * <p>
     * Must be {@code Long.MAX_VALUE}, not {@code Long.MIN_VALUE}: {@link System#nanoTime()} has
     * an unspecified origin and may legitimately be <b>negative</b>, so it is not guaranteed to
     * be greater than {@code Long.MIN_VALUE}. A {@code MIN_VALUE} sentinel would trip the
     * "budget spent" branch on the very first position and silently disable all acceleration.
     */
    public static final long NO_DEADLINE = Long.MAX_VALUE;

    /**
     * Accelerate a single block position. Called from all torch types.
     *
     * @param world        the world
     * @param torchX       torch X coordinate (center, to skip self)
     * @param torchY       torch Y coordinate
     * @param torchZ       torch Z coordinate
     * @param timeRate     effective speed (already multiplied)
     * @param x            target block X
     * @param y            target block Y
     * @param z            target block Z
     * @param tickDeadline per-torch-tick deadline from {@link #newTickDeadline()}, or
     *                     {@link #NO_DEADLINE} to run without a budget
     */
    public static void accelerateAtPosition(World world, int torchX, int torchY, int torchZ, int timeRate, int x, int y,
        int z, long tickDeadline) {
        // Skip self
        if (x == torchX && y == torchY && z == torchZ) {
            return;
        }

        // Skip air before anything else. Inside World.updateEntities() the added-tile-entity
        // list is being iterated (World.field_147481_N == true), so World.getTileEntity() on
        // an air position costs a linear scan of that list, a chunk lookup and then *another*
        // linear scan before returning null — for a position that provably has no tile entity.
        // Since most of a torch's area is air, this is the single cheapest big win here.
        Block block = world.getBlock(x, y, z);
        if (block.isAir(world, x, y, z)) {
            return;
        }

        // Capture the metadata-specific tile capability once before overlap tracking. Ordinary
        // non-ticking blocks without tiles can never benefit from either operation.
        final int metadata = world.getBlockMetadata(x, y, z);
        final boolean hasTileEntity = block.hasTileEntity(metadata);
        final boolean randomTicks = block.getTickRandomly();
        if (!hasTileEntity && !randomTicks) return;

        // Overlap detection: only active when stacking acceleration is disabled.
        // Keep this before random ticks so the established fastest-wins ordering for
        // random-ticking blocks (including crops) does not change.
        final boolean useOverlap = !Config.enableStackingAcceleration && Config.enableOverlapDetection;

        if (useOverlap) {
            int existingSpeed = getPositionSpeed(world, x, y, z);
            if (existingSpeed >= timeRate) {
                return;
            }
        }

        // A completed final random tick must not suppress the tile's first update merely
        // because that final call crossed the deadline. The helper checks the budget before
        // each additional random tick and stops if the block changes or throws.
        if (randomTicks && !tickBlock(world, block, x, y, z, timeRate, tickDeadline)) return;

        // Recheck metadata after random ticking: a state change may add/remove a tile entity.
        if (!block.hasTileEntity(world.getBlockMetadata(x, y, z))) return;

        // Accelerate tile entity
        TileEntity tileEntity = world.getTileEntity(x, y, z);
        if (tileEntity == null || isTorcherinoTile(tileEntity) || tileEntity.isInvalid()) {
            return;
        }

        // Allow ITileEntityTickAcceleration implementations to be accelerated even when
        // canUpdate() returns false (e.g. Forestry multiblock parts which are ticked via controller)
        if (tileEntity instanceof ITileEntityTickAcceleration) {
            // Mark position with speed for fastest-wins overlap detection
            if (useOverlap) {
                markPositionAccelerated(world, x, y, z, timeRate);
            }
            try {
                if (((ITileEntityTickAcceleration) tileEntity).tickAcceleration(timeRate)) {
                    return;
                }
                // The interface contract explicitly allows a hook to decline acceleration and
                // request the ordinary updateEntity() fallback below (used by some GT machines).
            } catch (Exception ignored) {
                // Do not retry a partially executed compatibility hook through updateEntity().
                return;
            }
        }

        if (!tileEntity.canUpdate()) {
            return;
        }

        // Mark position with speed for fastest-wins overlap detection
        if (useOverlap) {
            markPositionAccelerated(world, x, y, z, timeRate);
        }

        // Fallback: call updateEntity() repeatedly
        for (int i = 0; i < timeRate; i++) {
            try {
                tileEntity.updateEntity();
            } catch (Exception ignored) {
                // Stop retrying a failing machine; preserve the remaining tick budget for others.
                return;
            }
            if (System.nanoTime() > tickDeadline) {
                return;
            }
        }
    }

    /**
     * Run random ticks until the requested rate is reached, the block changes, an exception
     * occurs, or the budget expires before another iteration. Expiry after the final tick does
     * not invalidate that completed work or suppress tile-entity acceleration at this position.
     */
    private static boolean tickBlock(World world, Block block, int x, int y, int z, int timeRate,
        long tickDeadline) {
        for (int i = 0; i < timeRate; i++) {
            if (i > 0 && System.nanoTime() > tickDeadline) return false;
            try {
                block.updateTick(world, x, y, z, SHARED_RANDOM);
            } catch (Exception ignored) {
                return false;
            }
            if (world.getBlock(x, y, z) != block) return false;
        }
        return true;
    }

    /**
     * Returns true if the given TileEntity is any type of Torcherino tile.
     * Uses ITorcherinoTile interface — all torch tile types implement it.
     * Used to prevent torches from accelerating each other (infinite recursion).
     */
    public static boolean isTorcherinoTile(TileEntity tile) {
        return tile instanceof ITorcherinoTile;
    }

    /**
     * Pack block coordinates into a single long for efficient storage in maps.
     * <p>
     * Layout is 26 bits X | 12 bits Y | 26 bits Z, which covers the whole coordinate range a
     * 1.7.10 {@code World} accepts (±30,000,000 in X/Z, 0–255 in Y) with room to spare.
     * <p>
     * The previous 21-bits-per-axis layout only covered ±2,097,151 and wrapped silently: a
     * position at x = 2,097,252 produced the exact same key as x = 100, so two far-apart
     * machines shared one overlap-detection entry and one of them was skipped as "already
     * accelerated". Far-out bases are unusual, but not unusual enough to silently lose
     * acceleration over.
     */
    private static long packPosition(int x, int y, int z) {
        return ((long) (x) & 0x3FFFFFFL) << 38 | ((long) (y) & 0xFFFL) << 26 | ((long) (z) & 0x3FFFFFFL);
    }

    /**
     * Returns the speed of the torch that previously accelerated this position this world tick,
     * or 0 if the position hasn't been accelerated yet this tick.
     * Used for "fastest wins" overlap detection.
     */
    private static int getPositionSpeed(World world, int x, int y, int z) {
        synchronized (worldTrackers) {
            TickTracker tracker = worldTrackers.get(world);
            if (tracker == null) return 0;
            long currentTick = world.getTotalWorldTime();
            if (tracker.worldTick != currentTick) {
                // New tick, clear tracking
                tracker.worldTick = currentTick;
                tracker.acceleratedPositions.clear();
                return 0;
            }
            Integer speed = tracker.acceleratedPositions.get(packPosition(x, y, z));
            return speed != null ? speed : 0;
        }
    }

    /**
     * Mark a position as having been accelerated this world tick, recording the speed
     * of the torch that accelerated it. A faster torch can override a slower one's claim.
     */
    private static void markPositionAccelerated(World world, int x, int y, int z, int speed) {
        synchronized (worldTrackers) {
            long currentTick = world.getTotalWorldTime();
            TickTracker tracker = worldTrackers.computeIfAbsent(world, w -> new TickTracker());
            if (tracker.worldTick != currentTick) {
                tracker.worldTick = currentTick;
                tracker.acceleratedPositions.clear();
            }
            tracker.acceleratedPositions.put(packPosition(x, y, z), speed);
        }
    }

    /**
     * Called periodically to clean up world trackers for unloaded worlds.
     * Should be called from updateEntity() when the world tick changes.
     */
    public static void cleanupWorldTrackers() {
        synchronized (worldTrackers) {
            worldTrackers.values()
                .removeIf(tracker -> {
                    // Remove trackers that are more than 2 ticks old
                    // (they'll be recreated if the world is still active)
                    return tracker.lastAccessTick > 0;
                });
        }
    }

    /**
     * Per-world tick state for fastest-wins overlap detection.
     * Maps packed position → speed of the torch that accelerated it.
     * A faster torch can override a slower one's entry; equal or slower is skipped.
     */
    private static class TickTracker {

        long worldTick = -1;
        long lastAccessTick = 0;
        final Map<Long, Integer> acceleratedPositions = new HashMap<>(256);
    }
}

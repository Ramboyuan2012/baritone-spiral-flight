/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.process;

import baritone.api.IBaritone;
import baritone.api.process.IBaritoneProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.Helper;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Creative-flight exploration driven by the saved chunks in Xaero's World Map.
 * <p>
 * The square [-R, R]^2 is split into small {@link #TILE_WIDTH_CHUNKS}-chunk
 * tiles. The tiles are visited in a snake (boustrophedon) order over the tile
 * grid, and inside each tile the unsearched stretches are swept in horizontal
 * rows {@link #ROW_SPACING_CHUNKS} (8) chunks apart. Because the tiles are
 * small, the flight turns around every tile instead of running in a straight
 * line across the whole square.
 * <p>
 * The tile plan is built on the background thread from Xaero's files plus the
 * in-memory capture prediction, and handed to the client thread as an
 * immutable {@link TilePlan}.
 */
public final class SpiralExploreProcess implements IBaritoneProcess, Helper {

    public static final int MAX_OUTER_RADIUS_CHUNKS = (Integer.MAX_VALUE - 1) / 2;
    public static final double BLOCKS_PER_CHUNK = 16.0;
    public static final int CAPTURE_RADIUS_CHUNKS = 4;
    public static final int CAPTURE_INTERVAL_TICKS = 20;
    /** Distance between neighbouring sweep rows in chunks: 9x9 footprint minus 1 chunk of overlap. */
    public static final int ROW_SPACING_CHUNKS = 2 * CAPTURE_RADIUS_CHUNKS;
    /** Side of one work tile in chunks. Small enough to turn back often. */
    public static final int TILE_WIDTH_CHUNKS = 16;
    private static final double MIN_SPEED = 0.1;
    private static final double MAX_SPEED = 20.0;
    private static final long SCAN_REFRESH_MS = 180L;

    private final IBaritone baritone;

    private volatile boolean active;
    private volatile int generation;
    private volatile String mapDirectory = "(not located yet)";
    private volatile int playerChunkX;
    private volatile int playerChunkZ;
    private volatile Set<Long> visitedChunks = ConcurrentHashMap.newKeySet();
    /** Tile ordinal the client wants planned. The scanner rebuilds its plan when this changes. */
    private volatile long requestedTile = -1L;
    private volatile TilePlan tilePlan;
    private volatile String scanError;
    private volatile String phase = "idle";

    private int outerRadiusChunks;
    private int spacingChunks;
    private int ringCount;
    private double altitude;
    private double speedBlocksPerSecond;
    private boolean clockwise;
    private Path gameDirectory;

    // Accessed only on the client thread.
    private long tileCount;
    private int tilesPerSide;
    private long sweepTile;
    private int sweepTileRow;
    private int sweepDir;
    private int[] intervalLo = new int[0];
    private int[] intervalHi = new int[0];
    private int intervalCount;
    private int intervalCursor;
    private boolean rowLoaded;
    private boolean hasFlyTarget;
    private int flyTargetChunkX;
    private int flyTargetChunkZ;
    private boolean flyTargetPartialLeg;
    private int ticksUntilNextCapture;
    private Thread scannerThread;

    public SpiralExploreProcess(IBaritone baritone) {
        this.baritone = baritone;
    }

    /**
     * Validates a requested explore run. There is no scan-area/chunk-count cap.
     * Outer radius and spacing must be whole numbers of chunks; the radius is
     * additionally bounded only by the 32-bit Minecraft chunk-coordinate range.
     */
    public static String validate(double outerRadiusChunks, double spacingChunks, double altitude, double speed) {
        if (!isWholeNumber(spacingChunks) || spacingChunks < 1.0) {
            return "spacing must be a positive whole number of chunks";
        }
        if (!isWholeNumber(outerRadiusChunks) || outerRadiusChunks < 1.0) {
            return "outerRadius must be a positive whole number of chunks";
        }
        if (outerRadiusChunks + 1.0E-9 < spacingChunks) {
            return "outerRadius must be at least one spacing";
        }
        if (outerRadiusChunks > MAX_OUTER_RADIUS_CHUNKS) {
            return "outerRadius exceeds the 32-bit chunk coordinate range";
        }
        if (!Double.isFinite(altitude)) {
            return "altitude must be a finite number";
        }
        if (!Double.isFinite(speed) || speed < MIN_SPEED || speed > MAX_SPEED) {
            return String.format(Locale.ROOT, "speed must be between %.1f and %.1f blocks/second", MIN_SPEED, MAX_SPEED);
        }
        return null;
    }

    private static boolean isWholeNumber(double value) {
        return Double.isFinite(value) && Math.abs(value - Math.rint(value)) < 1.0E-9;
    }

    public void start(int requestedOuterChunks, int spacingChunks, double altitude, double speedBlocksPerSecond, boolean clockwise, Path gameDirectory) {
        stopWorker();
        this.generation++;
        this.spacingChunks = spacingChunks;
        this.ringCount = requestedOuterChunks / spacingChunks;
        this.outerRadiusChunks = ringCount * spacingChunks;
        this.altitude = altitude;
        this.speedBlocksPerSecond = speedBlocksPerSecond;
        this.clockwise = clockwise;
        this.gameDirectory = gameDirectory;
        this.visitedChunks = ConcurrentHashMap.newKeySet();
        long side = (long) outerRadiusChunks * 2L + 1L;
        this.tilesPerSide = (int) ((side + TILE_WIDTH_CHUNKS - 1L) / TILE_WIDTH_CHUNKS);
        this.tileCount = (long) tilesPerSide * (long) tilesPerSide;
        this.sweepTile = 0L;
        this.sweepTileRow = 0;
        this.sweepDir = 1;
        this.intervalLo = new int[0];
        this.intervalHi = new int[0];
        this.intervalCount = 0;
        this.intervalCursor = 0;
        this.rowLoaded = false;
        this.hasFlyTarget = false;
        this.flyTargetPartialLeg = false;
        this.ticksUntilNextCapture = 0;
        this.requestedTile = -1L;
        this.tilePlan = null;
        this.scanError = null;
        this.phase = "waiting for Xaero scan";
        this.mapDirectory = "(not located yet)";
        this.active = true;
        final int workerGeneration = this.generation;
        scannerThread = new Thread(() -> scanLoop(workerGeneration), "Baritone-Spiral-Xaero-Scanner");
        scannerThread.setDaemon(true);
        scannerThread.start();
    }

    // ---- tile geometry (tile indices are derived from the snake-ordered ordinal) ----

    private int tileTz(long ordinal) {
        return (int) (ordinal / tilesPerSide);
    }

    private int tileTx(long ordinal) {
        long tz = ordinal / tilesPerSide;
        int pos = (int) (ordinal % tilesPerSide);
        return (tz & 1L) == 0L ? pos : tilesPerSide - 1 - pos;
    }

    private int tileXStart(int tx) {
        long x = -(long) outerRadiusChunks + (long) tx * TILE_WIDTH_CHUNKS;
        return (int) Math.max((long) -outerRadiusChunks, x);
    }

    private int tileXEnd(int tx) {
        long x = -(long) outerRadiusChunks + (long) tx * TILE_WIDTH_CHUNKS + TILE_WIDTH_CHUNKS - 1L;
        return (int) Math.min((long) outerRadiusChunks, x);
    }

    private int tileZStart(int tz) {
        long z = -(long) outerRadiusChunks + (long) tz * TILE_WIDTH_CHUNKS;
        return (int) Math.max((long) -outerRadiusChunks, z);
    }

    private int tileZEnd(int tz) {
        long z = -(long) outerRadiusChunks + (long) tz * TILE_WIDTH_CHUNKS + TILE_WIDTH_CHUNKS - 1L;
        return (int) Math.min((long) outerRadiusChunks, z);
    }

    private void scanLoop(int workerGeneration) {
        XaeroSurfaceMap map = null;
        int consecutiveErrors = 0;
        long lastPlannedTile = -1L;
        while (active && generation == workerGeneration && !Thread.currentThread().isInterrupted()) {
            try {
                if (map == null) {
                    map = new XaeroSurfaceMap(XaeroSurfaceMap.locateCurrent(gameDirectory));
                    mapDirectory = map.directory().toString();
                }
                map.beginScan();
                long requested = requestedTile;
                if (requested >= 0L && requested < tileCount && requested != lastPlannedTile) {
                    TilePlan plan = buildTilePlan(map, visitedChunks, workerGeneration, requested);
                    if (active && generation == workerGeneration) {
                        tilePlan = plan;
                        lastPlannedTile = requested;
                    }
                }
                scanError = null;
                consecutiveErrors = 0;
                Thread.sleep(SCAN_REFRESH_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                consecutiveErrors++;
                if (consecutiveErrors >= 3) {
                    if (active && generation == workerGeneration) {
                        scanError = "Xaero scan failed: " + t;
                    }
                }
                map = null;
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * Builds the per-row missing-interval plan for one tile.
     */
    private TilePlan buildTilePlan(XaeroSurfaceMap map, Set<Long> visited, int workerGeneration, long ordinal) {
        int tx = tileTx(ordinal);
        int tz = tileTz(ordinal);
        int xs = tileXStart(tx);
        int xe = tileXEnd(tx);
        int zs = tileZStart(tz);
        int ze = tileZEnd(tz);
        int rows = (ze - zs + 1 + 7) / 8;
        int[] zCenters = new int[rows];
        int[][] lo = new int[rows][];
        int[][] hi = new int[rows][];
        for (int k = 0; k < rows; k++) {
            int zCenter = zs + 4 + 8 * k;
            zCenters[k] = zCenter;
            int zLo = Math.max(-outerRadiusChunks, zCenter - CAPTURE_RADIUS_CHUNKS);
            int zHi = Math.min(outerRadiusChunks, zCenter + CAPTURE_RADIUS_CHUNKS);
            List<int[]> intervals = new ArrayList<>();
            boolean inRun = false;
            int runStart = 0;
            for (int x = xs; x <= xe; x++) {
                boolean missing = false;
                for (int z = zLo; z <= zHi; z++) {
                    if (isUnsearched(map, visited, x, z)) {
                        missing = true;
                        break;
                    }
                }
                if (missing) {
                    if (!inRun) {
                        inRun = true;
                        runStart = x;
                    }
                } else if (inRun) {
                    intervals.add(new int[]{runStart, x - 1});
                    inRun = false;
                }
            }
            if (inRun) {
                intervals.add(new int[]{runStart, xe});
            }
            List<int[]> merged = new ArrayList<>();
            for (int[] iv : intervals) {
                if (!merged.isEmpty()) {
                    int[] last = merged.get(merged.size() - 1);
                    if (iv[0] - last[1] <= 2 * CAPTURE_RADIUS_CHUNKS) {
                        last[1] = Math.max(last[1], iv[1]);
                        continue;
                    }
                }
                merged.add(new int[]{iv[0], iv[1]});
            }
            int[] thisLo = new int[merged.size()];
            int[] thisHi = new int[merged.size()];
            for (int i = 0; i < merged.size(); i++) {
                thisLo[i] = merged.get(i)[0];
                thisHi[i] = merged.get(i)[1];
            }
            lo[k] = thisLo;
            hi[k] = thisHi;
        }
        return new TilePlan(workerGeneration, ordinal, zCenters, lo, hi);
    }

    private boolean isUnsearched(XaeroSurfaceMap map, Set<Long> visited, int chunkX, int chunkZ) {
        if (Math.max(Math.abs((long) chunkX), Math.abs((long) chunkZ)) > outerRadiusChunks) {
            return false;
        }
        long key = XaeroSurfaceMap.pack(chunkX, chunkZ);
        if (visited.contains(key)) {
            return false;
        }
        try {
            return !map.isMapped(chunkX, chunkZ);
        } catch (java.io.IOException e) {
            // The outer catch in scanLoop handles repeated scan errors; treat
            // this cell as not a candidate for this pass.
            return false;
        }
    }

    private void stopWorker() {
        Thread worker = scannerThread;
        if (worker != null) {
            worker.interrupt();
        }
        scannerThread = null;
    }

    public boolean isRunning() {
        return active;
    }

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (!active) {
            return null;
        }
        LocalPlayer player = baritone.getPlayerContext().player();
        if (player == null || !player.isAlive()) {
            stop(false);
            return null;
        }
        if (!player.getAbilities().mayfly) {
            abort("Spiral exploration stopped: this player does not have creative-flight permission (mayFly is false)");
            return null;
        }
        if (!player.getAbilities().flying) {
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
        }

        Vec3 pos = player.position();
        double speedPerTick = speedBlocksPerSecond / 20.0;
        int pcx = Math.floorDiv((int) Math.floor(pos.x), 16);
        int pcz = Math.floorDiv((int) Math.floor(pos.z), 16);
        this.playerChunkX = pcx;
        this.playerChunkZ = pcz;
        visitedChunks.add(XaeroSurfaceMap.pack(pcx, pcz));
        // Xaero records a 9x9 chunk square around the player once per second.
        if (--ticksUntilNextCapture <= 0) {
            markCaptureFootprint(pcx, pcz);
            ticksUntilNextCapture = CAPTURE_INTERVAL_TICKS;
        }

        String error = scanError;
        if (error != null) {
            abort(error);
            return null;
        }

        if (hasFlyTarget) {
            boolean arrived = flyToward(player, pos, flyTargetChunkX * 16.0 + 8.0, flyTargetChunkZ * 16.0 + 8.0, speedPerTick);
            if (arrived) {
                hasFlyTarget = false;
                onTargetArrived();
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        return advanceSweep(player, pos, pcx, speedPerTick);
    }

    /**
     * Called when the current flight target is reached. A "partial leg" (from
     * inside an interval to its nearer end) does not finish the interval: the
     * next decision will fly to the other end and cover the rest.
     */
    private void onTargetArrived() {
        boolean partial = flyTargetPartialLeg;
        flyTargetPartialLeg = false;
        if (!partial) {
            intervalCursor += sweepDir;
        }
    }

    private PathingCommand advanceSweep(LocalPlayer player, Vec3 pos, int pcx, double speedPerTick) {
        while (true) {
            if (sweepTile >= tileCount) {
                complete();
                return null;
            }
            TilePlan plan = tilePlan;
            if (plan == null || plan.generation != generation || plan.tileOrdinal != sweepTile) {
                requestedTile = sweepTile;
                phase = String.format(Locale.ROOT, "scanning tile %d/%d", sweepTile + 1, tileCount);
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            if (!rowLoaded) {
                if (sweepTileRow >= plan.lo.length) {
                    // Tile finished, move to the next tile (snake order).
                    sweepTile++;
                    sweepTileRow = 0;
                    rowLoaded = false;
                    requestedTile = sweepTile;
                    continue;
                }
                intervalLo = plan.lo[sweepTileRow];
                intervalHi = plan.hi[sweepTileRow];
                intervalCount = intervalLo.length;
                if (intervalCount == 0) {
                    // This row band is fully covered; try the next row.
                    sweepTileRow++;
                    rowLoaded = false;
                    continue;
                }
                rowLoaded = true;
                int xs = tileXStart(tileTx(sweepTile));
                int xe = tileXEnd(tileTx(sweepTile));
                int sFirst = Math.max(xs, intervalLo[0] - CAPTURE_RADIUS_CHUNKS);
                int eLast = Math.min(xe, intervalHi[intervalCount - 1] + CAPTURE_RADIUS_CHUNKS);
                sweepDir = Math.abs((long) pcx - sFirst) <= Math.abs((long) pcx - eLast) ? 1 : -1;
                intervalCursor = sweepDir > 0 ? 0 : intervalCount - 1;
            }
            if (intervalCursor < 0 || intervalCursor >= intervalCount) {
                sweepTileRow++;
                rowLoaded = false;
                continue;
            }
            int index = intervalCursor;
            int zCenter = plan.zCenters[sweepTileRow];
            int xs = tileXStart(tileTx(sweepTile));
            int xe = tileXEnd(tileTx(sweepTile));
            int s = Math.max(xs, intervalLo[index] - CAPTURE_RADIUS_CHUNKS);
            int e = Math.min(xe, intervalHi[index] + CAPTURE_RADIUS_CHUNKS);
            int targetX;
            boolean partial;
            if (pcx <= s) {
                targetX = e;
                partial = false;
            } else if (pcx >= e) {
                targetX = s;
                partial = false;
            } else {
                partial = true;
                targetX = (pcx - s <= e - pcx) ? s : e;
            }
            flyTargetChunkX = targetX;
            flyTargetChunkZ = zCenter;
            hasFlyTarget = true;
            flyTargetPartialLeg = partial;
            phase = String.format(Locale.ROOT, "sweeping tile %d/%d row %d/%d %s, interval %d/%d, target chunk (%d,%d)", sweepTile + 1, tileCount, sweepTileRow + 1, plan.lo.length, sweepDir > 0 ? "+x" : "-x", index + 1, intervalCount, targetX, zCenter);
            boolean arrived = flyToward(player, pos, targetX * 16.0 + 8.0, zCenter * 16.0 + 8.0, speedPerTick);
            if (arrived) {
                hasFlyTarget = false;
                onTargetArrived();
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
    }

    /**
     * Marks the 9x9 chunk footprint Xaero captures around the player once per
     * second. This is only an in-memory prediction used for decisions; it
     * never writes or modifies Xaero's files.
     */
    private void markCaptureFootprint(int centerChunkX, int centerChunkZ) {
        for (int dx = -CAPTURE_RADIUS_CHUNKS; dx <= CAPTURE_RADIUS_CHUNKS; dx++) {
            for (int dz = -CAPTURE_RADIUS_CHUNKS; dz <= CAPTURE_RADIUS_CHUNKS; dz++) {
                visitedChunks.add(XaeroSurfaceMap.pack(centerChunkX + dx, centerChunkZ + dz));
            }
        }
    }

    /**
     * @return true when the tick's velocity reaches the requested point.
     */
    private boolean flyToward(LocalPlayer player, Vec3 pos, double targetX, double targetZ, double speedPerTick) {
        double dx = targetX - pos.x;
        double dz = targetZ - pos.z;
        double distance = Math.hypot(dx, dz);
        double vx;
        double vz;
        boolean arrived = distance <= speedPerTick;
        if (arrived) {
            vx = dx;
            vz = dz;
        } else {
            vx = dx / distance * speedPerTick;
            vz = dz / distance * speedPerTick;
        }
        applyFlightVelocity(player, vx, vz, verticalVelocity(pos.y, speedPerTick), speedPerTick);
        return arrived;
    }

    private double verticalVelocity(double currentY, double speedPerTick) {
        double error = altitude - currentY;
        double maxVertical = Math.min(0.25, speedPerTick * 0.75);
        return Math.abs(error) < 0.01 ? 0.0 : clamp(error * 0.05, -maxVertical, maxVertical);
    }

    private static void applyFlightVelocity(LocalPlayer player, double vx, double vz, double vy, double speedPerTick) {
        player.setDeltaMovement(vx, vy, vz);
        if (Math.abs(vx) + Math.abs(vz) > 1.0E-9) {
            player.setYRot((float) Math.toDegrees(Math.atan2(-vx, vz)));
        }
        player.setXRot((float) -Math.toDegrees(Math.atan2(vy, speedPerTick)));
    }

    private void abort(String message) {
        stop(true);
        logDirect(message);
    }

    private void complete() {
        stop(true);
        logDirect(String.format(Locale.ROOT, "Auto spiral exploration finished: swept square radius %d chunks in %d tiles, no unsearched surface chunks remain.", outerRadiusChunks, tileCount));
    }

    private void stop(boolean zeroVelocity) {
        active = false;
        generation++;
        phase = "stopped";
        stopWorker();
        if (zeroVelocity) {
            LocalPlayer player = baritone.getPlayerContext().player();
            if (player != null) {
                player.setDeltaMovement(0.0, 0.0, 0.0);
            }
        }
    }

    public String status() {
        if (!active) {
            return "Auto spiral exploration is not running";
        }
        TilePlan plan = tilePlan;
        String planState;
        if (scanError != null) {
            planState = "ERROR " + scanError;
        } else if (plan == null || plan.generation != generation || plan.tileOrdinal != sweepTile) {
            planState = "waiting for tile scan";
        } else {
            int tx = tileTx(sweepTile);
            int tz = tileTz(sweepTile);
            int rowIndex = Math.min(sweepTileRow, plan.lo.length - 1);
            int zc = plan.lo.length == 0 ? 0 : plan.zCenters[Math.max(0, rowIndex)];
            int nIntervals = plan.lo.length == 0 ? 0 : plan.lo[Math.max(0, rowIndex)].length;
            planState = String.format(Locale.ROOT, "tile=%d/%d (tx=%d,tz=%d) row=%d/%d z=%d intervals=%d cursor=%d dir=%s", sweepTile + 1, tileCount, tx, tz, sweepTileRow + 1, plan.lo.length, zc, nIntervals, intervalCursor, sweepDir > 0 ? "+x" : "-x");
        }
        String target = "(none)";
        if (hasFlyTarget) {
            target = String.format(Locale.ROOT, "chunk center=(%.0f, %.0f) block", flyTargetChunkX * 16.0 + 8.0, flyTargetChunkZ * 16.0 + 8.0);
        }
        return String.format(Locale.ROOT, "Auto spiral: phase=%s, %s, target=%s, visitedOverlay=%d, capture=9x9 chunks per %d ticks, tileWidth=%d chunks, rowSpacing=%d chunks, radius=%d chunks, spacing=%d chunks, outer=%d chunks (%d rings), Y=%.2f, speed=%.2f blocks/s, direction=%s, XaeroFolder=%s",
                phase, planState, target, visitedChunks.size(), CAPTURE_INTERVAL_TICKS, TILE_WIDTH_CHUNKS, ROW_SPACING_CHUNKS, outerRadiusChunks, spacingChunks, outerRadiusChunks, ringCount,
                altitude, speedBlocksPerSecond, clockwise ? "cw" : "ccw", mapDirectory);
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    @Override
    public boolean isTemporary() {
        return false;
    }

    @Override
    public void onLostControl() {
        boolean wasActive = active;
        stop(wasActive);
    }

    @Override
    public double priority() {
        return 100.0;
    }

    @Override
    public String displayName0() {
        return "Xaero Auto-Explore Spiral";
    }

    private static final class TilePlan {
        final int generation;
        final long tileOrdinal;
        final int[] zCenters;
        final int[][] lo;
        final int[][] hi;

        TilePlan(int generation, long tileOrdinal, int[] zCenters, int[][] lo, int[][] hi) {
            this.generation = generation;
            this.tileOrdinal = tileOrdinal;
            this.zCenters = zCenters;
            this.lo = lo;
            this.hi = hi;
        }
    }
}

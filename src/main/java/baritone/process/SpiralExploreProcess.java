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
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Creative-flight exploration driven by the saved chunks in Xaero's World Map.
 * <p>
 * The background worker reads Xaero's surface region files. The logical scan
 * order is the unit-step square spiral over every 16x16 chunk in the square
 * [-R, R]^2. For the next 125 chunks from {@link #scanCursor}:
 * <ul>
 *     <li>if more than 75% are unsearched, keep flying the normal coarse
 *     spiral trajectory;</li>
 *     <li>otherwise navigate directly to the center of the next unsearched
 *     chunk. After arriving, continue scanning after that chunk.</li>
 * </ul>
 * A chunk counts as searched when Xaero has a persisted surface tile for it
 * or when the player has entered that chunk during this run (an overlay that
 * bridges Xaero's delayed disk writes).
 * <p>
 * Neither the scan sequence nor the normal-flight route is stored as an
 * array. Both coordinates are derived analytically from their index, so the
 * scan area is not subject to an arbitrary chunk-count limit and does not use
 * memory proportional to the square of the radius.
 */
public final class SpiralExploreProcess implements IBaritoneProcess, Helper {

    public static final int LOOKAHEAD_CHUNKS = 125;
    public static final int MAX_OUTER_RADIUS_CHUNKS = (Integer.MAX_VALUE - 1) / 2;
    public static final double BLOCKS_PER_CHUNK = 16.0;
    public static final int CAPTURE_RADIUS_CHUNKS = 4;
    public static final int CAPTURE_INTERVAL_TICKS = 20;
    private static final double MIN_SPEED = 0.1;
    private static final double MAX_SPEED = 20.0;
    private static final long SCAN_REFRESH_MS = 180L;
    private static final int[] DIR_X = {1, 0, -1, 0};
    private static final int[] DIR_Z_CLOCKWISE = {0, 1, 0, -1};

    private final IBaritone baritone;

    private volatile boolean active;
    private volatile int generation;
    private volatile long scanCursor;
    private volatile long totalScanChunks;
    private volatile Set<Long> visitedChunks = ConcurrentHashMap.newKeySet();
    private volatile ScanSnapshot snapshot;
    private volatile String mapDirectory = "(not located yet)";

    private int outerRadiusChunks;
    private int spacingChunks;
    private int ringCount;
    private double altitude;
    private double speedBlocksPerSecond;
    private boolean clockwise;
    private Path gameDirectory;

    // Normal coarse spiral state, generated one corner at a time. Accessed
    // only on the client thread.
    private long totalRouteLegs;
    private long nextRouteLeg;
    private int routeChunkX;
    private int routeChunkZ;
    private boolean routeAvailable;
    private long routeWaypointsPassed;

    // Accessed only on the client thread.
    private long sparseTargetIndex = -1L;
    private long dwellTargetIndex = -1L;
    private int dwellTicks;
    private int ticksUntilNextCapture;
    private boolean denseMode;
    private volatile String phase = "idle";
    private Thread scannerThread;

    public SpiralExploreProcess(IBaritone baritone) {
        this.baritone = baritone;
    }

    /**
     * Validates a requested explore run. There is no scan-area/chunk-count cap.
     * Outer radius and spacing must be whole numbers of chunks; the radius is
     * additionally bounded only by the 32-bit Minecraft chunk-coordinate and
     * 64-bit spiral-index number ranges.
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
            return "outerRadius exceeds the 32-bit chunk coordinate / 64-bit scan index range";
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
        this.scanCursor = 0L;
        long side = (long) outerRadiusChunks * 2L + 1L;
        this.totalScanChunks = side * side;
        this.totalRouteLegs = (long) ringCount * 4L;
        this.nextRouteLeg = 0L;
        this.routeChunkX = 0;
        this.routeChunkZ = 0;
        this.routeAvailable = true;
        this.routeWaypointsPassed = 0;
        this.sparseTargetIndex = -1L;
        this.dwellTargetIndex = -1L;
        this.dwellTicks = 0;
        // Xaero has normally already captured the area around the player
        // before the command is used. Take the first 9x9 sample immediately.
        this.ticksUntilNextCapture = 0;
        this.denseMode = false;
        this.phase = "waiting for Xaero scan";
        this.snapshot = null;
        this.mapDirectory = "(not located yet)";
        this.active = true;
        final int workerGeneration = this.generation;
        scannerThread = new Thread(() -> scanLoop(workerGeneration), "Baritone-Spiral-Xaero-Scanner");
        scannerThread.setDaemon(true);
        scannerThread.start();
    }

    private int zSign() {
        return clockwise ? 1 : -1;
    }

    /**
     * Unit-step square-spiral index -> chunk coordinate.
     * Index 0 is (0,0); ring r starts at (r, -(r-1)) for clockwise.
     */
    private long chunkAt(long index) {
        if (index == 0L) {
            return XaeroSurfaceMap.pack(0, 0);
        }
        long squareRoot = (long) Math.sqrt((double) index);
        while ((squareRoot + 1L) * (squareRoot + 1L) <= index) {
            squareRoot++;
        }
        while (squareRoot * squareRoot > index) {
            squareRoot--;
        }
        long r = (squareRoot + 1L) / 2L;
        long ringStart = (2L * r - 1L) * (2L * r - 1L);
        long k = index - ringStart;
        long x;
        long z;
        if (k < 2L * r) {
            x = r;
            z = -r + 1L + k;
        } else if (k < 4L * r) {
            long kk = k - 2L * r;
            x = r - 1L - kk;
            z = r;
        } else if (k < 6L * r) {
            long kk = k - 4L * r;
            x = -r;
            z = r - 1L - kk;
        } else {
            long kk = k - 6L * r;
            x = -r + 1L + kk;
            z = -r;
        }
        if (!clockwise) {
            z = -z;
        }
        return XaeroSurfaceMap.pack((int) x, (int) z);
    }

    /**
     * Chunk coordinate -> unit-step square-spiral index (inverse of chunkAt).
     */
    private long spiralIndex(int x, int z) {
        int mirroredZ = clockwise ? z : -z;
        if (x == 0 && mirroredZ == 0) {
            return 0L;
        }
        long r = Math.max(Math.abs((long) x), Math.abs((long) mirroredZ));
        long ringStart = (2L * r - 1L) * (2L * r - 1L);
        long k;
        if (x == r && mirroredZ > -r) {
            k = mirroredZ + r - 1L;
        } else if (mirroredZ == r) {
            k = 3L * r - 1L - x;
        } else if (x == -r) {
            k = 5L * r - 1L - mirroredZ;
        } else {
            k = 7L * r - 1L + x;
        }
        return ringStart + k;
    }

    /**
     * Generates the next coarse normal-spiral corner in O(1).
     */
    private void advanceRoute() {
        if (nextRouteLeg >= totalRouteLegs) {
            routeAvailable = false;
            return;
        }
        int direction = (int) (nextRouteLeg % 4L);
        long length = (long) spacingChunks * (nextRouteLeg / 2L + 1L);
        routeChunkX = (int) (routeChunkX + DIR_X[direction] * length);
        routeChunkZ = (int) (routeChunkZ + DIR_Z_CLOCKWISE[direction] * zSign() * length);
        nextRouteLeg++;
        routeWaypointsPassed++;
        routeAvailable = true;
    }

    private void advanceRouteToCursor() {
        while (routeAvailable && spiralIndex(routeChunkX, routeChunkZ) < scanCursor) {
            advanceRoute();
        }
    }

    private void scanLoop(int workerGeneration) {
        XaeroSurfaceMap map = null;
        int consecutiveErrors = 0;
        while (active && generation == workerGeneration && !Thread.currentThread().isInterrupted()) {
            try {
                if (map == null) {
                    map = new XaeroSurfaceMap(XaeroSurfaceMap.locateCurrent(gameDirectory));
                    mapDirectory = map.directory().toString();
                }
                map.beginScan();
                long cursor = Math.max(0L, Math.min(scanCursor, totalScanChunks));
                int windowLength = (int) Math.min((long) LOOKAHEAD_CHUNKS, totalScanChunks - cursor);
                Set<Long> visited = visitedChunks;
                int missingInWindow = 0;
                long nextMissing = -1L;
                long windowEnd = cursor + windowLength;
                for (long i = cursor; i < totalScanChunks; i++) {
                    long key = chunkAt(i);
                    boolean searched = visited.contains(key) || map.isMapped(XaeroSurfaceMap.unpackX(key), XaeroSurfaceMap.unpackZ(key));
                    if (!searched) {
                        if (i < windowEnd) {
                            missingInWindow++;
                        }
                        if (nextMissing == -1L) {
                            nextMissing = i;
                        }
                    }
                    // The decision only needs the 125-chunk window and the
                    // first missing index. Never walk the rest of a huge
                    // uncapped range just to refresh one snapshot.
                    if (i + 1L >= windowEnd && nextMissing != -1L) {
                        break;
                    }
                }
                if (active && generation == workerGeneration) {
                    snapshot = new ScanSnapshot(workerGeneration, cursor, windowLength, missingInWindow, nextMissing, null);
                }
                consecutiveErrors = 0;
                Thread.sleep(SCAN_REFRESH_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                consecutiveErrors++;
                if (consecutiveErrors >= 3) {
                    if (active && generation == workerGeneration) {
                        snapshot = new ScanSnapshot(workerGeneration, scanCursor, 0, 0, -1L, "Xaero scan failed: " + t.getMessage());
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
        int playerChunkX = Math.floorDiv((int) Math.floor(pos.x), 16);
        int playerChunkZ = Math.floorDiv((int) Math.floor(pos.z), 16);
        visitedChunks.add(XaeroSurfaceMap.pack(playerChunkX, playerChunkZ));
        // Xaero records a 9x9 chunk square around the player once per second.
        // Model that footprint in the in-memory overlay at the same cadence.
        if (--ticksUntilNextCapture <= 0) {
            markCaptureFootprint(playerChunkX, playerChunkZ);
            ticksUntilNextCapture = CAPTURE_INTERVAL_TICKS;
        }

        ScanSnapshot current = snapshot;
        if (current != null && current.generation == generation && current.error != null) {
            abort(current.error);
            return null;
        }

        if (dwellTargetIndex >= 0L) {
            long targetIndex = dwellTargetIndex;
            long key = chunkAt(targetIndex);
            int targetChunkX = XaeroSurfaceMap.unpackX(key);
            int targetChunkZ = XaeroSurfaceMap.unpackZ(key);
            // Stay on the missing chunk's center for a full capture interval
            // so Xaero actually samples a 9x9 square there.
            flyToward(player, pos, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0, speedPerTick);
            dwellTicks++;
            if (dwellTicks >= CAPTURE_INTERVAL_TICKS) {
                markCaptureFootprint(targetChunkX, targetChunkZ);
                visitedChunks.add(key);
                dwellTargetIndex = -1L;
                dwellTicks = 0;
                scanCursor = targetIndex + 1L;
                advanceRouteToCursor();
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (sparseTargetIndex >= 0L) {
            long targetIndex = sparseTargetIndex;
            long key = chunkAt(targetIndex);
            int targetChunkX = XaeroSurfaceMap.unpackX(key);
            int targetChunkZ = XaeroSurfaceMap.unpackZ(key);
            boolean arrived = flyToward(player, pos, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0, speedPerTick);
            if (arrived) {
                sparseTargetIndex = -1L;
                dwellTargetIndex = targetIndex;
                dwellTicks = 0;
                phase = "capturing 9x9 at target (dwell)";
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (current == null || current.generation != generation || current.cursor != scanCursor) {
            phase = "waiting for Xaero scan";
            // Do not write a zero velocity every tick while waiting: that
            // would also trap the player and make rotation/mouse input feel
            // disabled. Leave normal control alone until a snapshot is ready.
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (scanCursor >= totalScanChunks) {
            complete();
            return null;
        }

        boolean dense = current.windowLength == LOOKAHEAD_CHUNKS && current.missingInWindow * 4 > LOOKAHEAD_CHUNKS * 3;
        if (dense) {
            advanceRouteToCursor();
        }
        if (dense && routeAvailable) {
            denseMode = true;
            phase = "dense window -> normal spiral";
            boolean arrived = flyToward(player, pos, routeChunkX * 16.0 + 8.0, routeChunkZ * 16.0 + 8.0, speedPerTick);
            if (arrived) {
                advanceRoute();
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        denseMode = false;
        if (current.nextMissingIndex < 0L) {
            complete();
            return null;
        }
        long targetIndex = current.nextMissingIndex;
        sparseTargetIndex = targetIndex;
        scanCursor = targetIndex;
        phase = "sparse missing chunk -> center";
        long targetKey = chunkAt(targetIndex);
        int targetChunkX = XaeroSurfaceMap.unpackX(targetKey);
        int targetChunkZ = XaeroSurfaceMap.unpackZ(targetKey);
        boolean arrived = flyToward(player, pos, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0, speedPerTick);
        if (arrived) {
            sparseTargetIndex = -1L;
            dwellTargetIndex = targetIndex;
            dwellTicks = 0;
            phase = "capturing 9x9 at target (dwell)";
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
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
        logDirect(String.format(Locale.ROOT, "Auto spiral exploration finished: scanned square radius %d chunks, %d chunks in scan order, no unsearched surface chunks remain.", outerRadiusChunks, totalScanChunks));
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
        ScanSnapshot s = snapshot;
        String scanState;
        if (s == null || s.generation != generation) {
            scanState = "waiting for background scan";
        } else if (s.error != null) {
            scanState = "ERROR " + s.error;
        } else {
            scanState = String.format(Locale.ROOT, "window=%d chunks, unsearched=%d, searched=%d, nextMissingIndex=%d", s.windowLength, s.missingInWindow, s.windowLength - s.missingInWindow, s.nextMissingIndex);
        }
        String target = "(none)";
        if (sparseTargetIndex >= 0L) {
            long key = chunkAt(sparseTargetIndex);
            target = String.format(Locale.ROOT, "sparse chunk center=(%.0f, %.0f) block", XaeroSurfaceMap.unpackX(key) * 16.0 + 8.0, XaeroSurfaceMap.unpackZ(key) * 16.0 + 8.0);
        } else if (dwellTargetIndex >= 0L) {
            target = String.format(Locale.ROOT, "capturing 9x9 at chunk index %d (dwell %d/%d ticks)", dwellTargetIndex, dwellTicks, CAPTURE_INTERVAL_TICKS);
        } else if (denseMode && routeAvailable) {
            target = String.format(Locale.ROOT, "normal spiral corner chunk=(%d, %d)", routeChunkX, routeChunkZ);
        }
        String mode = dwellTargetIndex >= 0L ? "dwell" : denseMode ? "dense" : "sparse";
        return String.format(Locale.ROOT, "Auto spiral: phase=%s, cursor=%d/%d, %s, target=%s, waypointsPassed=%d, visitedOverlay=%d, capture=9x9 chunks per %d ticks, mode=%s, radius=%d chunks, spacing=%d chunks, outer=%d chunks (%d rings), Y=%.2f, speed=%.2f blocks/s, direction=%s, XaeroFolder=%s",
                phase, scanCursor, totalScanChunks, scanState, target, routeWaypointsPassed, visitedChunks.size(), CAPTURE_INTERVAL_TICKS, mode, outerRadiusChunks, spacingChunks, outerRadiusChunks, ringCount,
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

    private static final class ScanSnapshot {
        final int generation;
        final long cursor;
        final int windowLength;
        final int missingInWindow;
        final long nextMissingIndex;
        final String error;

        ScanSnapshot(int generation, long cursor, int windowLength, int missingInWindow, long nextMissingIndex, String error) {
            this.generation = generation;
            this.cursor = cursor;
            this.windowLength = windowLength;
            this.missingInWindow = missingInWindow;
            this.nextMissingIndex = nextMissingIndex;
            this.error = error;
        }
    }
}

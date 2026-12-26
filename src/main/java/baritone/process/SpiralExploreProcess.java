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
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Locale;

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
 */
public final class SpiralExploreProcess implements IBaritoneProcess, Helper {

    public static final int LOOKAHEAD_CHUNKS = 125;
    public static final int MAX_SCAN_CHUNKS = 1_500_000;
    public static final double BLOCKS_PER_CHUNK = 16.0;
    private static final double MIN_SPEED = 0.1;
    private static final double MAX_SPEED = 20.0;
    private static final long SCAN_REFRESH_MS = 180L;

    private final IBaritone baritone;

    private volatile boolean active;
    private volatile int generation;
    private volatile int scanCursor;
    private volatile Set<Long> visitedChunks = ConcurrentHashMap.newKeySet();
    private volatile ScanSnapshot snapshot;
    private volatile String mapDirectory = "(not located yet)";

    private long[] scanChunks;
    private int[] routeChunkX;
    private int[] routeChunkZ;
    private int[] routeScanIndex;
    private int outerRadiusChunks;
    private int spacingChunks;
    private int ringCount;
    private double altitude;
    private double speedBlocksPerSecond;
    private boolean clockwise;
    private Path gameDirectory;

    // Accessed only on the client thread.
    private int routeWaypointIndex;
    private int sparseTargetIndex = -1;
    private boolean denseMode;
    private volatile String phase = "idle";
    private Thread scannerThread;

    public SpiralExploreProcess(IBaritone baritone) {
        this.baritone = baritone;
    }

    /**
     * Validates a requested explore run. Outer radius and spacing must be whole
     * numbers of chunks so that every route corner is an exact chunk center.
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
        long side = (long) (Math.floor(outerRadiusChunks) * 2L + 1L);
        if (side * side > MAX_SCAN_CHUNKS) {
            return "scan area is too large (" + (side * side) + " chunks); maximum is " + MAX_SCAN_CHUNKS + " chunks";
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
        this.scanCursor = 0;
        this.routeWaypointIndex = 0;
        this.sparseTargetIndex = -1;
        this.denseMode = false;
        this.phase = "waiting for Xaero scan";
        this.snapshot = null;
        this.mapDirectory = "(not located yet)";
        buildGeometry();
        this.active = true;
        final int workerGeneration = this.generation;
        scannerThread = new Thread(() -> scanLoop(workerGeneration), "Baritone-Spiral-Xaero-Scanner");
        scannerThread.setDaemon(true);
        scannerThread.start();
    }

    private void buildGeometry() {
        int side = outerRadiusChunks * 2 + 1;
        int total = side * side;
        scanChunks = new long[total];

        int[] dirX = {1, 0, -1, 0};
        int[] dirZ = clockwise ? new int[]{0, 1, 0, -1} : new int[]{0, -1, 0, 1};
        int x = 0;
        int z = 0;
        int index = 0;
        scanChunks[index++] = XaeroSurfaceMap.pack(x, z);
        int leg = 0;
        while (index < total) {
            int length = leg / 2 + 1;
            int direction = leg % 4;
            for (int step = 0; step < length && index < total; step++) {
                x += dirX[direction];
                z += dirZ[direction];
                scanChunks[index++] = XaeroSurfaceMap.pack(x, z);
            }
            leg++;
        }

        // Coarse spiral flight corners, measured in chunk coordinates.
        int legCount = ringCount * 4;
        routeChunkX = new int[legCount + 1];
        routeChunkZ = new int[legCount + 1];
        int rx = 0;
        int rz = 0;
        routeChunkX[0] = 0;
        routeChunkZ[0] = 0;
        for (int i = 0; i < legCount; i++) {
            int length = spacingChunks * (i / 2 + 1);
            int direction = i % 4;
            rx += dirX[direction] * length;
            rz += dirZ[direction] * length;
            routeChunkX[i + 1] = rx;
            routeChunkZ[i + 1] = rz;
        }

        // Locate each coarse corner in the unit-spiral scan order. The corners
        // are a subsequence of the unit spiral in the same direction.
        Map<Long, Integer> pending = new HashMap<>();
        for (int i = 0; i < routeChunkX.length; i++) {
            pending.put(XaeroSurfaceMap.pack(routeChunkX[i], routeChunkZ[i]), i);
        }
        routeScanIndex = new int[routeChunkX.length];
        java.util.Arrays.fill(routeScanIndex, -1);
        for (int i = 0; i < scanChunks.length && !pending.isEmpty(); i++) {
            Integer routeIndex = pending.remove(scanChunks[i]);
            if (routeIndex != null) {
                routeScanIndex[routeIndex] = i;
            }
        }
        if (!pending.isEmpty()) {
            throw new IllegalStateException("Internal geometry error: coarse waypoint is outside scan spiral");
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
                int cursor = Math.max(0, Math.min(scanCursor, scanChunks.length));
                int windowLength = Math.min(LOOKAHEAD_CHUNKS, scanChunks.length - cursor);
                Set<Long> visited = visitedChunks;
                int missingInWindow = 0;
                int nextMissing = -1;
                for (int i = cursor; i < scanChunks.length; i++) {
                    long key = scanChunks[i];
                    boolean searched = visited.contains(key) || map.isMapped(XaeroSurfaceMap.unpackX(key), XaeroSurfaceMap.unpackZ(key));
                    if (!searched) {
                        if (i < cursor + windowLength) {
                            missingInWindow++;
                        }
                        if (nextMissing == -1) {
                            nextMissing = i;
                        }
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
                        snapshot = new ScanSnapshot(workerGeneration, scanCursor, 0, 0, -1, "Xaero scan failed: " + t.getMessage());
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

        ScanSnapshot current = snapshot;
        if (current != null && current.generation == generation && current.error != null) {
            abort(current.error);
            return null;
        }

        if (sparseTargetIndex >= 0) {
            int targetIndex = sparseTargetIndex;
            int targetChunkX = XaeroSurfaceMap.unpackX(scanChunks[targetIndex]);
            int targetChunkZ = XaeroSurfaceMap.unpackZ(scanChunks[targetIndex]);
            boolean arrived = flyToward(player, pos, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0, speedPerTick);
            if (arrived) {
                visitedChunks.add(scanChunks[targetIndex]);
                sparseTargetIndex = -1;
                scanCursor = targetIndex + 1;
                advanceRouteToCursor();
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (current == null || current.generation != generation || current.cursor != scanCursor) {
            phase = "waiting for Xaero scan";
            applyFlightVelocity(player, 0.0, 0.0, verticalVelocity(pos.y, speedPerTick), speedPerTick);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (scanCursor >= scanChunks.length) {
            complete();
            return null;
        }

        boolean dense = current.windowLength == LOOKAHEAD_CHUNKS && current.missingInWindow * 4 > LOOKAHEAD_CHUNKS * 3;
        if (dense && routeWaypointIndex < routeChunkX.length) {
            denseMode = true;
            phase = "dense window -> normal spiral";
            int targetChunkX = routeChunkX[routeWaypointIndex];
            int targetChunkZ = routeChunkZ[routeWaypointIndex];
            boolean arrived = flyToward(player, pos, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0, speedPerTick);
            if (arrived) {
                routeWaypointIndex++;
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        denseMode = false;
        if (current.nextMissingIndex < 0) {
            complete();
            return null;
        }
        int targetIndex = current.nextMissingIndex;
        sparseTargetIndex = targetIndex;
        scanCursor = targetIndex;
        phase = "sparse missing chunk -> center";
        int targetChunkX = XaeroSurfaceMap.unpackX(scanChunks[targetIndex]);
        int targetChunkZ = XaeroSurfaceMap.unpackZ(scanChunks[targetIndex]);
        boolean arrived = flyToward(player, pos, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0, speedPerTick);
        if (arrived) {
            visitedChunks.add(scanChunks[targetIndex]);
            sparseTargetIndex = -1;
            scanCursor = targetIndex + 1;
            advanceRouteToCursor();
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private void advanceRouteToCursor() {
        while (routeWaypointIndex < routeScanIndex.length && routeScanIndex[routeWaypointIndex] < scanCursor) {
            routeWaypointIndex++;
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
        logDirect(String.format(Locale.ROOT, "Auto spiral exploration finished: scanned square radius %d chunks, %d chunks in scan order, no unsearched surface chunks remain.", outerRadiusChunks, scanChunks.length));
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
        int total = scanChunks == null ? 0 : scanChunks.length;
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
        if (sparseTargetIndex >= 0) {
            target = String.format(Locale.ROOT, "sparse chunk center=(%.0f, %.0f) block", XaeroSurfaceMap.unpackX(scanChunks[sparseTargetIndex]) * 16.0 + 8.0, XaeroSurfaceMap.unpackZ(scanChunks[sparseTargetIndex]) * 16.0 + 8.0);
        } else if (denseMode && routeWaypointIndex < routeChunkX.length) {
            target = String.format(Locale.ROOT, "normal spiral corner chunk=(%d, %d)", routeChunkX[routeWaypointIndex], routeChunkZ[routeWaypointIndex]);
        }
        return String.format(Locale.ROOT, "Auto spiral: phase=%s, cursor=%d/%d, %s, target=%s, visitedOverlay=%d, mode=%s, radius=%d chunks, spacing=%d chunks, outer=%d chunks (%d rings), Y=%.2f, speed=%.2f blocks/s, direction=%s, XaeroFolder=%s",
                phase, scanCursor, total, scanState, target, visitedChunks.size(), denseMode ? "dense" : "sparse", outerRadiusChunks, spacingChunks, outerRadiusChunks, ringCount,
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
        final int cursor;
        final int windowLength;
        final int missingInWindow;
        final int nextMissingIndex;
        final String error;

        ScanSnapshot(int generation, int cursor, int windowLength, int missingInWindow, int nextMissingIndex, String error) {
            this.generation = generation;
            this.cursor = cursor;
            this.windowLength = windowLength;
            this.missingInWindow = missingInWindow;
            this.nextMissingIndex = nextMissingIndex;
            this.error = error;
        }
    }
}

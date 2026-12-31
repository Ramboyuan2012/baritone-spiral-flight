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
 * Map-fill mode: before each trip, searches outward from the player's current
 * chunk in expanding Chebyshev rings for the nearest chunk that Xaero has no
 * surface data for (ties are resolved by Euclidean distance to the player's
 * chunk). It then flies directly to that chunk's center, docks there for one
 * second (so Xaero's centered 9x9 capture is taken), and repeats the search
 * from the new position after docking.
 * <p>
 * Unlike {@link SpiralExploreProcess} (which traces and expands the current
 * boundary), this mode is meant to patch holes left inside an already
 * explored area. It is deliberately simple and does not try to be efficient.
 */
public final class SpiralFillProcess implements IBaritoneProcess, Helper {

    public static final int MAX_OUTER_RADIUS_CHUNKS = (Integer.MAX_VALUE - 1) / 2;
    public static final double BLOCKS_PER_CHUNK = 16.0;
    public static final int CAPTURE_RADIUS_CHUNKS = 4;
    public static final int CAPTURE_INTERVAL_TICKS = 20;
    private static final double MIN_SPEED = 0.1;
    private static final double MAX_SPEED = 20.0;
    private static final long SCAN_REFRESH_MS = 180L;
    /** Ticks to wait for the server to sync creative-flight permission after a world join/resume. */
    private static final int MAYFLY_GRACE_TICKS = 200;
    /** In manual mode the player is considered arrived when this close (horizontally) to the target center. */
    private static final double MANUAL_ARRIVAL_RADIUS = 4.0;

    private final IBaritone baritone;

    private volatile boolean active;
    private volatile int generation;
    /** Request serial written by the client; the scanner runs a fresh nearest search when it changes. */
    private volatile long searchRequestId;
    private volatile FillSnapshot snapshot;
    private volatile String mapDirectory = "(not located yet)";
    private volatile String scanError;
    private volatile String phase = "idle";
    private volatile int playerChunkX;
    private volatile int playerChunkZ;
    private volatile Set<Long> visitedChunks = ConcurrentHashMap.newKeySet();

    private int outerRadiusChunks;
    private double altitude;
    private double speedBlocksPerSecond;
    private boolean manualMode;
    private boolean markPoint;
    private Path gameDirectory;

    // Accessed only on the client thread.
    private long searchRequestSerial;
    private long searchAwaitId = -1L;
    private boolean hasFlyTarget;
    private int flyTargetChunkX;
    private int flyTargetChunkZ;
    private boolean dwelling;
    private int dwellChunkX;
    private int dwellChunkZ;
    private int dwellTicks;
    private int ticksUntilNextCapture;
    private int mayFlyWaitTicks;
    private boolean markerActive;
    private Thread scannerThread;

    public SpiralFillProcess(IBaritone baritone) {
        this.baritone = baritone;
    }

    public static String validate(double outerRadiusChunks, double altitude, double speed) {
        if (!isWholeNumber(outerRadiusChunks) || outerRadiusChunks < 1.0) {
            return "outerRadius must be a positive whole number of chunks";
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

    public void start(int outerRadiusChunks, double altitude, double speedBlocksPerSecond, boolean manualMode, boolean markPoint, Path gameDirectory) {
        stopWorker();
        this.generation++;
        this.outerRadiusChunks = outerRadiusChunks;
        this.altitude = altitude;
        this.speedBlocksPerSecond = speedBlocksPerSecond;
        this.manualMode = manualMode;
        this.markPoint = markPoint;
        this.gameDirectory = gameDirectory;
        this.visitedChunks = ConcurrentHashMap.newKeySet();
        this.searchRequestSerial = 0L;
        this.searchAwaitId = -1L;
        this.searchRequestId = 0L;
        this.snapshot = null;
        this.hasFlyTarget = false;
        this.dwelling = false;
        this.dwellTicks = 0;
        this.ticksUntilNextCapture = 0;
        this.mayFlyWaitTicks = 0;
        this.markerActive = false;
        this.scanError = null;
        this.mapDirectory = "(not located yet)";
        this.phase = "waiting for nearest-gap search";
        this.active = true;
        SpiralExploreResume.onTaskStarted(this, () -> start(this.outerRadiusChunks, this.altitude, this.speedBlocksPerSecond, this.manualMode, this.markPoint, this.gameDirectory));
        final int workerGeneration = this.generation;
        scannerThread = new Thread(() -> scanLoop(workerGeneration), "Baritone-Spiral-Fill-Scanner");
        scannerThread.setDaemon(true);
        scannerThread.start();
    }

    private void scanLoop(int workerGeneration) {
        XaeroSurfaceMap map = null;
        int consecutiveErrors = 0;
        long lastRequest = -1L;
        while (active && generation == workerGeneration && !Thread.currentThread().isInterrupted()) {
            try {
                if (map == null) {
                    map = new XaeroSurfaceMap(XaeroSurfaceMap.locateCurrent(gameDirectory));
                    mapDirectory = map.directory().toString();
                }
                long requested = searchRequestId;
                if (requested > 0L && requested != lastRequest) {
                    map.beginScan();
                    int pcx = playerChunkX;
                    int pcz = playerChunkZ;
                    FillSnapshot result = findNearest(map, workerGeneration, requested, pcx, pcz);
                    if (active && generation == workerGeneration) {
                        snapshot = result;
                        lastRequest = requested;
                        scanError = null;
                        consecutiveErrors = 0;
                    }
                }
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
     * Searches outward from the player's chunk in expanding Chebyshev rings and
     * returns the nearest unsearched chunk inside [-R, R]^2. Ties within a ring
     * are resolved by the smallest Euclidean chunk distance, and the search
     * stops as soon as no further ring could beat the current best.
     */
    private FillSnapshot findNearest(XaeroSurfaceMap map, int workerGeneration, long requestId, int pcx, int pcz) throws java.io.IOException {
        int r = outerRadiusChunks;
        long maxRing = Math.max(
                Math.max(Math.abs((long) pcx + r), Math.abs((long) pcx - r)),
                Math.max(Math.abs((long) pcz + r), Math.abs((long) pcz - r)));
        double bestSq = Double.POSITIVE_INFINITY;
        int bestX = 0;
        int bestZ = 0;
        boolean found = false;
        for (long ring = 0L; ring <= maxRing; ring++) {
            if (ring == 0L) {
                double sq = candidateDistance(map, pcx, pcz, pcx, pcz);
                if (sq < bestSq) {
                    bestSq = sq;
                    bestX = pcx;
                    bestZ = pcz;
                    found = true;
                }
            } else {
                for (long dx = -ring; dx <= ring; dx++) {
                    double sq = candidateDistance(map, pcx + dx, pcz - ring, pcx, pcz);
                    if (sq < bestSq) {
                        bestSq = sq;
                        bestX = (int) (pcx + dx);
                        bestZ = (int) (pcz - ring);
                        found = true;
                    }
                    sq = candidateDistance(map, pcx + dx, pcz + ring, pcx, pcz);
                    if (sq < bestSq) {
                        bestSq = sq;
                        bestX = (int) (pcx + dx);
                        bestZ = (int) (pcz + ring);
                        found = true;
                    }
                }
                for (long dz = -(ring - 1); dz <= ring - 1; dz++) {
                    double sq = candidateDistance(map, pcx - ring, pcz + dz, pcx, pcz);
                    if (sq < bestSq) {
                        bestSq = sq;
                        bestX = (int) (pcx - ring);
                        bestZ = (int) (pcz + dz);
                        found = true;
                    }
                    sq = candidateDistance(map, pcx + ring, pcz + dz, pcx, pcz);
                    if (sq < bestSq) {
                        bestSq = sq;
                        bestX = (int) (pcx + ring);
                        bestZ = (int) (pcz + dz);
                        found = true;
                    }
                }
            }
            if (found) {
                if (bestSq == 0.0) {
                    break;
                }
                double nextRingSq = (double) (ring + 1) * (double) (ring + 1);
                if (nextRingSq > bestSq) {
                    break;
                }
            }
        }
        if (!found) {
            return new FillSnapshot(workerGeneration, requestId, false, 0, 0, 0, null);
        }
        int distance = (int) Math.ceil(Math.sqrt(bestSq));
        return new FillSnapshot(workerGeneration, requestId, true, bestX, bestZ, distance, null);
    }

    /**
     * @return squared chunk distance from the search center when (cx, cz) is an
     * unsearched chunk inside the configured square; +infinity otherwise.
     */
    private double candidateDistance(XaeroSurfaceMap map, long cx, long cz, int pcx, int pcz) throws java.io.IOException {
        int r = outerRadiusChunks;
        if (cx < -r || cx > r || cz < -r || cz > r) {
            return Double.POSITIVE_INFINITY;
        }
        long key = XaeroSurfaceMap.pack((int) cx, (int) cz);
        if (visitedChunks.contains(key)) {
            return Double.POSITIVE_INFINITY;
        }
        if (map.isMapped((int) cx, (int) cz)) {
            return Double.POSITIVE_INFINITY;
        }
        double dx = (double) cx - pcx;
        double dz = (double) cz - pcz;
        return dx * dx + dz * dz;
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
            SpiralExploreResume.clear();
            stop(false);
            return null;
        }
        if (!manualMode) {
            if (!player.getAbilities().mayfly) {
                if (mayFlyWaitTicks < MAYFLY_GRACE_TICKS) {
                    mayFlyWaitTicks++;
                    phase = "waiting for creative-flight permission (mayFly)";
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                abort("Map fill stopped: this player does not have creative-flight permission (mayFly is false)");
                return null;
            }
            mayFlyWaitTicks = 0;
            if (!player.getAbilities().flying) {
                player.getAbilities().flying = true;
                player.onUpdateAbilities();
            }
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

        if (dwelling) {
            return tickDwell(player, pos, speedPerTick);
        }

        if (hasFlyTarget) {
            if (markPoint && !markerActive) {
                markerActive = SpiralWaypointMarker.setTarget(flyTargetChunkX * 16 + 8, flyTargetChunkZ * 16 + 8, (int) Math.round(altitude));
            }
            boolean arrived = reachTarget(player, pos, flyTargetChunkX * 16.0 + 8.0, flyTargetChunkZ * 16.0 + 8.0, speedPerTick);
            if (arrived) {
                startDwell(flyTargetChunkX, flyTargetChunkZ);
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (searchAwaitId < 0L) {
            searchAwaitId = ++searchRequestSerial;
            searchRequestId = searchAwaitId;
            phase = "searching nearest unsearched chunk";
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        FillSnapshot current = snapshot;
        if (current == null || current.generation != generation || current.requestId != searchAwaitId) {
            searchRequestId = searchAwaitId;
            phase = "searching nearest unsearched chunk";
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (!current.found) {
            complete();
            return null;
        }

        flyTargetChunkX = current.chunkX;
        flyTargetChunkZ = current.chunkZ;
        hasFlyTarget = true;
        if (markPoint) {
            markerActive = SpiralWaypointMarker.setTarget(flyTargetChunkX * 16 + 8, flyTargetChunkZ * 16 + 8, (int) Math.round(altitude));
        }
        phase = String.format(Locale.ROOT, "flying to nearest unsearched chunk (%d,%d), distance=%d chunks", flyTargetChunkX, flyTargetChunkZ, current.distanceChunks);
        boolean arrived = reachTarget(player, pos, flyTargetChunkX * 16.0 + 8.0, flyTargetChunkZ * 16.0 + 8.0, speedPerTick);
        if (arrived) {
            startDwell(flyTargetChunkX, flyTargetChunkZ);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private void startDwell(int chunkX, int chunkZ) {
        hasFlyTarget = false;
        dwelling = true;
        dwellChunkX = chunkX;
        dwellChunkZ = chunkZ;
        dwellTicks = 0;
        phase = String.format(Locale.ROOT, "docked at chunk (%d,%d), waiting 1s capture", chunkX, chunkZ);
    }

    private PathingCommand tickDwell(LocalPlayer player, Vec3 pos, double speedPerTick) {
        int chunkX = dwellChunkX;
        int chunkZ = dwellChunkZ;
        if (manualMode) {
            // Manual mode: do not touch velocity. If the player leaves the
            // arrival circle, restart the docking wait.
            double dx = chunkX * 16.0 + 8.0 - pos.x;
            double dz = chunkZ * 16.0 + 8.0 - pos.z;
            if (dx * dx + dz * dz > MANUAL_ARRIVAL_RADIUS * MANUAL_ARRIVAL_RADIUS) {
                dwellTicks = 0;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        } else {
            // Dock: hold position (no horizontal velocity) for one capture interval.
            double vy = verticalVelocity(pos.y, speedPerTick);
            player.setDeltaMovement(0.0, vy, 0.0);
        }
        dwellTicks++;
        if (dwellTicks >= CAPTURE_INTERVAL_TICKS) {
            markCaptureFootprint(chunkX, chunkZ);
            visitedChunks.add(XaeroSurfaceMap.pack(chunkX, chunkZ));
            dwelling = false;
            dwellTicks = 0;
            clearMarker();
            // Next search starts from the player's new position.
            searchAwaitId = -1L;
            phase = "nearest unsearched chunk search";
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    /**
     * In automatic mode this flies the player to the point. In manual mode the
     * player controls movement and is considered arrived once within a few
     * blocks (horizontally) of the target chunk center.
     */
    private boolean reachTarget(LocalPlayer player, Vec3 pos, double targetX, double targetZ, double speedPerTick) {
        if (!manualMode) {
            return flyToward(player, pos, targetX, targetZ, speedPerTick);
        }
        double dx = targetX - pos.x;
        double dz = targetZ - pos.z;
        return dx * dx + dz * dz <= MANUAL_ARRIVAL_RADIUS * MANUAL_ARRIVAL_RADIUS;
    }

    private void clearMarker() {
        if (markerActive) {
            SpiralWaypointMarker.clear();
            markerActive = false;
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
        SpiralExploreResume.clear();
        stop(true);
        logDirect(message);
    }

    private void complete() {
        SpiralExploreResume.clear();
        stop(true);
        logDirect(String.format(Locale.ROOT, "Auto map fill finished: no unsearched surface chunks remain in radius %d chunks.", outerRadiusChunks));
    }

    private void stop(boolean zeroVelocity) {
        clearMarker();
        active = false;
        generation++;
        phase = "stopped";
        stopWorker();
        if (zeroVelocity && !manualMode) {
            LocalPlayer player = baritone.getPlayerContext().player();
            if (player != null) {
                player.setDeltaMovement(0.0, 0.0, 0.0);
            }
        }
    }

    public String status() {
        if (!active) {
            return "Auto map fill is not running";
        }
        FillSnapshot s = snapshot;
        String scanState;
        if (scanError != null) {
            scanState = "ERROR " + scanError;
        } else if (s == null || s.generation != generation || s.requestId != searchAwaitId) {
            scanState = "waiting for nearest-gap search";
        } else if (!s.found) {
            scanState = "no unsearched chunks remain";
        } else {
            scanState = String.format(Locale.ROOT, "nearestMissing=(%d,%d) distance=%d chunks", s.chunkX, s.chunkZ, s.distanceChunks);
        }
        String target = "(none)";
        if (dwelling) {
            target = String.format(Locale.ROOT, "docked at (%d,%d) chunk center; dwell %d/%d ticks", dwellChunkX, dwellChunkZ, dwellTicks, CAPTURE_INTERVAL_TICKS);
        } else if (hasFlyTarget) {
            target = String.format(Locale.ROOT, "chunk center=(%.0f, %.0f) block", flyTargetChunkX * 16.0 + 8.0, flyTargetChunkZ * 16.0 + 8.0);
        }
        return String.format(Locale.ROOT, "Auto map fill: phase=%s, %s, target=%s, visitedOverlay=%d, capture=9x9 chunks per %d ticks, radius=%d chunks, Y=%.2f, speed=%.2f blocks/s, manual=%s, markPoint=%s, XaeroFolder=%s",
                phase, scanState, target, visitedChunks.size(), CAPTURE_INTERVAL_TICKS, outerRadiusChunks, altitude, speedBlocksPerSecond, manualMode, markPoint, mapDirectory);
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
        if (wasActive) {
            if (baritone.getPlayerContext().player() != null && baritone.getPlayerContext().world() != null) {
                SpiralExploreResume.clear();
            } else {
                SpiralExploreResume.onTaskInterrupted(this);
            }
        }
        stop(wasActive);
    }

    @Override
    public double priority() {
        return 100.0;
    }

    @Override
    public String displayName0() {
        return "Xaero Auto Map Fill";
    }

    private static final class FillSnapshot {
        final int generation;
        final long requestId;
        final boolean found;
        final int chunkX;
        final int chunkZ;
        final int distanceChunks;
        final String error;

        FillSnapshot(int generation, long requestId, boolean found, int chunkX, int chunkZ, int distanceChunks, String error) {
            this.generation = generation;
            this.requestId = requestId;
            this.found = found;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.distanceChunks = distanceChunks;
            this.error = error;
        }
    }
}

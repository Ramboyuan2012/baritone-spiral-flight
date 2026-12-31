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

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * Map-fill mode for gaps inside the known Xaero surface map.
 * <p>
 * The boundary is derived automatically from the outermost known map chunks:
 * an unmapped chunk is inside the boundary only when it is enclosed by mapped
 * chunks and cannot reach the outside through unmapped chunks. A missing area
 * connected to the outside (for example a deleted quadrant or simply unexplored
 * land beyond the map edge) is therefore never a target.
 * <p>
 * Each search picks the Euclidean-nearest remaining gap to the player's current
 * chunk. The bot then flies to that chunk's center. The target chunk is polled
 * through Xaero's files every 500 ms; once surface data exists for it, the bot
 * holds for 100 ms, searches again from its new position, and repeats. With
 * markPoint enabled, the current target is the single light-grey "X" waypoint:
 * a new target's X is added before the previous target's X is removed.
 */
public final class SpiralFillProcess implements IBaritoneProcess, Helper {

    public static final double BLOCKS_PER_CHUNK = 16.0;
    private static final double MIN_SPEED = 0.1;
    private static final double MAX_SPEED = 20.0;
    /** How often the worker re-reads Xaero's region metadata for the target chunk. */
    private static final long TARGET_POLL_INTERVAL_NANOS = 500_000_000L;
    /** How long the bot waits after the target chunk becomes mapped. */
    private static final long TARGET_SETTLE_NANOS = 100_000_000L;
    private static final long WORKER_IDLE_SLEEP_MS = 25L;
    /** Ticks to wait for the server to sync creative-flight permission after a world join/resume. */
    private static final int MAYFLY_GRACE_TICKS = 200;

    private final IBaritone baritone;

    private volatile boolean active;
    private volatile int generation;
    private volatile SearchRequest pendingSearch;
    private volatile TargetPoll activeTargetPoll;
    private volatile TargetStatus targetStatus;
    private volatile FillSnapshot snapshot;
    private volatile String boundaryDescription = "(not scanned yet)";
    private volatile String mapDirectory = "(not located yet)";
    private volatile String scanError;
    private volatile String phase = "idle";

    private double altitude;
    private double speedBlocksPerSecond;
    private boolean manualMode;
    private boolean markPoint;
    private Path gameDirectory;

    // Accessed only on the client thread.
    private long searchRequestSerial;
    private long searchAwaitId = -1L;
    private long targetToken;
    private boolean hasTarget;
    private int targetChunkX;
    private int targetChunkZ;
    private double targetDistanceChunks;
    private boolean dwelling;
    private long dwellUntilNanos;
    private int mayFlyWaitTicks;
    private boolean markerActive;
    private Thread scannerThread;

    public SpiralFillProcess(IBaritone baritone) {
        this.baritone = baritone;
    }

    public static String validate(double altitude, double speed) {
        if (!Double.isFinite(altitude)) {
            return "altitude must be a finite number";
        }
        if (!Double.isFinite(speed) || speed < MIN_SPEED || speed > MAX_SPEED) {
            return String.format(Locale.ROOT, "speed must be between %.1f and %.1f blocks/second", MIN_SPEED, MAX_SPEED);
        }
        return null;
    }

    public void start(double altitude, double speedBlocksPerSecond, boolean manualMode, boolean markPoint, Path gameDirectory) {
        stopWorker();
        SpiralWaypointMarker.clear();
        this.generation++;
        this.altitude = altitude;
        this.speedBlocksPerSecond = speedBlocksPerSecond;
        this.manualMode = manualMode;
        this.markPoint = markPoint;
        this.gameDirectory = gameDirectory;
        this.pendingSearch = null;
        this.activeTargetPoll = null;
        this.targetStatus = null;
        this.snapshot = null;
        this.boundaryDescription = "(scanning known Xaero map)";
        this.mapDirectory = "(not located yet)";
        this.scanError = null;
        this.phase = "waiting for known-map boundary scan";
        this.searchRequestSerial = 0L;
        this.searchAwaitId = -1L;
        this.targetToken = 0L;
        this.hasTarget = false;
        this.targetChunkX = 0;
        this.targetChunkZ = 0;
        this.targetDistanceChunks = 0.0;
        this.dwelling = false;
        this.dwellUntilNanos = 0L;
        this.mayFlyWaitTicks = 0;
        this.markerActive = false;
        this.active = true;
        SpiralExploreResume.onTaskStarted(this, () -> start(this.altitude, this.speedBlocksPerSecond, this.manualMode, this.markPoint, this.gameDirectory));
        final int workerGeneration = this.generation;
        scannerThread = new Thread(() -> scanLoop(workerGeneration), "Baritone-Spiral-Fill-Scanner");
        scannerThread.setDaemon(true);
        scannerThread.start();
    }

    private void scanLoop(int workerGeneration) {
        XaeroSurfaceMap map = null;
        MapFillBoundary boundary = null;
        int consecutiveErrors = 0;
        long lastProcessedSearchId = -1L;
        long polledToken = -1L;
        long nextPollNanos = 0L;
        while (active && generation == workerGeneration && !Thread.currentThread().isInterrupted()) {
            try {
                if (map == null) {
                    map = new XaeroSurfaceMap(XaeroSurfaceMap.locateCurrent(gameDirectory));
                    mapDirectory = map.directory().toString();
                    boundary = null;
                    polledToken = -1L;
                }

                SearchRequest request = pendingSearch;
                if (request != null && request.generation == workerGeneration
                        && request.id != lastProcessedSearchId) {
                    if (request != pendingSearch) {
                        // A newer search superseded this one before it started.
                        continue;
                    }
                    map.beginScan();
                    if (boundary == null) {
                        Set<Long> known = map.collectKnownChunks();
                        MapFillBoundary.BuildResult built = MapFillBoundary.build(known);
                        if (built.error != null) {
                            if (active && generation == workerGeneration) {
                                snapshot = new FillSnapshot(workerGeneration, request.id, false, 0, 0, 0.0, built.error);
                                lastProcessedSearchId = request.id;
                                boundaryDescription = "(boundary unavailable)";
                                scanError = null;
                                consecutiveErrors = 0;
                            }
                            continue;
                        }
                        boundary = built.boundary;
                    }
                    MapFillBoundary.Nearest nearest = boundary.findNearest(
                            map, request.playerChunkX, request.playerChunkZ);
                    if (active && generation == workerGeneration) {
                        if (nearest == null) {
                            snapshot = new FillSnapshot(workerGeneration, request.id, false, 0, 0, 0.0, null);
                        } else {
                            snapshot = new FillSnapshot(workerGeneration, request.id, true,
                                    nearest.chunkX, nearest.chunkZ, nearest.distanceChunks, null);
                        }
                        boundaryDescription = boundary.describe();
                        lastProcessedSearchId = request.id;
                        scanError = null;
                        consecutiveErrors = 0;
                    }
                }

                TargetPoll poll = activeTargetPoll;
                if (poll != null) {
                    long now = System.nanoTime();
                    if (poll.token != polledToken) {
                        polledToken = poll.token;
                        nextPollNanos = now + TARGET_POLL_INTERVAL_NANOS;
                    }
                    if (now - nextPollNanos >= 0L) {
                        if (poll == activeTargetPoll) {
                            map.beginScan();
                            boolean mapped = map.isMapped(poll.chunkX, poll.chunkZ);
                            targetStatus = new TargetStatus(poll.token, mapped);
                            scanError = null;
                            consecutiveErrors = 0;
                        }
                        nextPollNanos = now + TARGET_POLL_INTERVAL_NANOS;
                    }
                }
                Thread.sleep(WORKER_IDLE_SLEEP_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                consecutiveErrors++;
                if (consecutiveErrors >= 3 && active && generation == workerGeneration) {
                    scanError = "Xaero scan failed: " + t;
                }
                map = null;
                boundary = null;
                polledToken = -1L;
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

        String error = scanError;
        if (error != null) {
            abort(error);
            return null;
        }

        Vec3 pos = player.position();
        double speedPerTick = speedBlocksPerSecond / 20.0;
        int pcx = Math.floorDiv((int) Math.floor(pos.x), 16);
        int pcz = Math.floorDiv((int) Math.floor(pos.z), 16);

        if (dwelling) {
            return tickDwell(player, pos, speedPerTick, pcx, pcz);
        }
        if (hasTarget) {
            return tickTarget(player, pos, speedPerTick);
        }
        return advanceSearch(player, pos, speedPerTick, pcx, pcz);
    }

    private PathingCommand advanceSearch(LocalPlayer player, Vec3 pos, double speedPerTick, int pcx, int pcz) {
        if (searchAwaitId < 0L) {
            requestSearch(pcx, pcz);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        FillSnapshot current = snapshot;
        if (current == null || current.generation != generation || current.requestId != searchAwaitId) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (current.error != null) {
            abort("Map fill stopped: " + current.error);
            return null;
        }
        if (!current.found) {
            complete();
            return null;
        }

        searchAwaitId = -1L;
        targetChunkX = current.chunkX;
        targetChunkZ = current.chunkZ;
        targetDistanceChunks = current.distanceChunks;
        hasTarget = true;
        targetToken++;
        targetStatus = null;
        activeTargetPoll = new TargetPoll(targetToken, targetChunkX, targetChunkZ);
        if (markPoint) {
            markerActive = SpiralWaypointMarker.setTarget(
                    targetChunkX * 16 + 8, targetChunkZ * 16 + 8, (int) Math.round(altitude));
        }
        phase = String.format(Locale.ROOT,
                "flying to nearest enclosed unexplored chunk (%d,%d), distance=%.1f chunks",
                targetChunkX, targetChunkZ, targetDistanceChunks);
        return tickTarget(player, pos, speedPerTick);
    }

    private void requestSearch(int pcx, int pcz) {
        long requestId = ++searchRequestSerial;
        searchAwaitId = requestId;
        pendingSearch = new SearchRequest(generation, requestId, pcx, pcz);
        phase = "searching nearest unexplored chunk inside the known-map boundary";
    }

    private PathingCommand tickTarget(LocalPlayer player, Vec3 pos, double speedPerTick) {
        TargetStatus status = targetStatus;
        if (status != null && status.token == targetToken && status.mapped) {
            hasTarget = false;
            activeTargetPoll = null;
            startDwell(player, pos, speedPerTick);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (activeTargetPoll == null) {
            activeTargetPoll = new TargetPoll(targetToken, targetChunkX, targetChunkZ);
        }
        if (markPoint && !markerActive) {
            markerActive = SpiralWaypointMarker.setTarget(
                    targetChunkX * 16 + 8, targetChunkZ * 16 + 8, (int) Math.round(altitude));
        }
        if (!manualMode) {
            flyToward(player, pos, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0, speedPerTick);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private void startDwell(LocalPlayer player, Vec3 pos, double speedPerTick) {
        dwelling = true;
        dwellUntilNanos = System.nanoTime() + TARGET_SETTLE_NANOS;
        phase = String.format(Locale.ROOT,
                "target chunk (%d,%d) is mapped; holding 100 ms before the next search",
                targetChunkX, targetChunkZ);
        if (!manualMode) {
            // Stop horizontal travel as soon as Xaero reports the target, then
            // hover in place for the 100 ms settle delay.
            player.setDeltaMovement(0.0, verticalVelocity(pos.y, speedPerTick), 0.0);
        }
    }

    private PathingCommand tickDwell(LocalPlayer player, Vec3 pos, double speedPerTick, int pcx, int pcz) {
        if (System.nanoTime() - dwellUntilNanos < 0L) {
            if (!manualMode) {
                player.setDeltaMovement(0.0, verticalVelocity(pos.y, speedPerTick), 0.0);
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        dwelling = false;
        // The old target's X stays until a new target's X has been added.
        requestSearch(pcx, pcz);
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    /**
     * In automatic mode this flies the player to the point. In manual mode the
     * player controls movement and no velocity or rotation is touched.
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

    private void clearMarker() {
        if (markerActive || markPoint) {
            SpiralWaypointMarker.clear();
            markerActive = false;
        }
    }

    private void abort(String message) {
        SpiralExploreResume.clear();
        clearMarker();
        stop(true);
        logDirect(message);
    }

    private void complete() {
        SpiralExploreResume.clear();
        clearMarker();
        stop(true);
        logDirect("Auto map fill finished: all chunks inside the known-map outer boundary are explored ("
                + boundaryDescription + ").");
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
        } else if (s.error != null) {
            scanState = "ERROR " + s.error;
        } else if (!s.found) {
            scanState = "no enclosed unexplored chunks remain";
        } else {
            scanState = String.format(Locale.ROOT,
                    "nearestMissing=(%d,%d) distance=%.1f chunks", s.chunkX, s.chunkZ, s.distanceChunks);
        }
        String target = "(none)";
        TargetStatus status = targetStatus;
        if (hasTarget) {
            target = String.format(Locale.ROOT,
                    "chunk (%d,%d), center=(%.0f,%.0f) block, distance=%.1f chunks, polledState=%s",
                    targetChunkX, targetChunkZ, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0,
                    targetDistanceChunks,
                    status != null && status.token == targetToken ? (status.mapped ? "mapped" : "not mapped") : "waiting");
        } else if (dwelling) {
            target = String.format(Locale.ROOT, "settling at mapped chunk (%d,%d) for 100 ms", targetChunkX, targetChunkZ);
        }
        return String.format(Locale.ROOT,
                "Auto map fill: phase=%s, %s, target=%s, boundary=[%s], Y=%.2f, speed=%.2f blocks/s, manual=%s, markPoint=%s, targetPoll=500 ms, settle=100 ms, XaeroFolder=%s",
                phase, scanState, target, boundaryDescription, altitude, speedBlocksPerSecond,
                manualMode, markPoint, mapDirectory);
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

    private static final class SearchRequest {
        final int generation;
        final long id;
        final int playerChunkX;
        final int playerChunkZ;

        SearchRequest(int generation, long id, int playerChunkX, int playerChunkZ) {
            this.generation = generation;
            this.id = id;
            this.playerChunkX = playerChunkX;
            this.playerChunkZ = playerChunkZ;
        }
    }

    private static final class TargetPoll {
        final long token;
        final int chunkX;
        final int chunkZ;

        TargetPoll(long token, int chunkX, int chunkZ) {
            this.token = token;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }
    }

    private static final class TargetStatus {
        final long token;
        final boolean mapped;

        TargetStatus(long token, boolean mapped) {
            this.token = token;
            this.mapped = mapped;
        }
    }

    private static final class FillSnapshot {
        final int generation;
        final long requestId;
        final boolean found;
        final int chunkX;
        final int chunkZ;
        final double distanceChunks;
        final String error;

        FillSnapshot(int generation, long requestId, boolean found, int chunkX, int chunkZ,
                     double distanceChunks, String error) {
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

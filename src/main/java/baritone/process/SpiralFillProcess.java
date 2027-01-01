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

/**
 * Map-fill mode for gaps inside the known Xaero surface map.
 * <p>
 * A command starts one background scan. The worker derives the known map's
 * outer boundary, builds the complete nearest-neighbour target table with
 * {@link MapFillPlanner}, and publishes it. Execution only walks that fixed
 * table: there is no route recomputation while flying.
 * <p>
 * While approaching the current target, its chunk is checked through Xaero's
 * files every 50 ms. If surface data appears before arrival, execution switches
 * immediately to the next table entry. Arrival at the chunk centre is an
 * independent completion condition: Xaero polling for that target stops, the
 * bot holds for 50 ms, and then advances. Auto mode treats horizontal distance
 * {@code <= 0.5} blocks as arrived; manual mode uses {@code <= 2} blocks. With
 * markPoint enabled, the current target is the single light-grey "X" waypoint;
 * a new target's X is added before the previous target's X is removed.
 */
public final class SpiralFillProcess implements IBaritoneProcess, Helper {

    public static final double BLOCKS_PER_CHUNK = 16.0;
    private static final double MIN_SPEED = 0.1;
    private static final double MAX_SPEED = 20.0;
    /** How often the worker re-reads Xaero's region metadata for the target chunk. */
    private static final long TARGET_POLL_INTERVAL_NANOS = 50_000_000L;
    /** One client tick at the normal 20 TPS rate, i.e. about 50 ms. */
    private static final int ARRIVAL_HOLD_TICKS = 1;
    private static final double AUTO_ARRIVAL_TOLERANCE_BLOCKS = 0.5;
    private static final double MANUAL_ARRIVAL_TOLERANCE_BLOCKS = 2.0;
    private static final long WORKER_IDLE_SLEEP_MS = 5L;
    /** Ticks to wait for the server to sync creative-flight permission after a world join/resume. */
    private static final int MAYFLY_GRACE_TICKS = 200;

    private final IBaritone baritone;

    private volatile boolean active;
    private volatile int generation;
    private volatile PlanSnapshot planSnapshot;
    private volatile TargetPoll activeTargetPoll;
    private volatile TargetStatus targetStatus;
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
    private boolean tableLoaded;
    private int[] planChunkX = new int[0];
    private int[] planChunkZ = new int[0];
    private int planSize;
    private int targetIndex;
    private long targetToken;
    private boolean hasTarget;
    private int targetChunkX;
    private int targetChunkZ;
    private int mayFlyWaitTicks;
    private boolean markerActive;
    private boolean arrivalHoldActive;
    private int arrivalHoldTicksRemaining;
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
        this.planSnapshot = null;
        this.activeTargetPoll = null;
        this.targetStatus = null;
        this.boundaryDescription = "(scanning known Xaero map and planning target table)";
        this.mapDirectory = "(not located yet)";
        this.scanError = null;
        this.phase = "waiting for one-time map scan and target-table planning";
        this.tableLoaded = false;
        this.planChunkX = new int[0];
        this.planChunkZ = new int[0];
        this.planSize = 0;
        this.targetIndex = 0;
        this.targetToken = 0L;
        this.hasTarget = false;
        this.targetChunkX = 0;
        this.targetChunkZ = 0;
        this.mayFlyWaitTicks = 0;
        this.markerActive = false;
        this.arrivalHoldActive = false;
        this.arrivalHoldTicksRemaining = 0;

        LocalPlayer player = baritone.getPlayerContext().player();
        int startChunkX = 0;
        int startChunkZ = 0;
        if (player != null) {
            Vec3 pos = player.position();
            startChunkX = Math.floorDiv((int) Math.floor(pos.x), 16);
            startChunkZ = Math.floorDiv((int) Math.floor(pos.z), 16);
        }

        this.active = true;
        SpiralExploreResume.onTaskStarted(this, () -> start(this.altitude, this.speedBlocksPerSecond, this.manualMode, this.markPoint, this.gameDirectory));
        final int workerGeneration = this.generation;
        final int planStartChunkX = startChunkX;
        final int planStartChunkZ = startChunkZ;
        scannerThread = new Thread(() -> scanLoop(workerGeneration, planStartChunkX, planStartChunkZ),
                "Baritone-Spiral-Fill-Planner");
        scannerThread.setDaemon(true);
        scannerThread.start();
    }

    private void scanLoop(int workerGeneration, int startChunkX, int startChunkZ) {
        XaeroSurfaceMap map = null;
        boolean planBuilt = false;
        int consecutiveErrors = 0;
        long polledToken = -1L;
        long nextPollNanos = 0L;
        while (active && generation == workerGeneration && !Thread.currentThread().isInterrupted()) {
            try {
                if (map == null) {
                    map = new XaeroSurfaceMap(XaeroSurfaceMap.locateCurrent(gameDirectory));
                    mapDirectory = map.directory().toString();
                    polledToken = -1L;
                }

                if (!planBuilt) {
                    Set<Long> known = map.collectKnownChunks();
                    MapFillBoundary.BuildResult built = MapFillBoundary.build(known);
                    if (built.error != null) {
                        if (active && generation == workerGeneration) {
                            boundaryDescription = "(boundary unavailable)";
                            planSnapshot = PlanSnapshot.error(workerGeneration, built.error);
                            planBuilt = true;
                            scanError = null;
                            consecutiveErrors = 0;
                        }
                        continue;
                    }
                    MapFillBoundary boundary = built.boundary;
                    MapFillPlanner.Plan plan = MapFillPlanner.plan(boundary, startChunkX, startChunkZ);
                    if (active && generation == workerGeneration) {
                        boundaryDescription = built.boundary.describe() + String.format(Locale.ROOT,
                                ", extents: horizontal b=%d, vertical a=%d, max(a,b)=%d",
                                plan.horizontalExtent, plan.verticalExtent, plan.maxExtent);
                        planSnapshot = PlanSnapshot.plan(workerGeneration, plan);
                        planBuilt = true;
                        scanError = null;
                        consecutiveErrors = 0;
                    }
                    continue;
                }

                TargetPoll poll = activeTargetPoll;
                if (poll != null) {
                    long now = System.nanoTime();
                    if (poll.token != polledToken) {
                        polledToken = poll.token;
                        // Check a newly selected target immediately; subsequent
                        // checks of that same target are 50 ms apart.
                        nextPollNanos = now;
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
                polledToken = -1L;
                // planBuilt is intentionally preserved: the table is built once
                // and must not be recomputed after execution has started.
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
        if (!tableLoaded) {
            return loadPlan(player, pos, speedPerTick);
        }
        return tickTarget(player, pos, speedPerTick);
    }

    private PathingCommand loadPlan(LocalPlayer player, Vec3 pos, double speedPerTick) {
        PlanSnapshot plan = planSnapshot;
        if (plan == null || plan.generation != generation) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (plan.error != null) {
            abort("Map fill stopped: " + plan.error);
            return null;
        }
        planChunkX = plan.chunkX;
        planChunkZ = plan.chunkZ;
        planSize = planChunkX.length;
        targetIndex = 0;
        tableLoaded = true;
        phase = "target table ready; starting execution";
        String limit = plan.stoppedByExtentLimit
                ? " Search ended early because l/2 > max(a,b)."
                : "";
        logDirect(String.format(Locale.ROOT,
                "Auto map fill target table ready: %d targets (enclosed missing at task start=%d, extents horizontal b=%d, vertical a=%d, max(a,b)=%d).%s The table is fixed and will be executed in order. While approaching, each target is checked every 50 ms; if mapped, switching is immediate. Otherwise arriving at the chunk centre (auto <=0.5 blocks, manual <=2 blocks) stops checking that target, holds 50 ms, then advances.",
                planSize, plan.initialMissingChunks, plan.horizontalExtent, plan.verticalExtent, plan.maxExtent, limit));
        if (planSize == 0) {
            complete();
            return null;
        }
        startTarget(0);
        return tickTarget(player, pos, speedPerTick);
    }

    private void startTarget(int index) {
        targetIndex = index;
        targetChunkX = planChunkX[index];
        targetChunkZ = planChunkZ[index];
        hasTarget = true;
        targetToken++;
        targetStatus = null;
        arrivalHoldActive = false;
        arrivalHoldTicksRemaining = 0;
        activeTargetPoll = new TargetPoll(targetToken, targetChunkX, targetChunkZ);
        if (markPoint) {
            markerActive = SpiralWaypointMarker.setTarget(
                    targetChunkX * 16 + 8, targetChunkZ * 16 + 8, (int) Math.round(altitude));
        }
        phase = String.format(Locale.ROOT, "executing target %d/%d: chunk (%d,%d)",
                targetIndex + 1, planSize, targetChunkX, targetChunkZ);
    }

    private PathingCommand tickTarget(LocalPlayer player, Vec3 pos, double speedPerTick) {
        while (true) {
            if (arrivalHoldActive) {
                // Polling for this target is stopped at arrival. Stay at the
                // centre (auto mode) and ignore any late Xaero result until the
                // independent 50 ms arrival hold has elapsed.
                if (!manualMode) {
                    holdPosition(player, player.position(), speedPerTick);
                }
                arrivalHoldTicksRemaining--;
                if (arrivalHoldTicksRemaining > 0) {
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                arrivalHoldActive = false;
                if (!advanceTarget()) {
                    return null;
                }
                pos = player.position();
                continue;
            }

            TargetStatus status = targetStatus;
            if (status != null && status.token == targetToken && status.mapped) {
                // Early Xaero detection still wins while approaching: advance
                // without visiting the centre or entering the arrival hold.
                if (!advanceTarget()) {
                    return null;
                }
                pos = player.position();
                continue;
            }
            if (hasArrivedAtTarget(pos)) {
                beginArrivalHold(player, pos, speedPerTick);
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
    }

    private boolean advanceTarget() {
        int nextIndex = targetIndex + 1;
        if (nextIndex >= planSize) {
            complete();
            return false;
        }
        startTarget(nextIndex);
        return true;
    }

    private boolean hasArrivedAtTarget(Vec3 pos) {
        double targetX = targetChunkX * 16.0 + 8.0;
        double targetZ = targetChunkZ * 16.0 + 8.0;
        double tolerance = manualMode ? MANUAL_ARRIVAL_TOLERANCE_BLOCKS : AUTO_ARRIVAL_TOLERANCE_BLOCKS;
        return Math.hypot(targetX - pos.x, targetZ - pos.z) <= tolerance;
    }

    private void beginArrivalHold(LocalPlayer player, Vec3 pos, double speedPerTick) {
        arrivalHoldActive = true;
        arrivalHoldTicksRemaining = ARRIVAL_HOLD_TICKS;
        // Arrival is a completion condition by itself. Do not keep consulting
        // Xaero while the current target is being held.
        activeTargetPoll = null;
        if (!manualMode) {
            holdPosition(player, pos, speedPerTick);
        }
        phase = String.format(Locale.ROOT,
                "arrived at target %d/%d chunk (%d,%d); holding 50 ms before advancing",
                targetIndex + 1, planSize, targetChunkX, targetChunkZ);
    }

    /** Stops horizontal movement for the arrival hold while maintaining altitude. */
    private void holdPosition(LocalPlayer player, Vec3 pos, double speedPerTick) {
        player.setDeltaMovement(0.0, verticalVelocity(pos.y, speedPerTick), 0.0);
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
        logDirect(String.format(Locale.ROOT,
                "Auto map fill finished: all targets in the fixed table are complete (mapped before arrival or reached and held 50 ms; table=%d, boundary=[%s]).",
                planSize, boundaryDescription));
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
        if (scanError != null) {
            return String.format(Locale.ROOT,
                    "Auto map fill: phase=%s, ERROR %s, boundary=[%s], XaeroFolder=%s",
                    phase, scanError, boundaryDescription, mapDirectory);
        }
        if (!tableLoaded) {
            PlanSnapshot plan = planSnapshot;
            String planState;
            if (plan == null || plan.generation != generation) {
                planState = "scanning known Xaero map and planning the target table";
            } else if (plan.error != null) {
                planState = "planning ERROR " + plan.error;
            } else {
                planState = "plan ready, waiting for client tick";
            }
            return String.format(Locale.ROOT,
                    "Auto map fill: phase=%s, %s, targetTable=pending, boundary=[%s], targetPoll=50 ms, tableFixedAfterPlanning=true, manual=%s, markPoint=%s, XaeroFolder=%s",
                    phase, planState, boundaryDescription, manualMode, markPoint, mapDirectory);
        }
        String target = "(none)";
        TargetStatus status = targetStatus;
        if (hasTarget) {
            double remainingMs = arrivalHoldActive ? arrivalHoldTicksRemaining * 50.0 : 0.0;
            String pollState = arrivalHoldActive
                    ? "stopped after arrival"
                    : (status != null && status.token == targetToken ? (status.mapped ? "mapped" : "not mapped") : "waiting");
            double tolerance = manualMode ? MANUAL_ARRIVAL_TOLERANCE_BLOCKS : AUTO_ARRIVAL_TOLERANCE_BLOCKS;
            target = String.format(Locale.ROOT,
                    "chunk (%d,%d), center=(%.0f,%.0f) block, index=%d/%d, polledState=%s, arrivalHold=%s, holdRemainingMs=%.1f, arrivalTolerance=%.1f blocks",
                    targetChunkX, targetChunkZ, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0,
                    targetIndex + 1, planSize,
                    pollState, arrivalHoldActive ? "active" : "inactive", remainingMs, tolerance);
        }
        return String.format(Locale.ROOT,
                "Auto map fill: phase=%s, targetTable=%d, target=%s, boundary=[%s], Y=%.2f, speed=%.2f blocks/s, manual=%s, markPoint=%s, targetPoll=50 ms, tableFixed=true, planning=once, XaeroFolder=%s",
                phase, planSize, target, boundaryDescription, altitude, speedBlocksPerSecond,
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

    private static final class PlanSnapshot {
        final int generation;
        final int[] chunkX;
        final int[] chunkZ;
        final int initialMissingChunks;
        final int horizontalExtent;
        final int verticalExtent;
        final int maxExtent;
        final boolean stoppedByExtentLimit;
        final String error;

        private PlanSnapshot(int generation, int[] chunkX, int[] chunkZ, int initialMissingChunks,
                             int horizontalExtent, int verticalExtent, int maxExtent,
                             boolean stoppedByExtentLimit, String error) {
            this.generation = generation;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.initialMissingChunks = initialMissingChunks;
            this.horizontalExtent = horizontalExtent;
            this.verticalExtent = verticalExtent;
            this.maxExtent = maxExtent;
            this.stoppedByExtentLimit = stoppedByExtentLimit;
            this.error = error;
        }

        static PlanSnapshot plan(int generation, MapFillPlanner.Plan plan) {
            return new PlanSnapshot(generation, plan.chunkX, plan.chunkZ, plan.initialMissingChunks,
                    plan.horizontalExtent, plan.verticalExtent, plan.maxExtent,
                    plan.stoppedByExtentLimit, null);
        }

        static PlanSnapshot error(int generation, String error) {
            return new PlanSnapshot(generation, new int[0], new int[0], 0, 0, 0, 0, false, error);
        }
    }
}

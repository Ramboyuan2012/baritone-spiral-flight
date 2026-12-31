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
 * Instead of sweeping a spiral or a lawnmower pattern, the bot traces the
 * <b>actual outer boundary</b> of the already-searched area (the connected
 * region around the player). One lap flies a closed contour around that
 * boundary; the contour is offset {@link #OUTLINE_OFFSET_CHUNKS} chunks
 * outward so the 9x9 per-second footprint grows the searched area by roughly
 * 8 chunks per lap. After a lap the boundary is traced again, and so on.
 * <p>
 * The boundary is traced with Moore-neighbour tracing on the chunk grid on the
 * background thread (Xaero surface tiles + the in-memory visited overlay).
 * Already-searched interior is never crossed. Tracing stops being useful once
 * the boundary reaches the edge of the requested square.
 */
public final class SpiralExploreProcess implements IBaritoneProcess, Helper {

    public static final int MAX_OUTER_RADIUS_CHUNKS = (Integer.MAX_VALUE - 1) / 2;
    public static final double BLOCKS_PER_CHUNK = 16.0;
    public static final int CAPTURE_RADIUS_CHUNKS = 4;
    public static final int CAPTURE_INTERVAL_TICKS = 20;
    /** The traced boundary is pushed this many chunks outward before flying it. */
    public static final int OUTLINE_OFFSET_CHUNKS = CAPTURE_RADIUS_CHUNKS;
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
    private volatile String mapDirectory = "(not located yet)";
    private volatile int playerChunkX;
    private volatile int playerChunkZ;
    private volatile Set<Long> visitedChunks = ConcurrentHashMap.newKeySet();
    /** Request serial written by the client; the scanner builds a new outline when it changes. */
    private volatile long outlineRequestId;
    private volatile OutlinePlan outlinePlan;
    private volatile String scanError;
    private volatile String phase = "idle";

    private int outerRadiusChunks;
    private int spacingChunks;
    private int ringCount;
    private double altitude;
    private double speedBlocksPerSecond;
    private boolean clockwise;
    private boolean manualMode;
    private boolean markPoint;
    private Path gameDirectory;

    // Accessed only on the client thread.
    private long outlineRequestSerial;
    private long outlineAwaitId = -1L;
    private int waypointIndex;
    private boolean hasFlyTarget;
    private int flyTargetChunkX;
    private int flyTargetChunkZ;
    private int ticksUntilNextCapture;
    private int mayFlyWaitTicks;
    private boolean markerActive;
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

    public void start(int requestedOuterChunks, int spacingChunks, double altitude, double speedBlocksPerSecond, boolean clockwise, boolean manualMode, boolean markPoint, Path gameDirectory) {
        stopWorker();
        this.generation++;
        this.spacingChunks = spacingChunks;
        this.ringCount = requestedOuterChunks / spacingChunks;
        this.outerRadiusChunks = ringCount * spacingChunks;
        this.altitude = altitude;
        this.speedBlocksPerSecond = speedBlocksPerSecond;
        this.clockwise = clockwise;
        this.manualMode = manualMode;
        this.markPoint = markPoint;
        this.gameDirectory = gameDirectory;
        this.visitedChunks = ConcurrentHashMap.newKeySet();
        this.outlineRequestSerial = 0L;
        this.outlineAwaitId = -1L;
        this.outlineRequestId = 0L;
        this.outlinePlan = null;
        this.waypointIndex = 0;
        this.hasFlyTarget = false;
        this.ticksUntilNextCapture = 0;
        this.mayFlyWaitTicks = 0;
        this.markerActive = false;
        this.scanError = null;
        this.phase = "waiting for Xaero scan";
        this.mapDirectory = "(not located yet)";
        SpiralExploreResume.onTaskStarted(this, () -> start(this.outerRadiusChunks, this.spacingChunks, this.altitude, this.speedBlocksPerSecond, this.clockwise, this.manualMode, this.markPoint, this.gameDirectory));
        this.active = true;
        final int workerGeneration = this.generation;
        scannerThread = new Thread(() -> scanLoop(workerGeneration), "Baritone-Spiral-Xaero-Scanner");
        scannerThread.setDaemon(true);
        scannerThread.start();
    }

    private void scanLoop(int workerGeneration) {
        XaeroSurfaceMap map = null;
        int consecutiveErrors = 0;
        long lastPlannedRequest = -1L;
        while (active && generation == workerGeneration && !Thread.currentThread().isInterrupted()) {
            try {
                if (map == null) {
                    map = new XaeroSurfaceMap(XaeroSurfaceMap.locateCurrent(gameDirectory));
                    mapDirectory = map.directory().toString();
                }
                map.beginScan();
                long requested = outlineRequestId;
                if (requested > 0L && requested != lastPlannedRequest) {
                    OutlinePlan plan = buildOutlinePlan(map, visitedChunks, workerGeneration, requested);
                    if (active && generation == workerGeneration) {
                        outlinePlan = plan;
                        lastPlannedRequest = requested;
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

    private boolean isSearched(XaeroSurfaceMap map, Set<Long> visited, int chunkX, int chunkZ) throws java.io.IOException {
        if (Math.max(Math.abs((long) chunkX), Math.abs((long) chunkZ)) > outerRadiusChunks) {
            return false;
        }
        long key = XaeroSurfaceMap.pack(chunkX, chunkZ);
        if (visited.contains(key)) {
            return true;
        }
        return map.isMapped(chunkX, chunkZ);
    }

    /**
     * Traces the outer boundary of the searched component that contains the
     * start cell. Returns the boundary cells in traversal order (the start cell
     * is included once, not repeated at the end).
     */
    private List<int[]> traceBoundary(XaeroSurfaceMap map, Set<Long> visited, int startX, int startZ, int outX, int outZ) throws java.io.IOException {
        // Clockwise order, starting east (x right, z down).
        final int[] orderX = {1, 1, 0, -1, -1, -1, 0, 1};
        final int[] orderZ = {0, 1, 1, 1, 0, -1, -1, -1};
        List<int[]> points = new ArrayList<>();
        points.add(new int[]{startX, startZ});
        int cx = startX;
        int cz = startZ;
        int bx = startX + outX;
        int bz = startZ + outZ;
        long side = (long) outerRadiusChunks * 2L + 1L;
        long maxSteps = side * side;
        for (long step = 0L; step < maxSteps; step++) {
            int backIndex = -1;
            for (int i = 0; i < 8; i++) {
                if (orderX[i] == bx - cx && orderZ[i] == bz - cz) {
                    backIndex = i;
                    break;
                }
            }
            if (backIndex < 0) {
                break;
            }
            boolean moved = false;
            for (int k = 1; k <= 8; k++) {
                int ni = (backIndex + k) & 7;
                int nx = cx + orderX[ni];
                int nz = cz + orderZ[ni];
                if (isSearched(map, visited, nx, nz)) {
                    int pi = (ni + 7) & 7;
                    bx = cx + orderX[pi];
                    bz = cz + orderZ[pi];
                    cx = nx;
                    cz = nz;
                    moved = true;
                    break;
                }
            }
            if (!moved) {
                break;
            }
            if (cx == startX && cz == startZ) {
                break;
            }
            points.add(new int[]{cx, cz});
        }
        return points;
    }

    /** Drops boundary points that lie on a straight run; keeps only corners. */
    private static List<int[]> simplifyContour(List<int[]> contour) {
        int n = contour.size();
        if (n < 3) {
            return new ArrayList<>(contour);
        }
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int[] prev = contour.get((i - 1 + n) % n);
            int[] cur = contour.get(i);
            int[] next = contour.get((i + 1) % n);
            int d1x = cur[0] - prev[0];
            int d1z = cur[1] - prev[1];
            int d2x = next[0] - cur[0];
            int d2z = next[1] - cur[1];
            if (Integer.signum(d1x) != Integer.signum(d2x) || Integer.signum(d1z) != Integer.signum(d2z)) {
                out.add(cur);
            }
        }
        return out.isEmpty() ? new ArrayList<>(contour) : out;
    }

    /**
     * Pushes the contour outward by {@code offset} chunks along its local
     * outward normal. With the traversal direction produced by
     * {@link #traceBoundary} the outward normal of a step (tx, tz) is (tz, -tx).
     */
    private List<int[]> offsetContour(List<int[]> contour, int offset) {
        int n = contour.size();
        if (n < 3) {
            return new ArrayList<>(contour);
        }
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int[] prev = contour.get((i - 1 + n) % n);
            int[] cur = contour.get(i);
            int[] next = contour.get((i + 1) % n);
            double tx = next[0] - prev[0];
            double tz = next[1] - prev[1];
            double len = Math.hypot(tx, tz);
            if (len < 1.0E-9) {
                continue;
            }
            double nx = tz / len;
            double nz = -tx / len;
            int ox = (int) Math.round(cur[0] + nx * offset);
            int oz = (int) Math.round(cur[1] + nz * offset);
            ox = Math.max(-outerRadiusChunks, Math.min(outerRadiusChunks, ox));
            oz = Math.max(-outerRadiusChunks, Math.min(outerRadiusChunks, oz));
            if (!out.isEmpty() && out.get(out.size() - 1)[0] == ox && out.get(out.size() - 1)[1] == oz) {
                continue;
            }
            out.add(new int[]{ox, oz});
        }
        if (out.size() >= 2 && out.get(0)[0] == out.get(out.size() - 1)[0] && out.get(0)[1] == out.get(out.size() - 1)[1]) {
            out.remove(out.size() - 1);
        }
        return out.size() < 3 ? new ArrayList<>(contour) : out;
    }

    /**
     * Builds one contour lap: find a boundary point of the searched component
     * around the player, trace its outer boundary, simplify it, and offset it
     * outward so the next flight expands the searched area by ~8 chunks.
     */
    private OutlinePlan buildOutlinePlan(XaeroSurfaceMap map, Set<Long> visited, int workerGeneration, long requestId) throws java.io.IOException {
        int pcx = playerChunkX;
        int pcz = playerChunkZ;
        // Pick the boundary point that is farthest along the four axial rays
        // from the player; a far point is most likely on the outer boundary
        // rather than inside a small hole.
        int[] dxs = {-1, 1, 0, 0};
        int[] dzs = {0, 0, -1, 1};
        int bestX = pcx;
        int bestZ = pcz;
        int bestDx = 1;
        int bestDz = 0;
        int bestDist = -1;
        for (int i = 0; i < 4; i++) {
            int x = pcx;
            int z = pcz;
            int d = 0;
            while (isSearched(map, visited, x + dxs[i], z + dzs[i])) {
                x += dxs[i];
                z += dzs[i];
                d++;
            }
            if (d > bestDist) {
                bestDist = d;
                bestX = x;
                bestZ = z;
                bestDx = dxs[i];
                bestDz = dzs[i];
            }
        }
        List<int[]> contour = traceBoundary(map, visited, bestX, bestZ, bestDx, bestDz);
        boolean finished = true;
        int r = outerRadiusChunks;
        for (int[] p : contour) {
            if (Math.max(Math.abs(p[0]), Math.abs(p[1])) != r) {
                finished = false;
                break;
            }
        }
        if (finished) {
            return new OutlinePlan(workerGeneration, requestId, new int[0], new int[0], true);
        }
        List<int[]> simplified = simplifyContour(contour);
        List<int[]> waypoints = offsetContour(simplified, OUTLINE_OFFSET_CHUNKS);
        int count = waypoints.size();
        int[] wx = new int[count];
        int[] wz = new int[count];
        for (int i = 0; i < count; i++) {
            wx[i] = waypoints.get(i)[0];
            wz[i] = waypoints.get(i)[1];
        }
        return new OutlinePlan(workerGeneration, requestId, wx, wz, false);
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
                abort("Spiral exploration stopped: this player does not have creative-flight permission (mayFly is false)");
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

        if (hasFlyTarget) {
            if (markPoint && !markerActive) {
                markerActive = SpiralWaypointMarker.setTarget(flyTargetChunkX * 16 + 8, flyTargetChunkZ * 16 + 8, (int) Math.round(altitude));
            }
            boolean arrived = reachTarget(player, pos, flyTargetChunkX * 16.0 + 8.0, flyTargetChunkZ * 16.0 + 8.0, flyTargetChunkX, flyTargetChunkZ, speedPerTick);
            if (arrived) {
                hasFlyTarget = false;
                waypointIndex++;
                clearMarker();
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        return advanceOutline(player, pos, speedPerTick);
    }

    private PathingCommand advanceOutline(LocalPlayer player, Vec3 pos, double speedPerTick) {
        if (outlineAwaitId < 0L) {
            outlineAwaitId = ++outlineRequestSerial;
            outlineRequestId = outlineAwaitId;
            phase = "requesting boundary outline scan";
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        OutlinePlan plan = outlinePlan;
        if (plan == null || plan.generation != generation || plan.requestId != outlineAwaitId) {
            outlineRequestId = outlineAwaitId;
            phase = "tracing explored-area boundary";
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (plan.finished) {
            complete();
            return null;
        }
        if (waypointIndex >= plan.wx.length) {
            // Lap done: trace the grown boundary again for the next lap.
            outlineAwaitId = ++outlineRequestSerial;
            outlineRequestId = outlineAwaitId;
            waypointIndex = 0;
            phase = "outline lap complete, tracing next boundary";
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        int targetX = plan.wx[waypointIndex];
        int targetZ = plan.wz[waypointIndex];
        flyTargetChunkX = targetX;
        flyTargetChunkZ = targetZ;
        hasFlyTarget = true;
        if (markPoint) {
            markerActive = SpiralWaypointMarker.setTarget(targetX * 16 + 8, targetZ * 16 + 8, (int) Math.round(altitude));
        }
        phase = String.format(Locale.ROOT, "outlining boundary, waypoint %d/%d, target chunk (%d,%d)", waypointIndex + 1, plan.wx.length, targetX, targetZ);
        boolean arrived = reachTarget(player, pos, targetX * 16.0 + 8.0, targetZ * 16.0 + 8.0, targetX, targetZ, speedPerTick);
        if (arrived) {
            hasFlyTarget = false;
            waypointIndex++;
            clearMarker();
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    /**
     * In automatic mode this flies the player to the point. In manual mode the
     * player controls movement and is considered arrived once within a few
     * blocks (horizontally) of the target chunk center.
     */
    private boolean reachTarget(LocalPlayer player, Vec3 pos, double targetX, double targetZ, int targetChunkX, int targetChunkZ, double speedPerTick) {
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
        logDirect(String.format(Locale.ROOT, "Auto spiral exploration finished: outlined square radius %d chunks, the explored boundary reached the square border.", outerRadiusChunks));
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
            return "Auto spiral exploration is not running";
        }
        OutlinePlan plan = outlinePlan;
        String planState;
        if (scanError != null) {
            planState = "ERROR " + scanError;
        } else if (plan == null || plan.generation != generation || plan.requestId != outlineAwaitId) {
            planState = "waiting for boundary trace";
        } else {
            planState = String.format(Locale.ROOT, "outline waypoint=%d/%d%s", Math.min(waypointIndex + 1, Math.max(plan.wx.length, 1)), plan.wx.length, plan.finished ? " (border reached)" : "");
        }
        String target = "(none)";
        if (hasFlyTarget) {
            target = String.format(Locale.ROOT, "chunk center=(%.0f, %.0f) block", flyTargetChunkX * 16.0 + 8.0, flyTargetChunkZ * 16.0 + 8.0);
        }
        return String.format(Locale.ROOT, "Auto spiral: phase=%s, %s, target=%s, visitedOverlay=%d, capture=9x9 chunks per %d ticks, outlineOffset=%d chunks, radius=%d chunks, spacing=%d chunks, outer=%d chunks (%d rings), Y=%.2f, speed=%.2f blocks/s, direction=%s, XaeroFolder=%s",
                phase, planState, target, visitedChunks.size(), CAPTURE_INTERVAL_TICKS, OUTLINE_OFFSET_CHUNKS, outerRadiusChunks, spacingChunks, outerRadiusChunks, ringCount,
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
        if (wasActive) {
            if (baritone.getPlayerContext().player() != null && baritone.getPlayerContext().world() != null) {
                // Stopped while still in the world (user stop, or another process took over).
                SpiralExploreResume.clear();
            } else {
                // The world was unloaded: this is a disconnect. Keep the task resumable.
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
        return "Xaero Auto-Explore Spiral";
    }

    private static final class OutlinePlan {
        final int generation;
        final long requestId;
        final int[] wx;
        final int[] wz;
        final boolean finished;

        OutlinePlan(int generation, long requestId, int[] wx, int[] wz, boolean finished) {
            this.generation = generation;
            this.requestId = requestId;
            this.wx = wx;
            this.wz = wz;
            this.finished = finished;
        }
    }
}

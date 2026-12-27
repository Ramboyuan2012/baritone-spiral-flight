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
 * The background worker reads Xaero's surface region files. Chunk coordinates
 * are ordered as a unit-step square spiral over the square [-R, R]^2, but
 * movement targets are chosen by <b>spatial locality with sweep momentum</b>:
 * the bot advances the current row at a fixed {@link #SWEEP_STRIDE_CHUNKS}
 * stride, prefers the nearest unsearched chunk in a forward cone, and only
 * turns to a different direction when the forward frontier runs out. This
 * tiles consecutive 9x9 footprints with a one-chunk overlap and avoids both
 * long cross-region commutes and re-walking already-covered ground.
 * <p>
 * For the next {@link #LOOKAHEAD_CHUNKS} spiral chunks after the frontier
 * pointer:
 * <ul>
 *     <li>if more than 75% are unsearched, the bot keeps flying without a
 *     dwell (the 9x9 per-second footprint covers the frontier band);</li>
 *     <li>otherwise it flies to the next stride point and dwells there for
 *     one second so the centered 9x9 square is actually captured.</li>
 * </ul>
 * Dense/sparse switching uses hysteresis to avoid rapid flapping on a ragged
 * frontier.
 */
public final class SpiralExploreProcess implements IBaritoneProcess, Helper {

    public static final int LOOKAHEAD_CHUNKS = 50;
    public static final int MAX_OUTER_RADIUS_CHUNKS = (Integer.MAX_VALUE - 1) / 2;
    public static final double BLOCKS_PER_CHUNK = 16.0;
    public static final int CAPTURE_RADIUS_CHUNKS = 4;
    public static final int CAPTURE_INTERVAL_TICKS = 20;
    public static final int LOCAL_SEARCH_RADIUS_CHUNKS = 64;
    public static final int DENSE_ENTER_PERCENT = 75;
    public static final int DENSE_EXIT_PERCENT = 60;
    public static final int SWEEP_STRIDE_CHUNKS = 8;
    private static final double FORWARD_CONE_MIN_DOT = 0.5;
    private static final double MIN_SPEED = 0.1;
    private static final double MAX_SPEED = 20.0;
    private static final long SCAN_REFRESH_MS = 180L;

    private final IBaritone baritone;

    private volatile boolean active;
    private volatile int generation;
    private volatile long scanCursor;
    private volatile long totalScanChunks;
    private volatile Set<Long> visitedChunks = ConcurrentHashMap.newKeySet();
    private volatile ScanSnapshot snapshot;
    private volatile String mapDirectory = "(not located yet)";
    private volatile int playerChunkX;
    private volatile int playerChunkZ;
    private volatile double sweepHeadingX;
    private volatile double sweepHeadingZ;
    private volatile boolean haveSweepHeading;

    private int outerRadiusChunks;
    private int spacingChunks;
    private int ringCount;
    private double altitude;
    private double speedBlocksPerSecond;
    private boolean clockwise;
    private Path gameDirectory;

    // Accessed only on the client thread.
    private long flyTargetIndex = -1L;
    private long dwellTargetIndex = -1L;
    private boolean dwellOnArrival;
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
        this.flyTargetIndex = -1L;
        this.dwellTargetIndex = -1L;
        this.dwellOnArrival = false;
        this.dwellTicks = 0;
        // Xaero has normally already captured the area around the player
        // before the command is used. Take the first 9x9 sample immediately.
        this.ticksUntilNextCapture = 0;
        this.denseMode = false;
        this.sweepHeadingX = 0.0;
        this.sweepHeadingZ = 0.0;
        this.haveSweepHeading = false;
        this.phase = "waiting for Xaero scan";
        this.snapshot = null;
        this.mapDirectory = "(not located yet)";
        this.active = true;
        final int workerGeneration = this.generation;
        scannerThread = new Thread(() -> scanLoop(workerGeneration), "Baritone-Spiral-Xaero-Scanner");
        scannerThread.setDaemon(true);
        scannerThread.start();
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
                long windowEnd = cursor + windowLength;
                Set<Long> visited = visitedChunks;
                int missingInWindow = 0;
                long nextMissing = -1L;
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
                    // Stop as soon as the window has been counted and the first
                    // missing chunk has been found. Never walk a huge uncapped
                    // range just to refresh one snapshot.
                    if (i + 1L >= windowEnd && nextMissing != -1L) {
                        break;
                    }
                }

                // Spatial-locality target selection, in three tiers so the bot
                // sweeps the frontier in long forward rows instead of hopping
                // between distant corners or re-walking already-covered land:
                //   1. continue the current row at a fixed stride so consecutive
                //      9x9 footprints tile with only a one-chunk overlap
                //      (stopping at the nearest missing chunk would only move
                //      5 chunks and waste almost half of each footprint);
                //   2. otherwise prefer the nearest missing chunk inside a
                //      forward 60-degree cone, keeping the sweep moving ahead;
                //   3. otherwise turn to the nearest missing chunk anywhere.
                long localTarget = -1L;
                int localDistance = Integer.MAX_VALUE;
                if (nextMissing != -1L) {
                    int pcx = playerChunkX;
                    int pcz = playerChunkZ;
                    if (haveSweepHeading) {
                        int ax = pcx + (int) Math.rint(sweepHeadingX * SWEEP_STRIDE_CHUNKS);
                        int az = pcz + (int) Math.rint(sweepHeadingZ * SWEEP_STRIDE_CHUNKS);
                        if ((ax != pcx || az != pcz) && isUnsearched(map, visited, ax, az)) {
                            localTarget = spiralIndex(ax, az);
                            localDistance = SWEEP_STRIDE_CHUNKS;
                        }
                    }
                    if (localTarget == -1L && haveSweepHeading) {
                        localTarget = nearestMissing(map, visited, pcx, pcz, sweepHeadingX, sweepHeadingZ, FORWARD_CONE_MIN_DOT);
                        if (localTarget != -1L) {
                            long key = chunkAt(localTarget);
                            localDistance = chebyshev(pcx, pcz, XaeroSurfaceMap.unpackX(key), XaeroSurfaceMap.unpackZ(key));
                        }
                    }
                    if (localTarget == -1L) {
                        localTarget = nearestMissing(map, visited, pcx, pcz, 0.0, 0.0, -2.0);
                        if (localTarget != -1L) {
                            long key = chunkAt(localTarget);
                            localDistance = chebyshev(pcx, pcz, XaeroSurfaceMap.unpackX(key), XaeroSurfaceMap.unpackZ(key));
                        }
                    }
                }

                if (active && generation == workerGeneration) {
                    snapshot = new ScanSnapshot(workerGeneration, cursor, windowLength, missingInWindow, nextMissing, localTarget, localDistance, null);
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
                        snapshot = new ScanSnapshot(workerGeneration, scanCursor, 0, 0, -1L, -1L, Integer.MAX_VALUE, "Xaero scan failed: " + t.getMessage());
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
            // The outer catch handles scan errors; treat this cell as not a
            // candidate for this pass.
            return false;
        }
    }

    /**
     * Nearest unsearched chunk around (pcx,pcz), searched in expanding
     * Chebyshev rings. When {@code minDot > -1}, only candidates whose unit
     * direction from the player dots at least {@code minDot} against
     * ({@code coneX},{@code coneZ}) are considered; this keeps the sweep
     * moving forward instead of doubling back over covered ground.
     */
    private long nearestMissing(XaeroSurfaceMap map, Set<Long> visited, int pcx, int pcz, double coneX, double coneZ, double minDot) {
        for (int r = 0; r <= LOCAL_SEARCH_RADIUS_CHUNKS; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz : new int[]{-r, r}) {
                    if (coneOk(pcx, pcz, pcx + dx, pcz + dz, coneX, coneZ, minDot) && isUnsearched(map, visited, pcx + dx, pcz + dz)) {
                        return spiralIndex(pcx + dx, pcz + dz);
                    }
                }
            }
            for (int dz = -(r - 1); dz <= (r - 1); dz++) {
                for (int dx : new int[]{-r, r}) {
                    if (coneOk(pcx, pcz, pcx + dx, pcz + dz, coneX, coneZ, minDot) && isUnsearched(map, visited, pcx + dx, pcz + dz)) {
                        return spiralIndex(pcx + dx, pcz + dz);
                    }
                }
            }
        }
        return -1L;
    }

    private static boolean coneOk(int pcx, int pcz, int cx, int cz, double coneX, double coneZ, double minDot) {
        if (minDot <= -1.0) {
            return true;
        }
        double dx = cx - pcx;
        double dz = cz - pcz;
        double len = Math.hypot(dx, dz);
        if (len < 1.0E-9) {
            return true;
        }
        return (dx / len * coneX + dz / len * coneZ) >= minDot;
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
        this.playerChunkX = playerChunkX;
        this.playerChunkZ = playerChunkZ;
        visitedChunks.add(XaeroSurfaceMap.pack(playerChunkX, playerChunkZ));
        // Xaero records a 9x9 chunk square around the player once per second.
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
            flyToward(player, pos, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0, speedPerTick);
            dwellTicks++;
            if (dwellTicks >= CAPTURE_INTERVAL_TICKS) {
                markCaptureFootprint(targetChunkX, targetChunkZ);
                visitedChunks.add(key);
                dwellTargetIndex = -1L;
                dwellTicks = 0;
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (flyTargetIndex >= 0L) {
            long targetIndex = flyTargetIndex;
            long key = chunkAt(targetIndex);
            int targetChunkX = XaeroSurfaceMap.unpackX(key);
            int targetChunkZ = XaeroSurfaceMap.unpackZ(key);
            boolean arrived = flyToward(player, pos, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0, speedPerTick);
            if (arrived) {
                flyTargetIndex = -1L;
                if (dwellOnArrival) {
                    dwellTargetIndex = targetIndex;
                    dwellTicks = 0;
                    phase = "capturing 9x9 at target (dwell)";
                }
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (current == null || current.generation != generation) {
            phase = "waiting for Xaero scan";
            // Do not write a zero velocity every tick while waiting.
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (current.nextMissingIndex < 0L) {
            complete();
            return null;
        }

        // Advance the spiral frontier pointer to the first unsearched chunk.
        // It is monotonic: the searched set only grows, so a stale snapshot can
        // never move the frontier backward.
        scanCursor = Math.max(scanCursor, current.nextMissingIndex);

        boolean dense;
        if (current.windowLength == LOOKAHEAD_CHUNKS) {
            int missing = current.missingInWindow;
            if (denseMode) {
                // Hysteresis: leave dense mode only after it drops well below
                // the entry threshold, avoiding rapid flapping on ragged edges.
                dense = missing * 100 > current.windowLength * DENSE_EXIT_PERCENT;
            } else {
                dense = missing * 100 > current.windowLength * DENSE_ENTER_PERCENT;
            }
        } else {
            dense = false;
        }
        denseMode = dense;

        long targetIndex = current.localTargetIndex >= 0L ? current.localTargetIndex : current.nextMissingIndex;
        flyTargetIndex = targetIndex;
        dwellOnArrival = !dense;
        setSweepHeading(pos.x, pos.z, targetIndex);
        phase = dense ? "dense frontier -> sweep forward (no dwell)" : "sparse frontier -> stride capture (dwell)";

        long targetKey = chunkAt(targetIndex);
        int targetChunkX = XaeroSurfaceMap.unpackX(targetKey);
        int targetChunkZ = XaeroSurfaceMap.unpackZ(targetKey);
        boolean arrived = flyToward(player, pos, targetChunkX * 16.0 + 8.0, targetChunkZ * 16.0 + 8.0, speedPerTick);
        if (arrived) {
            flyTargetIndex = -1L;
            if (dwellOnArrival) {
                dwellTargetIndex = targetIndex;
                dwellTicks = 0;
                phase = "capturing 9x9 at target (dwell)";
            }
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

    /**
     * Records the sweep direction the bot is currently following. The scanner
     * uses it to keep advancing the same row at a fixed stride and to prefer
     * forward candidates, which avoids doubling back over covered ground.
     */
    private void setSweepHeading(double fromX, double fromZ, long targetIndex) {
        long key = chunkAt(targetIndex);
        double dx = XaeroSurfaceMap.unpackX(key) * 16.0 + 8.0 - fromX;
        double dz = XaeroSurfaceMap.unpackZ(key) * 16.0 + 8.0 - fromZ;
        double len = Math.hypot(dx, dz);
        if (len > 1.0E-6) {
            sweepHeadingX = dx / len;
            sweepHeadingZ = dz / len;
            haveSweepHeading = true;
        }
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
            scanState = String.format(Locale.ROOT, "window=%d chunks, unsearched=%d, searched=%d, nextMissingIndex=%d, localMissing=%s (dist=%d)", s.windowLength, s.missingInWindow, s.windowLength - s.missingInWindow, s.nextMissingIndex, s.localTargetIndex >= 0 ? String.valueOf(s.localTargetIndex) : "none", s.localTargetDistance);
        }
        String target = "(none)";
        if (dwellTargetIndex >= 0L) {
            target = String.format(Locale.ROOT, "capturing 9x9 at chunk index %d (dwell %d/%d ticks)", dwellTargetIndex, dwellTicks, CAPTURE_INTERVAL_TICKS);
        } else if (flyTargetIndex >= 0L) {
            long key = chunkAt(flyTargetIndex);
            target = String.format(Locale.ROOT, "chunk center=(%.0f, %.0f) block", XaeroSurfaceMap.unpackX(key) * 16.0 + 8.0, XaeroSurfaceMap.unpackZ(key) * 16.0 + 8.0);
        }
        String mode = dwellTargetIndex >= 0L ? "dwell" : flyTargetIndex >= 0L ? (dwellOnArrival ? "sparse-fly" : "dense-fly") : denseMode ? "dense" : "sparse";
        return String.format(Locale.ROOT, "Auto spiral: phase=%s, frontier=%d/%d, %s, target=%s, visitedOverlay=%d, capture=9x9 chunks per %d ticks, localSearchRadius=%d chunks, stride=%d chunks, mode=%s, radius=%d chunks, spacing=%d chunks, outer=%d chunks (%d rings), Y=%.2f, speed=%.2f blocks/s, direction=%s, XaeroFolder=%s",
                phase, scanCursor, totalScanChunks, scanState, target, visitedChunks.size(), CAPTURE_INTERVAL_TICKS, LOCAL_SEARCH_RADIUS_CHUNKS, SWEEP_STRIDE_CHUNKS, mode, outerRadiusChunks, spacingChunks, outerRadiusChunks, ringCount,
                altitude, speedBlocksPerSecond, clockwise ? "cw" : "ccw", mapDirectory);
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int chebyshev(int ax, int az, int bx, int bz) {
        return Math.max(Math.abs(ax - bx), Math.abs(az - bz));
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
        final long localTargetIndex;
        final int localTargetDistance;
        final String error;

        ScanSnapshot(int generation, long cursor, int windowLength, int missingInWindow, long nextMissingIndex, long localTargetIndex, int localTargetDistance, String error) {
            this.generation = generation;
            this.cursor = cursor;
            this.windowLength = windowLength;
            this.missingInWindow = missingInWindow;
            this.nextMissingIndex = nextMissingIndex;
            this.localTargetIndex = localTargetIndex;
            this.localTargetDistance = localTargetDistance;
            this.error = error;
        }
    }
}

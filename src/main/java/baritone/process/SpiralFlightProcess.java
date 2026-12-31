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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Creative-flight square spiral centred on block X=0, Z=0.
 * <p>
 * Coordinates in the user-facing command are chunk coordinates. Chunk point
 * (cx, cz) maps to block point (cx * 16, cz * 16). With chunk spacing 3 and
 * the default clockwise direction, the waypoints are:
 * (0,0) -> (3,0) -> (3,3) -> (-3,3) -> (-3,-3) -> (6,-3) -> ...
 * <p>
 * This process deliberately does not use the walking pathfinder. It asks
 * Baritone's process manager to keep normal pathing paused, then steers the
 * local creative-flying player between the generated waypoints. Map
 * recording remains entirely the job of the installed map mod.
 */
public final class SpiralFlightProcess implements IBaritoneProcess, Helper {

    public static final double BLOCKS_PER_CHUNK = 16.0;
    private static final double MIN_SPEED = 0.1;
    private static final double MAX_SPEED = 20.0;
    private static final int MAX_RINGS = 10000;
    private static final double MANUAL_ARRIVAL_RADIUS = 4.0;

    private final IBaritone baritone;

    private boolean active;
    private double requestedOuterChunks;
    private double outerChunks;
    private double spacingChunks;
    private int ringCount;
    private double altitude;
    private double speedBlocksPerSecond;
    private boolean clockwise;
    private boolean manualMode;
    private boolean markPoint;

    private List<double[]> waypoints;
    private int waypointIndex;
    private boolean finishPending;
    private boolean markerActive;
    private int markerChunkX = Integer.MIN_VALUE;
    private int markerChunkZ = Integer.MIN_VALUE;

    public SpiralFlightProcess(IBaritone baritone) {
        this.baritone = baritone;
    }

    /**
     * @return null when the settings are valid, otherwise a human-readable error.
     */
    public static String validate(double outerChunks, double spacingChunks, double altitude, double speed) {
        if (!Double.isFinite(spacingChunks) || spacingChunks <= 0.0) {
            return "spacing must be a finite number > 0 (unit: chunks)";
        }
        if (!Double.isFinite(outerChunks) || outerChunks <= 0.0) {
            return "outerRadius must be a finite number > 0 (unit: chunks)";
        }
        if (outerChunks + 1.0E-9 < spacingChunks) {
            return "outerRadius must be at least one spacing";
        }
        double rings = Math.floor(outerChunks / spacingChunks + 1.0E-9);
        if (rings > MAX_RINGS) {
            return "too many rings (max " + MAX_RINGS + "); increase spacing or reduce outerRadius";
        }
        if (!Double.isFinite(altitude)) {
            return "altitude must be a finite number";
        }
        if (!Double.isFinite(speed) || speed < MIN_SPEED || speed > MAX_SPEED) {
            return String.format(Locale.ROOT, "speed must be between %.1f and %.1f blocks/second", MIN_SPEED, MAX_SPEED);
        }
        return null;
    }

    /**
     * Builds the square-spiral waypoints in block coordinates.
     * <p>
     * Leg lengths are spacing, spacing, 2*spacing, 2*spacing, 3*spacing, ...
     * with directions +X, +Z, -X, -Z for clockwise (the direction shown in
     * the specification). The route starts at the origin (0,0).
     */
    private static List<double[]> buildWaypoints(double spacingChunks, int rings, boolean clockwise) {
        double spacingBlocks = spacingChunks * BLOCKS_PER_CHUNK;
        int[] dirX = {1, 0, -1, 0};
        int[] dirZ = clockwise ? new int[]{0, 1, 0, -1} : new int[]{0, -1, 0, 1};
        List<double[]> result = new ArrayList<>(rings * 4 + 1);
        double x = 0.0;
        double z = 0.0;
        result.add(new double[]{0.0, 0.0});
        for (int leg = 0; leg < rings * 4; leg++) {
            double lengthBlocks = spacingBlocks * (leg / 2 + 1);
            x += dirX[leg % 4] * lengthBlocks;
            z += dirZ[leg % 4] * lengthBlocks;
            result.add(new double[]{x, z});
        }
        return result;
    }

    public void start(double requestedOuterChunks, double spacingChunks, double altitude, double speedBlocksPerSecond, boolean clockwise, boolean manualMode, boolean markPoint) {
        this.requestedOuterChunks = requestedOuterChunks;
        this.spacingChunks = spacingChunks;
        this.ringCount = (int) Math.floor(requestedOuterChunks / spacingChunks + 1.0E-9);
        this.outerChunks = ringCount * spacingChunks;
        this.altitude = altitude;
        this.speedBlocksPerSecond = speedBlocksPerSecond;
        this.clockwise = clockwise;
        this.manualMode = manualMode;
        this.markPoint = markPoint;
        this.waypoints = buildWaypoints(spacingChunks, ringCount, clockwise);
        this.waypointIndex = 0;
        this.finishPending = false;
        this.markerActive = false;
        this.markerChunkX = Integer.MIN_VALUE;
        this.markerChunkZ = Integer.MIN_VALUE;
        this.active = true;
    }

    public boolean isRunning() {
        return active;
    }

    public String status() {
        if (!active) {
            return "Square spiral flight is not running";
        }
        LocalPlayer player = baritone.getPlayerContext().player();
        if (player == null) {
            return "Square spiral flight is active but there is no local player";
        }
        Vec3 p = player.position();
        double currentRadiusChunks = Math.max(Math.abs(p.x), Math.abs(p.z)) / BLOCKS_PER_CHUNK;
        int shownIndex = Math.min(waypointIndex, waypoints.size() - 1);
        double[] target = waypoints.get(shownIndex);
        return String.format(
                Locale.ROOT,
                "Square spiral: blocks=(%.2f, %.2f), radius=%.3f chunks, target=(%.3f, %.3f) chunks, waypoint=%d/%d, spacing=%.3f chunks, outer=%.3f chunks (%d rings), requestedOuter=%.3f, Y=%.2f, speed=%.2f blocks/s, direction=%s",
                p.x, p.z, currentRadiusChunks, target[0] / BLOCKS_PER_CHUNK, target[1] / BLOCKS_PER_CHUNK,
                shownIndex, waypoints.size() - 1, spacingChunks, outerChunks, ringCount, requestedOuterChunks,
                altitude, speedBlocksPerSecond, clockwise ? "cw" : "ccw"
        );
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
        if (!manualMode) {
            if (!player.getAbilities().mayfly) {
                abort("Spiral flight stopped: this player does not have creative-flight permission (mayFly is false)");
                return null;
            }

            // Directly enabling flying sends an abilities update to the server.
            // The server only accepts this when it has granted mayFly (creative mode).
            if (!player.getAbilities().flying) {
                player.getAbilities().flying = true;
                player.onUpdateAbilities();
            }
        }

        Vec3 pos = player.position();
        double speedPerTick = speedBlocksPerSecond / 20.0;

        if (finishPending) {
            // The previous tick's velocity took us onto the final waypoint.
            // If an explicit target altitude was supplied, hold at the final
            // point until that altitude is reached before ending the task.
            if (!manualMode) {
                double remainingY = altitude - pos.y;
                if (Math.abs(remainingY) > 0.05) {
                    double maxVertical = Math.min(0.25, speedPerTick * 0.75);
                    double vy = clamp(remainingY * 0.05, -maxVertical, maxVertical);
                    applyFlightVelocity(player, 0.0, 0.0, vy, speedPerTick);
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
            finish();
            return null;
        }

        if (waypointIndex >= waypoints.size()) {
            finish();
            return null;
        }

        double[] target = waypoints.get(waypointIndex);
        int targetChunkX = Math.floorDiv((int) Math.floor(target[0]), 16);
        int targetChunkZ = Math.floorDiv((int) Math.floor(target[1]), 16);
        double centerX = targetChunkX * 16.0 + 8.0;
        double centerZ = targetChunkZ * 16.0 + 8.0;
        updateMarker(targetChunkX, targetChunkZ);

        if (manualMode) {
            double dx = centerX - pos.x;
            double dz = centerZ - pos.z;
            if (dx * dx + dz * dz <= MANUAL_ARRIVAL_RADIUS * MANUAL_ARRIVAL_RADIUS) {
                waypointIndex++;
                clearMarker();
                if (waypointIndex >= waypoints.size()) {
                    finishPending = true;
                }
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        double dx = target[0] - pos.x;
        double dz = target[1] - pos.z;
        double distance = Math.hypot(dx, dz);
        double vx;
        double vz;
        if (distance <= speedPerTick) {
            // Land exactly on the corner. The next tick starts the next leg,
            // giving the square spiral its sharp turns rather than a curve.
            vx = dx;
            vz = dz;
            waypointIndex++;
            clearMarker();
            if (waypointIndex >= waypoints.size()) {
                finishPending = true;
            }
        } else {
            vx = dx / distance * speedPerTick;
            vz = dz / distance * speedPerTick;
        }

        double yError = altitude - pos.y;
        double maxVertical = Math.min(0.25, speedPerTick * 0.75);
        double vy = Math.abs(yError) < 0.01 ? 0.0 : clamp(yError * 0.05, -maxVertical, maxVertical);
        applyFlightVelocity(player, vx, vz, vy, speedPerTick);

        // REQUEST_PAUSE keeps Baritone's walking path executor from replacing
        // our velocity with its own movement inputs or starting a new path.
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private void updateMarker(int chunkX, int chunkZ) {
        if (!markPoint) {
            return;
        }
        if (markerActive && markerChunkX == chunkX && markerChunkZ == chunkZ) {
            return;
        }
        markerActive = SpiralWaypointMarker.setTarget(chunkX * 16 + 8, chunkZ * 16 + 8, (int) Math.round(altitude));
        markerChunkX = chunkX;
        markerChunkZ = chunkZ;
    }

    private void clearMarker() {
        if (markerActive) {
            SpiralWaypointMarker.clear();
            markerActive = false;
        }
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

    private void finish() {
        stop(true);
        logDirect(String.format(Locale.ROOT, "Square spiral flight finished: outer radius %.3f chunks (%d rings), final waypoint (%.0f, %.0f) blocks", outerChunks, ringCount, waypoints.get(waypoints.size() - 1)[0], waypoints.get(waypoints.size() - 1)[1]));
    }

    private void stop(boolean zeroVelocity) {
        clearMarker();
        active = false;
        if (!zeroVelocity) {
            return;
        }
        if (manualMode) {
            return;
        }
        LocalPlayer player = baritone.getPlayerContext().player();
        if (player != null) {
            player.setDeltaMovement(0.0, 0.0, 0.0);
        }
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
        // #stop / #cancel / leaving the world must also stop the creative-flight
        // velocity we control outside the normal walking path executor.
        boolean wasActive = active;
        stop(wasActive);
    }

    @Override
    public double priority() {
        // Take control from walking/building processes when the user starts
        // a spiral. #stop still cancels all processes normally.
        return 100.0;
    }

    @Override
    public String displayName0() {
        return String.format(Locale.ROOT, "Square Spiral Flight (spacing %.3f chunks, outer %.3f chunks)", spacingChunks, outerChunks);
    }
}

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

import java.util.Locale;

/**
 * Creative-flight spiral centred on world X=0, Z=0.
 * <p>
 * This process deliberately does not use the walking pathfinder. It asks
 * Baritone's process manager to keep normal pathing paused, then steers the
 * local creative-flying player toward a continuously expanding spiral. Map
 * recording remains entirely the job of the installed map mod.
 */
public final class SpiralFlightProcess implements IBaritoneProcess, Helper {

    private static final double TWO_PI = Math.PI * 2.0;
    private static final double MIN_INNER_RADIUS = 1.0;
    private static final double MIN_SPEED = 0.1;
    private static final double MAX_SPEED = 20.0;

    private final IBaritone baritone;

    private boolean active;
    private double innerRadius;
    private double outerRadius;
    private double ringSpacing;
    private double altitude;
    private double speedBlocksPerSecond;
    private int direction; // +1 = counterclockwise, -1 = clockwise

    private double lastPolarAngle;
    private double angularProgress;
    private boolean enteredSpiral;
    private boolean reachedOuterRadius;
    private double finishProgress;

    public SpiralFlightProcess(IBaritone baritone) {
        this.baritone = baritone;
    }

    /**
     * @return null when the settings are valid, otherwise a human-readable error.
     */
    public static String validate(double innerRadius, double outerRadius, double ringSpacing, double altitude, double speed) {
        if (!Double.isFinite(outerRadius) || outerRadius < MIN_INNER_RADIUS) {
            return "outerRadius must be a finite number >= " + MIN_INNER_RADIUS;
        }
        if (!Double.isFinite(innerRadius) || innerRadius < MIN_INNER_RADIUS) {
            return "innerRadius must be a finite number >= " + MIN_INNER_RADIUS;
        }
        if (innerRadius > outerRadius) {
            return "innerRadius must not be larger than outerRadius";
        }
        if (!Double.isFinite(ringSpacing) || ringSpacing <= 0.0) {
            return "ringSpacing must be a finite number > 0";
        }
        if (!Double.isFinite(altitude)) {
            return "altitude must be a finite number";
        }
        if (!Double.isFinite(speed) || speed < MIN_SPEED || speed > MAX_SPEED) {
            return String.format(Locale.ROOT, "speed must be between %.1f and %.1f blocks/second", MIN_SPEED, MAX_SPEED);
        }
        return null;
    }

    public void start(double innerRadius, double outerRadius, double ringSpacing, double altitude, double speedBlocksPerSecond, boolean counterclockwise) {
        this.innerRadius = innerRadius;
        this.outerRadius = outerRadius;
        this.ringSpacing = ringSpacing;
        this.altitude = altitude;
        this.speedBlocksPerSecond = speedBlocksPerSecond;
        this.direction = counterclockwise ? 1 : -1;
        this.lastPolarAngle = 0.0;
        this.angularProgress = 0.0;
        this.enteredSpiral = false;
        this.reachedOuterRadius = false;
        // When innerRadius == outerRadius this is a single circular lap.
        this.finishProgress = innerRadius >= outerRadius ? TWO_PI : Double.POSITIVE_INFINITY;
        this.active = true;
    }

    public boolean isRunning() {
        return active;
    }

    public String status() {
        if (!active) {
            return "Spiral flight is not running";
        }
        LocalPlayer player = baritone.getPlayerContext().player();
        if (player == null) {
            return "Spiral flight is active but there is no local player";
        }
        Vec3 p = player.position();
        double distance = Math.hypot(p.x, p.z);
        double target = currentTargetRadius();
        return String.format(
                Locale.ROOT,
                "Spiral: position=(%.2f, %.2f), radius=%.2f, targetRadius=%.2f, range=%.2f..%.2f, spacing=%.2f, Y=%.2f, speed=%.2f blocks/s, direction=%s, turns=%.3f",
                p.x, p.z, distance, target, innerRadius, outerRadius, ringSpacing, altitude, speedBlocksPerSecond,
                direction > 0 ? "ccw" : "cw", Math.max(0.0, angularProgress) / TWO_PI
        );
    }

    private double currentTargetRadius() {
        if (reachedOuterRadius) {
            return outerRadius;
        }
        return Math.min(outerRadius, innerRadius + ringSpacing * Math.max(0.0, angularProgress) / TWO_PI);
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
            abort("Spiral flight stopped: this player does not have creative-flight permission (mayFly is false)");
            return null;
        }

        // Directly enabling flying sends an abilities update to the server.
        // The server only accepts this when it has granted mayFly (creative mode).
        if (!player.getAbilities().flying) {
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
        }

        Vec3 pos = player.position();
        double dx = pos.x;
        double dz = pos.z;
        double distance = Math.hypot(dx, dz);
        double polarAngle = distance > 1.0E-6 ? Math.atan2(dz, dx) : 0.0;
        double speedPerTick = speedBlocksPerSecond / 20.0;

        double yError = altitude - pos.y;
        double maxVertical = Math.min(0.25, speedPerTick * 0.75);
        double vy = Math.abs(yError) < 0.01 ? 0.0 : clamp(yError * 0.05, -maxVertical, maxVertical);

        double radialX;
        double radialZ;
        if (distance > 1.0E-4) {
            radialX = dx / distance;
            radialZ = dz / distance;
        } else {
            // At the exact centre there is no polar angle. Start toward +X.
            radialX = 1.0;
            radialZ = 0.0;
        }

        if (!enteredSpiral) {
            // First get onto the requested inner ring. Counting an angle near
            // the origin would be meaningless (and would advance the spiral
            // radius far too quickly), so move radially until we are close.
            double tolerance = Math.max(0.1, Math.min(1.0, innerRadius * 0.25));
            if (Math.abs(distance - innerRadius) <= tolerance) {
                enteredSpiral = true;
                lastPolarAngle = polarAngle;
                angularProgress = 0.0;
            } else {
                double radialCorrection = clamp((innerRadius - distance) * 0.02, -0.8 * speedPerTick, 0.8 * speedPerTick);
                applyFlightVelocity(player, radialX * radialCorrection, radialZ * radialCorrection, vy, speedPerTick);
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }

        // Unwrap the angle so crossing the +/-pi seam does not create a jump.
        double deltaAngle = Math.atan2(Math.sin(polarAngle - lastPolarAngle), Math.cos(polarAngle - lastPolarAngle));
        lastPolarAngle = polarAngle;
        angularProgress += direction * deltaAngle;

        if (!reachedOuterRadius && innerRadius + ringSpacing * Math.max(0.0, angularProgress) / TWO_PI >= outerRadius) {
            reachedOuterRadius = true;
            // Finish one complete lap at the outer radius so that the final
            // ring is filled rather than stopping as soon as it is reached.
            finishProgress = Math.max(0.0, angularProgress) + TWO_PI;
        }
        if (angularProgress >= finishProgress) {
            finish();
            return null;
        }

        double targetRadius = currentTargetRadius();
        double tangentX = -radialZ * direction;
        double tangentZ = radialX * direction;

        // Direct velocity control makes the configured speed meaningful while
        // flying (holding the vanilla forward key would only give one speed).
        double radialCorrection = clamp((targetRadius - distance) * 0.02, -0.8 * speedPerTick, 0.8 * speedPerTick);
        double tangentialSpeed = Math.sqrt(Math.max(0.0, speedPerTick * speedPerTick - radialCorrection * radialCorrection));
        double vx = radialX * radialCorrection + tangentX * tangentialSpeed;
        double vz = radialZ * radialCorrection + tangentZ * tangentialSpeed;

        applyFlightVelocity(player, vx, vz, vy, speedPerTick);

        // REQUEST_PAUSE keeps Baritone's walking path executor from replacing
        // our velocity with its own movement inputs or starting a new path.
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private static void applyFlightVelocity(LocalPlayer player, double vx, double vz, double vy, double speedPerTick) {
        player.setDeltaMovement(vx, vy, vz);
        player.setYRot((float) Math.toDegrees(Math.atan2(-vx, vz)));
        player.setXRot((float) -Math.toDegrees(Math.atan2(vy, speedPerTick)));
    }

    private void abort(String message) {
        stop(true);
        logDirect(message);
    }

    private void finish() {
        stop(true);
        logDirect(String.format(Locale.ROOT, "Spiral flight finished at radius %.2f (one full outer lap completed)", outerRadius));
    }

    private void stop(boolean zeroVelocity) {
        active = false;
        if (!zeroVelocity) {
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
        return String.format(Locale.ROOT, "Spiral Flight (%.1f..%.1f)", innerRadius, outerRadius);
    }
}

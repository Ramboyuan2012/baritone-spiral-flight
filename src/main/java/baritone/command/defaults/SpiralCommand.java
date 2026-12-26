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

package baritone.command.defaults;

import baritone.api.IBaritone;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.process.SpiralFlightProcess;
import net.minecraft.client.player.LocalPlayer;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Starts an outward creative-flight spiral centred on world X=0, Z=0.
 * Only movement is controlled here; mapping is left to the user's map mod.
 */
public class SpiralCommand extends Command {

    public static final double DEFAULT_INNER_RADIUS = 4.0;
    public static final double DEFAULT_RING_SPACING = 4.0;
    public static final double DEFAULT_SPEED = 4.0;

    private final SpiralFlightProcess spiral;

    public SpiralCommand(IBaritone baritone) {
        super(baritone, "spiral", "orbitflight");
        this.spiral = new SpiralFlightProcess(baritone);
        baritone.getPathingControlManager().registerProcess(this.spiral);
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        args.requireMax(6);
        if (args.hasAny() && args.peekString().equalsIgnoreCase("stop")) {
            args.requireExactly(1);
            baritone.getPathingBehavior().cancelEverything();
            logDirect("Spiral flight stopped");
            return;
        }
        if (args.hasAny() && args.peekString().equalsIgnoreCase("status")) {
            args.requireExactly(1);
            logDirect(spiral.status());
            return;
        }

        args.requireMin(1);
        double outerRadius = args.getAs(Double.class);
        double innerRadius = DEFAULT_INNER_RADIUS;
        double ringSpacing = DEFAULT_RING_SPACING;
        double altitude = Double.NaN;
        double speed = DEFAULT_SPEED;
        boolean counterclockwise = true;

        if (args.hasAny()) {
            innerRadius = args.getAs(Double.class);
        }
        if (args.hasAny()) {
            ringSpacing = args.getAs(Double.class);
        }
        if (args.hasAny()) {
            altitude = args.getAs(Double.class);
        }
        if (args.hasAny()) {
            speed = args.getAs(Double.class);
        }
        if (args.hasAny()) {
            String direction = args.getString().toLowerCase(Locale.ROOT);
            if (direction.equals("cw") || direction.equals("clockwise")) {
                counterclockwise = false;
            } else if (direction.equals("ccw") || direction.equals("counterclockwise")) {
                counterclockwise = true;
            } else {
                throw new CommandInvalidStateException("direction must be cw or ccw");
            }
        }
        args.requireMax(0);

        LocalPlayer player = ctx.player();
        if (player == null) {
            throw new CommandInvalidStateException("No local player");
        }
        if (!player.getAbilities().mayfly) {
            throw new CommandInvalidStateException("Creative flight is not available (mayFly is false). Switch to creative mode on a server that allows it first.");
        }
        if (Double.isNaN(altitude)) {
            altitude = player.position().y;
        }
        String validationError = SpiralFlightProcess.validate(innerRadius, outerRadius, ringSpacing, altitude, speed);
        if (validationError != null) {
            throw new CommandInvalidStateException(validationError);
        }

        // Stop existing Baritone tasks before taking over movement. This also
        // stops a previously running spiral through onLostControl().
        baritone.getPathingBehavior().cancelEverything();
        spiral.start(innerRadius, outerRadius, ringSpacing, altitude, speed, counterclockwise);
        logDirect(String.format(
                Locale.ROOT,
                "Spiral flight started: centre=(0,0), inner=%.2f, outer=%.2f, ringSpacing=%.2f, Y=%.2f, speed=%.2f blocks/s, direction=%s. Use #stop to stop or #spiral status to check.",
                innerRadius, outerRadius, ringSpacing, altitude, speed, counterclockwise ? "ccw" : "cw"
        ));
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) {
        if (args.hasAtMost(1)) {
            String prefix = args.rawRest().toLowerCase(Locale.ROOT);
            return Stream.of("stop", "status").filter(s -> s.startsWith(prefix));
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Creative-flight outward spiral around (0,0)";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Flies the local player in an outward spiral centred on world X=0, Z=0 using creative flight.",
                "This only controls movement (turn, altitude, speed); map recording is not handled.",
                "",
                "Usage:",
                "> spiral <outerRadius> [innerRadius] [ringSpacing] [altitude] [speed] [cw|ccw]",
                "> spiral status",
                "> spiral stop",
                "",
                "Defaults: innerRadius=4, ringSpacing=4, altitude=current Y, speed=4 blocks/second, direction=ccw.",
                "After reaching outerRadius it completes one more full lap and stops. #stop also stops it.",
                "Use cw or ccw as the final argument. If you pass a direction you must pass altitude and speed before it.",
                "Requires creative flight permission (mayFly). Keep movement keys released while it is active."
        );
    }
}

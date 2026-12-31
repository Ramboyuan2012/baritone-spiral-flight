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
 * Starts a square outward spiral centred on block X=0, Z=0.
 * Radius and spacing are measured in chunks. Only movement is controlled
 * here; mapping is left to the user's map mod.
 */
public class SpiralCommand extends Command {

    public static final double DEFAULT_SPACING_CHUNKS = 3.0;
    public static final double DEFAULT_SPEED_BLOCKS_PER_SECOND = 4.0;

    private final SpiralFlightProcess spiral;

    public SpiralCommand(IBaritone baritone) {
        super(baritone, "spiral", "squarespiral");
        this.spiral = new SpiralFlightProcess(baritone);
        baritone.getPathingControlManager().registerProcess(this.spiral);
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        args.requireMax(7);
        if (args.hasAny() && args.peekString().equalsIgnoreCase("stop")) {
            args.requireExactly(1);
            baritone.getPathingBehavior().cancelEverything();
            logDirect("Square spiral flight stopped");
            return;
        }
        if (args.hasAny() && args.peekString().equalsIgnoreCase("status")) {
            args.requireExactly(1);
            logDirect(spiral.status());
            return;
        }

        args.requireMin(1);
        double outerChunks = args.getAs(Double.class);
        double spacingChunks = DEFAULT_SPACING_CHUNKS;
        double altitude = Double.NaN;
        double speed = DEFAULT_SPEED_BLOCKS_PER_SECOND;
        boolean clockwise = true;

        if (args.hasAny()) {
            spacingChunks = args.getAs(Double.class);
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
                clockwise = true;
            } else if (direction.equals("ccw") || direction.equals("counterclockwise")) {
                clockwise = false;
            } else {
                throw new CommandInvalidStateException("direction must be cw or ccw");
            }
        }
        boolean manualMode = false;
        boolean markPoint = false;
        if (args.hasAny()) {
            manualMode = CommandBools.parse(args);
        }
        if (args.hasAny()) {
            markPoint = CommandBools.parse(args);
        }
        args.requireMax(0);

        LocalPlayer player = ctx.player();
        if (player == null) {
            throw new CommandInvalidStateException("No local player");
        }
        if (!manualMode && !player.getAbilities().mayfly) {
            throw new CommandInvalidStateException("Creative flight is not available (mayFly is false). Switch to creative mode on a server that allows it first.");
        }
        if (Double.isNaN(altitude)) {
            altitude = player.position().y;
        }
        String validationError = SpiralFlightProcess.validate(outerChunks, spacingChunks, altitude, speed);
        if (validationError != null) {
            throw new CommandInvalidStateException(validationError);
        }

        int rings = (int) Math.floor(outerChunks / spacingChunks + 1.0E-9);
        double effectiveOuterChunks = rings * spacingChunks;
        double spacingBlocks = spacingChunks * SpiralFlightProcess.BLOCKS_PER_CHUNK;
        double outerBlocks = effectiveOuterChunks * SpiralFlightProcess.BLOCKS_PER_CHUNK;

        // Stop existing Baritone tasks before taking over movement. This also
        // stops a previously running spiral through onLostControl().
        baritone.getPathingBehavior().cancelEverything();
        spiral.start(outerChunks, spacingChunks, altitude, speed, clockwise, manualMode, markPoint);
        logDirect(String.format(
                Locale.ROOT,
                "Square spiral flight started: centre=(0,0) blocks, outer=%.3f chunks (%.1f blocks, %d full rings), spacing=%.3f chunks (%.1f blocks), Y=%.2f, speed=%.2f blocks/s, direction=%s, manual=%s, markPoint=%s. Chunk point (cx,cz) = block (cx*16, cz*16). Route: (0,0)->(%.3f,0)->(%.3f,%.3f)->... Use #stop to stop or #spiral status to check.",
                effectiveOuterChunks, outerBlocks, rings, spacingChunks, spacingBlocks, altitude, speed,
                clockwise ? "cw" : "ccw", manualMode, markPoint, spacingChunks, spacingChunks, spacingChunks
        ));
        if (Math.abs(effectiveOuterChunks - outerChunks) > 1.0E-7) {
            logDirect(String.format(Locale.ROOT, "Note: outerRadius was rounded down to %.3f chunks so the final square ring is complete.", effectiveOuterChunks));
        }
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
        return "Square creative-flight spiral around (0,0), in chunks";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Flies the local player along an outward square spiral centred on world block X=0, Z=0 using creative flight.",
                "Radius and spacing are measured in chunks (1 chunk = 16 blocks). Chunk point (cx,cz) is block (cx*16, cz*16).",
                "This only controls movement (turn, altitude, speed); map recording is not handled.",
                "",
                "Usage:",
                "> spiral <outerRadiusChunks> [spacingChunks] [altitude] [speedBlocksPerSecond] [cw|ccw] [manual] [markPoint]",
                "> spiral status",
                "> spiral stop",
                "",
                "Defaults: spacing=3 chunks, altitude=current Y, speed=4 blocks/second, direction=cw.",
                "manual=true: the bot does not take over movement; you fly, and a waypoint counts as reached when you are within 4 blocks horizontally of its chunk center.",
                "markPoint=true: the current target's chunk center is shown on Xaero's map as a light-grey waypoint named X. The old waypoint is removed when the target changes.",
                "With spacing 3 and cw the route is: (0,0)->(3,0)->(3,3)->(-3,3)->(-3,-3)->(6,-3)->(6,6)->... in chunk coordinates.",
                "outerRadius is rounded down to a whole number of rings so the final square is complete.",
                "The last waypoint is (-outerRadius,-outerRadius) for cw and (-outerRadius,+outerRadius) for ccw, in chunks.",
                "Use cw or ccw as the final argument. If you pass a direction you must pass altitude and speed before it.",
                "Automatic mode requires creative flight permission (mayFly) and movement keys should be released."
        );
    }
}

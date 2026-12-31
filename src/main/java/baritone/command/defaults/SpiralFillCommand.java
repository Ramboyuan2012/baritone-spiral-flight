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
import baritone.process.SpiralFillProcess;
import net.minecraft.client.player.LocalPlayer;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Fill holes in the Xaero surface map: each time, search outward from the
 * player's current chunk for the nearest unsearched chunk inside
 * [-R, R]^2, fly directly to its center, dock there for one second, then
 * search again from the player's new position.
 */
public class SpiralFillCommand extends Command {

    public static final double DEFAULT_SPEED_BLOCKS_PER_SECOND = 4.0;

    private final SpiralFillProcess fill;

    public SpiralFillCommand(IBaritone baritone) {
        super(baritone, "mapfill", "fillmap", "autofill", "spiralfill");
        this.fill = new SpiralFillProcess(baritone);
        baritone.getPathingControlManager().registerProcess(this.fill);
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        args.requireMax(5);
        if (args.hasAny() && args.peekString().equalsIgnoreCase("stop")) {
            args.requireExactly(1);
            baritone.getPathingBehavior().cancelEverything();
            logDirect("Auto map fill stopped");
            return;
        }
        if (args.hasAny() && args.peekString().equalsIgnoreCase("status")) {
            args.requireExactly(1);
            logDirect(fill.status());
            return;
        }

        args.requireMin(1);
        double outerChunks = args.getAs(Double.class);
        double altitude = Double.NaN;
        double speed = DEFAULT_SPEED_BLOCKS_PER_SECOND;

        if (args.hasAny()) {
            altitude = args.getAs(Double.class);
        }
        if (args.hasAny()) {
            speed = args.getAs(Double.class);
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
        String validationError = SpiralFillProcess.validate(outerChunks, altitude, speed);
        if (validationError != null) {
            throw new CommandInvalidStateException(validationError);
        }

        int requestedOuter = (int) Math.rint(outerChunks);
        long side = (long) requestedOuter * 2L + 1L;
        long total = side * side;

        baritone.getPathingBehavior().cancelEverything();
        fill.start(requestedOuter, altitude, speed, manualMode, markPoint, ctx.minecraft().gameDirectory.toPath());
        logDirect(String.format(
                Locale.ROOT,
                "Auto map fill started: nearest-gap search inside radius=%d chunks (%d chunks), Y=%.2f, speed=%.2f blocks/s, manual=%s, markPoint=%s. Each time it finds the nearest unsearched chunk to the player, goes to its center and docks there for 1 second. Use #stop to stop or #mapfill status to check.",
                requestedOuter, total, altitude, speed, manualMode, markPoint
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
        return "Fill the nearest unsearched map chunk, repeating from the player's position";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Reads Xaero World Map surface files in a background thread and flies to chunks that have no saved surface data.",
                "Each time it needs a target, it searches outward from the player's current chunk in expanding Chebyshev rings over the square [-outerRadius, +outerRadius] and picks the nearest unsearched chunk (ties broken by Euclidean distance).",
                "The bot flies directly to that chunk center (cx*16+8, cz*16+8), docks there for about one second so Xaero's centered 9x9 capture happens, then searches again from the player's new position.",
                "This is a simple hole-filling mode intended to patch gaps inside an already explored area (for example after the outline sweep).",
                "",
                "Usage:",
                "> mapfill <outerRadiusChunks> [altitude] [speedBlocksPerSecond] [manual] [markPoint]",
                "> mapfill status",
                "> mapfill stop",
                "",
                "Also available as: fillmap, autofill, spiralfill.",
                "outerRadiusChunks must be a positive whole number of chunks (1 chunk = 16 blocks).",
                "Defaults: altitude=current Y, speed=4 blocks/second.",
                "manual=true: the bot does not take over movement; you fly, and a target counts as reached when you are within 4 blocks horizontally of its chunk center (stay in that circle for the 1 second docking).",
                "markPoint=true: the current target's chunk center is shown on Xaero's map as a light-grey waypoint named X. The old waypoint is removed when the target changes.",
                "Requires Xaero's World Map to be installed and creative flight permission (mayFly)."
        );
    }
}

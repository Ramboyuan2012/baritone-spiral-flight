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
import baritone.process.SpiralExploreProcess;
import net.minecraft.client.player.LocalPlayer;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Xaero-driven automatic exploration using the square spiral scan order.
 */
public class SpiralExploreCommand extends Command {

    public static final double DEFAULT_SPACING_CHUNKS = 3.0;
    public static final double DEFAULT_SPEED_BLOCKS_PER_SECOND = 4.0;

    private final SpiralExploreProcess explore;

    public SpiralExploreCommand(IBaritone baritone) {
        super(baritone, "autospiral", "spiralauto", "spiralexplore");
        this.explore = new SpiralExploreProcess(baritone);
        baritone.getPathingControlManager().registerProcess(this.explore);
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        args.requireMax(7);
        if (args.hasAny() && args.peekString().equalsIgnoreCase("stop")) {
            args.requireExactly(1);
            baritone.getPathingBehavior().cancelEverything();
            logDirect("Auto spiral exploration stopped");
            return;
        }
        if (args.hasAny() && args.peekString().equalsIgnoreCase("status")) {
            args.requireExactly(1);
            logDirect(explore.status());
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
        String validationError = SpiralExploreProcess.validate(outerChunks, spacingChunks, altitude, speed);
        if (validationError != null) {
            throw new CommandInvalidStateException(validationError);
        }

        int requestedOuter = (int) Math.rint(outerChunks);
        int spacing = (int) Math.rint(spacingChunks);
        int rings = requestedOuter / spacing;
        int effectiveOuter = rings * spacing;
        long side = (long) effectiveOuter * 2L + 1L;
        long total = side * side;

        baritone.getPathingBehavior().cancelEverything();
        explore.start(requestedOuter, spacing, altitude, speed, clockwise, manualMode, markPoint, ctx.minecraft().gameDirectory.toPath());
        logDirect(String.format(
                Locale.ROOT,
                "Auto spiral started: Xaero surface map; outline-surround sweep of square radius=%d chunks (%d chunks), outer=%d chunks (%d rings), Y=%.2f, speed=%.2f blocks/s, direction=%s, manual=%s, markPoint=%s. Each lap traces the explored-area boundary offset %d chunks outward (~8 chunks grown per lap). Use #stop to stop or #autospiral status to check.",
                effectiveOuter, total, effectiveOuter, rings, altitude, speed, clockwise ? "cw" : "ccw", manualMode, markPoint, SpiralExploreProcess.OUTLINE_OFFSET_CHUNKS
        ));
        if (effectiveOuter != requestedOuter) {
            logDirect(String.format(Locale.ROOT, "Note: outerRadius was rounded down from %d to %d chunks to keep whole spiral rings.", requestedOuter, effectiveOuter));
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
        return "Xaero-driven auto exploration with a lawnmower row sweep";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Reads Xaero World Map surface files in a background thread and controls creative flight to explore unsearched 16x16 chunks.",
                "It traces the actual outer boundary of the already-searched area (the connected region around the player) with Moore-neighbour tracing on the chunk grid, one closed lap at a time, then traces the grown boundary again.",
                "The boundary is offset 4 chunks outward before flying it, so the 9x9 per-second footprint grows the explored area by about 8 chunks per lap. Already-searched interior is never swept again.",
                "Recently entered chunks are overlaid as searched so Xaero's disk-write delay does not cause immediate revisits. Cave map data is ignored.",
                "",
                "Usage:",
                "> autospiral <outerRadiusChunks> [spacingChunks] [altitude] [speedBlocksPerSecond] [cw|ccw] [manual] [markPoint]",
                "> autospiral status",
                "> autospiral stop",
                "",
                "outerRadiusChunks and spacingChunks must be positive whole numbers of chunks (1 chunk = 16 blocks).",
                "There is no scan-area/chunk-count cap; one boundary lap is traced at a time on the worker thread.",
                "Defaults: spacing=3 chunks, altitude=current Y, speed=4 blocks/second, direction=cw.",
                "manual=true: the bot does not take over movement; you fly, and a target counts as reached when you are within 4 blocks horizontally of its chunk center.",
                "markPoint=true: the current target's chunk center is shown on Xaero's map as a light-grey waypoint named X. The old waypoint is removed when the target changes.",
                "Requires Xaero's World Map to be installed and creative flight permission (mayFly)."
        );
    }
}

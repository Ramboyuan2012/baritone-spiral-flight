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
        args.requireMax(5);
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
        explore.start(requestedOuter, spacing, altitude, speed, clockwise, ctx.minecraft().gameDirectory.toPath());
        logDirect(String.format(
                Locale.ROOT,
                "Auto spiral started: Xaero surface map; sweep square radius=%d chunks (%d chunks), outer=%d chunks (%d rings), Y=%.2f, speed=%.2f blocks/s, direction=%s. %d-chunk tiles in snake order, rows every %d chunks; Xaero-searched rows/intervals are skipped. Use #stop to stop or #autospiral status to check.",
                effectiveOuter, total, effectiveOuter, rings, altitude, speed, clockwise ? "cw" : "ccw", SpiralExploreProcess.TILE_WIDTH_CHUNKS, SpiralExploreProcess.ROW_SPACING_CHUNKS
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
                "It splits the square [-outerRadius, +outerRadius] into 16-chunk tiles visited in snake order; inside each tile, horizontal rows 8 chunks apart alternate left-to-right and right-to-left, so the bot turns around every tile instead of flying straight across the square.",
                "Each tile is scanned from Xaero's files first; runs of already-searched chunks, fully-searched rows and fully-searched tiles are skipped instead of being flown again.",
                "Recently entered chunks are overlaid as searched so Xaero's disk-write delay does not cause immediate revisits. Cave map data is ignored.",
                "",
                "Usage:",
                "> autospiral <outerRadiusChunks> [spacingChunks] [altitude] [speedBlocksPerSecond] [cw|ccw]",
                "> autospiral status",
                "> autospiral stop",
                "",
                "outerRadiusChunks and spacingChunks must be positive whole numbers of chunks (1 chunk = 16 blocks).",
                "There is no scan-area/chunk-count cap; rows are planned one at a time on the worker thread.",
                "Defaults: spacing=3 chunks, altitude=current Y, speed=4 blocks/second, direction=cw.",
                "Requires Xaero's World Map to be installed and creative flight permission (mayFly)."
        );
    }
}

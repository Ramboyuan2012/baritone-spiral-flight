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
 * Fill holes inside the outer boundary of the known Xaero surface map. The
 * boundary is detected automatically and a fixed nearest-neighbour target table
 * is planned once at task start. Execution walks that table, checking the
 * current target every 50 ms while approaching and also accepting arrival at
 * its centre followed by a 50 ms hold.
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
        args.requireMax(4);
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

        double altitude = Double.NaN;
        double speed = DEFAULT_SPEED_BLOCKS_PER_SECOND;
        boolean manualMode = false;
        boolean markPoint = false;

        if (args.hasAny()) {
            altitude = args.getAs(Double.class);
        }
        if (args.hasAny()) {
            speed = args.getAs(Double.class);
        }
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
        String validationError = SpiralFillProcess.validate(altitude, speed);
        if (validationError != null) {
            throw new CommandInvalidStateException(validationError);
        }

        baritone.getPathingBehavior().cancelEverything();
        fill.start(altitude, speed, manualMode, markPoint, ctx.minecraft().gameDirectory.toPath());
        logDirect(String.format(
                Locale.ROOT,
                "Auto map fill started: scanning the known Xaero surface map once to build a fixed nearest-neighbour target table; only enclosed unexplored chunks are included. Y=%.2f, speed=%.2f blocks/s, manual=%s, markPoint=%s. The table is executed in order; while approaching, each target is checked every 50 ms and switching is immediate once mapped. Otherwise reaching the chunk centre (auto <=0.5 blocks, manual <=2 blocks) starts a 50 ms hold, then advances. Use #stop to stop or #mapfill status to check.",
                altitude, speed, manualMode, markPoint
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
        return "Build and execute a nearest-neighbour table of enclosed unexplored chunks";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "At task start, reads Xaero World Map surface files once, automatically derives the known map's outer boundary, and plans the complete ordered target table in a background thread. There is no radius argument.",
                "The first target is the nearest enclosed unexplored chunk to the player; each following target is the nearest remaining enclosed unexplored chunk to the previous target. Already-listed chunks are excluded from later searches.",
                "Each nearest-target search uses an expanding square centred on the current chunk: initial side 3 chunks, then 5, 7, ... (one chunk added on every side). The search stops at the first newly added ring that contains candidates and picks the smallest Euclidean chunk distance, rounded to two decimals; ties use lower Z then lower X.",
                "Only boundary-internal unknown chunks are candidates. After a ring has no candidates the search stops when l/2 > max(a,b), where a is the known map's vertical chunk extent and b its horizontal chunk extent.",
                "Execution follows the fixed table in order. With manual=false the bot flies to the current target center (cx*16+8, cz*16+8); with manual=true it does not control movement. There is no route recomputation during execution.",
                "While approaching, the current target is checked against Xaero's files every 50 ms. If it is mapped before arrival, execution switches immediately to the next table entry, including skipping entries already mapped earlier, and no arrival hold is used.",
                "Arrival is an independent completion condition: the target counts as arrived when the player's horizontal distance to the chunk centre is <= 0.5 blocks in auto mode or <= 2 blocks in manual mode. Arrival stops Xaero polling for that target, holds 50 ms, then advances to the next target; no Xaero file write is awaited.",
                "markPoint=true shows the current target as X. When the target changes, the new X waypoint is added first and the previous X waypoint is then removed.",
                "The table itself finishes when the expanding-square search reaches the l/2 > max(a,b) limit; execution ends after the final target is either mapped before arrival or reached and held for 50 ms.",
                "",
                "Usage:",
                "> mapfill [altitude] [speedBlocksPerSecond] [manual] [markPoint]",
                "> mapfill status",
                "> mapfill stop",
                "",
                "Also available as: fillmap, autofill, spiralfill.",
                "Defaults: altitude=current Y, speed=4 blocks/second, manual=false, markPoint=false.",
                "manual=true: the bot does not take over movement; you fly to the current target. Early Xaero detection still advances immediately, and arrival within 2 blocks of the centre holds for 50 ms before advancing.",
                "markPoint=true: the current target's chunk center is shown on Xaero's map as a light-grey waypoint named X. The new X is added before the old X is removed when the target changes.",
                "Requires Xaero's World Map to be installed and, when manual=false, creative flight permission (mayFly)."
        );
    }
}

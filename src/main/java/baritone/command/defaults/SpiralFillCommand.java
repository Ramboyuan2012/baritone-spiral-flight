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
 * boundary is detected automatically; there is no radius parameter. Each time,
 * fly to the nearest enclosed unexplored chunk and poll it every 500 ms.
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
                "Auto map fill started: boundary is detected automatically from the known Xaero surface map; only enclosed unexplored chunks are filled. Y=%.2f, speed=%.2f blocks/s, manual=%s, markPoint=%s. Each target is polled every 500 ms; after it becomes mapped the bot waits 100 ms, then searches again from its new position. Use #stop to stop or #mapfill status to check.",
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
        return "Fill enclosed unexplored chunks inside the known Xaero map boundary";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Reads Xaero World Map surface files in a background thread and automatically derives the boundary from the known map's outer contour; there is no radius argument.",
                "Only unmapped chunks enclosed by known chunks are targets. Unexplored areas outside the known map boundary are never selected, and no movement command is issued for them.",
                "Each time, the nearest remaining enclosed unexplored chunk to the player is chosen. With manual=false the bot flies directly to that chunk center (cx*16+8, cz*16+8); with manual=true it does not control movement.",
                "The target chunk is checked against Xaero's files every 500 ms. When it is mapped, the bot holds for 100 ms, then picks the nearest remaining gap from its new position.",
                "markPoint=true shows the current target as X. When the target changes, the new X waypoint is added first and the previous X waypoint is then removed.",
                "The task ends when no enclosed unexplored chunks remain inside the detected boundary.",
                "",
                "Usage:",
                "> mapfill [altitude] [speedBlocksPerSecond] [manual] [markPoint]",
                "> mapfill status",
                "> mapfill stop",
                "",
                "Also available as: fillmap, autofill, spiralfill.",
                "Defaults: altitude=current Y, speed=4 blocks/second, manual=false, markPoint=false.",
                "manual=true: the bot does not take over movement; you fly to the current target while it still polls and advances.",
                "markPoint=true: the current target's chunk center is shown on Xaero's map as a light-grey waypoint named X. The old waypoint is removed when the target changes.",
                "Requires Xaero's World Map to be installed and, when manual=false, creative flight permission (mayFly)."
        );
    }
}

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

import java.nio.file.Path;

/**
 * Small public bridge used by the companion "spiral reconnect" mod (and any
 * other integration) to resume the last {@code #autospiral} task after a
 * disconnect.
 * <p>
 * When a running task is lost because the world is unloaded (disconnect), its
 * parameters are kept here as "suspended". After the client is back in a
 * world, {@link #resumeSuspendedTask()} starts the same exploration again.
 * The new run re-reads Xaero's saved map data, so it continues from the
 * boundary of what was already explored instead of starting over.
 * <p>
 * A task that was explicitly stopped or completed is never resumed.
 */
public final class SpiralExploreResume {

    private SpiralExploreResume() {
    }

    private static final class Task {
        final SpiralExploreProcess process;
        final int outerRadiusChunks;
        final int spacingChunks;
        final double altitude;
        final double speedBlocksPerSecond;
        final boolean clockwise;
        final Path gameDirectory;

        Task(SpiralExploreProcess process, int outerRadiusChunks, int spacingChunks, double altitude,
             double speedBlocksPerSecond, boolean clockwise, Path gameDirectory) {
            this.process = process;
            this.outerRadiusChunks = outerRadiusChunks;
            this.spacingChunks = spacingChunks;
            this.altitude = altitude;
            this.speedBlocksPerSecond = speedBlocksPerSecond;
            this.clockwise = clockwise;
            this.gameDirectory = gameDirectory;
        }
    }

    private static volatile Task lastTask;
    private static volatile boolean suspended;

    /** Called by the scanner when a new task starts; a fresh task clears any old suspended state. */
    static void onTaskStarted(SpiralExploreProcess process, int outerRadiusChunks, int spacingChunks, double altitude,
                              double speedBlocksPerSecond, boolean clockwise, Path gameDirectory) {
        lastTask = new Task(process, outerRadiusChunks, spacingChunks, altitude, speedBlocksPerSecond, clockwise, gameDirectory);
        suspended = false;
    }

    /**
     * Called when a running task loses control because the world is gone
     * (disconnect). The task stays resumable until it is resumed or cleared.
     */
    static void onTaskInterrupted(SpiralExploreProcess process) {
        Task task = lastTask;
        if (task != null && task.process == process) {
            suspended = true;
        }
    }

    /** Forget the last task (explicit stop, completion, fatal error). */
    public static void clear() {
        suspended = false;
        lastTask = null;
    }

    /** @return true if a previous autospiral task was interrupted by a disconnect and can be resumed. */
    public static boolean hasSuspendedTask() {
        return suspended && lastTask != null;
    }

    /**
     * Restarts the last task that was interrupted by a disconnect. Does
     * nothing and returns false when there is nothing to resume.
     */
    public static boolean resumeSuspendedTask() {
        Task task = lastTask;
        if (!suspended || task == null || task.process == null) {
            return false;
        }
        suspended = false;
        task.process.start(task.outerRadiusChunks, task.spacingChunks, task.altitude, task.speedBlocksPerSecond, task.clockwise, task.gameDirectory);
        return true;
    }
}

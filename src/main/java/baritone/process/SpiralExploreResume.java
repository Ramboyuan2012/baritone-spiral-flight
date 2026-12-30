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

/**
 * Public bridge used by the companion "spiral reconnect" mod (and any other
 * integration) to resume the last exploration task after a disconnect.
 * <p>
 * Both the outline task ({@link SpiralExploreProcess}) and the map-fill task
 * ({@link SpiralFillProcess}) register a restart action here when they start.
 * When a running task loses control because the world is unloaded (disconnect),
 * it is marked as "suspended". After the client is back in a world,
 * {@link #resumeSuspendedTask()} invokes that restart action with the original
 * task parameters.
 * <p>
 * A task that was explicitly stopped or completed is never resumed.
 */
public final class SpiralExploreResume {

    private SpiralExploreResume() {
    }

    private static volatile Object lastOwner;
    private static volatile Runnable lastStarter;
    private static volatile boolean suspended;

    /** Called by a scanner process when a new task starts; a fresh task clears any old suspended state. */
    static void onTaskStarted(Object owner, Runnable starter) {
        lastOwner = owner;
        lastStarter = starter;
        suspended = false;
    }

    /**
     * Called when a running task loses control because the world is gone
     * (disconnect). The task stays resumable until it is resumed or cleared.
     */
    static void onTaskInterrupted(Object owner) {
        if (lastOwner == owner && lastStarter != null) {
            suspended = true;
        }
    }

    /** Forget the last task (explicit stop, completion, fatal error). */
    public static void clear() {
        suspended = false;
        lastStarter = null;
        lastOwner = null;
    }

    /** @return true if a previous exploration task was interrupted by a disconnect and can be resumed. */
    public static boolean hasSuspendedTask() {
        return suspended && lastStarter != null;
    }

    /**
     * Restarts the last task that was interrupted by a disconnect. Does
     * nothing and returns false when there is nothing to resume.
     */
    public static boolean resumeSuspendedTask() {
        Runnable starter = lastStarter;
        if (!suspended || starter == null) {
            return false;
        }
        suspended = false;
        starter.run();
        return true;
    }
}

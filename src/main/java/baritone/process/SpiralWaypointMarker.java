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

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Optional destination marker for the spiral commands.
 * <p>
 * When a command is run with the "markPoint" boolean set, the current target
 * chunk center is shown as an Xaero waypoint named "X" in light grey
 * ({@code WaypointColor.GRAY}, 0xFFAAAAAA). Changing the target removes the
 * old X waypoint and adds the new one. Only the single current target is kept.
 * <p>
 * Xaero's classes are accessed reflectively so the rest of the mod does not
 * need a compile-time dependency on a particular Xaero's Minimap version.
 */
public final class SpiralWaypointMarker {

    private static final String WAYPOINT_NAME = "X";

    private SpiralWaypointMarker() {
    }

    private static final class Context {
        final Object session;
        final Object world;
        final Object waypointSet;

        Context(Object session, Object world, Object waypointSet) {
            this.session = session;
            this.world = world;
            this.waypointSet = waypointSet;
        }
    }

    /**
     * Replaces the current X marker with one at the given block position.
     * Does nothing when Xaero's minimap session/waypoint set is not available.
     *
     * @return true when the marker was placed.
     */
    public static boolean setTarget(int blockX, int blockY, int blockZ) {
        try {
            Context ctx = currentContext();
            if (ctx == null) {
                return false;
            }
            Class<?> waypointClass = Class.forName("xaero.common.minimap.waypoints.Waypoint");
            List<Object> oldWaypoints = existingX(ctx);

            Class<?> colorClass = Class.forName("xaero.hud.minimap.waypoint.WaypointColor");
            Object gray = colorClass.getField("GRAY").get(null);
            Constructor<?> constructor = waypointClass.getConstructor(int.class, int.class, int.class, String.class, String.class, colorClass);
            Object waypoint = constructor.newInstance(blockX, blockY, blockZ, WAYPOINT_NAME, WAYPOINT_NAME, gray);

            Method add = ctx.waypointSet.getClass().getMethod("add", waypointClass);
            add.invoke(ctx.waypointSet, waypoint);
            // Add the new target first, then delete the previous X marker.
            Method remove = ctx.waypointSet.getClass().getMethod("remove", waypointClass);
            for (Object oldWaypoint : oldWaypoints) {
                if (oldWaypoint != waypoint) {
                    remove.invoke(ctx.waypointSet, oldWaypoint);
                }
            }
            save(ctx);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Removes the X marker from the current Xaero waypoint set, if any. */
    public static void clear() {
        try {
            Context ctx = currentContext();
            if (ctx == null) {
                return;
            }
            Class<?> waypointClass = Class.forName("xaero.common.minimap.waypoints.Waypoint");
            if (removeExistingX(ctx, waypointClass)) {
                save(ctx);
            }
        } catch (Throwable ignored) {
            // Xaero not available or the world is unloading: nothing to clear.
        }
    }

    private static List<Object> existingX(Context ctx) throws Exception {
        Method getWaypoints = ctx.waypointSet.getClass().getMethod("getWaypoints");
        Object iterable = getWaypoints.invoke(ctx.waypointSet);
        if (!(iterable instanceof Iterable<?>)) {
            return List.of();
        }
        List<Object> existing = new ArrayList<>();
        for (Object waypoint : (Iterable<?>) iterable) {
            Method getName = waypoint.getClass().getMethod("getName");
            if (WAYPOINT_NAME.equals(getName.invoke(waypoint))) {
                existing.add(waypoint);
            }
        }
        return existing;
    }

    private static boolean removeExistingX(Context ctx, Class<?> waypointClass) throws Exception {
        List<Object> toRemove = existingX(ctx);
        if (toRemove.isEmpty()) {
            return false;
        }
        Method remove = ctx.waypointSet.getClass().getMethod("remove", waypointClass);
        for (Object waypoint : toRemove) {
            remove.invoke(ctx.waypointSet, waypoint);
        }
        return true;
    }

    private static Context currentContext() throws Exception {
        Class<?> modules = Class.forName("xaero.hud.minimap.BuiltInHudModules");
        Object minimapModule = modules.getField("MINIMAP").get(null);
        if (minimapModule == null) {
            return null;
        }
        Object session = minimapModule.getClass().getMethod("getCurrentSession").invoke(minimapModule);
        if (session == null) {
            return null;
        }
        Object worldManager = session.getClass().getMethod("getWorldManager").invoke(session);
        if (worldManager == null) {
            return null;
        }
        Object world = worldManager.getClass().getMethod("getCurrentWorld").invoke(worldManager);
        if (world == null) {
            return null;
        }
        Object waypointSet = world.getClass().getMethod("getCurrentWaypointSet").invoke(world);
        if (waypointSet == null) {
            return null;
        }
        return new Context(session, world, waypointSet);
    }

    private static void save(Context ctx) {
        try {
            Object worldManagerIO = ctx.session.getClass().getMethod("getWorldManagerIO").invoke(ctx.session);
            if (worldManagerIO == null) {
                return;
            }
            Method saveWorld = worldManagerIO.getClass().getMethod("saveWorld", ctx.world.getClass());
            saveWorld.invoke(worldManagerIO, ctx.world);
        } catch (Throwable ignored) {
            // The live waypoint set has already been modified; Xaero will save
            // it later on its own if this immediate save fails.
        }
    }
}

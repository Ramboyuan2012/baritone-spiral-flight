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

import java.util.Arrays;
import java.util.BitSet;

/**
 * Builds the one-shot ordered target table for map-fill.
 * <p>
 * Starting at the player's chunk, a target is the first boundary-internal
 * unknown chunk found while expanding a square around the current centre:
 * side 3 first, then 5, 7, ... (the square grows by one chunk on every side per
 * step). Only the newly added ring is checked once a square has been ruled out.
 * If that ring has several candidates, the candidate with the smallest
 * straight-line chunk distance, rounded to two decimal places, wins. Ties are
 * resolved by lower Z and then lower X for a stable result.
 * <p>
 * The selected chunk becomes the centre for the next search and is removed from
 * the remaining set. The search also terminates when half the current square
 * side, {@code l / 2}, is greater than the larger of the known map's horizontal
 * and vertical chunk extents. The resulting table is fixed; execution never
 * reruns the nearest-target search.
 */
final class MapFillPlanner {

    private MapFillPlanner() {
    }

    static Plan plan(MapFillBoundary boundary, int startChunkX, int startChunkZ) {
        BitSet remaining = boundary.copyMissing();
        int initialCapacity = Math.min(remaining.cardinality(), 1024);
        int[] targetX = new int[initialCapacity];
        int[] targetZ = new int[initialCapacity];
        int planned = 0;
        int centreX = startChunkX;
        int centreZ = startChunkZ;
        int maxExtent = Math.max(boundary.width - 1, boundary.height - 1);

        while (!remaining.isEmpty()) {
            int[] next = findNext(boundary, remaining, centreX, centreZ, maxExtent);
            if (next == null) {
                break;
            }
            if (planned == targetX.length) {
                targetX = Arrays.copyOf(targetX, targetX.length * 2 + 1);
                targetZ = Arrays.copyOf(targetZ, targetZ.length * 2 + 1);
            }
            targetX[planned] = next[0];
            targetZ[planned] = next[1];
            planned++;
            remaining.clear(indexOf(boundary, next[0], next[1]));
            centreX = next[0];
            centreZ = next[1];
        }

        return new Plan(
                Arrays.copyOf(targetX, planned),
                Arrays.copyOf(targetZ, planned),
                boundary.initialMissingChunks,
                boundary.width - 1,
                boundary.height - 1,
                maxExtent,
                !remaining.isEmpty());
    }

    /**
     * Searches square radii 1, 2, 3, ... around the centre. Radius 1 is the
     * whole initial 3x3 square; each later radius is only the newly added ring.
     * After a ring is ruled out, the specified {@code l / 2} limit is checked
     * before moving to the next side length.
     */
    private static int[] findNext(MapFillBoundary boundary, BitSet remaining,
                                  int centreX, int centreZ, int maxExtent) {
        for (int radius = 1; ; radius++) {
            Candidate winner = radius == 1
                    ? findBestSquare(boundary, remaining, centreX, centreZ, radius)
                    : findBestRing(boundary, remaining, centreX, centreZ, radius);
            if (winner != null) {
                return new int[]{winner.chunkX, winner.chunkZ};
            }

            double side = 2.0 * radius + 1.0;
            if (side / 2.0 > maxExtent) {
                return null;
            }
        }
    }

    private static Candidate findBestSquare(MapFillBoundary boundary, BitSet remaining,
                                            int centreX, int centreZ, int radius) {
        Candidate winner = null;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                winner = consider(boundary, remaining, centreX, centreZ,
                        centreX + dx, centreZ + dz, winner);
            }
        }
        return winner;
    }

    private static Candidate findBestRing(MapFillBoundary boundary, BitSet remaining,
                                          int centreX, int centreZ, int radius) {
        Candidate winner = null;
        for (int dx = -radius; dx <= radius; dx++) {
            winner = consider(boundary, remaining, centreX, centreZ,
                    centreX + dx, centreZ - radius, winner);
            winner = consider(boundary, remaining, centreX, centreZ,
                    centreX + dx, centreZ + radius, winner);
        }
        for (int dz = -(radius - 1); dz <= radius - 1; dz++) {
            winner = consider(boundary, remaining, centreX, centreZ,
                    centreX - radius, centreZ + dz, winner);
            winner = consider(boundary, remaining, centreX, centreZ,
                    centreX + radius, centreZ + dz, winner);
        }
        return winner;
    }

    private static Candidate consider(MapFillBoundary boundary, BitSet remaining,
                                      int centreX, int centreZ, int chunkX, int chunkZ,
                                      Candidate current) {
        if (!contains(boundary, chunkX, chunkZ) || !remaining.get(indexOf(boundary, chunkX, chunkZ))) {
            return current;
        }
        double dx = (double) chunkX - centreX;
        double dz = (double) chunkZ - centreZ;
        double distance = Math.round(Math.sqrt(dx * dx + dz * dz) * 100.0) / 100.0;
        if (current == null || distance < current.distance
                || (distance == current.distance
                && (chunkZ < current.chunkZ || (chunkZ == current.chunkZ && chunkX < current.chunkX)))) {
            return new Candidate(chunkX, chunkZ, distance);
        }
        return current;
    }

    private static boolean contains(MapFillBoundary boundary, int chunkX, int chunkZ) {
        return chunkX >= boundary.minChunkX && chunkX < boundary.minChunkX + boundary.width
                && chunkZ >= boundary.minChunkZ && chunkZ < boundary.minChunkZ + boundary.height;
    }

    private static int indexOf(MapFillBoundary boundary, int chunkX, int chunkZ) {
        return (chunkZ - boundary.minChunkZ) * boundary.width + (chunkX - boundary.minChunkX);
    }

    private static final class Candidate {
        final int chunkX;
        final int chunkZ;
        final double distance;

        Candidate(int chunkX, int chunkZ, double distance) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.distance = distance;
        }
    }

    static final class Plan {
        final int[] chunkX;
        final int[] chunkZ;
        final int initialMissingChunks;
        final int horizontalExtent;
        final int verticalExtent;
        final int maxExtent;
        final boolean stoppedByExtentLimit;

        Plan(int[] chunkX, int[] chunkZ, int initialMissingChunks, int horizontalExtent,
             int verticalExtent, int maxExtent, boolean stoppedByExtentLimit) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.initialMissingChunks = initialMissingChunks;
            this.horizontalExtent = horizontalExtent;
            this.verticalExtent = verticalExtent;
            this.maxExtent = maxExtent;
            this.stoppedByExtentLimit = stoppedByExtentLimit;
        }
    }
}

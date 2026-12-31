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

import java.io.IOException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Locale;
import java.util.Set;

/**
 * The fillable region derived from the known Xaero surface map.
 * <p>
 * A chunk is inside the boundary when it is either already mapped or is an
 * unmapped chunk enclosed by mapped chunks (not connected to the outside by a
 * four-neighbour path). This follows the actual outer contour of the known
 * map, rather than a bounding rectangle: a missing quadrant that opens to the
 * outside stays outside and is never selected. Smaller holes inside the known
 * map are the fill targets.
 * <p>
 * The initial unknown set is kept as a bitmap. On each search, chunks that
 * Xaero has since saved are removed from it; no new unknown chunks are added,
 * so the boundary detected when the task starts stays fixed for that task.
 */
final class MapFillBoundary {

    /** Guards the area bitmap from unbounded allocation on pathological maps. */
    private static final long MAX_GRID_CELLS = 64_000_000L;

    final int minChunkX;
    final int minChunkZ;
    final int width;
    final int height;
    final int knownChunks;
    final int initialMissingChunks;
    private final BitSet missing;

    private MapFillBoundary(int minChunkX, int minChunkZ, int width, int height,
                            int knownChunks, int initialMissingChunks, BitSet missing) {
        this.minChunkX = minChunkX;
        this.minChunkZ = minChunkZ;
        this.width = width;
        this.height = height;
        this.knownChunks = knownChunks;
        this.initialMissingChunks = initialMissingChunks;
        this.missing = missing;
    }

    static BuildResult build(Set<Long> known) {
        if (known.isEmpty()) {
            return BuildResult.error("Xaero surface map has no known chunks; cannot determine a boundary");
        }
        int minX = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (long key : known) {
            int x = XaeroSurfaceMap.unpackX(key);
            int z = XaeroSurfaceMap.unpackZ(key);
            minX = Math.min(minX, x);
            minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x);
            maxZ = Math.max(maxZ, z);
        }

        long widthLong = (long) maxX - minX + 1L;
        long heightLong = (long) maxZ - minZ + 1L;
        long paddedWidthLong = widthLong + 2L;
        long paddedHeightLong = heightLong + 2L;
        if (paddedWidthLong > MAX_GRID_CELLS || paddedHeightLong > MAX_GRID_CELLS
                || paddedWidthLong * paddedHeightLong > MAX_GRID_CELLS) {
            return BuildResult.error(String.format(Locale.ROOT,
                    "known map spans %d x %d chunks, too large to derive a boundary safely (limit is %d cells)",
                    widthLong, heightLong, MAX_GRID_CELLS));
        }

        int width = (int) widthLong;
        int height = (int) heightLong;
        int paddedWidth = width + 2;
        int paddedHeight = height + 2;
        int cells = paddedWidth * paddedHeight;
        BitSet mapped = new BitSet(cells);
        for (long key : known) {
            int x = XaeroSurfaceMap.unpackX(key);
            int z = XaeroSurfaceMap.unpackZ(key);
            mapped.set((z - minZ + 1) * paddedWidth + (x - minX + 1));
        }

        // One unknown cell of padding surrounds the bounding box. Flood-filling
        // unknown cells from that ring marks everything connected to the outside.
        BitSet exterior = new BitSet(cells);
        IntQueue queue = new IntQueue();
        exterior.set(0);
        queue.add(0);
        while (!queue.isEmpty()) {
            int index = queue.remove();
            int px = index % paddedWidth;
            int pz = index / paddedWidth;
            if (px > 0) {
                enqueue(index - 1, mapped, exterior, queue);
            }
            if (px + 1 < paddedWidth) {
                enqueue(index + 1, mapped, exterior, queue);
            }
            if (pz > 0) {
                enqueue(index - paddedWidth, mapped, exterior, queue);
            }
            if (pz + 1 < paddedHeight) {
                enqueue(index + paddedWidth, mapped, exterior, queue);
            }
        }

        BitSet missing = new BitSet(width * height);
        for (int z = 0; z < height; z++) {
            int paddedRow = (z + 1) * paddedWidth + 1;
            for (int x = 0; x < width; x++) {
                int paddedIndex = paddedRow + x;
                if (!mapped.get(paddedIndex) && !exterior.get(paddedIndex)) {
                    missing.set(z * width + x);
                }
            }
        }

        int count = missing.cardinality();
        return BuildResult.success(new MapFillBoundary(
                minX, minZ, width, height, known.size(), count, missing));
    }

    private static void enqueue(int index, BitSet mapped, BitSet exterior, IntQueue queue) {
        if (!mapped.get(index) && !exterior.get(index)) {
            exterior.set(index);
            queue.add(index);
        }
    }

    int remainingMissing() {
        return missing.cardinality();
    }

    String describe() {
        return String.format(Locale.ROOT,
                "known map chunkX=%d..%d chunkZ=%d..%d, known chunks=%d, enclosed missing at task start=%d, remaining=%d",
                minChunkX, minChunkX + width - 1, minChunkZ, minChunkZ + height - 1,
                knownChunks, initialMissingChunks, remainingMissing());
    }

    /**
     * Removes chunks that Xaero has now saved and picks the Euclidean-nearest
     * remaining chunk. Only the initial enclosed gap set is iterated, so a chunk
     * outside the map boundary can never become a movement target.
     */
    Nearest findNearest(XaeroSurfaceMap map, int playerChunkX, int playerChunkZ) throws IOException {
        int bestX = 0;
        int bestZ = 0;
        boolean found = false;
        double bestSquared = Double.POSITIVE_INFINITY;
        int index = missing.nextSetBit(0);
        while (index >= 0) {
            int x = minChunkX + index % width;
            int z = minChunkZ + index / width;
            if (map.isMapped(x, z)) {
                missing.clear(index);
            } else {
                double dx = (double) x - playerChunkX;
                double dz = (double) z - playerChunkZ;
                double squared = dx * dx + dz * dz;
                if (!found || squared < bestSquared
                        || (squared == bestSquared && (z < bestZ || (z == bestZ && x < bestX)))) {
                    bestSquared = squared;
                    bestX = x;
                    bestZ = z;
                    found = true;
                }
            }
            index = missing.nextSetBit(index + 1);
        }
        if (!found) {
            return null;
        }
        return new Nearest(bestX, bestZ, Math.sqrt(bestSquared), remainingMissing());
    }

    static final class Nearest {
        final int chunkX;
        final int chunkZ;
        final double distanceChunks;
        final int remainingMissing;

        Nearest(int chunkX, int chunkZ, double distanceChunks, int remainingMissing) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.distanceChunks = distanceChunks;
            this.remainingMissing = remainingMissing;
        }
    }

    static final class BuildResult {
        final MapFillBoundary boundary;
        final String error;

        private BuildResult(MapFillBoundary boundary, String error) {
            this.boundary = boundary;
            this.error = error;
        }

        static BuildResult success(MapFillBoundary boundary) {
            return new BuildResult(boundary, null);
        }

        static BuildResult error(String error) {
            return new BuildResult(null, error);
        }
    }

    private static final class IntQueue {
        private int[] values = new int[1024];
        private int head;
        private int tail;

        void add(int value) {
            if (tail == values.length) {
                values = Arrays.copyOf(values, values.length * 2);
            }
            values[tail++] = value;
        }

        boolean isEmpty() {
            return head >= tail;
        }

        int remove() {
            return values[head++];
        }
    }
}

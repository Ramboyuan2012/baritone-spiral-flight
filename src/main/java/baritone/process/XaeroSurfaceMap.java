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

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Read-only, worker-thread access to the surface map files written by
 * Xaero's World Map (tested against Xaero's World Map 1.47.2 for MC 26.3).
 * <p>
 * A region zip named {@code <rx>_<rz>.zip} contains {@code region.xaero}.
 * A region covers 32x32 Minecraft chunks. Chunk records contain up to 4x4
 * 16x16-block map tiles. A tile that is present in the record means Xaero
 * has saved surface map data for that 16x16 Minecraft chunk. The parser
 * intentionally skips the pixel payloads; it only records which tiles exist.
 * Cave layers ({@code caves/}) and cache files are never read.
 */
final class XaeroSurfaceMap {

    private static final int CHUNKS_PER_REGION = 32;
    private static final int TILE_CHUNKS_PER_REGION = 8;
    private static final int TILES_PER_TILE_CHUNK = 4;
    private static final int PIXELS_PER_TILE = 256;
    private static final Pattern REGION_FILE = Pattern.compile("(-?\\d+)_(-?\\d+)\\.zip");

    private final Path directory;
    private final Map<Long, RegionEntry> cache = new HashMap<>();
    private int parsedRegions;
    private long scanCycle;

    XaeroSurfaceMap(Path directory) {
        this.directory = directory;
    }

    Path directory() {
        return directory;
    }

    int parsedRegions() {
        return parsedRegions;
    }

    /**
     * Marks a new background scan pass. Region file metadata is rechecked at
     * most once per region during that pass, not once per chunk lookup.
     */
    void beginScan() {
        scanCycle++;
    }

    /**
     * Reads every surface-map region in this folder and returns all chunks that
     * have saved surface data. This is used once per map-fill task to derive the
     * outer boundary of the known map; it never reads cave layers or cache files.
     */
    Set<Long> collectKnownChunks() throws IOException {
        Set<Long> known = new HashSet<>();
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                if (!Files.isRegularFile(file)) {
                    continue;
                }
                Matcher matcher = REGION_FILE.matcher(file.getFileName().toString());
                if (!matcher.matches()) {
                    continue;
                }
                int regionX;
                int regionZ;
                try {
                    regionX = Integer.parseInt(matcher.group(1));
                    regionZ = Integer.parseInt(matcher.group(2));
                } catch (NumberFormatException e) {
                    continue;
                }
                known.addAll(readRegion(file, regionX, regionZ));
            }
        }
        return known;
    }

    static Path locateCurrent(Path gameDirectory) throws Exception {
        String worldId = null;
        String dimId = null;
        String multiworldId = null;
        String reflectionError = null;
        try {
            Class<?> sessionClass = Class.forName("xaero.map.WorldMapSession");
            Method getCurrentSession = sessionClass.getMethod("getCurrentSession");
            Object session = getCurrentSession.invoke(null);
            if (session == null) {
                throw new IOException("Xaero World Map session is not ready yet");
            }
            Object processor = session.getClass().getMethod("getMapProcessor").invoke(session);
            if (processor == null) {
                throw new IOException("Xaero World Map map processor is not ready yet");
            }
            Class<?> processorClass = processor.getClass();
            worldId = (String) processorClass.getMethod("getCurrentWorldId").invoke(processor);
            dimId = (String) processorClass.getMethod("getCurrentDimId").invoke(processor);
            multiworldId = (String) processorClass.getMethod("getCurrentMWId").invoke(processor);
        } catch (Throwable t) {
            reflectionError = t.toString();
        }

        Path root = gameDirectory.resolve("xaero").resolve("world-map");
        if (worldId != null && dimId != null) {
            Path candidate = root.resolve(worldId).resolve(dimId);
            if (multiworldId != null) {
                candidate = candidate.resolve(multiworldId);
            }
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }

        // Fallback for class-name changes or a session that is still starting:
        // choose the surface map folder with the most recently written region.
        Path best = null;
        long bestModified = Long.MIN_VALUE;
        if (Files.isDirectory(root)) {
            try (Stream<Path> stream = Files.walk(root, 5)) {
                for (Path path : (Iterable<Path>) stream::iterator) {
                    if (!Files.isRegularFile(path)) {
                        continue;
                    }
                    String name = path.getFileName().toString();
                    if (!name.matches("-?\\d+_-?\\d+\\.zip")) {
                        continue;
                    }
                    Path parent = path.getParent();
                    if (parent == null) {
                        continue;
                    }
                    String normalized = parent.toString().replace('\\', '/');
                    if (normalized.contains("/caves/")) {
                        continue;
                    }
                    long modified = Files.getLastModifiedTime(path).toMillis();
                    if (modified > bestModified) {
                        bestModified = modified;
                        best = parent;
                    }
                }
            }
        }
        if (best != null) {
            return best;
        }
        throw new IOException("Could not locate the current Xaero surface map folder under " + root
                + (reflectionError == null ? "" : " (" + reflectionError + ")"));
    }

    /**
     * @return true if Xaero has saved a surface map tile for this 16x16 chunk.
     * @throws IOException if a needed region file exists but cannot be parsed.
     */
    boolean isMapped(int chunkX, int chunkZ) throws IOException {
        int regionX = Math.floorDiv(chunkX, CHUNKS_PER_REGION);
        int regionZ = Math.floorDiv(chunkZ, CHUNKS_PER_REGION);
        long regionKey = pack(regionX, regionZ);
        RegionEntry entry = cache.get(regionKey);
        if (entry == null || entry.lastCheckedCycle != scanCycle) {
            Path file = directory.resolve(regionX + "_" + regionZ + ".zip");
            if (!Files.isRegularFile(file)) {
                entry = new RegionEntry(0L, 0L, Collections.emptySet());
            } else {
                long modified = Files.getLastModifiedTime(file).toMillis();
                long size = Files.size(file);
                if (entry == null || entry.modified != modified || entry.size != size) {
                    Set<Long> mapped = readRegion(file, regionX, regionZ);
                    entry = new RegionEntry(modified, size, mapped);
                    parsedRegions++;
                }
            }
            entry.lastCheckedCycle = scanCycle;
            cache.put(regionKey, entry);
        }
        return entry.mapped.contains(pack(chunkX, chunkZ));
    }

    private static Set<Long> readRegion(Path file, int regionX, int regionZ) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if ("region.xaero".equals(entry.getName())) {
                    return parseRegion(new DataInputStream(new BufferedInputStream(zip, 8192)), regionX, regionZ);
                }
            }
        }
        throw new IOException("Xaero region zip has no region.xaero entry: " + file);
    }

    private static Set<Long> parseRegion(DataInputStream in, int regionX, int regionZ) throws IOException {
        int first = in.read();
        if (first == -1) {
            throw new IOException("Empty region.xaero entry");
        }
        int minorVersion = -1;
        int majorVersion = 0;
        boolean is115not114 = false;
        if (first == 0xFF) {
            int version = in.readInt();
            minorVersion = version & 0xFFFF;
            majorVersion = (version >>> 16) & 0xFFFF;
            if (majorVersion == 2 && minorVersion >= 5) {
                is115not114 = in.read() == 1;
            }
            if (majorVersion > 8 || minorVersion > 8) {
                throw new IOException("Unsupported Xaero region format " + majorVersion + "." + minorVersion
                        + " (this build understands up to 8.8)");
            }
            first = -1;
        }

        Set<Long> mapped = new HashSet<>();
        while (true) {
            int tileChunkCode = first == -1 ? in.read() : first;
            first = -1;
            if (tileChunkCode == -1) {
                break;
            }
            int o = tileChunkCode >>> 4;
            int p = tileChunkCode & 0x0F;
            if (o >= TILE_CHUNKS_PER_REGION || p >= TILE_CHUNKS_PER_REGION) {
                throw new IOException("Invalid Xaero tile-chunk coordinate " + tileChunkCode);
            }
            for (int i = 0; i < TILES_PER_TILE_CHUNK; i++) {
                for (int j = 0; j < TILES_PER_TILE_CHUNK; j++) {
                    int firstPixel = in.readInt();
                    if (firstPixel == -1) {
                        continue;
                    }
                    for (int pixel = 0; pixel < PIXELS_PER_TILE; pixel++) {
                        int parameters = pixel == 0 ? firstPixel : in.readInt();
                        skipPixel(in, parameters, minorVersion, majorVersion, is115not114);
                    }
                    if (minorVersion >= 4) {
                        in.readUnsignedByte();
                    }
                    if (minorVersion >= 6) {
                        in.readInt();
                        if (minorVersion >= 7) {
                            in.readUnsignedByte();
                        }
                    }
                    int chunkX = regionX * CHUNKS_PER_REGION + o * TILES_PER_TILE_CHUNK + i;
                    int chunkZ = regionZ * CHUNKS_PER_REGION + p * TILES_PER_TILE_CHUNK + j;
                    mapped.add(pack(chunkX, chunkZ));
                }
            }
        }
        return mapped;
    }

    private static void skipPixel(DataInputStream in, int parameters, int minorVersion, int majorVersion, boolean is115not114) throws IOException {
        if ((parameters & 1) != 0) {
            if (majorVersion == 0) {
                in.readInt();
            } else if ((parameters & 0x200000) != 0) {
                skipNbtRoot(in);
            } else {
                in.readInt();
            }
        }
        if ((parameters & 0x40) != 0) {
            in.readByte();
        }
        if (minorVersion >= 4 && (parameters & 0x1000000) != 0) {
            in.readByte();
        }
        if ((parameters & 2) != 0) {
            int overlays = in.readUnsignedByte();
            for (int k = 0; k < overlays; k++) {
                skipOverlay(in, minorVersion, majorVersion, is115not114);
            }
        }
        boolean usesColourType = minorVersion < 5 || (majorVersion <= 2 && !is115not114);
        int colourType = usesColourType ? (parameters >>> 2) & 3 : 0;
        if (colourType == 3) {
            in.readInt();
        }
        boolean hasBiome = colourType != 0 && colourType != 3 || (parameters & 0x100000) != 0;
        if (hasBiome) {
            if (majorVersion < 4) {
                in.readUnsignedByte();
                // Older formats are not produced by Xaero 1.47.2. Their
                // extended biome payload only exists in old save versions.
                throw new IOException("Old Xaero biome encoding is not supported (format " + majorVersion + "." + minorVersion + ")");
            }
            if ((parameters & 0x400000) != 0) {
                if ((parameters & 0x800000) != 0) {
                    in.readInt();
                } else {
                    in.readUTF();
                }
            } else {
                in.readInt();
            }
        }
        if (minorVersion == 2 && (parameters & 0x10) != 0) {
            in.readByte();
        }
    }

    private static void skipOverlay(DataInputStream in, int minorVersion, int majorVersion, boolean is115not114) throws IOException {
        int parameters = in.readInt();
        if ((parameters & 1) != 0) {
            if (majorVersion == 0) {
                in.readInt();
            } else if ((parameters & 0x400) != 0) {
                skipNbtRoot(in);
            } else {
                in.readInt();
            }
        }
        if (minorVersion < 1 && (parameters & 2) != 0) {
            in.readInt();
        }
        boolean usesColourType = minorVersion < 5 || (majorVersion <= 2 && !is115not114);
        int colourType = usesColourType ? (parameters >>> 8) & 3 : 0;
        if (colourType == 2 || (parameters & 4) != 0) {
            in.readInt();
        }
        if (minorVersion < 8 && (parameters & 8) != 0) {
            in.readInt();
        }
    }

    private static void skipNbtRoot(DataInputStream in) throws IOException {
        int type = in.readUnsignedByte();
        if (type == 0) {
            return;
        }
        in.readUTF();
        skipNbtPayload(in, type);
    }

    private static void skipNbtCompoundContents(DataInputStream in) throws IOException {
        while (true) {
            int type = in.readUnsignedByte();
            if (type == 0) {
                return;
            }
            in.readUTF();
            skipNbtPayload(in, type);
        }
    }

    private static void skipNbtPayload(DataInputStream in, int type) throws IOException {
        switch (type) {
            case 1 -> in.skipNBytes(1);
            case 2 -> in.skipNBytes(2);
            case 3 -> in.skipNBytes(4);
            case 4 -> in.skipNBytes(8);
            case 5 -> in.skipNBytes(4);
            case 6 -> in.skipNBytes(8);
            case 7 -> {
                int length = in.readInt();
                if (length < 0) {
                    throw new IOException("Negative NBT byte-array length");
                }
                in.skipNBytes(length);
            }
            case 8 -> in.readUTF();
            case 9 -> {
                int elementType = in.readUnsignedByte();
                int length = in.readInt();
                if (length < 0) {
                    throw new IOException("Negative NBT list length");
                }
                for (int i = 0; i < length; i++) {
                    if (elementType == 10) {
                        skipNbtCompoundContents(in);
                    } else {
                        skipNbtPayload(in, elementType);
                    }
                }
            }
            case 10 -> skipNbtCompoundContents(in);
            case 11 -> {
                int length = in.readInt();
                if (length < 0) {
                    throw new IOException("Negative NBT int-array length");
                }
                in.skipNBytes((long) length * 4L);
            }
            case 12 -> {
                int length = in.readInt();
                if (length < 0) {
                    throw new IOException("Negative NBT long-array length");
                }
                in.skipNBytes((long) length * 8L);
            }
            default -> throw new IOException("Unknown NBT tag type " + type);
        }
    }

    static long pack(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    static int unpackX(long key) {
        return (int) (key >> 32);
    }

    static int unpackZ(long key) {
        return (int) key;
    }

    private static final class RegionEntry {
        final long modified;
        final long size;
        final Set<Long> mapped;
        long lastCheckedCycle;

        RegionEntry(long modified, long size, Set<Long> mapped) {
            this.modified = modified;
            this.size = size;
            this.mapped = mapped;
        }
    }
}

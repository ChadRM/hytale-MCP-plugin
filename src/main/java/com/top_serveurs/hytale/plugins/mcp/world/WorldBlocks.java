package com.top_serveurs.hytale.plugins.mcp.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.accessor.SectionReader;
import com.hypixel.hytale.server.core.universe.world.chunk.BlockOperations;
import com.hypixel.hytale.server.core.universe.world.chunk.heightmap.HeightmapColumn;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.universe.world.storage.GetChunkFlags;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Block-level world access for the Update 8 (0.8.0) chunk model.
 *
 * <p>Update 8 removed {@code ChunkAccessor} from {@code World}: there is no more
 * {@code world.getChunk(long)}, {@code getBlockType(x,y,z)}, {@code setBlock}, {@code breakBlock},
 * and {@code WorldChunk} lost {@code placeBlock}/{@code getFluidId}/{@code getHeight}. Chunks are
 * now columns of 32-cubed <em>sections</em>, each an entity in the world's {@link ChunkStore}
 * (a {@code ChunkGrid}). This class is the one place the plugin talks to that model, mirroring
 * what the server's own {@code /block get} and {@code /block set} commands do:
 *
 * <ul>
 *   <li><b>Loading is asynchronous.</b> {@code ChunkStore.getChunkSectionReferenceAtBlock} only
 *   finds sections already in memory. The old {@code world.getChunk} loaded (and generated)
 *   synchronously; the replacement is {@code getChunkSectionReferenceAsync}, whose future
 *   completes off the world thread. Blocking on it <em>from</em> the world thread risks a
 *   deadlock, so each tool first calls one of the {@code load*} methods here and then does its
 *   work in {@code thenRunAsync(..., world)}, the same shape as {@code SimpleBlockCommand}.</li>
 *   <li><b>Everything else runs on the world thread</b>: reads via {@link SectionReader},
 *   writes via {@link BlockOperations#setBlock}, which also handles filler blocks, lighting,
 *   heightmap, block entities and physics, the things {@code WorldChunk.placeBlock} used to
 *   do.</li>
 * </ul>
 */
public final class WorldBlocks {

    /** Load the section, generating it if it was never generated: what the old getChunk did. */
    public static final int READ_FLAGS = GetChunkFlags.NONE;
    /** What the server's {@code /block set} passes before writing. */
    public static final int WRITE_FLAGS = GetChunkFlags.SET_TICKING;

    private WorldBlocks() {
    }

    private record SectionKey(int x, int y, int z) {
    }

    // ---------------------------------------------------------------- loading (any thread)

    /** Loads every section overlapping the inclusive block box. */
    public static CompletableFuture<Void> loadBox(World world, int minX, int minY, int minZ,
                                                  int maxX, int maxY, int maxZ, int flags) {
        Set<SectionKey> keys = new HashSet<>();
        for (int cx = ChunkUtil.chunkCoordinate(minX); cx <= ChunkUtil.chunkCoordinate(maxX); cx++) {
            for (int cy = ChunkUtil.chunkCoordinate(minY); cy <= ChunkUtil.chunkCoordinate(maxY); cy++) {
                for (int cz = ChunkUtil.chunkCoordinate(minZ); cz <= ChunkUtil.chunkCoordinate(maxZ); cz++) {
                    keys.add(new SectionKey(cx, cy, cz));
                }
            }
        }
        return loadSections(world, keys, flags);
    }

    /** Loads the sections holding each block position ({@code {x, y, z}} triples). */
    public static CompletableFuture<Void> loadBlocks(World world, Iterable<int[]> positions, int flags) {
        Set<SectionKey> keys = new HashSet<>();
        for (int[] p : positions) {
            keys.add(new SectionKey(ChunkUtil.chunkCoordinate(p[0]), ChunkUtil.chunkCoordinate(p[1]),
                    ChunkUtil.chunkCoordinate(p[2])));
        }
        return loadSections(world, keys, flags);
    }

    /**
     * The {@code {x, y, z}} of each well-formed entry in a JSON array of {@code {"x","y","z",...}}
     * objects, for preloading a batch. Malformed entries are skipped here; the batch loop reports
     * them.
     */
    public static List<int[]> positions(JsonArray entries) {
        List<int[]> out = new ArrayList<>(entries.size());
        for (JsonElement e : entries) {
            try {
                JsonObject o = e.getAsJsonObject();
                out.add(new int[]{o.get("x").getAsInt(), o.get("y").getAsInt(), o.get("z").getAsInt()});
            } catch (RuntimeException ignored) {
                // reported per-entry by the caller
            }
        }
        return out;
    }

    /** Loads the chunk columns (not their sections) covering the inclusive x/z rectangle. */
    public static CompletableFuture<Void> loadColumns(World world, int minX, int minZ, int maxX, int maxZ) {
        return CompletableFuture.supplyAsync(() -> {
            ChunkStore store = world.getChunkStore();
            List<CompletableFuture<?>> futures = new ArrayList<>();
            for (int cx = ChunkUtil.chunkCoordinate(minX); cx <= ChunkUtil.chunkCoordinate(maxX); cx++) {
                for (int cz = ChunkUtil.chunkCoordinate(minZ); cz <= ChunkUtil.chunkCoordinate(maxZ); cz++) {
                    futures.add(store.getChunkReferenceAsync(ChunkUtil.indexChunk(cx, cz), READ_FLAGS));
                }
            }
            return futures;
        }, world).thenCompose(WorldBlocks::allOf);
    }

    // Requests are issued from the world thread, as SimpleBlockCommand does; only the waiting
    // happens off it.
    private static CompletableFuture<Void> loadSections(World world, Set<SectionKey> keys, int flags) {
        return CompletableFuture.supplyAsync(() -> {
            ChunkStore store = world.getChunkStore();
            List<CompletableFuture<?>> futures = new ArrayList<>(keys.size());
            for (SectionKey k : keys) {
                futures.add(store.getChunkSectionReferenceAsync(k.x(), k.y(), k.z(), flags));
            }
            return futures;
        }, world).thenCompose(WorldBlocks::allOf);
    }

    private static CompletableFuture<Void> allOf(List<CompletableFuture<?>> futures) {
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    // ---------------------------------------------------------------- reads (world thread)

    /** A reader over the world's main chunk grid. Caches section lookups: one per job, not per block. */
    public static SectionReader reader(World world) {
        return new SectionReader(world.getChunkStore());
    }

    /**
     * The block type at a position, {@link BlockType#EMPTY} for air, or {@code null} when the
     * section isn't in memory: the same contract the old {@code World.getBlockType} had.
     */
    public static BlockType blockType(SectionReader reader, int x, int y, int z) {
        if (!reader.hasStorageInMemory(x, y, z)) {
            return null;
        }
        return BlockType.getAssetMap().getAsset(reader.getBlock(x, y, z));
    }

    /**
     * The engine's maintained top-of-column height at (x, z), or {@link HeightmapColumn#NO_HEIGHT}
     * if the column isn't loaded or has no height recorded.
     */
    public static int height(World world, int x, int z) {
        HeightmapColumn column = world.getChunkStore().getChunkComponent(
                ChunkUtil.indexChunkFromBlock(x, z), HeightmapColumn.getComponentType());
        if (column == null) {
            return HeightmapColumn.NO_HEIGHT;
        }
        return column.getHeight(x & ChunkUtil.SIZE_MASK, z & ChunkUtil.SIZE_MASK);
    }

    // ---------------------------------------------------------------- writes (world thread)

    /** Thrown when a write targets a section that isn't loaded. */
    public static final class NotLoadedException extends RuntimeException {
        public NotLoadedException(int x, int y, int z) {
            super("Chunk section not loaded at (" + x + "," + y + "," + z + ")");
        }
    }

    /**
     * Places a block unconditionally (no occupancy test: it overwrites whatever is there),
     * with the given {@code RotationTuple} index.
     *
     * @return {@code true} if the position changed; {@code false} if it already held exactly this
     *         block, rotation and filler (what {@link BlockOperations#setBlock} reports), so false
     *         is a no-op, not a rejection. Use {@link #isBlock} to tell them apart if needed.
     * @throws NotLoadedException if the target section isn't in memory
     */
    public static boolean setBlock(World world, int x, int y, int z, BlockType type, int rotationIndex) {
        ChunkStore store = world.getChunkStore();
        Ref<ChunkStore> section = store.getChunkSectionReferenceAtBlock(x, y, z);
        if (section == null || !section.isValid()) {
            throw new NotLoadedException(x, y, z);
        }
        int id = BlockType.getAssetMap().getIndex(type.getId());
        return BlockOperations.setBlock(store, section, x, y, z, id, type, rotationIndex, 0, 0);
    }

    /** Whether the loaded position currently holds {@code type}. */
    public static boolean isBlock(World world, int x, int y, int z, BlockType type) {
        BlockType actual = blockType(reader(world), x, y, z);
        return actual != null && actual.getId().equals(type.getId());
    }

    /** Sets the position to air. Same contract as {@link #setBlock}. */
    public static boolean breakBlock(World world, int x, int y, int z) {
        return setBlock(world, x, y, z, BlockType.EMPTY, 0);
    }
}

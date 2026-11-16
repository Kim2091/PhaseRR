package dev.kim2091.photondlssrr.voxel;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.dispatch.SingleVariant;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Encodes one 16^3 section of the client level into the cell words the writer decodes. A cell gets a word
 * pair when its block is of a kind the pack takes from the mod and at least one of its faces is visible:
 * x = class id | (appearance + 1) << 15, y = the tint of that face as RGBA8 (red in the low byte). Every
 * other cell is 0, as the shadow pass writes nothing for it. The class id is Iris's id of the block state
 * (the one Sodium hands the shadow pass as mc_Entity), 0 when the state has none.
 */
final class SectionEncoder {
    /** Faces in the order the first visible one supplies the appearance. */
    private static final Direction[] FACE_ORDER = {Direction.UP, Direction.DOWN, Direction.NORTH, Direction.SOUTH,
        Direction.WEST, Direction.EAST};

    private final Object2IntMap<BlockState> ids;
    private final int kinds;
    private final AppearanceTable appearances;
    private final BlockStateModelSet models;
    private final BlockColors colors;
    private final Reference2ObjectOpenHashMap<BlockState, BakedQuad[]> fixedFaces = new Reference2ObjectOpenHashMap<>();
    private final List<BlockStateModelPart> parts = new ArrayList<>();
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos neighbourPos = new BlockPos.MutableBlockPos();
    private final Long2IntOpenHashMap palette = new Long2IntOpenHashMap();

    SectionEncoder(Object2IntMap<BlockState> ids, int kinds, AppearanceTable appearances) {
        this.ids = ids;
        this.kinds = kinds;
        this.appearances = appearances;
        Minecraft mc = Minecraft.getInstance();
        this.models = mc.getModelManager().getBlockStateModelSet();
        this.colors = mc.getBlockColors();
        palette.defaultReturnValue(-1);
    }

    BlockStateModelSet models() {
        return models;
    }

    /** Iris's id for a state, clamped at 0 like the shadow pass's max(mc_Entity.x, 0). */
    int classId(BlockState state) {
        int id = ids != null && ids.containsKey(state) ? ids.getInt(state) : 0;
        return Math.max(id, 0) & 0x7fff;
    }

    /** Whether a class is of a kind the pack takes from the mod (ptpack voxel/mod_interop.glsl). */
    static boolean covered(int id, int kinds) {
        boolean fullCube = (id & 15) == 0 && ((id >> 4) & 7) == 0 && ((id >> 10) & 31) == 0;
        return fullCube && (kinds & ModVoxels.KIND_FULL_CUBES) != 0;
    }

    /** The encoded section at section coordinates, or {@link EncodedSection#EMPTY}. */
    EncodedSection encode(ClientLevel level, int sx, int sy, int sz) {
        int sectionIndex = level.getSectionIndexFromSectionY(sy);
        if (sectionIndex < 0 || sectionIndex >= level.getSectionsCount()) {
            return EncodedSection.EMPTY;
        }
        LevelChunk chunk = level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
        if (chunk == null) {
            return EncodedSection.EMPTY;
        }
        LevelChunkSection section = chunk.getSection(sectionIndex);
        if (section == null || section.hasOnlyAir()) {
            return EncodedSection.EMPTY;
        }
        palette.clear();
        int[] words = null;
        char[] cells = null;
        int paletteSize = 0;
        int x0 = sx << 4;
        int y0 = sy << 4;
        int z0 = sz << 4;
        for (int y = 0; y < 16; ++y) {
            for (int z = 0; z < 16; ++z) {
                for (int x = 0; x < 16; ++x) {
                    BlockState state = section.getBlockState(x, y, z);
                    if (state.isAir() || state.getRenderShape() != RenderShape.MODEL) {
                        continue;
                    }
                    int id = classId(state);
                    if (!covered(id, kinds)) {
                        continue;
                    }
                    pos.set(x0 + x, y0 + y, z0 + z);
                    long word = encodeCell(level, section, state, id, x, y, z);
                    if (word == 0L) {
                        continue;
                    }
                    int entry = palette.get(word);
                    if (entry < 0) {
                        entry = paletteSize++;
                        palette.put(word, entry);
                        if (words == null) {
                            words = new int[16];
                            cells = new char[4096];
                        } else if (2 * paletteSize > words.length) {
                            words = java.util.Arrays.copyOf(words, words.length * 2);
                        }
                        words[2 * entry] = (int) word;
                        words[2 * entry + 1] = (int) (word >>> 32);
                    }
                    cells[(y << 8) | (z << 4) | x] = (char) (entry + 1);
                }
            }
        }
        return words == null ? EncodedSection.EMPTY : new EncodedSection(java.util.Arrays.copyOf(words, 2 * paletteSize), cells);
    }

    /** The cell's word pair (low: class and appearance, high: tint), 0 when no face of it is drawn. */
    private long encodeCell(ClientLevel level, LevelChunkSection section, BlockState state, int id, int x, int y,
                            int z) {
        BakedQuad[] faces = null;
        for (Direction d : FACE_ORDER) {
            int nx = x + d.getStepX();
            int ny = y + d.getStepY();
            int nz = z + d.getStepZ();
            BlockState neighbour;
            if (nx >= 0 && nx < 16 && ny >= 0 && ny < 16 && nz >= 0 && nz < 16) {
                neighbour = section.getBlockState(nx, ny, nz);
            } else {
                neighbourPos.setWithOffset(pos, d);
                neighbour = level.getBlockState(neighbourPos);
            }
            if (!Block.shouldRenderFace(state, neighbour, d)) {
                continue;
            }
            if (faces == null) {
                faces = facesOf(state);
            }
            BakedQuad quad = faces[d.ordinal()];
            if (quad == null) {
                continue;
            }
            int look = appearances.indexOf(quad);
            if (look < 0) {
                return 0L;
            }
            int tint = 0xFFFFFFFF;
            int tintIndex = quad.materialInfo().tintIndex();
            if (tintIndex >= 0) {
                BlockTintSource source = colors.getTintSource(state, tintIndex);
                if (source != null) {
                    int argb = source.colorInWorld(state, level, pos);
                    tint = 0xFF000000 | ((argb >> 16) & 0xFF) | (argb & 0xFF00) | ((argb & 0xFF) << 16);
                }
            }
            long low = (id | ((long) (look + 1) << 15)) & 0xFFFFFFFFL;
            return low | ((long) tint << 32);
        }
        return 0L;
    }

    /** The first quad of each face of the block's model at pos, by Direction ordinal. */
    private BakedQuad[] facesOf(BlockState state) {
        BakedQuad[] cached = fixedFaces.get(state);
        if (cached != null) {
            return cached;
        }
        BlockStateModel model = models.get(state);
        parts.clear();
        model.collectParts(RandomSource.create(state.getSeed(pos)), parts);
        BakedQuad[] faces = new BakedQuad[6];
        for (BlockStateModelPart part : parts) {
            for (Direction d : Direction.values()) {
                if (faces[d.ordinal()] == null) {
                    List<BakedQuad> quads = part.getQuads(d);
                    if (!quads.isEmpty()) {
                        faces[d.ordinal()] = quads.get(0);
                    }
                }
            }
        }
        if (model instanceof SingleVariant) {
            fixedFaces.put(state, faces);
        }
        return faces;
    }

    /** A section's cells as a palette of word pairs and one palette index + 1 per cell (0 empty). */
    record EncodedSection(int[] palette, char[] cells) {
        static final EncodedSection EMPTY = new EncodedSection(new int[0], null);

        boolean empty() {
            return cells == null;
        }
    }
}

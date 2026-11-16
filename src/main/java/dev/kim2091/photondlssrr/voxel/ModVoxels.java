package dev.kim2091.photondlssrr.voxel;

import static org.lwjgl.opengl.GL11.GL_TEXTURE_HEIGHT;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_INTERNAL_FORMAT;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_WIDTH;
import static org.lwjgl.opengl.GL11.GL_UNSIGNED_INT;
import static org.lwjgl.opengl.GL12.GL_TEXTURE_DEPTH;
import static org.lwjgl.opengl.GL30.GL_R32UI;
import static org.lwjgl.opengl.GL30.GL_RED_INTEGER;
import static org.lwjgl.opengl.GL42.GL_BUFFER_UPDATE_BARRIER_BIT;
import static org.lwjgl.opengl.GL42.glMemoryBarrier;
import static org.lwjgl.opengl.GL44.glClearTexImage;
import static org.lwjgl.opengl.GL45.glGetNamedBufferSubData;
import static org.lwjgl.opengl.GL45.glGetTextureLevelParameteri;
import static org.lwjgl.opengl.GL45.glNamedBufferSubData;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.backend.opengl.GlSampler;
import com.mojang.renderpearl.backend.opengl.GlTexture;

import dev.kim2091.photondlssrr.config.RrConfig;
import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.mixin.IrisRenderingPipelineAccessor;
import dev.kim2091.photondlssrr.mixin.ShaderStorageBufferAccessor;
import dev.kim2091.photondlssrr.mixin.ShaderStorageBufferHolderAccessor;
import dev.kim2091.photondlssrr.voxel.SectionEncoder.EncodedSection;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import net.irisshaders.iris.gl.buffer.BuiltShaderStorageInfo;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.gl.image.GlImage;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.irisshaders.iris.uniforms.CameraUniforms;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.SectionPos;
import net.minecraft.data.AtlasIds;

import org.joml.Vector3i;
import org.lwjgl.system.MemoryStack;

/**
 * Keeps the static terrain cells of a pack that asks for them (ptpack, Voxel Source: Mod (Auto)) in the
 * pack's mod voxel image, and writes the voxel handshake. The contract is ptpack's
 * docs/design/MOD-VOXELS.md: the image is Iris custom image "modVoxelImg" (R32UI, size^3, texel = world
 * block mod size), the interop words are bufferObject 0 (fixed, 128 bytes); any other buffer there (an
 * older pack) leaves the feature off. Runs on the render thread at the start of Iris's shadow pass.
 *
 * Sections are encoded on the CPU into a cache that covers the volume's box plus one section, uploaded
 * when they enter the box, change, load or unload, and decoded into the image by {@link CellWriter}.
 * Encoding is capped by the configured CPU budget per frame; the handshake says "complete" only when no
 * section of the box waits for upload.
 */
public final class ModVoxels {
    public static final String IMAGE_NAME = "modVoxelImg";
    public static final int INTEROP_BUFFER = 0;
    public static final int INTEROP_BYTES = 128;
    public static final int PACK_MAGIC = 0x50545631;
    public static final int MOD_MAGIC = 0x4D565831;
    public static final int VERSION = 1;
    public static final int KIND_FULL_CUBES = 1;
    static final int FLAG_COMPLETE = 1;
    static final int MAX_STAGED = 512;
    static final int CELLS = 4096;
    static final long STATS_NANOS = 10_000_000_000L;

    private static final ModVoxels INSTANCE = new ModVoxels();

    private final Long2ObjectOpenHashMap<EncodedSection> cache = new Long2ObjectOpenHashMap<>();
    private final LongLinkedOpenHashSet upload = new LongLinkedOpenHashSet();
    private final LongLinkedOpenHashSet build = new LongLinkedOpenHashSet();
    private final LongOpenHashSet dirty = new LongOpenHashSet();
    private final AppearanceTable appearances = new AppearanceTable();

    private Object pipeline;
    private ClientLevel level;
    private Object models;
    private boolean active;
    private boolean failed;
    private CellWriter writer;
    private SectionEncoder encoder;
    private int image;
    private int interop;
    private int size;
    private int albedoCorrection;
    private int kinds;
    private boolean haveBox;
    private int boxX;
    private int boxY;
    private int boxZ;
    private ByteBuffer jobs = ByteBuffer.allocateDirect(16 * MAX_STAGED).order(ByteOrder.nativeOrder());
    private ByteBuffer cells = ByteBuffer.allocateDirect(8 * CELLS * 16).order(ByteOrder.nativeOrder());

    private long statsStart;
    private long statsCpuNanos;
    private long statsSections;
    private long statsEncoded;
    private long statsFrames;

    private ModVoxels() {
    }

    public static ModVoxels get() {
        return INSTANCE;
    }

    /** Called at the head of IrisRenderingPipeline.renderShadows. */
    public void beforeShadows(Object irisPipeline) {
        if (failed) {
            return;
        }
        try {
            ClientLevel lvl = Minecraft.getInstance().level;
            if (!RrConfig.get().modVoxels || lvl == null) {
                if (active) {
                    deactivate(RrConfig.get().modVoxels ? "off: no level" : "off in the config");
                }
                pipeline = null;
                return;
            }
            Object currentModels = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
            if (irisPipeline != pipeline || lvl != level || currentModels != models) {
                pipeline = irisPipeline;
                level = lvl;
                models = currentModels;
                setup(irisPipeline);
            }
            if (!active) {
                return;
            }
            long start = System.nanoTime();
            Vector3i cam = CameraUniforms.getCameraPositionInt(CameraUniforms.getUnshiftedCameraPosition());
            moveTo(cam.x, cam.y, cam.z);
            drainDirty();
            int staged = process(start + (long) (Math.max(RrConfig.get().voxelBudgetMs, 0.05f) * 1_000_000.0));
            writeHandshake(cam, staged);
            stats(System.nanoTime() - start, staged);
        } catch (Throwable t) {
            failed = true;
            active = false;
            RrLog.error("Voxel upload failed; it stays off until the game restarts", t);
            RrStatus.set("Voxels", "off: error " + t);
        }
    }

    /** Marks the sections of a block and of its neighbours dirty. */
    public void markBlock(int x, int y, int z) {
        markSections((x - 1) >> 4, (y - 1) >> 4, (z - 1) >> 4, (x + 1) >> 4, (y + 1) >> 4, (z + 1) >> 4);
    }

    /** Marks every section of a box of section coordinates (inclusive) dirty, within the cached region. */
    public void markSections(int x0, int y0, int z0, int x1, int y1, int z1) {
        if (!active || !haveBox) {
            return;
        }
        int lx = Math.max(x0, sectionLo(boxX) - 1);
        int ly = Math.max(y0, sectionLo(boxY) - 1);
        int lz = Math.max(z0, sectionLo(boxZ) - 1);
        int hx = Math.min(x1, sectionHi(boxX) + 1);
        int hy = Math.min(y1, sectionHi(boxY) + 1);
        int hz = Math.min(z1, sectionHi(boxZ) + 1);
        synchronized (dirty) {
            for (int x = lx; x <= hx; ++x) {
                for (int y = ly; y <= hy; ++y) {
                    for (int z = lz; z <= hz; ++z) {
                        dirty.add(SectionPos.asLong(x, y, z));
                    }
                }
            }
        }
    }

    /** Marks every section of a box of chunk columns (inclusive) dirty. */
    public void markColumns(int cx0, int cz0, int cx1, int cz1) {
        if (!active || !haveBox) {
            return;
        }
        markSections(cx0, sectionLo(boxY) - 1, cz0, cx1, sectionHi(boxY) + 1, cz1);
    }

    private void setup(Object irisPipeline) {
        active = false;
        haveBox = false;
        cache.clear();
        upload.clear();
        build.clear();
        synchronized (dirty) {
            dirty.clear();
        }
        appearances.clear();
        if (writer != null) {
            writer.forgetLooks();
        }
        if (!(irisPipeline instanceof IrisRenderingPipelineAccessor pa)) {
            RrStatus.setIfChanged("Voxels", "off: not an Iris rendering pipeline");
            return;
        }
        GlImage found = null;
        for (GlImage img : pa.photonDlssRr$getCustomImages()) {
            if (IMAGE_NAME.equals(img.getName())) {
                found = img;
            }
        }
        if (found == null) {
            RrStatus.setIfChanged("Voxels", "off: the pack has no " + IMAGE_NAME
                + " (Phase Shaders: Voxel Source is Shadow Pass)");
            return;
        }
        ShaderStorageBufferHolder holder = pa.photonDlssRr$getShaderStorageBufferHolder();
        ShaderStorageBuffer[] buffers = holder == null ? null
            : ((ShaderStorageBufferHolderAccessor) holder).photonDlssRr$getBuffers();
        if (buffers == null || buffers.length <= INTEROP_BUFFER || buffers[INTEROP_BUFFER] == null) {
            RrStatus.setIfChanged("Voxels", "off: the pack has no buffer " + INTEROP_BUFFER);
            return;
        }
        BuiltShaderStorageInfo info = ((ShaderStorageBufferAccessor) buffers[INTEROP_BUFFER]).photonDlssRr$getInfo();
        if (info == null || info.relative() || info.size() != INTEROP_BYTES) {
            RrStatus.setIfChanged("Voxels", "off: buffer " + INTEROP_BUFFER + " is "
                + (info == null ? "unknown" : (info.relative() ? "relative" : info.size() + " bytes"))
                + ", not the fixed " + INTEROP_BYTES + "-byte interop buffer (pack older than the mod?)");
            return;
        }
        int buffer = buffers[INTEROP_BUFFER].getId();
        int[] words = new int[8];
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer w = stack.mallocInt(8);
            glGetNamedBufferSubData(buffer, 0, w);
            w.get(words);
        }
        if (words[0] != PACK_MAGIC || words[1] != VERSION) {
            RrStatus.setIfChanged("Voxels", "off: the pack's interop words are " + Integer.toHexString(words[0])
                + " version " + words[1] + ", the mod speaks " + Integer.toHexString(PACK_MAGIC) + " version "
                + VERSION);
            return;
        }
        int img = found.getId();
        int w = glGetTextureLevelParameteri(img, 0, GL_TEXTURE_WIDTH);
        int h = glGetTextureLevelParameteri(img, 0, GL_TEXTURE_HEIGHT);
        int d = glGetTextureLevelParameteri(img, 0, GL_TEXTURE_DEPTH);
        int format = glGetTextureLevelParameteri(img, 0, GL_TEXTURE_INTERNAL_FORMAT);
        int s = words[2];
        if (s < 16 || Integer.bitCount(s) != 1 || w != s || h != s || d != s || format != GL_R32UI) {
            RrStatus.setIfChanged("Voxels", "off: " + IMAGE_NAME + " is " + w + "x" + h + "x" + d + " format 0x"
                + Integer.toHexString(format) + ", the pack's volume is " + s);
            return;
        }
        if (writer == null) {
            writer = new CellWriter();
        }
        image = img;
        interop = buffer;
        size = s;
        albedoCorrection = words[3];
        kinds = words[5];
        encoder = new SectionEncoder(WorldRenderingSettings.INSTANCE.getBlockStateIds(), kinds, appearances);
        glClearTexImage(image, 0, GL_RED_INTEGER, GL_UNSIGNED_INT, (IntBuffer) null);
        active = true;
        statsStart = System.nanoTime();
        RrStatus.set("Voxels", "on: volume " + size + ", albedo correction " + albedoCorrection + ", kinds 0x"
            + Integer.toHexString(kinds));
    }

    private void deactivate(String why) {
        active = false;
        haveBox = false;
        cache.clear();
        upload.clear();
        build.clear();
        RrStatus.set("Voxels", why);
    }

    private int sectionLo(int lo) {
        return lo >> 4;
    }

    private int sectionHi(int lo) {
        return (lo + size - 1) >> 4;
    }

    private boolean inBox(long key) {
        int x = SectionPos.x(key);
        int y = SectionPos.y(key);
        int z = SectionPos.z(key);
        return x >= sectionLo(boxX) && x <= sectionHi(boxX) && y >= sectionLo(boxY) && y <= sectionHi(boxY)
            && z >= sectionLo(boxZ) && z <= sectionHi(boxZ);
    }

    private boolean wanted(long key) {
        int x = SectionPos.x(key);
        int y = SectionPos.y(key);
        int z = SectionPos.z(key);
        return x >= sectionLo(boxX) - 1 && x <= sectionHi(boxX) + 1 && y >= sectionLo(boxY) - 1
            && y <= sectionHi(boxY) + 1 && z >= sectionLo(boxZ) - 1 && z <= sectionHi(boxZ) + 1;
    }

    /** Follows the camera block: re-uploads the sections under the cells that enter the box. */
    private void moveTo(int cx, int cy, int cz) {
        int half = size / 2;
        int nx = cx - half;
        int ny = cy - half;
        int nz = cz - half;
        if (haveBox && nx == boxX && ny == boxY && nz == boxZ) {
            return;
        }
        boolean jump = !haveBox || Math.abs(nx - boxX) >= size || Math.abs(ny - boxY) >= size
            || Math.abs(nz - boxZ) >= size;
        int ox = boxX;
        int oy = boxY;
        int oz = boxZ;
        boolean sectionsMoved = !haveBox || sectionLo(nx) != sectionLo(ox) || sectionLo(ny) != sectionLo(oy)
            || sectionLo(nz) != sectionLo(oz) || sectionHi(nx) != sectionHi(ox) || sectionHi(ny) != sectionHi(oy)
            || sectionHi(nz) != sectionHi(oz);
        boxX = nx;
        boxY = ny;
        boxZ = nz;
        if (jump) {
            if (haveBox) {
                glClearTexImage(image, 0, GL_RED_INTEGER, GL_UNSIGNED_INT, (IntBuffer) null);
            }
            haveBox = true;
            upload.clear();
            for (int x = sectionLo(boxX); x <= sectionHi(boxX); ++x) {
                for (int y = sectionLo(boxY); y <= sectionHi(boxY); ++y) {
                    for (int z = sectionLo(boxZ); z <= sectionHi(boxZ); ++z) {
                        upload.add(SectionPos.asLong(x, y, z));
                    }
                }
            }
        } else {
            enqueueSlab(0, ox, nx);
            enqueueSlab(1, oy, ny);
            enqueueSlab(2, oz, nz);
        }
        if (sectionsMoved) {
            cache.long2ObjectEntrySet().removeIf(e -> !wanted(e.getLongKey()));
            build.removeIf(k -> !wanted(k));
            for (int x = sectionLo(boxX) - 1; x <= sectionHi(boxX) + 1; ++x) {
                for (int y = sectionLo(boxY) - 1; y <= sectionHi(boxY) + 1; ++y) {
                    for (int z = sectionLo(boxZ) - 1; z <= sectionHi(boxZ) + 1; ++z) {
                        long key = SectionPos.asLong(x, y, z);
                        if (!cache.containsKey(key)) {
                            build.add(key);
                        }
                    }
                }
            }
        }
    }

    /** Queues, ahead of everything else, the sections holding the cells that entered along one axis. */
    private void enqueueSlab(int axis, int oldLo, int newLo) {
        if (oldLo == newLo) {
            return;
        }
        int a0 = newLo > oldLo ? oldLo + size : newLo;
        int a1 = newLo > oldLo ? newLo + size : oldLo;
        int[] lo = {sectionLo(boxX), sectionLo(boxY), sectionLo(boxZ)};
        int[] hi = {sectionHi(boxX), sectionHi(boxY), sectionHi(boxZ)};
        lo[axis] = a0 >> 4;
        hi[axis] = (a1 - 1) >> 4;
        for (int x = lo[0]; x <= hi[0]; ++x) {
            for (int y = lo[1]; y <= hi[1]; ++y) {
                for (int z = lo[2]; z <= hi[2]; ++z) {
                    upload.addAndMoveToFirst(SectionPos.asLong(x, y, z));
                }
            }
        }
    }

    private void drainDirty() {
        long[] keys;
        synchronized (dirty) {
            if (dirty.isEmpty()) {
                return;
            }
            keys = dirty.toLongArray();
            dirty.clear();
        }
        for (long key : keys) {
            cache.remove(key);
            if (inBox(key)) {
                upload.add(key);
            } else if (wanted(key)) {
                build.add(key);
            }
        }
    }

    /** Encodes and stages within the deadline, then writes the staged sections; returns how many. */
    private int process(long deadline) {
        jobs.clear();
        cells.clear();
        int staged = 0;
        int cellOffset = 0;
        while (!upload.isEmpty() && staged < MAX_STAGED) {
            long key = upload.firstLong();
            EncodedSection e = cache.get(key);
            if (e == null) {
                if (staged > 0 && System.nanoTime() > deadline) {
                    break;
                }
                e = encode(key);
            }
            upload.removeFirstLong();
            jobs.putInt(SectionPos.x(key) << 4).putInt(SectionPos.y(key) << 4).putInt(SectionPos.z(key) << 4);
            if (e.empty()) {
                jobs.putInt(-1);
            } else {
                jobs.putInt(cellOffset);
                ensureCells(8 * (cellOffset + CELLS));
                int[] palette = e.palette();
                char[] c = e.cells();
                for (int i = 0; i < CELLS; ++i) {
                    int entry = c[i];
                    if (entry == 0) {
                        cells.putLong(0L);
                    } else {
                        cells.putInt(palette[2 * entry - 2]).putInt(palette[2 * entry - 1]);
                    }
                }
                cellOffset += CELLS;
            }
            ++staged;
        }
        while (!build.isEmpty() && System.nanoTime() < deadline) {
            long key = build.removeFirstLong();
            if (!cache.containsKey(key) && wanted(key)) {
                encode(key);
            }
        }
        if (staged > 0) {
            if (cellOffset == 0) {
                cells.putLong(0L);
            }
            jobs.flip();
            cells.flip();
            writer.uploadLooks(appearances.looks(), appearances.count());
            writer.write(image, atlasTexture(), atlasSampler(), size, albedoCorrection, boxX, boxY, boxZ, jobs,
                staged, cells);
        }
        return staged;
    }

    private EncodedSection encode(long key) {
        EncodedSection e = encoder.encode(level, SectionPos.x(key), SectionPos.y(key), SectionPos.z(key));
        cache.put(key, e);
        ++statsEncoded;
        return e;
    }

    private void ensureCells(int bytes) {
        if (bytes <= cells.capacity()) {
            return;
        }
        ByteBuffer grown = ByteBuffer.allocateDirect(Math.max(bytes, cells.capacity() * 2)).order(ByteOrder.nativeOrder());
        cells.flip();
        grown.put(cells);
        cells = grown;
    }

    private static int atlasTexture() {
        TextureAtlas atlas = Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
        return ((GlTexture) atlas.getTexture()).glId();
    }

    /** The sampler Iris binds to gtexture in the shadow pass. */
    private static int atlasSampler() {
        return ((GlSampler) RenderSystem.getSamplerCache().getSampler(AddressMode.CLAMP_TO_EDGE,
            AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST, FilterMode.NEAREST, true)).getId();
    }

    private void writeHandshake(Vector3i cam, int staged) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer w = stack.mallocInt(8);
            w.put(MOD_MAGIC).put(SystemTimeUniforms.COUNTER.getAsInt()).put(cam.x).put(cam.y).put(cam.z)
                .put(upload.isEmpty() ? FLAG_COMPLETE : 0).put(upload.size()).put(staged).flip();
            glNamedBufferSubData(interop, 32, w);
        }
    }

    private void stats(long cpuNanos, int staged) {
        statsCpuNanos += cpuNanos;
        statsSections += staged;
        ++statsFrames;
        long now = System.nanoTime();
        if (now - statsStart < STATS_NANOS) {
            return;
        }
        String line = String.format("cached %d, waiting %d, building %d, uploaded %.1f and encoded %.1f sections"
                + " per frame, CPU %.3f ms per frame, %d appearances", cache.size(), upload.size(), build.size(),
            statsSections / (double) statsFrames, statsEncoded / (double) statsFrames,
            statsCpuNanos / 1e6 / statsFrames, appearances.count());
        RrStatus.setQuiet("Voxel upload", line);
        RrLog.info("Voxel upload: " + line);
        statsStart = now;
        statsCpuNanos = 0;
        statsSections = 0;
        statsEncoded = 0;
        statsFrames = 0;
    }
}

package dev.kim2091.photondlssrr.irisvk;

import static org.lwjgl.opengl.GL42.GL_BUFFER_UPDATE_BARRIER_BIT;
import static org.lwjgl.opengl.GL42.glMemoryBarrier;
import static org.lwjgl.opengl.GL45.glNamedBufferSubData;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;

import dev.kim2091.photondlssrr.config.RrConfig;
import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.irisvk.mixin.IrisRenderingPipelineImagesAccessor;
import dev.kim2091.photondlssrr.irisvk.mixin.VulkanCommandEncoderVkAccessor;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.pipeline.GraphicsBackend;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.irisshaders.iris.targets.CustomImage;
import net.irisshaders.iris.uniforms.CameraUniforms;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.irisshaders.iris.vulkan.VulkanCommandBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import org.joml.Vector3i;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkMemoryBarrier;

/**
 * Lets a pack that asks for it (Phase Shaders, Voxel Source: Mod (Auto)) keep its voxel volume between
 * frames, so Iris's shadow pass draws only the chunk sections whose voxels changed. The contract is the
 * pack's shaders/voxel/mod_interop.glsl (interop words in bufferObject 0, version 2):
 *
 * <ul>
 * <li>At the start of each frame, before the shadow computes, this writes the handshake (frame counter,
 *     camera block, mode) and the list of sections the pack must empty this frame.</li>
 * <li>During the shadow pass it filters Sodium's render lists: a section draws its terrain only when its
 *     voxels must be (re)written this frame: it is listed, it is new to the volume, or the camera's move
 *     brought part of it into one of the volume's boxes. Its block entities and entities still draw.</li>
 * </ul>
 *
 * The pack writes every cell the same way on every frame, so a section drawn more often than needed is
 * harmless; the bookkeeping only has to make sure that every section whose cells would differ from a full
 * rebuild is emptied and drawn. Anything unexpected (no handshake written this frame, a teleport, a new
 * pipeline, level or Sodium renderer, too many changes) makes the frame a full rebuild: the pack empties
 * the volume and the shadow pass draws every section, as without the mod.
 */
public final class ModVoxels {
    public static final int MOD_MAGIC = 0x4D565832;
    public static final int MODE_NONE = 0;
    public static final int MODE_FULL = 1;
    public static final int MODE_KEPT = 2;
    static final int FLAG_BITS = 1;
    static final int LIST_BASE = 32;
    static final int LIST_CAPACITY = 8192;
    static final int BITS_BASE = LIST_BASE + 2 * LIST_CAPACITY;
    static final int BITS_WORDS = 16384;
    /** The smallest bufferObject 0 of a pack that reads the handshake (with Voxel Source Off it is smaller). */
    static final long MIN_BUFFER_BYTES = 4L * BITS_BASE;
    static final String VOLUME_IMAGE = "voxelImg";
    static final String REFERENCE_IMAGE = "voxelRefImg";
    /** Every kept section is redrawn once in this time, so slow per-cell drift (wetness, seasons) follows. */
    static final double REFRESH_SECONDS = 4.0;
    static final int REFRESH_MAX_PER_FRAME = 512;
    static final long STATS_NANOS = 10_000_000_000L;
    // The pack's far-field level box (voxel/cascades.glsl).
    static final int CASCADE_LOW_Y = 48;
    // The pack's block ids (voxel/classes.glsl): shape in bits 0-3, emitter in bits 10-14.
    static final int SHAPE_CUSTOM = 10;
    static final int SHAPE_NONE = 11;
    static final int EMITTER_BEACON = 19;
    static final int EMITTER_PORTAL = 21;

    private static final ModVoxels INSTANCE = new ModVoxels();

    // What the volume was built for.
    private Object pipeline;
    private Object level;
    private Object sectionManager;
    private boolean managerChanged;
    private int size;
    private int levels;
    private boolean compare;
    private final Vector3i lastCamera = new Vector3i();

    // This frame.
    private Thread renderThread;
    private int mode = MODE_NONE;
    private boolean wroteLast;
    private boolean traversed;
    private final Vector3i camera = new Vector3i();
    private final int[] boxes = new int[6 * 8];
    private int boxCount;
    private final int[] slabs = new int[6 * 48];
    private int slabCount;

    // Sections (SectionPos longs): in the volume (G, each with the number of the last shadow pass that
    // listed it), changed since the last frame, emptied this frame, holding block entities that write
    // voxels.
    private final Long2IntOpenHashMap grid = new Long2IntOpenHashMap();
    {
        grid.defaultReturnValue(-1);
    }
    /** Number of this frame's shadow pass, and the sections of G it has listed. */
    private int pass;
    private int seenNow;
    private boolean movedLast = true;
    private final LongOpenHashSet dirty = new LongOpenHashSet();
    private final LongOpenHashSet cleared = new LongOpenHashSet();
    private final Long2IntOpenHashMap voxelEntities = new Long2IntOpenHashMap();
    private final LongArrayList refreshQueue = new LongArrayList();
    private int refreshAt;
    private double refreshCarry;
    private long lastFrameNanos;

    private final ByteBuffer words = MemoryUtil.memAlignedAlloc(16, 4 * BITS_WORDS).order(ByteOrder.nativeOrder());
    private final IntBuffer ints = words.asIntBuffer();

    // Stats.
    private long statsStart;
    private int statsFrames;
    private int statsFull;
    private int statsKept;
    private long statsCleared;
    private long statsDrawn;
    private long statsStripped;
    // Sections listed per reason (a section listed for two reasons counts once, for the first).
    private long statsOutOfView;
    private long statsChanged;
    private long statsEntities;
    private long statsRefresh;
    private long statsSlabDrawn;
    private long statsLeaving;
    private long statsHookNanos;
    private long statsHookMax;
    private final String[] lastReason = {""};

    private ModVoxels() {
    }

    public static ModVoxels get() {
        return INSTANCE;
    }

    // ---------------------------------------------------------------------------------------------
    // Start of the frame: IrisRenderingPipeline.beginLevelRendering, before the shadow computes.

    public void beginLevel(IrisRenderingPipeline p) {
        long t0 = System.nanoTime();
        renderThread = Thread.currentThread();
        mode = MODE_NONE;
        try {
            String off = beginOrWhyNot(p);
            if (off != null) {
                stop(off);
            }
        } catch (ClassCastException | LinkageError e) {
            stop("off: Iris or Sodium layout not recognised (" + e + ")");
        } catch (Throwable t) {
            RrLog.error("Voxel handshake failed; the pack builds its voxels in the shadow pass", t);
            stop("off: error " + t);
        }
        long dt = System.nanoTime() - t0;
        statsHookNanos += dt;
        statsHookMax = Math.max(statsHookMax, dt);
        stats();
    }

    private void stop(String why) {
        mode = MODE_NONE;
        wroteLast = false;
        grid.clear();
        dirty.clear();
        RrStatus.setIfChanged("Voxels", why);
    }

    private String beginOrWhyNot(IrisRenderingPipeline p) {
        if (!RrConfig.get().modVoxels) {
            return "off in the settings (the pack builds its voxels in the shadow pass)";
        }
        ShaderStorageBuffer ssbo = Iris112Parts.buffer(p.getStorageBuffers(), 0);
        if (ssbo == null || ssbo.getSize() < MIN_BUFFER_BYTES) {
            return "off: the shader pack does not ask for it";
        }
        IrisImage volume = null;
        boolean reference = false;
        for (CustomImage image : ((IrisRenderingPipelineImagesAccessor) p).photonDlssRr$getCustomImages()) {
            if (VOLUME_IMAGE.equals(image.getName())) {
                volume = image.image();
            } else if (REFERENCE_IMAGE.equals(image.getName())) {
                reference = true;
            }
        }
        if (volume == null) {
            return "off: the shader pack has no voxel volume";
        }
        int s = volume.getWidth();
        int lv = Math.max(0, 2 * ((volume.getDepth() - (2 * s + 1)) / s));
        if (s < 16 || (s & (s - 1)) != 0) {
            return "off: voxel volume size " + s + " not recognised";
        }

        Vector3i cam = CameraUniforms.getCameraPositionInt(CameraUniforms.getUnshiftedCameraPosition());
        Object lvl = Minecraft.getInstance().level;
        String full = null;
        if (p != pipeline) {
            full = "new pipeline";
        } else if (lvl != level) {
            full = "new level";
        } else if (managerChanged) {
            full = "new Sodium renderer";
        } else if (s != size || lv != levels) {
            full = "volume size changed";
        } else if (reference != compare) {
            full = "compare view changed";
        } else if (!wroteLast) {
            full = "no handshake last frame";
        } else if (!traversed) {
            full = "no shadow pass last frame";
        } else if (Math.max(Math.abs(cam.x - lastCamera.x), Math.max(Math.abs(cam.y - lastCamera.y),
            Math.abs(cam.z - lastCamera.z))) >= s / 2) {
            full = "teleport";
        }
        pipeline = p;
        level = lvl;
        managerChanged = false;
        size = s;
        levels = lv;
        compare = reference;
        camera.set(cam);

        // The sections of G the last shadow pass listed carry its number; G as it stood after that pass
        // is all of them unless the pass missed some, or the boxes moved.
        boolean moved = !cam.equals(lastCamera);
        boolean allSeen = seenNow == grid.size() && !movedLast && !moved;
        seenNow = 0;
        int lastPass = pass;
        pass++;
        movedLast = moved;
        traversed = false;

        computeBoxes(cam);
        cleared.clear();
        slabCount = 0;
        if (full == null) {
            full = planKept(lastPass, allSeen);
        }
        if (full != null) {
            mode = MODE_FULL;
            cleared.clear();
            slabCount = 0;
            grid.clear();
            dirty.clear();
            refreshQueue.clear();
            refreshAt = 0;
            lastReason[0] = full;
        } else {
            mode = MODE_KEPT;
            computeSlabs(lastCamera, cam);
        }

        if (!write(ssbo, SystemTimeUniforms.COUNTER.getAsInt())) {
            mode = MODE_NONE;
            wroteLast = false;
            grid.clear();
            return null;
        }
        wroteLast = true;
        lastCamera.set(cam);
        RrStatus.setIfChanged("Voxels", "on: the pack keeps its voxel volume and the shadow pass redraws only "
            + "changed sections (" + (GraphicsBackend.isVulkan() ? "Vulkan" : "OpenGL") + ")");
        if (mode == MODE_FULL) {
            statsFull++;
        } else {
            statsKept++;
        }
        statsCleared += cleared.size();
        return null;
    }

    /** Fills {@link #cleared} for a kept frame; returns why the frame must be a full rebuild instead, or null. */
    private String planKept(int lastPass, boolean allSeen) {
        // Sections the last shadow pass did not see, or that left every box: out of the volume. With
        // the camera still and every section seen there is nothing to find, and the scan is skipped.
        if (!allSeen) {
            ObjectIterator<Long2IntMap.Entry> it = grid.long2IntEntrySet().fastIterator();
            while (it.hasNext()) {
                Long2IntMap.Entry e = it.next();
                long key = e.getLongKey();
                if (!relevant(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key))) {
                    // No cell of it is stored any more (the boxes are stored toroidally and the cells that
                    // replace it are emptied when they enter).
                    it.remove();
                } else if (e.getIntValue() != lastPass) {
                    cleared.add(key);
                    statsOutOfView++;
                }
            }
        }
        LongIterator d = dirty.iterator();
        while (d.hasNext()) {
            long key = d.nextLong();
            if (grid.containsKey(key) && cleared.add(key)) {
                statsChanged++;
            }
        }
        dirty.clear();
        // Sections whose block entities write voxels: their cells change without a rebuild (a chest
        // opens, a banner sways), so they are emptied every frame whether or not their terrain is in
        // the volume, with the neighbours a block entity on the border may reach into.
        for (Long2IntOpenHashMap.Entry e : voxelEntities.long2IntEntrySet()) {
            long key = e.getLongKey();
            int border = e.getIntValue();
            int x = SectionPos.x(key);
            int y = SectionPos.y(key);
            int z = SectionPos.z(key);
            for (int dx = (border & 1) != 0 ? -1 : 0; dx <= ((border & 2) != 0 ? 1 : 0); dx++) {
                for (int dy = (border & 4) != 0 ? -1 : 0; dy <= ((border & 8) != 0 ? 1 : 0); dy++) {
                    for (int dz = (border & 16) != 0 ? -1 : 0; dz <= ((border & 32) != 0 ? 1 : 0); dz++) {
                        if (relevant(x + dx, y + dy, z + dz) && cleared.add(SectionPos.asLong(x + dx, y + dy, z + dz))) {
                            statsEntities++;
                        }
                    }
                }
            }
        }
        leavingFineBox(lastCamera);
        if (cleared.size() > LIST_CAPACITY) {
            return "too many changed sections (" + cleared.size() + ")";
        }
        // Refresh: every kept section once per REFRESH_SECONDS, within the list's room.
        long now = System.nanoTime();
        double dt = lastFrameNanos == 0 ? 0.0 : Math.min(0.25, (now - lastFrameNanos) * 1e-9);
        lastFrameNanos = now;
        refreshCarry += grid.size() * dt / REFRESH_SECONDS;
        int n = (int) Math.min(Math.min(refreshCarry, REFRESH_MAX_PER_FRAME), LIST_CAPACITY - cleared.size());
        refreshCarry = Math.min(refreshCarry - Math.max(n, 0), REFRESH_MAX_PER_FRAME);
        for (int i = 0; i < n; i++) {
            if (refreshAt >= refreshQueue.size()) {
                refreshQueue.clear();
                refreshQueue.addAll(grid.keySet());
                refreshAt = 0;
                if (refreshQueue.isEmpty()) {
                    break;
                }
            }
            long key = refreshQueue.getLong(refreshAt++);
            if (grid.containsKey(key) && cleared.add(key)) {
                statsRefresh++;
            }
        }
        // The emptied sections are out of the volume until the shadow pass draws them again.
        LongIterator c = cleared.iterator();
        while (c.hasNext()) {
            grid.remove(c.nextLong());
        }
        return null;
    }

    // ---------------------------------------------------------------------------------------------
    // The pack's boxes (voxel/volume.glsl, voxel/cascades.glsl), in blocks: lo inclusive, hi exclusive.

    private void computeBoxes(Vector3i cam) {
        boxCount = 0;
        box(cam, 0, boxes, boxCount++);
        for (int c = 1; c <= levels; c++) {
            box(cam, c, boxes, boxCount++);
        }
    }

    private void box(Vector3i cam, int c, int[] out, int index) {
        int o = 6 * index;
        if (c == 0) {
            int half = size / 2;
            out[o] = cam.x - half;
            out[o + 1] = cam.y - half;
            out[o + 2] = cam.z - half;
            out[o + 3] = out[o] + size;
            out[o + 4] = out[o + 1] + size;
            out[o + 5] = out[o + 2] + size;
            return;
        }
        int height = size / 2;
        int keepAbove = height / 4;
        int cx = cam.x >> c;
        int cy = cam.y >> c;
        int cz = cam.z >> c;
        // GLSL clamp(x, lo, hi) = min(max(x, lo), hi).
        int low = Math.min(Math.max(CASCADE_LOW_Y >> c, cy - height + keepAbove), cy - height / 2);
        out[o] = (cx - size / 2) << c;
        out[o + 1] = low << c;
        out[o + 2] = (cz - size / 2) << c;
        out[o + 3] = out[o] + (size << c);
        out[o + 4] = out[o + 1] + (height << c);
        out[o + 5] = out[o + 2] + (size << c);
    }

    /**
     * Lists the kept sections that reach into the cells that left the fine volume's box since the last
     * frame's camera. The shadow pass writes a block into the far-field levels by a rule that depends on
     * whether the block lies in the fine volume (outside it, a face without sky light stays out of the
     * levels, Skip Hidden Far Terrain), so a block that leaves the volume changes its level cells
     * without any rebuild; its section is emptied and drawn again.
     */
    private void leavingFineBox(Vector3i from) {
        int[] old = new int[6];
        box(from, 0, old, 0);
        for (int axis = 0; axis < 3; axis++) {
            int oldLo = old[axis];
            int oldHi = old[3 + axis];
            int newLo = boxes[axis];
            int newHi = boxes[3 + axis];
            if (newLo > oldLo) {
                listSlab(old, axis, oldLo, Math.min(newLo, oldHi));
            }
            if (newHi < oldHi) {
                listSlab(old, axis, Math.max(newHi, oldLo), oldHi);
            }
        }
    }

    /** Lists the kept sections that overlap the block range lo..hi along axis, across box b in the other axes. */
    private void listSlab(int[] b, int axis, int lo, int hi) {
        int[] l = new int[3];
        int[] h = new int[3];
        for (int a = 0; a < 3; a++) {
            l[a] = Math.floorDiv((a == axis ? lo : b[a]) - 1, 16);
            h[a] = Math.floorDiv((a == axis ? hi : b[3 + a]) + 1 - 1, 16);
        }
        for (int x = l[0]; x <= h[0]; x++) {
            for (int y = l[1]; y <= h[1]; y++) {
                for (int z = l[2]; z <= h[2]; z++) {
                    long key = SectionPos.asLong(x, y, z);
                    if (grid.containsKey(key) && cleared.add(key)) {
                        statsLeaving++;
                    }
                }
            }
        }
    }

    /** Whether section (x, y, z) overlaps any of this frame's boxes. */
    private boolean relevant(int x, int y, int z) {
        int bx = x << 4;
        int by = y << 4;
        int bz = z << 4;
        // The largest box first: it holds most sections.
        for (int i = boxCount - 1; i >= 0; i--) {
            int o = 6 * i;
            if (bx + 16 > boxes[o] && bx < boxes[o + 3] && by + 16 > boxes[o + 1] && by < boxes[o + 4]
                && bz + 16 > boxes[o + 2] && bz < boxes[o + 5]) {
                return true;
            }
        }
        return false;
    }

    /**
     * The block ranges each box gained since the last frame's camera (shadow_a.csh empties their cells):
     * per box and axis the slab between the old and the new face, across the whole new box in the other
     * two axes, one block wider on every side.
     */
    private void computeSlabs(Vector3i from, Vector3i to) {
        int[] old = new int[6];
        for (int i = 0; i < boxCount; i++) {
            box(from, i, old, 0);
            int o = 6 * i;
            for (int axis = 0; axis < 3; axis++) {
                int newLo = boxes[o + axis];
                int newHi = boxes[o + 3 + axis];
                int oldLo = old[axis];
                int oldHi = old[3 + axis];
                if (newLo < oldLo) {
                    addSlab(o, axis, newLo, Math.min(oldLo, newHi));
                }
                if (newHi > oldHi) {
                    addSlab(o, axis, Math.max(oldHi, newLo), newHi);
                }
            }
        }
    }

    private void addSlab(int o, int axis, int lo, int hi) {
        int s = 6 * slabCount++;
        for (int a = 0; a < 3; a++) {
            slabs[s + a] = (a == axis ? lo : boxes[o + a]) - 1;
            slabs[s + 3 + a] = (a == axis ? hi : boxes[o + 3 + a]) + 1;
        }
    }

    private boolean inSlab(int x, int y, int z) {
        int bx = x << 4;
        int by = y << 4;
        int bz = z << 4;
        for (int i = 0; i < slabCount; i++) {
            int o = 6 * i;
            if (bx + 16 > slabs[o] && bx < slabs[o + 3] && by + 16 > slabs[o + 1] && by < slabs[o + 4]
                && bz + 16 > slabs[o + 2] && bz < slabs[o + 5]) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------------------------------
    // The handshake and the list, into bufferObject 0.

    private boolean write(ShaderStorageBuffer ssbo, int frame) {
        ints.clear();
        ints.put(MOD_MAGIC).put(frame).put(camera.x).put(camera.y).put(camera.z).put(mode).put(cleared.size())
            .put(compare ? FLAG_BITS : 0);
        int head = 8;
        GpuBuffer buffer = ssbo.buffer();
        boolean vulkan = GraphicsBackend.isVulkan();
        long vkBuffer = 0;
        int glBuffer = 0;
        if (vulkan) {
            VulkanCommandEncoder encoder = VulkanCommandBridge.encoder();
            if (((VulkanCommandEncoderVkAccessor) encoder).photonDlssRr$getCurrentRenderPass() != null) {
                return false;
            }
            vkBuffer = ((VulkanGpuBuffer) buffer).vkBuffer();
            // Earlier readers and writers of the buffer first; Iris's next sync orders the shadow
            // computes after this transfer write.
            Iris.getRenderBackend().sync(VK_PIPELINE_STAGE_2_ALL_TRANSFER, 0L, VK_ACCESS_2_TRANSFER_WRITE);
            barrier(VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT);
        } else {
            if (!(buffer instanceof GlBuffer gl)) {
                return false;
            }
            glBuffer = gl.handle();
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        }
        upload(vulkan, vkBuffer, glBuffer, 8, head);
        if (!cleared.isEmpty()) {
            ints.clear();
            LongIterator it = cleared.iterator();
            while (it.hasNext()) {
                long key = it.nextLong();
                ints.put(SectionPos.x(key));
                ints.put((SectionPos.z(key) << 8) | (SectionPos.y(key) & 255));
            }
            upload(vulkan, vkBuffer, glBuffer, LIST_BASE, 2 * cleared.size());
        }
        if (compare) {
            // One bit per section of the 128 x 32 x 128 around the camera: set where this frame's shadow
            // pass writes the kept volume (everything but the sections kept from earlier frames).
            ints.clear();
            for (int i = 0; i < BITS_WORDS; i++) {
                ints.put(i, -1);
            }
            if (mode == MODE_KEPT) {
                LongIterator it = grid.keySet().iterator();
                while (it.hasNext()) {
                    long key = it.nextLong();
                    int x = SectionPos.x(key);
                    int y = SectionPos.y(key);
                    int z = SectionPos.z(key);
                    if (!inSlab(x, y, z)) {
                        int bit = (x & 127) + 128 * ((y & 31) + 32 * (z & 127));
                        ints.put(bit >> 5, ints.get(bit >> 5) & ~(1 << (bit & 31)));
                    }
                }
            }
            upload(vulkan, vkBuffer, glBuffer, BITS_BASE, BITS_WORDS);
        }
        if (vulkan) {
            barrier(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT);
        }
        return true;
    }

    private void upload(boolean vulkan, long vkBuffer, int glBuffer, int wordOffset, int wordCount) {
        ByteBuffer data = MemoryUtil.memSlice(words, 0, 4 * wordCount);
        if (vulkan) {
            // At most 65536 bytes per call; the list and the bits are exactly that at most.
            VK10.vkCmdUpdateBuffer(VulkanCommandBridge.commandBuffer(), vkBuffer, 4L * wordOffset, data);
        } else {
            glNamedBufferSubData(glBuffer, 4L * wordOffset, data);
        }
    }

    /** One global memory barrier on Minecraft's command buffer, outside any render pass. */
    private static void barrier(int srcStage, int srcAccess, int dstStage, int dstAccess) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier.Buffer b = VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(srcAccess)
                .dstAccessMask(dstAccess);
            VK10.vkCmdPipelineBarrier(VulkanCommandBridge.commandBuffer(), srcStage, dstStage, 0, b, null, null);
        }
    }

    static final long VK_PIPELINE_STAGE_2_ALL_TRANSFER = 0x1000L;
    static final long VK_ACCESS_2_TRANSFER_WRITE = 0x1000L;

    // ---------------------------------------------------------------------------------------------
    // Sodium: section results and the shadow pass's render lists.

    /** RenderSectionManager.updateSectionInfo: the section was built, emptied or removed. */
    public void sectionInfo(Object manager, int x, int y, int z, BlockEntity[] global, BlockEntity[] culled) {
        if (manager != sectionManager) {
            if (sectionManager != null) {
                managerChanged = true;
            }
            sectionManager = manager;
        }
        long key = SectionPos.asLong(x, y, z);
        dirty.add(key);
        int writers = voxelWriters(global) | voxelWriters(culled);
        if (writers != 0) {
            voxelEntities.put(key, writers >>> 1);
        } else {
            voxelEntities.remove(key);
        }
    }

    /**
     * Bit 0: a block entity writes voxels; bits 1-6: one of them sits on the section's low or high x, y or
     * z face (x-, x+, y-, y+, z-, z+).
     */
    private static int voxelWriters(BlockEntity[] entities) {
        if (entities == null || entities.length == 0) {
            return 0;
        }
        Object2IntMap<BlockState> ids = WorldRenderingSettings.INSTANCE.getBlockStateIds();
        int out = 0;
        for (BlockEntity e : entities) {
            boolean writes;
            if (ids == null) {
                writes = true;
            } else {
                // The pack reads max(blockEntityId, 0).
                int id = Math.max(ids.getInt(e.getBlockState()), 0);
                int shape = id & 15;
                int emitter = (id >>> 10) & 31;
                writes = (shape == SHAPE_CUSTOM && emitter != EMITTER_BEACON)
                    || (shape == SHAPE_NONE && emitter == EMITTER_PORTAL);
            }
            if (writes) {
                out |= 1;
                BlockPos p = e.getBlockPos();
                int lx = p.getX() & 15;
                int ly = p.getY() & 15;
                int lz = p.getZ() & 15;
                out |= (lx == 0 ? 2 : 0) | (lx == 15 ? 4 : 0) | (ly == 0 ? 8 : 0) | (ly == 15 ? 16 : 0)
                    | (lz == 0 ? 32 : 0) | (lz == 15 ? 64 : 0);
            }
        }
        return out;
    }

    /**
     * ChunkRenderList.add during Iris's shadow pass: the section's render flags, with the geometry flag
     * (bit 0) cleared when its terrain must not draw this frame.
     */
    public int shadowFlags(int x, int y, int z, int flags) {
        if (mode == MODE_NONE || Thread.currentThread() != renderThread
            || !ShadowRenderingState.areShadowsCurrentlyBeingRendered()) {
            return flags;
        }
        traversed = true;
        if ((flags & 1) == 0) {
            return flags;
        }
        boolean draw;
        if (!relevant(x, y, z)) {
            draw = false;
        } else {
            // The emptied sections left G in planKept, so a section not in G draws.
            long key = SectionPos.asLong(x, y, z);
            int old = grid.put(key, pass);
            if (old != pass) {
                seenNow++;
            }
            draw = mode == MODE_FULL || old == -1;
            if (!draw && inSlab(x, y, z)) {
                draw = true;
                statsSlabDrawn++;
            }
        }
        if (draw || compare) {
            statsDrawn++;
            return flags;
        }
        statsStripped++;
        return flags & ~1;
    }

    // ---------------------------------------------------------------------------------------------

    private void stats() {
        long now = System.nanoTime();
        if (statsStart == 0) {
            statsStart = now;
            return;
        }
        statsFrames++;
        if (now - statsStart < STATS_NANOS) {
            return;
        }
        int frames = Math.max(1, statsFrames);
        String line = String.format("%d frames: %d kept, %d full (last: %s); per frame %.1f sections emptied "
                + "(%.1f out of view, %.1f changed, %.1f block entities, %.1f left the fine box, %.1f refresh), %.1f drawn (%.1f for the "
                + "camera's move), %.1f skipped; handshake %.3f ms mean, %.3f ms max; %d sections kept",
            statsFrames, statsKept, statsFull, lastReason[0], statsCleared / (double) frames,
            statsOutOfView / (double) frames, statsChanged / (double) frames, statsEntities / (double) frames,
            statsLeaving / (double) frames,
            statsRefresh / (double) frames, statsDrawn / (double) frames, statsSlabDrawn / (double) frames,
            statsStripped / (double) frames, statsHookNanos / 1e6 / frames, statsHookMax / 1e6, grid.size());
        RrStatus.setQuiet("Voxel stats", line);
        if (statsKept + statsFull > 0) {
            RrLog.info("Voxels: " + line);
        }
        statsStart = now;
        statsFrames = 0;
        statsFull = 0;
        statsKept = 0;
        statsCleared = 0;
        statsDrawn = 0;
        statsStripped = 0;
        statsOutOfView = 0;
        statsChanged = 0;
        statsEntities = 0;
        statsRefresh = 0;
        statsSlabDrawn = 0;
        statsLeaving = 0;
        statsHookNanos = 0;
        statsHookMax = 0;
    }
}

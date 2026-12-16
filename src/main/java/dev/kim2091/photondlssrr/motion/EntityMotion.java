package dev.kim2091.photondlssrr.motion;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;

import dev.kim2091.photondlssrr.core.Backend;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.iris.IrisPresence;
import dev.kim2091.photondlssrr.rr.RrRuntime;
import dev.kim2091.photondlssrr.vkrr.VkRrRuntime;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;

import java.util.ArrayDeque;
import java.util.Locale;

import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.irisshaders.iris.vertices.ImmediateState;
import net.minecraft.world.phys.Vec3;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

/**
 * Per-vertex previous-frame positions for entities. Iris's ENTITY vertex format carries one extra
 * attribute, {@link #ATTRIBUTE}: xyz is the vertex's position in the previous frame, in this frame's
 * vertex space, and w is the frame tag (2 + frameCounter mod 256) when that position is known, 0 otherwise.
 *
 * <p>Render-thread state only. A key names what is being drawn: an entity instance, a block entity or the
 * first-person hand pass, set while its renderer submits and carried on each submit to the time it is
 * built. Each model part and
 * item submit drawn under a key keeps its pose of the previous frame in a {@link PartHistory}; the delta
 * matrix of the part being built is applied to every ENTITY vertex written meanwhile. Everything is off,
 * and every vertex gets w = 0, unless the mod's RR is ready and enabled, and only the main level pass
 * and the first-person hand pass are tracked: not the shadow pass, not GUIs. It works the same with Iris 1.11.7 and 1.12, on OpenGL and
 * on Vulkan: both builds bind a pack input to the ENTITY element of the same name.
 */
public final class EntityMotion {
    public static final String ATTRIBUTE = "at_prevPos";
    public static final long ENTITY_TAG = 1L << 62;
    public static final long BLOCK_ENTITY_TAG = 1L << 61;
    /** The first-person hand pass: the arms and held items, posed in the camera's frame. */
    public static final long HAND_KEY = 1L << 60;
    private static final long ITEM_IDENTITY = 1L << 40;
    private static final int MAX_DEPTH = 16;
    private static final long STATUS_NANOS = 10_000_000_000L;

    /** Vertex size of Iris's ENTITY format, or -1 when the attribute was not added. */
    private static int entityStride = -1;
    /** Byte offset of {@link #ATTRIBUTE} in Iris's ENTITY format, or -1. */
    private static int entityOffset = -1;

    private static boolean active;
    private static int frame;
    private static float tag;
    private static boolean hasCamera;
    private static double camX;
    private static double camY;
    private static double camZ;
    private static float camDx;
    private static float camDy;
    private static float camDz;

    private static long currentKey;
    private static int ordinal;
    private static final long[] KEY_STACK = new long[MAX_DEPTH];
    private static final int[] ORDINAL_STACK = new int[MAX_DEPTH];
    private static int depth;

    private static long renderKey;
    private static boolean deltaValid;
    private static final Matrix4f DELTA = new Matrix4f();
    private static final Matrix4f SCRATCH = new Matrix4f();
    private static final Matrix4f VIEW_POSE = new Matrix4f();
    /** The hand's submits are being made: they are tracked whatever pass Iris is in. */
    private static boolean handPass;
    /**
     * The next number for the hand's item, block model and custom submits: it runs on through the frame,
     * because Iris submits the hand twice (its solid and its translucent hand pass).
     */
    private static int handOrdinal;
    /** The model-view matrix the hand is drawn with, and its inverse. */
    private static final Matrix4f HAND_VIEW = new Matrix4f();
    private static final Matrix4f HAND_VIEW_INVERSE = new Matrix4f();
    private static final Long2ObjectOpenHashMap<PartHistory> HISTORY = new Long2ObjectOpenHashMap<>(2048);
    private static final Long2IntOpenHashMap OCCURRENCES = new Long2IntOpenHashMap(2048);
    private static final ArrayDeque<PartHistory> POOL = new ArrayDeque<>();

    private static long statusNanos;
    private static int statusFrames;
    private static int presents;
    private static long parts;
    private static long items;
    private static long invalid;
    private static long vertices;
    private static long cpuNanos;
    private static long keys;

    private EntityMotion() {
    }

    /** Records the layout of Iris's ENTITY format once the attribute is in it. */
    public static void onEntityFormat(VertexFormat format) {
        VertexFormatElement element = format.getElement(ATTRIBUTE);
        if (element == null) {
            RrStatus.set("Entity vertex format", "WARNING: " + ATTRIBUTE + " is missing from Iris's ENTITY format");
            return;
        }
        entityStride = format.getVertexSize();
        entityOffset = element.offset();
        RrStatus.set("Entity vertex format", "Iris ENTITY has " + format.getElements().size() + " elements, "
            + entityStride + " bytes; " + ATTRIBUTE + " at index " + format.getElements().indexOf(element)
            + ", offset " + entityOffset);
    }

    public static int entityStride() {
        return entityStride;
    }

    public static int entityOffset() {
        return entityOffset;
    }

    public static long entityKey(int entityId) {
        return ENTITY_TAG | (entityId & 0xFFFFFFFFL);
    }

    public static long blockEntityKey(long blockPos) {
        long key = BLOCK_ENTITY_TAG ^ HashCommon.mix(blockPos);
        return key == 0 ? BLOCK_ENTITY_TAG : key;
    }

    /** Starts a frame of the main level pass, before any entity submits. */
    public static void beginFrame(Vec3 camera) {
        RrSettings s = RrRuntime.get().settings();
        String off = !IrisPresence.LOADED ? "off: Iris is not loaded"
            : entityOffset < 0 ? "off: Iris's ENTITY format has no " + ATTRIBUTE
            : s == null || !s.enabled() ? "off: the mod is disabled"
            : !s.entityMotion() ? "off: Entity motion vectors is off"
            : !rrReady() ? "off: RR is not ready" : null;
        active = off == null;
        currentKey = 0;
        ordinal = 0;
        depth = 0;
        renderKey = 0;
        deltaValid = false;
        handPass = false;
        handOrdinal = 0;
        if (!active) {
            if (!HISTORY.isEmpty()) {
                HISTORY.clear();
                OCCURRENCES.clear();
            }
            RrStatus.setIfChanged("Entity motion", off);
            hasCamera = false;
            statusNanos = 0;
            return;
        }
        frame++;
        tag = 2.0f + (SystemTimeUniforms.COUNTER.getAsInt() & 255);
        if (hasCamera) {
            camDx = (float) (camX - camera.x);
            camDy = (float) (camY - camera.y);
            camDz = (float) (camZ - camera.z);
        } else {
            camDx = 0.0f;
            camDy = 0.0f;
            camDz = 0.0f;
        }
        camX = camera.x;
        camY = camera.y;
        camZ = camera.z;
        hasCamera = true;
        OCCURRENCES.clear();
        ObjectIterator<Long2ObjectMap.Entry<PartHistory>> it = HISTORY.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            PartHistory h = it.next().getValue();
            if (h.frame() < frame - 1) {
                it.remove();
                h.clear();
                POOL.push(h);
            }
        }
        report();
    }

    /** Whether RR can run on the live backend: the interop probe on OpenGL, NGX on Minecraft's Vulkan device. */
    private static boolean rrReady() {
        return Backend.isVulkan() ? VkRrRuntime.get().isReady() : RrRuntime.get().isReady();
    }

    /** Counts presented frames on the OpenGL backend, to report level frames per presented frame. */
    public static void onPresent() {
        presents++;
    }

    private static boolean tracking() {
        return active && !ShadowRenderer.ACTIVE && (ImmediateState.isRenderingLevel || handPass);
    }

    /**
     * The first-person arms and held items start being submitted, under {@link #HAND_KEY}; the game and
     * Iris draw them later in the same frame, outside the level pass. The hand pass's model-view matrix MV
     * (the view rotation in the game's own pass, which then poses the hand with its inverse; the identity
     * in Iris's, which puts the view bob into the hand projection instead) is applied by the pack after the
     * delta, so the delta is taken in view space and turned back: D = MV^-1 * V_prev * V_now^-1 * MV with
     * V = MV * pose, and no camera move. The view bob in Iris's hand projection has no previous value and
     * stays out of the motion.
     */
    public static void beginHand() {
        handPass = active;
        if (active) {
            // Iris may draw the hand before the level's entities: the tag is this frame's either way.
            tag = 2.0f + (SystemTimeUniforms.COUNTER.getAsInt() & 255);
        }
        beginKey(handPass ? HAND_KEY : 0);
        if (handPass) {
            ordinal = handOrdinal;
        }
    }

    /** The hand's submits are made. */
    public static void endHand() {
        if (handPass) {
            handOrdinal = ordinal;
        }
        endKey();
        handPass = false;
    }

    /** Whether a submit made under {@code key} is tracked while it is built. */
    private static boolean trackingAtBuild(long key) {
        return key == HAND_KEY ? active && !ShadowRenderer.ACTIVE : tracking();
    }

    /** Stores {@code pose} as the pose of history {@code id} this frame and sets the delta from it. */
    private static boolean updateDelta(long key, long id, Matrix4fc pose) {
        PartHistory h = history(id);
        if (key != HAND_KEY) {
            return h.update(frame, pose, camDx, camDy, camDz, DELTA, SCRATCH);
        }
        HAND_VIEW.set(RenderSystem.getModelViewStack());
        if (Math.abs(HAND_VIEW.determinant()) < PartHistory.MIN_DETERMINANT) {
            return false;
        }
        HAND_VIEW_INVERSE.set(HAND_VIEW).invert();
        VIEW_POSE.set(HAND_VIEW).mul(pose);
        if (!h.update(frame, VIEW_POSE, 0.0f, 0.0f, 0.0f, DELTA, SCRATCH)) {
            return false;
        }
        DELTA.mulLocal(HAND_VIEW_INVERSE).mul(HAND_VIEW);
        return true;
    }

    /** An entity or block entity renderer starts submitting under {@code key}. */
    public static void beginKey(long key) {
        if (depth < MAX_DEPTH) {
            KEY_STACK[depth] = currentKey;
            ORDINAL_STACK[depth] = ordinal;
        }
        depth++;
        currentKey = tracking() ? key : 0;
        ordinal = 0;
        if (currentKey != 0) {
            keys++;
        }
    }

    /** The renderer that called {@link #beginKey} has returned. */
    public static void endKey() {
        if (depth > 0) {
            depth--;
        }
        if (depth < MAX_DEPTH) {
            currentKey = KEY_STACK[depth];
            ordinal = ORDINAL_STACK[depth];
        } else {
            currentKey = 0;
        }
    }

    /** The key a submit created now carries to render time; 0 means no history. */
    public static long submitKey() {
        return currentKey;
    }

    /** Numbers the item and custom submits made under the current key, in submit order. */
    public static int nextOrdinal() {
        return currentKey == 0 ? -1 : ordinal++;
    }

    /** A model submit made under {@code key} starts building its vertices. */
    public static void beginSubmit(long key) {
        renderKey = key != 0 && trackingAtBuild(key) ? key : 0;
        deltaValid = false;
    }

    /** The submit being built is done; vertices written from now on have no history. */
    public static void endSubmit() {
        renderKey = 0;
        deltaValid = false;
    }

    /** A model part is about to write its vertices, posed by {@code pose}. */
    public static void onPart(Object part, Matrix4fc pose) {
        if (renderKey == 0 || !trackingAtBuild(renderKey)) {
            deltaValid = false;
            return;
        }
        long t0 = System.nanoTime();
        long base = HashCommon.mix(HashCommon.mix(renderKey) + System.identityHashCode(part));
        int occurrence = OCCURRENCES.addTo(base, 1);
        deltaValid = updateDelta(renderKey, HashCommon.mix(base + occurrence), pose);
        parts++;
        if (!deltaValid) {
            invalid++;
        }
        cpuNanos += System.nanoTime() - t0;
    }

    /**
     * An item, block model or custom geometry submit made under {@code key} as number {@code ordinal}
     * writes its vertices.
     */
    public static void beginPose(long key, int ordinal, Matrix4fc pose) {
        if (key == 0 || ordinal < 0 || !trackingAtBuild(key)) {
            deltaValid = false;
            return;
        }
        long t0 = System.nanoTime();
        long id = HashCommon.mix(HashCommon.mix(key) + (ITEM_IDENTITY | ordinal));
        deltaValid = updateDelta(key, id, pose);
        items++;
        if (!deltaValid) {
            invalid++;
        }
        cpuNanos += System.nanoTime() - t0;
    }

    private static PartHistory history(long id) {
        PartHistory h = HISTORY.get(id);
        if (h == null) {
            h = POOL.isEmpty() ? new PartHistory() : POOL.pop();
            HISTORY.put(id, h);
        }
        return h;
    }

    /**
     * Writes the previous position of the vertex at buffer position (x, y, z) and its tag to the four
     * floats at {@code address}: D applied to the position and the frame tag while a part with history is
     * being built, otherwise the position itself and 0.
     */
    public static void writePrev(long address, float x, float y, float z) {
        if (deltaValid) {
            Matrix4f d = DELTA;
            MemoryUtil.memPutFloat(address, d.m00() * x + d.m10() * y + d.m20() * z + d.m30());
            MemoryUtil.memPutFloat(address + 4, d.m01() * x + d.m11() * y + d.m21() * z + d.m31());
            MemoryUtil.memPutFloat(address + 8, d.m02() * x + d.m12() * y + d.m22() * z + d.m32());
            MemoryUtil.memPutFloat(address + 12, tag);
            vertices++;
        } else {
            MemoryUtil.memPutFloat(address, x);
            MemoryUtil.memPutFloat(address + 4, y);
            MemoryUtil.memPutFloat(address + 8, z);
            MemoryUtil.memPutFloat(address + 12, 0.0f);
        }
    }

    private static void report() {
        statusFrames++;
        long now = System.nanoTime();
        if (statusNanos == 0) {
            statusNanos = now;
            statusFrames = 0;
            presents = 0;
            return;
        }
        if (now - statusNanos < STATUS_NANOS) {
            return;
        }
        double f = Math.max(1, statusFrames);
        RrStatus.set("Entity motion", String.format(Locale.ROOT,
            "%.0f parts, %.0f items tracked, %.0f without history, %.0f keys, %.0f vertices with history, "
                + "%.1f us/frame CPU (pose deltas; %d entries)%s",
            parts / f, items / f, invalid / f, keys / f, vertices / f, cpuNanos / f / 1000.0, HISTORY.size(),
            presents == 0 ? "" : String.format(Locale.ROOT, "; %.2f level frames per presented frame",
                statusFrames / (double) presents)));
        statusNanos = now;
        statusFrames = 0;
        presents = 0;
        parts = 0;
        items = 0;
        invalid = 0;
        keys = 0;
        vertices = 0;
        cpuNanos = 0;
    }
}

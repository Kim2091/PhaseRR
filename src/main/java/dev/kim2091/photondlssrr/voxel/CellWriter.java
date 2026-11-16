package dev.kim2091.photondlssrr.voxel;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.GL_ACTIVE_TEXTURE;
import static org.lwjgl.opengl.GL13.GL_TEXTURE0;
import static org.lwjgl.opengl.GL13.glActiveTexture;
import static org.lwjgl.opengl.GL15.GL_STREAM_DRAW;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.GL_R32UI;
import static org.lwjgl.opengl.GL30.glGetIntegeri;
import static org.lwjgl.opengl.GL33.GL_SAMPLER_BINDING;
import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL42.*;
import static org.lwjgl.opengl.GL43.*;
import static org.lwjgl.opengl.GL45.*;

import java.nio.ByteBuffer;

import org.lwjgl.system.MemoryUtil;

/**
 * The GL side of the voxel upload: one compute program that decodes staged sections into the pack's mod
 * voxel image. Each staged section is a job (its world origin and the offset of its 4096 cell words, or -1
 * for a section without cells); one work group writes one 16 x 16 slice of a job, and only cells inside the
 * volume's box. A cell word pair holds the block's class id and appearance (x) and its tint (y, RGBA8).
 * The albedo is the mean of the appearance's texture tile times the tint, the same taps and encoding as the
 * pack's shadow pass (ptpack program/shadow.vert.glsl, voxel/volume.glsl, core/albedo.glsl).
 */
final class CellWriter implements AutoCloseable {
    static final int JOB_BINDING = 24;
    static final int CELL_BINDING = 25;
    static final int LOOK_BINDING = 26;
    static final int IMAGE_UNIT = 7;
    static final int TEXTURE_UNIT = 15;

    private static final String SOURCE = """
        #version 430
        layout(local_size_x = 16, local_size_y = 16) in;
        layout(r32ui) uniform writeonly restrict uimage3D cells;
        uniform sampler2D atlas;
        uniform ivec3 boxLo;
        uniform int volumeSize;
        uniform int albedoCorrection;
        layout(std430, binding = 24) readonly restrict buffer Jobs { ivec4 jobs[]; };
        layout(std430, binding = 25) readonly restrict buffer Cells { uvec2 cellData[]; };
        layout(std430, binding = 26) readonly restrict buffer Looks { vec4 looks[]; };

        vec3 srgbToLinear(vec3 c) {
            vec3 lo = c * (1.0 / 12.92);
            vec3 hi = pow((c + 0.055) * (1.0 / 1.055), vec3(2.4));
            return mix(hi, lo, lessThanEqual(c, vec3(0.04045)));
        }

        vec3 linearToSrgb(vec3 c) {
            c = max(c, vec3(0.0));
            vec3 lo = c * 12.92;
            vec3 hi = 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055;
            return mix(hi, lo, lessThanEqual(c, vec3(0.0031308)));
        }

        vec3 albedoCorrectSrgb(vec3 srgb) {
            vec3 lin = srgbToLinear(srgb);
            float m = max(lin.r, max(lin.g, lin.b));
            if (m <= 0.6) return srgb;
            float u = (m - 0.6) * (1.0 / 0.3);
            return linearToSrgb(lin * ((0.6 + 0.3 * u / (1.0 + u)) / m));
        }

        vec3 tileMeanColour(vec2 uv, vec2 mid) {
            vec2 h = abs(uv - mid) * 0.5;
            vec2 tile = h * 4.0 * vec2(textureSize(atlas, 0));
            float tileTexels = max(tile.x, tile.y);
            float lod = clamp(log2(max(tileTexels, 1.0)) - 1.0, 0.0, float(textureQueryLevels(atlas) - 1));
            vec4 a = textureLod(atlas, mid + vec2(-h.x, -h.y), lod);
            vec4 b = textureLod(atlas, mid + vec2(h.x, -h.y), lod);
            vec4 c = textureLod(atlas, mid + vec2(-h.x, h.y), lod);
            vec4 d = textureLod(atlas, mid + vec2(h.x, h.y), lod);
            vec3 sum = a.rgb * a.a + b.rgb * b.a + c.rgb * c.a + d.rgb * d.a;
            return sum / max(a.a + b.a + c.a + d.a, 1e-3);
        }

        uint cellPack(vec3 albedoSrgb, uint shape, uint optics, uint emitter) {
            uvec3 q = uvec3(clamp(albedoSrgb, 0.0, 1.0) * vec3(31.0, 63.0, 31.0) + 0.5);
            return q.x | (q.y << 5u) | (q.z << 11u) | (shape << 16u) | (optics << 20u) | (emitter << 23u) | 0x80000000u;
        }

        void main() {
            ivec4 job = jobs[gl_WorkGroupID.y];
            ivec3 inSection = ivec3(gl_LocalInvocationID.x, gl_WorkGroupID.x, gl_LocalInvocationID.y);
            ivec3 world = job.xyz + inSection;
            ivec3 rel = world - boxLo;
            if (any(lessThan(rel, ivec3(0))) || any(greaterThanEqual(rel, ivec3(volumeSize)))) return;
            uint cell = 0u;
            if (job.w >= 0) {
                int index = (inSection.y << 8) | (inSection.z << 4) | inSection.x;
                uvec2 d = cellData[job.w + index];
                if (d.x != 0u) {
                    uint id = d.x & 0x7fffu;
                    vec4 look = looks[(d.x >> 15u) - 1u];
                    vec3 albedo = tileMeanColour(look.xy, look.zw) * unpackUnorm4x8(d.y).rgb;
                    if (albedoCorrection >= 1) albedo = albedoCorrectSrgb(albedo);
                    cell = cellPack(albedo, id & 15u, (id >> 4u) & 7u, (id >> 10u) & 31u);
                }
            }
            imageStore(cells, world & (volumeSize - 1), uvec4(cell));
        }
        """;

    private final int program;
    private final int uBoxLo;
    private final int uVolumeSize;
    private final int uAlbedoCorrection;
    private final int jobBuffer;
    private final int cellBuffer;
    private final int lookBuffer;
    private int lookCount = -1;

    CellWriter() {
        int shader = glCreateShader(GL_COMPUTE_SHADER);
        glShaderSource(shader, SOURCE);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) != GL_TRUE) {
            String log = glGetShaderInfoLog(shader);
            glDeleteShader(shader);
            throw new IllegalStateException("voxel cell writer did not compile: " + log);
        }
        program = glCreateProgram();
        glAttachShader(program, shader);
        glLinkProgram(program);
        glDeleteShader(shader);
        if (glGetProgrami(program, GL_LINK_STATUS) != GL_TRUE) {
            String log = glGetProgramInfoLog(program);
            glDeleteProgram(program);
            throw new IllegalStateException("voxel cell writer did not link: " + log);
        }
        uBoxLo = glGetUniformLocation(program, "boxLo");
        uVolumeSize = glGetUniformLocation(program, "volumeSize");
        uAlbedoCorrection = glGetUniformLocation(program, "albedoCorrection");
        glProgramUniform1i(program, glGetUniformLocation(program, "atlas"), TEXTURE_UNIT);
        glProgramUniform1i(program, glGetUniformLocation(program, "cells"), IMAGE_UNIT);
        jobBuffer = glCreateBuffers();
        cellBuffer = glCreateBuffers();
        lookBuffer = glCreateBuffers();
    }

    /** Uploads the appearance table when it grew; looks holds four floats per appearance. */
    void uploadLooks(float[] looks, int count) {
        if (count == lookCount) {
            return;
        }
        lookCount = count;
        ByteBuffer data = MemoryUtil.memAlloc(Math.max(count, 1) * 16);
        try {
            data.asFloatBuffer().put(looks, 0, count * 4);
            glNamedBufferData(lookBuffer, data, GL_STREAM_DRAW);
        } finally {
            MemoryUtil.memFree(data);
        }
    }

    void forgetLooks() {
        lookCount = -1;
    }

    /**
     * Writes the staged jobs into the image. jobs holds four ints per job, cells two ints per cell; box is
     * the volume's low corner in world blocks. cells must hold at least one pair even when every job is
     * empty, since GL refuses a zero-sized storage buffer binding.
     */
    void write(int image, int atlasTexture, int atlasSampler, int volumeSize, int albedoCorrection,
               int boxX, int boxY, int boxZ, ByteBuffer jobs, int jobCount, ByteBuffer cells) {
        if (jobCount == 0) {
            return;
        }
        glNamedBufferData(jobBuffer, jobs, GL_STREAM_DRAW);
        glNamedBufferData(cellBuffer, cells, GL_STREAM_DRAW);
        try (Saved saved = new Saved()) {
            glUseProgram(program);
            glUniform3i(uBoxLo, boxX, boxY, boxZ);
            glUniform1i(uVolumeSize, volumeSize);
            glUniform1i(uAlbedoCorrection, albedoCorrection);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, JOB_BINDING, jobBuffer);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, CELL_BINDING, cellBuffer);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, LOOK_BINDING, lookBuffer);
            glBindImageTexture(IMAGE_UNIT, image, 0, true, 0, GL_WRITE_ONLY, GL_R32UI);
            glActiveTexture(GL_TEXTURE0 + TEXTURE_UNIT);
            glBindTexture(GL_TEXTURE_2D, atlasTexture);
            glBindSampler(TEXTURE_UNIT, atlasSampler);
            glDispatchCompute(16, jobCount, 1);
            glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);
        }
    }

    @Override
    public void close() {
        glDeleteProgram(program);
        glDeleteBuffers(jobBuffer);
        glDeleteBuffers(cellBuffer);
        glDeleteBuffers(lookBuffer);
    }

    /** The GL state the dispatch changes, put back on close. */
    private static final class Saved implements AutoCloseable {
        private final int program = glGetInteger(GL_CURRENT_PROGRAM);
        private final int[] ssbo = new int[3];
        private final int activeTexture = glGetInteger(GL_ACTIVE_TEXTURE);
        private final int texture;
        private final int sampler;
        private final int imageName = glGetIntegeri(GL_IMAGE_BINDING_NAME, IMAGE_UNIT);
        private final int imageLevel = glGetIntegeri(GL_IMAGE_BINDING_LEVEL, IMAGE_UNIT);
        private final boolean imageLayered = glGetIntegeri(GL_IMAGE_BINDING_LAYERED, IMAGE_UNIT) != 0;
        private final int imageLayer = glGetIntegeri(GL_IMAGE_BINDING_LAYER, IMAGE_UNIT);
        private final int imageAccess = glGetIntegeri(GL_IMAGE_BINDING_ACCESS, IMAGE_UNIT);
        private final int imageFormat = glGetIntegeri(GL_IMAGE_BINDING_FORMAT, IMAGE_UNIT);

        Saved() {
            for (int i = 0; i < 3; ++i) {
                ssbo[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, JOB_BINDING + i);
            }
            glActiveTexture(GL_TEXTURE0 + TEXTURE_UNIT);
            texture = glGetInteger(GL_TEXTURE_BINDING_2D);
            sampler = glGetInteger(GL_SAMPLER_BINDING);
            glActiveTexture(activeTexture);
        }

        @Override
        public void close() {
            glUseProgram(program);
            for (int i = 0; i < 3; ++i) {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, JOB_BINDING + i, ssbo[i]);
            }
            glActiveTexture(GL_TEXTURE0 + TEXTURE_UNIT);
            glBindTexture(GL_TEXTURE_2D, texture);
            glBindSampler(TEXTURE_UNIT, sampler);
            glActiveTexture(activeTexture);
            glBindImageTexture(IMAGE_UNIT, imageName, imageLevel, imageLayered, imageLayer,
                imageAccess == 0 ? GL_READ_ONLY : imageAccess, imageFormat == 0 ? GL_R32UI : imageFormat);
        }
    }
}

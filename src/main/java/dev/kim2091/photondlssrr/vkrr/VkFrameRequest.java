package dev.kim2091.photondlssrr.vkrr;

import dev.kim2091.photondlssrr.rr.CameraView;

/**
 * One frame handed over by the Iris Vulkan hook: the device that renders it, the pack's Vulkan objects,
 * the sizes, the pack's render scale and the camera state. view is null when Iris has not captured the
 * camera matrices.
 */
public record VkFrameRequest(VkRrDevice device, VkRrFrame.Sources sources, int outputWidth, int outputHeight,
                             int renderWidth, int renderHeight, float packScale, int frameCounter, boolean reset,
                             CameraView view) {
}

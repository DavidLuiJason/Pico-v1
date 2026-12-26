package com.pico.companion.attachments

/**
 * Zero-cost status and future provider contract for Image Generation & Editing.
 *
 * Verified zero-cost finding (no billing account allowed):
 *  - Dedicated Gemini image-generation API endpoints (e.g., gemini-2.5-flash-image / nano-banana lines)
 *    are billed/paid features and are NOT part of the standard free-tier text/multimodal pool.
 *  - Local offline Stable Diffusion 1.5 (FP16/INT8 via ONNX/LiteRT/MNN) requires roughly
 *    6–8 GB RAM and 2–4 GB of free storage — unsuitable to force onto entry-level phones.
 *
 * Therefore, PICO honestly reports image generation as UNAVAILABLE under the strict zero-cost rule
 * until either a genuinely free API quota exists or a compatible device explicitly installs a local
 * open-source diffusion model.
 */
object ImageGenerationCapability {
    const val AVAILABLE_ZERO_COST: Boolean = false
    const val REASON: String =
        "Image generation is unavailable under the strict zero-cost rule: Gemini image-generation API endpoints require paid billing, and local Stable Diffusion requires 6–8 GB RAM and 2–4 GB storage."
    const val MINIMUM_LOCAL_RAM_MB: Long = 6144L
    const val MINIMUM_LOCAL_STORAGE_MB: Long = 3500L

    fun describeForDevice(totalRamMb: Long, freeStorageMb: Long): String {
        val localFeasible = totalRamMb >= MINIMUM_LOCAL_RAM_MB && freeStorageMb >= MINIMUM_LOCAL_STORAGE_MB
        return if (localFeasible) {
            "Cloud image generation is disabled (paid API). This device meets rough RAM/storage thresholds for optional future local SD 1.5 (~2–4 GB download)."
        } else {
            "Cloud image generation is disabled (paid API), and this device has insufficient RAM/storage for local Stable Diffusion 1.5 (needs >= 6 GB RAM, >= 3.5 GB free storage)."
        }
    }
}

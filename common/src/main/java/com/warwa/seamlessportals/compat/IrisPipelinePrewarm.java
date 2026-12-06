package com.warwa.seamlessportals.compat;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pre-warms a destination dimension's Iris shader pipeline OUTSIDE the render pass.
 *
 * <h2>The defect this exists for (2026-12-06)</h2>
 * With a shaderpack active, the Iris portal renderer's cross-dim nested render calls
 * {@code PipelineManager.preparePipeline(destDim)} from INSIDE the frame (see
 * {@code IrisCompatOn262Renderer} — "A cross-dim nested render calls preparePipeline() for the DEST
 * dimension"). On Iris 1.12.2 the FIRST call for a dimension CREATES the pipeline, and creating a
 * pipeline while the frame already has one bound throws
 * {@code IllegalStateException: Pipeline data already bound}. Iris then treats the shader session as
 * broken and persists {@code enableShaders=false} into {@code iris.properties} — the user's shaders
 * get switched off the first time they look at a portal. Voxy's Iris integration runs at the same
 * moment, which is why the failure also pulls the destination's LOD world into the main view.
 *
 * <p>Warming on the client tick (outside the pass) makes the destination pipeline exist and be
 * cached BEFORE the frame needs it: the in-pass {@code preparePipeline} then returns the cached
 * object without creating anything, so nothing is ever bound twice.
 *
 * <p>Iris is optional and this class must never throw into gameplay: every entry point resolves
 * reflectively once and degrades to a no-op (Voxy/lithium-style optional-mod handling).
 */
public final class IrisPipelinePrewarm {
    private static final Logger LOGGER = LoggerFactory.getLogger("SeamlessPortals/IrisPrewarm");

    private static final java.util.Map<ResourceKey<Level>, Object> WARMED = new ConcurrentHashMap<>();
    private static final Set<ResourceKey<Level>> LOGGED_FAILURES = ConcurrentHashMap.newKeySet();

    private static boolean resolved;
    private static boolean unavailable;

    private static java.lang.reflect.Method getPipelineManager;
    private static java.lang.reflect.Method getPipelineNullable;
    private static java.lang.reflect.Method preparePipeline;
    private static java.lang.reflect.Method shadersEnabled;

    private IrisPipelinePrewarm() {}

    private static synchronized void resolve() {
        if (resolved) {
            return;
        }
        resolved = true;
        try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            Class<?> pipelineManager = Class.forName("net.irisshaders.iris.pipeline.PipelineManager");
            getPipelineManager = iris.getMethod("getPipelineManager");
            shadersEnabled = iris.getMethod("isShadersEnabled");
            getPipelineNullable = pipelineManager.getMethod("getPipelineNullable");
            preparePipeline = pipelineManager.getMethod("preparePipeline", ResourceKey.class);
        }
        catch (Throwable t) {
            unavailable = true;
            LOGGER.info("[SEAMLESS-IRIS] Iris pipeline prewarm disabled (Iris not present or API changed): {}", t.toString());
        }
    }

    /**
     * Ensure {@code destDim}'s pipeline exists, ON THE CALLER'S THREAD, outside any render pass.
     * Call from the client tick (once per tick is fine — repeat calls are cached no-ops).
     */
    public static void warm(ResourceKey<Level> destDim) {
        if (unavailable) {
            return;
        }
        resolve();
        if (unavailable || destDim == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        ResourceKey<Level> activeDim = mc.level.dimension();
        if (destDim.equals(activeDim)) {
            return;
        }
        try {
            if (!(Boolean) shadersEnabled.invoke(null)) {
                // No shaderpack right now — nothing to warm. Do NOT mark, so enabling shaders later
                // still gets a prewarm before the first portal frame.
                return;
            }
            Object manager = getPipelineManager.invoke(null);
            if (manager == null) {
                return;
            }
            // A shader reload rebuilds the manager (and its whole pipeline cache). Keyed by the
            // manager INSTANCE, so a rebuilt manager forces a re-warm on the next tick instead of
            // letting the in-pass call create the pipeline again.
            Object warmedAgainst = WARMED.get(destDim);
            if (warmedAgainst == manager) {
                return;
            }
            // Only create when the destination is genuinely absent: preparePipeline(destDim) creates
            // and caches it; preparePipeline(activeDim) then restores the manager slot to the dim whose
            // frame is about to render (same restore the render path expects).
            preparePipeline.invoke(manager, destDim);
            preparePipeline.invoke(manager, activeDim);
            WARMED.put(destDim, manager);
            LOGGER.info("[SEAMLESS-IRIS] Pre-warmed shader pipeline for {} outside the render pass", destDim.identifier());
        }
        catch (Throwable t) {
            // Retry on the next tick, but do not spam: one line per distinct dim.
            WARMED.remove(destDim);
            if (LOGGED_FAILURES.add(destDim)) {
                LOGGER.warn("[SEAMLESS-IRIS] Pipeline prewarm failed for {} (will retry): {}", destDim.identifier(), t.toString());
            }
        }
    }

    /** Called when the shader pipeline manager is rebuilt (resource reload / shader toggle). */
    public static void invalidate() {
        WARMED.clear();
        LOGGED_FAILURES.clear();
    }
}

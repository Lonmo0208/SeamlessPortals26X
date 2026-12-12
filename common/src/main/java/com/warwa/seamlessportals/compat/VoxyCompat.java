package com.warwa.seamlessportals.compat;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.world.level.Level;

/**
 * Optional Voxy integration — keeps Voxy's per-{@link LevelRenderer} LOD world in sync with the
 * renderer's actual role.
 *
 * <h2>Why this exists</h2>
 * Voxy's {@code MixinLevelExtractor} injects into {@code LevelExtractor.setLevel(ClientLevel)} and
 * forwards that level into Voxy's PER-RENDERER world state
 * ({@code IVoxyRenderSystemHolder.voxy$setWorld}). Seamless Portals legitimately calls the real
 * {@code setLevel(...)} on a SECONDARY extractor (it needs {@code allChanged()} to build the
 * chunk infrastructure), so merely looking at a nether portal told Voxy "the current world is the
 * nether" for that renderer — Voxy then ingested/drew nether LOD terrain around the player while
 * they were still in the overworld (nether chunks floating in the overworld sky).
 *
 * <p>Rule enforced here: a SECONDARY renderer must own NO Voxy world (clear it right after the
 * secondary {@code setLevel}), and a renderer PROMOTED to main must own the new main level (the
 * promote path deliberately avoids {@code setLevel}, so nothing else would update Voxy).
 *
 * <h2>API binding</h2>
 * Voxy's client jar is a COMPILE-TIME dependency only ({@code compileOnly files(project.local_voxy)}
 * in common/build.gradle, resolved from the local Voxy build). The typed call lives in
 * {@link VoxyBridge}, a nested class that is only ever initialised after {@link #AVAILABLE} confirmed
 * the Voxy classes exist — so a player without Voxy never triggers a {@code NoClassDefFoundError}
 * (the JVM resolves a nested class on first use, and the gate prevents that use). Every entry point
 * is additionally throw-safe: LOD bookkeeping must never take down the render path.
 */
public final class VoxyCompat {
    /** True when Voxy's client classes are present on the runtime classpath. */
    private static final boolean AVAILABLE = detect();

    private VoxyCompat() {}

    private static boolean detect() {
        try {
            Class.forName("me.cortex.voxy.client.core.IVoxyRenderSystemHolder");
            return true;
        }
        catch (Throwable t) {
            return false;
        }
    }

    /**
     * Point this renderer's Voxy world at {@code level}, or clear it with {@code null}.
     * No-op when Voxy is not installed.
     */
    public static void setWorld(LevelRenderer renderer, Level level) {
        if (!AVAILABLE || renderer == null) {
            return;
        }
        try {
            VoxyBridge.setWorld(renderer, level);
        }
        catch (Throwable ignored) {
            // LOD bookkeeping must never take down the render path (e.g. a renderer that Voxy's
            // LevelRenderer mixin did not reach).
        }
    }

    // ===== TEMPORARY DIAGNOSTIC (2026-12-06, "LOD not loading" hunt) =====================
    // Enabled by -Dseamlessportals.voxyDiag=true; logs one line/second from the main render pass.
    // Reports whether the MAIN renderer holds a Voxy system, Voxy's config gates, and which Iris
    // pipeline slot/data is currently bound — the three states that decide whether a live system
    // can actually draw. Remove once the LOD-report is resolved.
    private static final boolean DIAG = Boolean.getBoolean("seamlessportals.voxyDiag");
    private static long lastDiagMs;

    public static void diagTick() {
        if (!DIAG || !AVAILABLE) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastDiagMs < 1000L) {
            return;
        }
        lastDiagMs = now;
        try {
            com.warwa.seamlessportals.SeamlessPortalsConstants.LOGGER.info(
                "[SEAMLESS-VOXY-DIAG] {}", VoxyBridge.diag());
        }
        catch (Throwable t) {
            com.warwa.seamlessportals.SeamlessPortalsConstants.LOGGER.warn(
                "[SEAMLESS-VOXY-DIAG] description failed", t);
        }
    }

    /**
     * Run {@code action} with Voxy's render-system creation disabled, restoring the previous
     * config value afterwards.
     *
     * <p>Voxy's {@code MixinLevelExtractor} injects into {@code LevelExtractor.setLevel} and the
     * method itself calls {@code allChanged()} internally — so a REAL {@code setLevel(...)} on a
     * SECONDARY extractor makes Voxy build a render system for that secondary world INSIDE the
     * call, before Seamless Portals can clear it. Voxy's Iris pipeline creation then takes
     * {@code Iris.getPipelineManager().getPipelineNullable()} — at that moment the MAIN dimension's
     * pipeline, whose Voxy data is already bound — and dies with "Pipeline data already bound";
     * Voxy's catch-all calls {@code IrisUtil.disableIrisShaders()}, which persists
     * {@code enableShaders=false}: the player's shaders are switched off just by opening a portal.
     * Suppressing creation for the duration of that call makes Voxy take its disabled-config
     * branch and touch no Iris state at all.
     */
    public static void withCreationSuppressed(Runnable action) {
        if (!AVAILABLE) {
            action.run();
            return;
        }
        boolean previous;
        try {
            previous = VoxyBridge.setEnabled(false);
        }
        catch (Throwable t) {
            action.run();
            return;
        }
        try {
            action.run();
        }
        finally {
            try {
                VoxyBridge.setEnabled(previous);
            }
            catch (Throwable ignored) {
                // Never propagate from the restore path either.
            }
        }
    }

    /**
     * Ensure the MAIN renderer owns a Voxy render system for {@code level} (the current main
     * level), binding the world identifier first and creating the system only when absent.
     *
     * <p>Used by the deferred post-crossing resume on the client tick: Seamless Portals suspends
     * Voxy systems on renderers that stop being main (they must not draw into portal dest passes),
     * so the renderer that becomes main again needs its system rebuilt. Creation must happen with
     * Iris' pipeline slot already pointing at {@code level} — Voxy's Iris pipeline binds the
     * CURRENTLY BOUND pipeline's data, and a stale slot would either fail ("Pipeline data already
     * bound") or attach the wrong dimension's pipeline data.
     */
    public static void ensureMainRenderSystem(LevelRenderer renderer, Level level) {
        if (!AVAILABLE || renderer == null || level == null) {
            return;
        }
        try {
            VoxyBridge.ensure(renderer, level);
        }
        catch (Throwable ignored) {
            // LOD bookkeeping must never take down the render path.
        }
    }

    /**
     * Point Iris' global pipeline slot back at the MAIN level. Call after a portal dest pass:
     * the nested dest render leaves the slot on the DEST dimension, and an out-of-render
     * {@code allChanged()} (e.g. Sodium's "Apply" in video settings) then makes Voxy's reload hook
     * create the MAIN renderer's system against the DEST pipeline's data — which a live dest-LOD
     * system owns → "Pipeline data already bound" → Voxy disables the player's shaders. Restoring
     * the slot at the end of every dest pass keeps out-of-frame creates on the main pipeline.
     */
    public static void restoreIrisSlot(Level level) {
        if (!AVAILABLE || level == null) {
            return;
        }
        try {
            IrisSlotBridge.prepareFor(level);
        }
        catch (Throwable ignored) {
            // best-effort
        }
    }

    // ===== DEST-DIMENSION LOD INSIDE PORTALS (2026-12-06, user request "门里也能看到对面维度的 LOD") ==
    // The Iris full-pipeline portal path renders the destination into a deferred snapshot and stamps
    // ONLY the portal aperture back onto the main frame (stencil-free D20 stamp), so a destination
    // renderer's Voxy system can safely draw LOD INSIDE the portal without leaking into the player's
    // own dimension — this is exactly the <1s "retention" the user observed when a dest system
    // briefly survived a crossing. The catch: such a system must be created while Iris' pipeline
    // slot IS the destination dimension (any other slot binds the main dim's data → "already bound"
    // → shaders off), so creation is deferred to the client tick with the slot explicitly prepared
    // and restored. Dest systems expire a couple of seconds after the portal stops being rendered.
    // Lever: -Dseamlessportals.disablePortalDestLod=true restores the old "no dest LOD" behaviour.
    private static final boolean DEST_LOD =
        !Boolean.getBoolean("seamlessportals.disablePortalDestLod");
    private static final java.util.Map<LevelRenderer, Object[]> DEST_LOD_USE =
        new java.util.concurrent.ConcurrentHashMap<>();
    // 8s (was 2.5s): a full VoxyRenderSystem creation is expensive (geometry buffers + Iris
    // pipeline); keeping it through short look-aways avoids destroy/create churn.
    // 60s (was 8s): a dest system is expensive to create (pipeline data + GPU buffers). 8s expired
    // constantly while building/playing near portals (look away > 8s, look back -> full recreate =
    // the "LOD reloads" stutter). Keeping them warm for a minute costs only their geometry buffers;
    // they still expire when genuinely unused.
    private static final long DEST_LOD_EXPIRY_NANOS = 60_000_000_000L;

    /** True when the portal-destination LOD feature is active (Voxy present, lever not set). */
    public static boolean destLodEnabled() {
        return DEST_LOD && AVAILABLE;
    }

    private static final int[] EMPTY_TEXTURE_IDS = new int[0];

    /** Called from the Iris dest-pass shell for every cross-dimension dest render. */
    public static void noteDestPass(LevelRenderer destRenderer, Level destLevel) {
        if (!destLodEnabled() || destRenderer == null || destLevel == null) {
            return;
        }
        DEST_LOD_USE.put(destRenderer, new Object[]{destLevel, System.nanoTime()});
    }

    /**
     * A renderer just stopped being the MAIN renderer (crossing demote). With portal-window LOD
     * enabled the leaving dimension's Voxy system is KEPT alive (seeded into the dest keep-alive
     * set) instead of cleared: clearing it made the look-back portal show a full LOD clear/reload
     * flash (user-reported churn "1 的 lod 会被清理一次重新加载"). A secondary's system cannot draw
     * into the main view — Voxy resolves its holder through {@code Minecraft.levelRenderer}, which
     * only points at this renderer during a portal dest pass. Without the feature, the old hard
     * clear remains.
     */
    public static void onRendererDemoted(LevelRenderer renderer, Level level) {
        if (!AVAILABLE || renderer == null) {
            return;
        }
        if (destLodEnabled() && level != null) {
            noteDestPass(renderer, level);
            return;
        }
        setWorld(renderer, null);
    }

    /**
     * Client-tick upkeep for destination-dimension LOD systems: create/keep one for every dest
     * renderer seen recently (slot prepared per dimension, main slot restored afterwards), and
     * suspend it once the portal has not been rendered for {@link #DEST_LOD_EXPIRY_NANOS}.
     */
    public static void tickDestLod() {
        if (!destLodEnabled() || DEST_LOD_USE.isEmpty()) {
            return;
        }
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        long now = System.nanoTime();
        boolean preparedAny = false;
        for (var it = DEST_LOD_USE.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            // A dest renderer that became the MAIN renderer (player crossed the portal) must be
            // dropped from this map immediately: expiry would otherwise suspend the MAIN system —
            // the observed "mainSys=false right after a crossing into the dest dimension" bug.
            if (mc.levelRenderer != null && entry.getKey() == mc.levelRenderer) {
                it.remove();
                continue;
            }
            Object[] value = entry.getValue();
            Level level = (Level) value[0];
            long seen = (Long) value[1];
            if (now - seen > DEST_LOD_EXPIRY_NANOS) {
                try {
                    VoxyBridge.suspend(entry.getKey());
                }
                catch (Throwable ignored) {
                    // suspension is best-effort
                }
                it.remove();
                continue;
            }
            try {
                VoxyBridge.ensureDest(entry.getKey(), level);
                preparedAny = true;
            }
            catch (Throwable ignored) {
                // never propagate from the tick path
            }
        }
        if (preparedAny && mc.level != null) {
            try {
                IrisSlotBridge.prepareFor(mc.level);
            }
            catch (Throwable ignored) {
                // restore is best-effort
            }
        }
    }

    /**
     * Per-frame invariant check for the MAIN renderer's Voxy system, called from the main render
     * pass (cheap: a few field reads; never throws).
     *
     * <p>WHY THIS IS NEEDED (2026-12-06, "LOD not loading" hunt): Iris' {@code destroyPipeline()}
     * can run AFTER the main Voxy system was created — most notably Seamless Portals' own
     * {@code PortalRenderer.switchToCorrectRenderer} queues a pipeline reload when the active portal
     * renderer switches to the shader-compat family (first portal + shaders on), and Iris also
     * destroys pipelines on a vanilla dimension change. The Voxy system survives that destroy but
     * stays bound to the FREED Iris pipeline's data, so its LOD draw targets a dead pipeline and
     * nothing appears. Diagnosis was conclusive: {@code mainSys=true} while the CURRENT Iris
     * pipeline's Voxy data was unbound for the whole session, immediately after the switch-time
     * "Destroying pipeline"/"Creating pipeline" pair.
     *
     * <p>Detection: a live system exists on the main renderer, yet the currently bound Iris
     * pipeline's Voxy data owns no pipeline ({@code thePipeline == null}) → the system is stale.
     * Action: only QUEUE a resume; the actual shutdown+rebuild happens on the client tick
     * ({@link #ensureMainRenderSystem}), outside any render pass.
     */
    public static void reconcileMainSystem() {
        if (!AVAILABLE) {
            return;
        }
        try {
            // Never judge the binding while a portal pass has the slot on the DEST pipeline.
            if (qouteall.imm_ptl.core.render.context_management.PortalRendering.isRendering()) {
                return;
            }
            // Two degraded states can survive on the MAIN renderer's Voxy system:
            //  (a) the system draws through Voxy's UNLIT Normal pipeline although the shaderpack
            //      offers the Voxy integration, and
            //  (b) the system's Iris pipeline data is NOT the data of the currently bound pipeline
            //      (the binding is dangling: a shader reload destroyed/recreated the pipeline after
            //      the system was created, so its programs/targets are freed and their GL ids are
            //      recyclable -- the "pale LOD shadow that follows the camera" report).
            // Both are healed by the deferred resume, which rebuilds with the slot prepared for
            // the main level. Identity, not "some system owns the data": after a reload the OLD
            // data still owns its old pipeline, so ownership is exactly what stays true while the
            // binding is dead.
            boolean unlit = IrisSlotBridge.packEnabled()
                && IrisSlotBridge.voxyDataApplicable()
                && VoxyBridge.mainSystemUnlit();
            boolean stale = VoxyBridge.mainSystemStale();
            if (VoxyBridge.mainSystemExists() && (unlit || stale)) {
                com.warwa.seamlessportals.client.PortalWorldManager.requestVoxyResume();
            }
        }
        catch (Throwable ignored) {
            // never propagate from the render path
        }
    }

    /**
     * Tear down any LIVE Voxy render system on {@code renderer} right before a portal dest pass,
     * returning {@code true} when a system was actually suspended (callers use that for a one-shot
     * log; an already-clean renderer stays silent). The world identifier is KEPT so a later
     * {@link #ensureMainRenderSystem} can rebind cheaply.
     *
     * <p>This is the deterministic backstop for the secondary-LOD leak: Voxy resolves its render
     * system through {@code Minecraft.levelRenderer}, which the portal shell swaps to the DEST
     * renderer for the pass. A secondary that still owns a system (any life-cycle path that slipped
     * past {@link #setWorld}, including Voxy's own same-identifier early-return in
     * {@code voxy$setWorld}) would draw its LOD into the portal pass — full-screen, unshaded and
     * ignoring the stencil. Secondaries must own no Voxy world, so suspending at the only moment
     * such a system is observable is always correct. Same-dim passes render through the MAIN
     * renderer; callers must skip this guard there.
     */
    public static boolean suspendForDestPass(LevelRenderer renderer) {
        if (!AVAILABLE || renderer == null) {
            return false;
        }
        try {
            return VoxyBridge.suspend(renderer);
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * The only class that names Voxy types. Initialised exclusively from {@link #setWorld}'s guarded
     * branch, so it is never linked when Voxy is absent.
     */
    private static final class VoxyBridge {
        static void setWorld(LevelRenderer renderer, Level level) {
            ((me.cortex.voxy.client.core.IVoxyRenderSystemHolder) renderer).voxy$setWorld(level);
        }

        static boolean setEnabled(boolean enabled) {
            me.cortex.voxy.client.config.VoxyConfig config =
                me.cortex.voxy.client.config.VoxyConfig.CONFIG;
            boolean previous = config.enabled;
            config.enabled = enabled;
            return previous;
        }


        static void ensure(LevelRenderer renderer, Level level) {
            me.cortex.voxy.client.core.IVoxyRenderSystemHolder holder =
                (me.cortex.voxy.client.core.IVoxyRenderSystemHolder) renderer;
            holder.voxy$setWorld(level);
            // ROUND 6 ORDER MATTERS: point the Iris slot at the MAIN level BEFORE inspecting
            // boundness. After a portal frame the nested dest render leaves the global slot on the
            // DEST dimension's pipeline — a "healthy-looking" bound state that belongs to the wrong
            // dimension — and that stale slot made this method's staleness check always pass, so the
            // corrupted main system was never rebuilt (the observed permanent "LOD not loading").
            try {
                IrisSlotBridge.prepareFor(level);
            }
            catch (Throwable ignored) {
                // Iris absent or its API moved — Voxy then falls back to its Normal pipeline.
            }
            if (holder.voxy$getRenderSystem() != null) {
                // DEGRADED-SYSTEM CHECK: Voxy's RenderPipelineFactory silently falls back to its
                // UNLIT NormalRenderPipeline when the Iris pipeline is momentarily unavailable
                // while the system is created (dimension crossing, a pipeline destroy/create
                // window, our own rebuild), and a system that survived an Iris reload keeps
                // drawing through the OLD pipeline's data -- whose programs/targets were destroyed
                // and whose GL ids can be recycled by the NEW pipeline (the pale LOD "shadow").
                // A live system is only acceptable when (with the integration available) it draws
                // through the Iris pipeline AND that system's data is identical to the currently
                // bound pipeline's data. Identity is required: after a reload the OLD data still
                // owns its OLD (dead) pipeline, so ownership checks stay true forever.
                me.cortex.voxy.client.core.VoxyRenderSystem system = holder.voxy$getRenderSystem();
                boolean unlit = IrisSlotBridge.packEnabled()
                    && IrisSlotBridge.voxyDataApplicable()
                    && !system.voxy$isIrisPipeline();
                Object sysData = system.voxy$getIrisPipelineData();
                boolean stale = sysData != null && !IrisSlotBridge.isSystemDataCurrent(sysData);
                if (!unlit && !stale) {
                    return;
                }
                // REVERTED 2026-12-12 02:5x: the in-place rebind is disabled. It made portal
                // destination LOD disappear (the user's "看门 lod 就没了"): a system rebound to the
                // other pipeline's targets stopped producing the dest view correctly. Role-switch
                // rebuilds are slower but correct; correctness wins.
                holder.voxy$shutdownRenderer();
                com.warwa.seamlessportals.SeamlessPortalsConstants.LOGGER.info(
                    "[SEAMLESS-VOXY] rebuilt main Voxy system for {} ({}) |{}",
                    level.dimension().identifier(),
                    unlit ? "unlit Normal pipeline" : "stale binding",
                    IrisSlotBridge.describe());
            }
            if (holder.voxy$getRenderSystem() == null) {
                // Safety gate: Voxy's Iris pipeline binds the CURRENTLY BOUND Iris pipeline's
                // data and THROWS "Pipeline data already bound" when that data is still owned by
                // another live Voxy system — and Voxy's catch-all answers that throw by disabling
                // the player's shaders. If the slot's data is still owned (a secondary slipped
                // through), skip the create: no LOD pop-in is far better than losing shaders.
                if (IrisSlotBridge.canBindVoxy()) {
                    holder.voxy$createRenderer();
                }
            }
        }

        static boolean mainSystemExists() {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            return mc.levelRenderer != null
                && ((me.cortex.voxy.client.core.IVoxyRenderSystemHolder) mc.levelRenderer)
                    .voxy$getRenderSystem() != null;
        }

        /** True when the MAIN system exists and draws through Voxy's unlit Normal pipeline. */
        static boolean mainSystemUnlit() {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc.levelRenderer == null) {
                return false;
            }
            me.cortex.voxy.client.core.VoxyRenderSystem system =
                ((me.cortex.voxy.client.core.IVoxyRenderSystemHolder) mc.levelRenderer)
                    .voxy$getRenderSystem();
            return system != null && !system.voxy$isIrisPipeline();
        }

        /**
         * True when the MAIN system draws through Iris data that is NOT the currently bound
         * pipeline's data (dangling binding after a shader reload/rebuild).
         */
        static boolean mainSystemStale() {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc.levelRenderer == null) {
                return false;
            }
            me.cortex.voxy.client.core.VoxyRenderSystem system =
                ((me.cortex.voxy.client.core.IVoxyRenderSystemHolder) mc.levelRenderer)
                    .voxy$getRenderSystem();
            if (system == null || !system.voxy$isIrisPipeline()) {
                return false;
            }
            Object data = system.voxy$getIrisPipelineData();
            return data != null && !IrisSlotBridge.isSystemDataCurrent(data);
        }

        /** Create/keep a DEST renderer's system with the Iris slot prepared for its own level. */
        static void ensureDest(LevelRenderer renderer, Level level) {
            me.cortex.voxy.client.core.IVoxyRenderSystemHolder holder =
                (me.cortex.voxy.client.core.IVoxyRenderSystemHolder) renderer;
            holder.voxy$setWorld(level);
            // 2026-12-12: preparing the dest slot leaves the global Iris slot on the portal-dest
            // pipeline (required for the Voxy create below to bind the dest data). Restore the MAIN
            // slot before returning (finally) so no later tick / reconcile read observes the portal
            // pipeline and judges the main Voxy system stale (rebuild churn).
            try {
                try {
                // Shared-pipeline destinations (skybox remap, e.g. Twilight Forest -> overworld)
                // get their OWN pipeline instance so this dest system binds its own targets; the
                // main view's targets stay untouched (the twilight<->overworld-only ghost).
                if (IrisSlotBridge.sharesMainPipeline(level)) {
                    IrisSlotBridge.prepareForPortalDest(level);
                }
                else {
                    IrisSlotBridge.prepareFor(level);
                }
            }
            catch (Throwable t) {
                // Iris absent / API moved — no dest LOD then (the Normal pipeline would collide
                // with the aperture stamp's assumptions anyway).
            }
            if (holder.voxy$getRenderSystem() != null) {
                Object sysData = holder.voxy$getRenderSystem().voxy$getIrisPipelineData();
                if (sysData != null && IrisSlotBridge.isSystemDataCurrent(sysData)) {
                    return;
                }
                // REVERTED 2026-12-12 02:5x: see ensureMain -- in-place rebind broke the dest LOD.
                holder.voxy$shutdownRenderer();
            }
            if (IrisSlotBridge.canShareVoxy()) {
                // SHARING (2026-12-11, replaces the exclusive-binding era): Voxy's pipeline data
                // ownership is refcounted, so the dest system draws through the SAME pipeline
                // data as the main view instead of hijacking it. That is required for every
                // destination dimension that shares a pipeline with the source under Iris'
                // dimension-type skybox mapping (e.g. Twilight Forest -> overworld pipeline) --
                // otherwise the main system owns the data and dest LOD can never exist.
                holder.voxy$createRenderer();
            }
            }
            finally {
                try {
                    net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
                    if (mc.level != null) {
                        IrisSlotBridge.prepareFor(mc.level);
                    }
                }
                catch (Throwable ignored) {
                    // Iris absent / API moved: nothing to restore.
                }
            }
        }

        static boolean suspend(LevelRenderer renderer) {
            me.cortex.voxy.client.core.IVoxyRenderSystemHolder holder =
                (me.cortex.voxy.client.core.IVoxyRenderSystemHolder) renderer;
            if (holder.voxy$getRenderSystem() == null) {
                return false;
            }
            holder.voxy$shutdownRenderer();
            return true;
        }

        static String diag() {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            me.cortex.voxy.client.core.IVoxyRenderSystemHolder holder =
                (me.cortex.voxy.client.core.IVoxyRenderSystemHolder) mc.levelRenderer;
            me.cortex.voxy.client.core.VoxyRenderSystem sys = holder.voxy$getRenderSystem();
            StringBuilder sb = new StringBuilder();
            sb.append("level=").append(mc.level == null ? "null" : mc.level.dimension().identifier())
                .append(" mainSys=").append(sys != null)
                .append(" cfgEnabled=").append(me.cortex.voxy.client.config.VoxyConfig.CONFIG.enabled)
                .append(" cfgRender=").append(me.cortex.voxy.client.config.VoxyConfig.CONFIG.isRenderingEnabled())
                .append(" irisInstalled=").append(me.cortex.voxy.client.core.util.IrisUtil.IRIS_INSTALLED)
                .append(" shaderPack=").append(me.cortex.voxy.client.core.util.IrisUtil.irisShaderPackEnabled())
                .append(IrisSlotBridge.describe());
            if (sys != null) {
                java.util.List<String> dbg = new java.util.ArrayList<>();
                try {
                    sys.addDebugInfo(dbg);
                }
                catch (Throwable t) {
                    dbg.add("dbgErr=" + t.getClass().getSimpleName());
                }
                int n = Math.min(dbg.size(), 24);
                for (int i = 0; i < n; i++) {
                    sb.append(" | ").append(dbg.get(i));
                }
            }
            return sb.toString();
        }
    }

    /**
     * The only class that names Iris types; kept separate (and only touched from
     * {@link VoxyBridge#ensure}) so a Voxy-without-Iris install never links them.
     */
    private static final class IrisSlotBridge {
        static void prepareFor(Level level) {
            if (!me.cortex.voxy.client.core.util.IrisUtil.IRIS_INSTALLED) {
                return;
            }
            // Push our dimensionPipelines setting (the option lives in this mod's config; Iris only
            // provides the LRU mechanism). Idempotent; first call happens once Iris is up.
            com.warwa.seamlessportals.config.SeamlessPortalsConfig.applyDimensionPipelineCapToIris();
            // MUST mirror Iris' own dimension selection: an exact dimension.properties entry wins,
            // otherwise the dimension-type skybox remaps the level to the END/OVERWORLD pipeline.
            // Using the raw level id here (the old bug) created a STRANDED second pipeline for
            // every modded overworld-skybox dimension (e.g. Twilight Forest): the frame loop keeps
            // binding the overworld pipeline while the Voxy system binds the stranded one, whose
            // targets are never composited -- the "pale LOD shadow" ghost.
            net.irisshaders.iris.Iris.getPipelineManager().preparePipeline(
                net.irisshaders.iris.Iris.getDimensionIdForLevel(level));
        }

        /**
         * True when Iris resolves the destination level onto the SAME pipeline id as the current
         * main level (dimension-type skybox remapping, e.g. Twilight Forest -> overworld pipeline).
         * Such pairs share one pipeline instance and its render targets today, which is exactly the
         * mechanism behind the destination content surfacing in the player's own view.
         */
        static boolean sharesMainPipeline(Level destLevel) {
            if (!me.cortex.voxy.client.core.util.IrisUtil.IRIS_INSTALLED) {
                return false;
            }
            try {
                Level main = net.minecraft.client.Minecraft.getInstance().level;
                if (main == null) {
                    return false;
                }
                return net.irisshaders.iris.Iris.getDimensionIdForLevel(destLevel)
                    .equals(net.irisshaders.iris.Iris.getDimensionIdForLevel(main));
            }
            catch (Throwable t) {
                return false;
            }
        }

        /**
         * Prepare the DEDICATED portal-destination pipeline for a shared-pipeline destination, so a
         * Voxy dest system created right after this binds its own targets instead of the main
         * view's. Sets the manager's routing flag only for the duration of the prepare.
         */
        static void prepareForPortalDest(Level level) {
            if (!me.cortex.voxy.client.core.util.IrisUtil.IRIS_INSTALLED) {
                return;
            }
            com.warwa.seamlessportals.config.SeamlessPortalsConfig.applyDimensionPipelineCapToIris();
            net.irisshaders.iris.pipeline.PipelineManager pm =
                net.irisshaders.iris.Iris.getPipelineManager();
            net.irisshaders.iris.shaderpack.materialmap.NamespacedId dim =
                net.irisshaders.iris.Iris.getDimensionIdForLevel(level);
            pm.setPortalDestination(dim);
            try {
                pm.preparePipeline(dim);
            }
            finally {
                pm.setPortalDestination(null);
            }
        }

        /**
         * Render-system creation is always allowed now: Voxy's pipeline-data ownership is
         * refcounted, so concurrent systems (main + portal dest views) share the same pack data
         * instead of colliding. A missing Voxy integration still falls back to the Normal
         * pipeline, as before.
         */
        static boolean canBindVoxy() {
            return true;
        }

        /**
         * Gate for DEST systems: require actual Voxy pipeline data on the current pipeline.
         * Without it Voxy would fall back to the unlit Normal pipeline, whose full-screen draw
         * cannot be confined to the portal aperture.
         */
        static boolean canShareVoxy() {
            return me.cortex.voxy.client.core.util.IrisUtil.IRIS_INSTALLED && currentVoxyData() != null;
        }

        /** True when Iris has a shaderpack enabled, i.e. Voxy must draw through the Iris pipeline. */
        static boolean packEnabled() {
            try {
                return me.cortex.voxy.client.core.util.IrisUtil.irisShaderPackEnabled();
            }
            catch (Throwable t) {
                return false;
            }
        }

        /** True when the bound Iris pipeline carries Voxy pipeline data (shaderpack integration). */
        static boolean voxyDataApplicable() {
            if (!me.cortex.voxy.client.core.util.IrisUtil.IRIS_INSTALLED) {
                return false;
            }
            Object pipeline = net.irisshaders.iris.Iris.getPipelineManager().getPipelineNullable();
            return pipeline instanceof me.cortex.voxy.client.iris.IGetIrisVoxyPipelineData holder
                && holder.voxy$getPipelineData() != null;
        }

        /** The Voxy data carried by the currently bound Iris pipeline, or {@code null}. */
        static Object currentVoxyData() {
            Object pipeline = net.irisshaders.iris.Iris.getPipelineManager().getPipelineNullable();
            if (pipeline instanceof me.cortex.voxy.client.iris.IGetIrisVoxyPipelineData holder) {
                return holder.voxy$getPipelineData();
            }
            return null;
        }

        /**
         * True when {@code systemData} is EXACTLY the currently bound Iris pipeline's Voxy data.
         * Identity is the only correct health criterion: after Iris destroys/recreates a pipeline
         * the old data still owns its old (dead) pipeline object, so any ownership-based check
         * ("thePipeline != null") reports a dangling binding as healthy forever.
         */
        static boolean isSystemDataCurrent(Object systemData) {
            return currentVoxyData() == systemData;
        }

        static String describe() {
            if (!me.cortex.voxy.client.core.util.IrisUtil.IRIS_INSTALLED) {
                return " iris=none";
            }
            try {
                Object pipeline = net.irisshaders.iris.Iris.getPipelineManager().getPipelineNullable();
                net.irisshaders.iris.shaderpack.materialmap.NamespacedId dim =
                    net.irisshaders.iris.Iris.getPipelineManager().getCurrentPipelineDimension();
                String dimStr = dim == null ? "null" : dim.getNamespace() + ":" + dim.getName();
                Object data = currentVoxyData();
                String state = "none";
                if (data instanceof me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData d) {
                    state = "owners=" + d.voxy$ownerCount();
                }
                return " slot=" + dimStr
                    + " pipeline=" + (pipeline == null ? "null" : pipeline.getClass().getSimpleName())
                    + " voxyData=" + state;
            }
            catch (Throwable t) {
                return " irisErr=" + t.getClass().getSimpleName();
            }
        }
    }
}

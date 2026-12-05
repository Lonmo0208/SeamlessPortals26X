package com.warwa.seamlessportals.mixin.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SkyRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * THE CURTAIN FIX.
 *
 * <p>Vanilla {@link SkyRenderer} CAPTURES the {@code RenderTarget} it is
 * constructed with — {@code LevelRenderer.addSkyPass} does
 * {@code new SkyRenderer(.., this.gameRenderer.mainRenderTarget())} — and from
 * then on renders the sky disc / sun / moon / stars straight into THAT captured
 * target ({@code renderSkyDisc}: {@code this.renderTarget.getColorTextureView()}).
 *
 * <p>This mod reuses one {@link net.minecraft.client.renderer.LevelRenderer}
 * instance for BOTH the portal-view destination render (where
 * {@code mc.gameRenderer.mainRenderTarget} is temporarily swapped to the mod's
 * {@code secondaryFbo}) AND the normal main-world render (the real window
 * target). So a {@code SkyRenderer} first created during a destination render
 * captures the SECONDARY FBO; when that same renderer later drives the MAIN
 * overworld render, its sky pass writes the overworld sky disc INTO the secondary
 * FBO, corrupting the destination (nether) FBO's above-horizon region with
 * overworld sky.
 *
 * <p>Fix: every color/depth texture read in {@code render} is taken from the
 * CURRENT {@code mc.gameRenderer.mainRenderTarget()} instead of the stale
 * captured one. During a dest render that is the secondary FBO (correct — the
 * dest sky belongs in the FBO); during the main render it is the real window
 * target (correct — fixes the leak). Vanilla single-target rendering is
 * unaffected (current == captured).
 *
 * <p>26.3 hook point: the captured-target hazard is unchanged — SkyRenderer still
 * stores the RenderTarget it was constructed with — but WHERE it is read moved.
 * 26.2's part methods each opened their own pass on {@code this.renderTarget};
 * 26.3 opens ONE "Sky" pass in {@code render(GpuBufferSlice, SkyRenderState)}
 * from {@code this.renderTarget.getColorTextureView()} /
 * {@code getDepthTextureView()}. The redirect therefore targets those two
 * INVOKEs, not the {@code renderTarget} GETFIELD.
 *
 * <p>Why not redirect the GETFIELD (as earlier builds did): a dynamic-resolution
 * mod (hydrogen 1.2.0's {@code SkyRendererTargetMixin}) also redirects that
 * GETFIELD, and two {@code @Redirect}s on one instruction do not coexist — Mixin
 * keeps the first and skips the other, and the skipped required redirect aborts
 * the launch ({@code InjectionError: hydrogen$scaledTarget}). Redirecting the
 * texture reads leaves the field instruction to the other mod; its handler runs
 * first and this handler receives the target it returned. When that target is
 * still our captured field (no substitution, e.g. DRS off) the current render
 * target is substituted exactly as before; when another mod substituted its own
 * target, that target is kept untouched.
 */
@Mixin(SkyRenderer.class)
public abstract class SkyRendererTargetMixin {

    @Shadow @Final private RenderTarget renderTarget;

    @Redirect(
        method = "render(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lnet/minecraft/client/renderer/state/level/SkyRenderState;)V",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;getColorTextureView()Lcom/mojang/renderpearl/api/textures/GpuTextureView;"
        )
    )
    private GpuTextureView seamlessportals$useCurrentMainTargetColor(RenderTarget target) {
        return seamlessportals$resolveTarget(target).getColorTextureView();
    }

    @Redirect(
        method = "render(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lnet/minecraft/client/renderer/state/level/SkyRenderState;)V",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/pipeline/RenderTarget;getDepthTextureView()Lcom/mojang/renderpearl/api/textures/GpuTextureView;"
        )
    )
    private GpuTextureView seamlessportals$useCurrentMainTargetDepth(RenderTarget target) {
        return seamlessportals$resolveTarget(target).getDepthTextureView();
    }

    /**
     * Resolves the target a sky texture read should use and runs the per-frame probe
     * accounting (count + up to 2 distinct target identities, sampled + reset by
     * TeleportFlashProbe.onFrameEnd). Called twice per sky render (color + depth), the
     * same cadence the earlier GETFIELD redirect had. Plain int writes, no allocation,
     * no logging — safe on every sky draw.
     */
    @Unique
    private RenderTarget seamlessportals$resolveTarget(RenderTarget target) {
        Minecraft mc = Minecraft.getInstance();
        RenderTarget current = mc.gameRenderer != null ? mc.gameRenderer.mainRenderTarget() : null;
        // target == this.renderTarget means the field read was not substituted by another mod, so
        // this is the stale capture; use the target in effect for this pass. Any other identity was
        // deliberately produced by another mod's redirect (hydrogen's DRS target) — keep it.
        RenderTarget resolved = (target == this.renderTarget && current != null) ? current : target;
        // Kit-verify fold (wf_a144117b-011): MAIN vs PORTAL-pass draws counted separately — under
        // flag-ON stencil-direct BOTH resolve the same main target, so target hashes cannot
        // disambiguate and a portal sky draw would mask a main-sky-skip frame in a combined count.
        if (qouteall.imm_ptl.core.render.context_management.WorldRenderInfo.isRendering()) {
            qouteall.imm_ptl.core.render.TeleportFlashProbe.portalSkyDrawsThisFrame++;
        }
        else {
            qouteall.imm_ptl.core.render.TeleportFlashProbe.skyDrawsThisFrame++;
        }
        int hash = System.identityHashCode(resolved);
        if (qouteall.imm_ptl.core.render.TeleportFlashProbe.skyTargetHashA == 0
            || qouteall.imm_ptl.core.render.TeleportFlashProbe.skyTargetHashA == hash) {
            qouteall.imm_ptl.core.render.TeleportFlashProbe.skyTargetHashA = hash;
        }
        else {
            qouteall.imm_ptl.core.render.TeleportFlashProbe.skyTargetHashB = hash;
        }
        return resolved;
    }
}

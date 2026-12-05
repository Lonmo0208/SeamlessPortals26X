package qouteall.imm_ptl.core.mixin.common.chunk_sync;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.PlayerMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import qouteall.imm_ptl.core.chunk_loading.ImmPtlChunkTracking;
import qouteall.imm_ptl.core.chunk_loading.PlayerChunkLoading;
import qouteall.imm_ptl.core.ducks.IEChunkMap;

@Mixin(value = ChunkMap.class, priority = 999)
public abstract class MixinChunkMap_C implements IEChunkMap {
    
    @Shadow
    @Final
    private ServerLevel level;
    
    @Shadow
    protected abstract ChunkHolder getVisibleChunkIfPresent(long long_1);
    
    @Shadow
    @Final
    private ThreadedLevelLightEngine lightEngine;
    
    @Shadow
    @Final
    private PlayerMap playerMap;
    
    @Shadow
    abstract int getPlayerViewDistance(ServerPlayer serverPlayer);
    
    @Override
    public int ip_getPlayerViewDistance(ServerPlayer player) {
        return getPlayerViewDistance(player);
    }
    
    @Override
    public ServerLevel ip_getWorld() {
        return level;
    }
    
    @Override
    public ThreadedLevelLightEngine ip_getLightingProvider() {
        return lightEngine;
    }
    
    @Override
    public ChunkHolder ip_getChunkHolder(long chunkPosLong) {
        return getVisibleChunkIfPresent(chunkPosLong);
    }
    
    /**
     * packets will be sent on {@link PlayerChunkLoading}
     */
    @Inject(
        method = "applyChunkTrackingView",
        at = @At("HEAD"),
        cancellable = true
    )
    private void onUpdateChunkTracking(
        ServerPlayer serverPlayer, ChunkTrackingView chunkTrackingView, CallbackInfo ci
    ) {
        ci.cancel();
    }
    
    /**
     * @author qouteall
     * @reason
     * <p>
     * api-map chunk-loading #6 (CHANGED): 26.2 onChunkReadyToSend gained the arg
     * (ChunkHolder chunkHolder, LevelChunk chunk) and a tail beyond the vanilla-sender player
     * loop IP suppresses: this.level.getChunkSource().onChunkReadyToSend(chunkHolder) registers
     * the holder for block-update broadcasts, and debugSynchronizers().registerChunk(chunk) is a
     * debug hook. A blind whole-method no-op would suppress the broadcast-set registration, so
     * block updates accumulated while a chunk loads would never flush. Only the vanilla
     * player-loop marking (IP's original intent) is cancelled; the broadcast + debug tail is
     * replayed.
     *
     * <p>
     * The player loop itself is kept as a shape, with an empty body: other mods (e.g. security
     * cameras) {@code @Inject} at the {@code ServerPlayer#getChunkTrackingView} call inside it,
     * and an {@code @Overwrite} that erases the instruction makes their required injections fail
     * hard ("cannot inject into onChunkReadyToSend ... merged by MixinChunkMap_C"). The loop still
     * evaluates the same instruction for every player, so those injections apply and run, while
     * IP keeps owning the actual chunk sending (PlayerChunkLoading); the vanilla
     * {@code markChunkPendingToSend} call is deliberately not made, exactly as before.
     *
     * <p>
     * The class priority is 999 (<em>below</em> Mixin's default 1000) on purpose. Mixin refuses to
     * prepare an injection into a method "merged by" another mixin whose priority is not strictly
     * lower than the injector's own
     * ({@code InjectionPoint.checkPriority(mergedPriority, injectorPriority)} = {@code merged < injector}).
     * At the original 1100 every default-priority mod injector on this method was rejected before
     * its anchor was even searched — that is the "securitycraft ... cannot inject into
     * onChunkReadyToSend ... with priority 1100" crash. 999 keeps the overwrite authoritative
     * (it still replaces the vanilla body) while allowing default-priority injectors through.
     */
    @Overwrite
    private void onChunkReadyToSend(ChunkHolder chunkHolder, LevelChunk chunk) {
        ChunkPos chunkPos = chunk.getPos();
        
        for (ServerPlayer player : this.playerMap.getAllPlayers()) {
            if (player.getChunkTrackingView().contains(chunkPos)) {
                // Intentionally empty: packet sending is owned by ImmPtlChunkTracking /
                // PlayerChunkLoading. The call above is the injection anchor other mods use.
            }
        }
        
        ImmPtlChunkTracking.onChunkProvidedDeferred(chunk);
        
        this.level.getChunkSource().onChunkReadyToSend(chunkHolder);
        this.level.debugSynchronizers().registerChunk(chunk);
    }
}

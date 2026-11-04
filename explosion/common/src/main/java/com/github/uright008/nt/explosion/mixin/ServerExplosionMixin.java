package com.github.uright008.nt.explosion.mixin;

import com.github.uright008.nt.explosion.ExplosionBlockStage;
import com.github.uright008.nt.explosion.ExplosionChunkGridCache;
import com.github.uright008.nt.explosion.ExplosionContext;
import com.github.uright008.nt.explosion.ExplosionEntityStage;
import com.github.uright008.nt.explosion.ExplosionRayParams;
import com.github.uright008.nt.explosion.ExplosionVisibilitySnapshot;
import com.github.uright008.nt.explosion.ExplosionConfig;
import com.github.uright008.nt.explosion.ExplosionEligibility;
import com.github.uright008.nt.explosion.WorldReadViewImpl;
import com.github.uright008.nt.core.ChunkGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Map;

/** Injection-only shell. All pipeline logic lives in
 *  {@link com.github.uright008.nt.explosion.ExplosionBlockStage} /
 *  {@link com.github.uright008.nt.explosion.ExplosionEntityStage} /
 *  {@link com.github.uright008.nt.explosion.ExplosionChunkGridCache}; this class only
 *  translates shadow fields into an {@link ExplosionContext}, short-circuits
 *  damage-only blasts, and hands the return values back. */
@Mixin(ServerExplosion.class)
public abstract class ServerExplosionMixin {

    @Shadow private ServerLevel level;
    @Shadow private Vec3 center;
    @Shadow private float radius;
    @Shadow @Nullable private Entity source;
    @Shadow private DamageSource damageSource;
    @Shadow private ExplosionDamageCalculator damageCalculator;
    @Shadow private Map<Player, Vec3> hitPlayers;
    @Shadow private native boolean interactsWithBlocks();
    @Shadow private boolean fire;

    /** Built lazily and shared by the two injection points within one blast;
     *  the grid itself is reused across blasts via ExplosionChunkGridCache. */
    @Unique private ChunkGrid cachedChunkGrid;

    /** The flat view built by the block stage, consumed by the entity stage
     *  within the same blast. Explicitly threaded through rather than hidden
     *  in the stages so the run-before ordering is visible at the call site. */
    @Unique private WorldReadViewImpl blastWorldView;

    /** Block-stage worker phase submitted by {@code calculateExplodedPositions}
     *  and joined at {@code hurtEntities}, after the entity capture has hidden
     *  its dispatch/wake-up latency. Non-null only between the two calls for a
     *  blast whose block stage ran. */
    @Unique private ExplosionBlockStage.Pending pendingBlockStage;

    // ──────────────────────────────────────────────
    //  Inject: intercept calculatedExplodedPositions
    @Inject(method = "calculateExplodedPositions", at = @At("HEAD"), cancellable = true)
    private void onCalculateExplodedPositions(CallbackInfoReturnable<List<BlockPos>> cir) {
        if (!ExplosionConfig.isEnabled()) return;
        if (!resolveTier().allowsWorkers()) return;
        ExplosionContext ctx = context();
        if (ctx.blockStageIsSkipped()) {
            // KEEP block interaction with fire off: vanilla's explode() still
            // runs the 1352-ray trace + flat view, but neither the block
            // drops nor the fire pass consume the result. The shortest
            // vanilla-identical path is to align the world RNG (one LCG step
            // per consumeCount — exactly the state advance of 1352
            // nextFloat) and let hurtEntities run vanilla-exact afterwards.
            // Entity damage is unaffected; the empty list only zeroes the
            // client blockCount, which weights explosion particles.
            this.level.getRandom().consumeCount(ExplosionRayParams.RAY_PARAMS.size());
            cir.setReturnValue(java.util.Collections.emptyList());
            return;
        }
        // Vanilla queues chunk promotions and they land after hurtEntities, so a blast never
        // sees entities in chunks it just loaded. Freeze "which chunks are loaded" BEFORE this
        // blast touches the world, so the capture can skip entities vanilla could not see yet.
        ExplosionVisibilitySnapshot.begin(this.level, ctx.center(), ctx.radius());
        // Submit the ray phase and return its lazy block list. The join is deferred
        // to hurtEntities so the entity capture can run while the workers
        // trace rays; blocks() joins on first access for any earlier consumer.
        ExplosionBlockStage.Pending pending = ExplosionBlockStage.begin(ctx, ensureChunksLoaded());
        this.pendingBlockStage = pending;
        this.blastWorldView = pending.worldView();
        cir.setReturnValue(pending.blocks());
    }

    // ──────────────────────────────────────────────
    @Inject(method = "hurtEntities", at = @At("HEAD"), cancellable = true)
    private void onHurtEntities(CallbackInfo ci) {
        ExplosionBlockStage.Pending blockStage = this.pendingBlockStage;
        if (blockStage == null) return;  // module off / skipped / non-worker tier: vanilla path
        this.pendingBlockStage = null;
        if (!ExplosionConfig.isEnabled() || !resolveTier().allowsWorkers()) {
            // Configuration changed between the two calls; the worker phase is
            // already in flight, so drain it and leave hurtEntities to vanilla.
            blockStage.join();
            ExplosionVisibilitySnapshot.end();
            return;
        }
        ExplosionContext ctx = context();
        ProfilerFiller profiler = Profiler.get();
        profiler.push("explosion_entities_worker");
        try {
            // Capture first: it only reads entities and never depends on the ray
            // phase's result, so the block-stage join below usually finds the
            // workers already done. Then compute damage and apply.
            ExplosionEntityStage.Pending captured =
                    ExplosionEntityStage.capture(ctx, this.blastWorldView);
            blockStage.join();
            if (captured != null
                    && ExplosionEntityStage.finish(captured, this.blastWorldView, ctx)) {
                ci.cancel();
            }
        } finally {
            ExplosionVisibilitySnapshot.end();
            profiler.pop();
        }
    }

    // ──────────────────────────────────────────────
    //  Thin helpers
    // ──────────────────────────────────────────────
    @Unique
    private ExplosionEligibility.Tier resolveTier() {
        return ExplosionEligibility.resolveTier(this.damageCalculator,
                this.source instanceof LivingEntity);
    }

    @Unique
    private ExplosionContext context() {
        return new ExplosionContext(this.level, this.center, this.radius, this.source,
                this.damageSource, this.damageCalculator, this.hitPlayers,
                this.fire, this.interactsWithBlocks(), (ServerExplosion) (Object) this);
    }

    @Unique
    private ChunkGrid ensureChunksLoaded() {
        if (this.cachedChunkGrid == null) {
            this.cachedChunkGrid = ExplosionChunkGridCache.forExplosion(context());
        }
        return this.cachedChunkGrid;
    }
}

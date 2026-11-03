package com.github.uright008.nt.explosion;

import com.github.uright008.nt.core.NtThreadPool;
import com.github.uright008.nt.core.NtWorker;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.EntityBasedExplosionDamageCalculator;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/** Main-thread entity damage pipeline: capture snapshots with a vanilla-ordered
 *  spatial query, compute damage on the worker pool (serial retrace on
 *  failure), apply on the main thread. Pure computation over an
 *  {@link ExplosionContext} plus the flat view built by
 *  {@link ExplosionBlockStage}. */
public final class ExplosionEntityStage {

    // Reusable capture lists. Every explosion fills and drains them within one
    // serial tick (capture → worker join → apply), so clearing and refilling
    // the same instances avoids allocating and repeatedly growing two
    // ArrayList per blast (~250k add + grow per profile under TNT chains).
    // Static (not per-ServerExplosion) so the reuse survives across blasts —
    // each explosion allocates a fresh ServerExplosion, so an instance field
    // would re-initialise the lists and negate the reuse. 8192 pre-sizes the
    // 3670-entity sustained chamber, so the units list never grows.
    private static final List<ExplosionEntityDamageComputer.EntityDamageSnapshot> CAPTURE_UNITS = new ArrayList<>(8192);
    // Captured victim references live in a plain array with an explicit count:
    // the 93k-TNT pile captures tens of thousands of victims per blast, and
    // ArrayList.add's modCount/bounds bookkeeping showed up as a top capture
    // self-time in JFR (attributed to the inlined ArrayList.add body). The array
    // is main-thread only, grows geometrically, and keeps strong refs until the
    // next capture (same contract as the old ArrayList).
    private static Entity[] CAPTURE_REFS = new Entity[8192];
    private static int CAPTURE_REF_COUNT;
    // Per-capture memo for exact PrimedTnt: entity tags cannot change within a
    // tick and every exact PrimedTnt victim shares the same type, so the
    // POWDER_SNOW_WALKABLE_MOBS lookup is done once per blast instead of once per
    // victim (it was 18% of capture self-time on the 93k-TNT pile).
    private static boolean PRIMED_TNT_POWDER_WALKABLE;
    private static boolean PRIMED_TNT_POWDER_KNOWN;

    // Per-blast captured-victim layout: every victim keeps its own refs entry and
    // its own ordered apply push, but compatible victims share one compute unit
    // (one snapshot, one worker task, one result). unitOfVictim[victimIndex] is
    // the compute-unit index; unitIsGroup[unitIndex] marks units whose apply is
    // push-only (see captureEntityDamageSnapshots / applyGroupedDamage).
    private static int[] VICTIM_UNITS = new int[8192];
    private static boolean[] UNIT_IS_GROUP = new boolean[8192];
    private static long ENTITY_LAST_UNITS;
    private static long ENTITY_LAST_GROUPED_VICTIMS;
    private static long ENTITY_LAST_VICTIMS;

    /** Tuning parameter sizes reported by {@code /nt explosion stats}. */
    static int exposureDedupCapacity() { return EXPOSURE_DEDUP_CAPACITY; }
    static int groupCapacity() { return GROUP_CAPACITY; }
    static long lastVictims() { return ENTITY_LAST_VICTIMS; }
    static long lastUnits() { return ENTITY_LAST_UNITS; }
    static long lastGroupedVictims() { return ENTITY_LAST_GROUPED_VICTIMS; }

    // Group table for the current blast: identical victims (same feet position,
    // eye height and sampled exposure) share one compute unit. Capacity 16; past
    // it a victim simply becomes an own unit, so a blast full of distinct victims
    // cannot degrade (no per-victim allocation happens either way).
    private static final int GROUP_CAPACITY = 16;
    private static final double[] GROUP_FEET_X = new double[GROUP_CAPACITY];
    private static final double[] GROUP_FEET_Y = new double[GROUP_CAPACITY];
    private static final double[] GROUP_FEET_Z = new double[GROUP_CAPACITY];
    private static final double[] GROUP_EYE_Y = new double[GROUP_CAPACITY];
    private static final float[] GROUP_EXPOSURE = new float[GROUP_CAPACITY];
    private static final int[] GROUP_UNIT = new int[GROUP_CAPACITY];
    // True for slots stored by groupStore (full key present). Slots created by
    // bindGroupSlot() carry only old delta + unit (their key lives in the TNT
    // sample table), so the generic key lookup must skip them.
    private static final boolean[] GROUP_HAS_KEY = new boolean[GROUP_CAPACITY];
    private static int groupSize;
    // Pre-explosion deltaMovement of each group. It is part of the group key
    // because the apply step now computes the post-push delta once per group and
    // shares it: vanilla Entity#push is exactly
    // setDeltaMovement(oldDelta.add(kb)) + needsSync. Two victims only share that
    // value when their old delta is identical, so it must be captured and keyed.
    private static final double[] GROUP_OLD_DELTA_X = new double[GROUP_CAPACITY];
    private static final double[] GROUP_OLD_DELTA_Y = new double[GROUP_CAPACITY];
    private static final double[] GROUP_OLD_DELTA_Z = new double[GROUP_CAPACITY];
    // Lazily computed shared post-push delta per group slot, per blast. Null means
    // vanilla push's finite filter rejected the impulse (nothing is written, and
    // needsSync is not set). Main-thread only; reset by the apply loop.
    private static final Vec3[] GROUP_SHARED_DELTA = new Vec3[GROUP_CAPACITY];
    private static final boolean[] GROUP_SHARED_READY = new boolean[GROUP_CAPACITY];
    // unit index -> group slot for grouped units (-1 otherwise); lets the apply
    // loop find the group's shared delta without a second lookup.
    private static int[] UNIT_GROUP_SLOT = new int[8192];

    // Exact-class PrimedTnt live sample table: one lookup caches both the sampled
    // live exposure and the group slot. For an exact PrimedTnt the collision
    // context is position-only (entity bottom + shift-down) and the bounding box
    // is a pure function of the feet position (fixed 0.98 dimensions, eyeY ==
    // feetY), so (feet xyz, old delta xyz) fully determines the vanilla exposure
    // and the grouped snapshot values. This replaces the generic dedup lookup plus
    // the group lookup for the dominant 93k-TNT-pile victim type. The generic
    // path (capacity EXPOSURE_DEDUP_CAPACITY, no unit) stays for non-TNT victims.
    private static final int TNT_SAMPLE_CAPACITY = GROUP_CAPACITY;
    private static final double[] TNT_SAMPLE_FEET_X = new double[TNT_SAMPLE_CAPACITY];
    private static final double[] TNT_SAMPLE_FEET_Y = new double[TNT_SAMPLE_CAPACITY];
    private static final double[] TNT_SAMPLE_FEET_Z = new double[TNT_SAMPLE_CAPACITY];
    private static final double[] TNT_SAMPLE_DELTA_X = new double[TNT_SAMPLE_CAPACITY];
    private static final double[] TNT_SAMPLE_DELTA_Y = new double[TNT_SAMPLE_CAPACITY];
    private static final double[] TNT_SAMPLE_DELTA_Z = new double[TNT_SAMPLE_CAPACITY];
    private static final float[] TNT_SAMPLE_EXPOSURE = new float[TNT_SAMPLE_CAPACITY];
    /** Group slot bound to the sample, or -1 when no groupable victim used it yet. */
    private static final int[] TNT_SAMPLE_GROUP_SLOT = new int[TNT_SAMPLE_CAPACITY];
    private static int tntSampleSize;

    // Per-blast exposure dedup scratch (cleared at every capture, primitive only).
    // For a non-living entity whose collision context reads nothing but its own
    // AABB, feet Y and shift-down flag, vanilla getSeenPercent is a pure function
    // of (AABB, feetY, isDescending, center, world). Repeated victims - the TNT
    // pile in one spot is the motivating case - then share one live sampling
    // instead of one per entity. See exposureContextIsPositionOnly.
    private static final int EXPOSURE_DEDUP_CAPACITY = 8;
    private static final double[] EXPOSURE_DEDUP_AABB = new double[EXPOSURE_DEDUP_CAPACITY * 6];
    private static final double[] EXPOSURE_DEDUP_FEET_Y = new double[EXPOSURE_DEDUP_CAPACITY];
    private static final boolean[] EXPOSURE_DEDUP_DESCENDING = new boolean[EXPOSURE_DEDUP_CAPACITY];
    private static final float[] EXPOSURE_DEDUP_VALUE = new float[EXPOSURE_DEDUP_CAPACITY];
    private static int exposureDedupSize;

    private static final Logger LOGGER = LoggerFactory.getLogger("native-threading:explosion:entity");
    // Explosions are serial on the main thread, so plain longs are sufficient
    // and avoid the 2.4% AtomicLong CAS seen in profiles. Only the server
    // thread writes; readers (if any) see eventually-consistent values.
    private static long WORKER_ENTITY_PATHS;
    private static long ENTITY_WORKER_BATCHES;
    private static long ENTITY_FALLBACKS;

    private ExplosionEntityStage() {}

    /**
     * Capture outcome for one blast. Main-thread only: capture and finish both run
     * on the server thread, and the captured snapshots point at the stage's
     * per-blast scratch arrays, so a pending capture must be finished (or
     * discarded) before the next blast starts.
     */
    public static final class Pending {

        private final List<ExplosionEntityDamageComputer.EntityDamageSnapshot> units;
        private final Entity[] refs;
        private final int refCount;
        private final int[] unitOfVictim;
        private final boolean[] unitIsGroup;
        private final int liveVictims;
        private final int dedupHits;
        private final long captureNanos;
        private final boolean handledEmpty;

        private Pending(List<ExplosionEntityDamageComputer.EntityDamageSnapshot> units,
                        Entity[] refs, int refCount, int[] unitOfVictim, boolean[] unitIsGroup,
                        int liveVictims, int dedupHits, long captureNanos, boolean handledEmpty) {
            this.units = units;
            this.refs = refs;
            this.refCount = refCount;
            this.unitOfVictim = unitOfVictim;
            this.unitIsGroup = unitIsGroup;
            this.liveVictims = liveVictims;
            this.dedupHits = dedupHits;
            this.captureNanos = captureNanos;
            this.handledEmpty = handledEmpty;
        }

        private static Pending handledEmpty(long captureNanos) {
            return new Pending(List.of(), EMPTY_ENTITY_REFS, 0, EMPTY_UNIT_MAP, EMPTY_GROUP_MAP,
                    0, 0, captureNanos, true);
        }
    }

    private static final Entity[] EMPTY_ENTITY_REFS = new Entity[0];
    private static final int[] EMPTY_UNIT_MAP = new int[0];
    private static final boolean[] EMPTY_GROUP_MAP = new boolean[0];

    /**
     * Main-thread capture of this blast's victims. Returns {@code null} when the
     * capture itself failed and vanilla {@code hurtEntities} must run; a non-null
     * pending either carries captured snapshots or marks the blast as handled with
     * nothing to damage. The capture does not depend on the block stage's worker
     * result, so it can run while that worker phase is still in flight.
     */
    public static Pending capture(ExplosionContext ctx, WorldReadViewImpl worldView) {
        if (ctx.radius() < 1.0E-5F) return Pending.handledEmpty(0L);
        // Diagnostics: a blast that never reaches the capture path (e.g. no
        // victims in range) must not report the previous blast's last values.
        ENTITY_LAST_VICTIMS = 0;
        ENTITY_LAST_UNITS = 0;
        ENTITY_LAST_GROUPED_VICTIMS = 0;

        float doubleRadius = ctx.radius() * 2.0F;
        int x0 = Mth.floor(ctx.center().x - doubleRadius - 1.0);
        int x1 = Mth.floor(ctx.center().x + doubleRadius + 1.0);
        int y0 = Mth.floor(ctx.center().y - doubleRadius - 1.0);
        int y1 = Mth.floor(ctx.center().y + doubleRadius + 1.0);
        int z0 = Mth.floor(ctx.center().z - doubleRadius - 1.0);
        int z1 = Mth.floor(ctx.center().z + doubleRadius + 1.0);

        final float dr = doubleRadius;
        final long captureStart = System.nanoTime();
        CapturedDamage captured;
        try {
            captured = captureEntityDamageSnapshots(ctx, worldView, x0, y0, z0, x1, y1, z1, dr);
        } catch (RuntimeException e) {
            // Capture is main-thread vanilla calls; a failure here has no
            // usable snapshots, so vanilla hurtEntities must run.
            ++ENTITY_FALLBACKS;
            ExplosionStats.recordEntitySerialFallback();
            LOGGER.error("Explosion entity capture failed; falling back to vanilla", e);
            return null;
        }
        final long captureNanos = System.nanoTime() - captureStart;
        if (captured.refCount() == 0) {
            ExplosionStats.recordEntityStage(captureNanos, 0L, 0L, 0, 0, 0, 0, 0L);
            return Pending.handledEmpty(captureNanos);
        }
        ENTITY_LAST_UNITS = captured.units().size();
        ENTITY_LAST_VICTIMS = captured.refCount();
        return new Pending(captured.units(), captured.refs(), captured.refCount(),
                captured.unitOfVictim(), captured.unitIsGroup(),
                captured.liveVictims(), captured.dedupHits(), captureNanos, false);
    }

    /**
     * Computes and applies the captured damage. Returns true when the parallel
     * path handled the blast (the caller then cancels vanilla
     * {@code hurtEntities}); a {@code null} capture is a vanilla fallback and is
     * not passed here.
     */
    public static boolean finish(Pending pending, WorldReadViewImpl worldView, ExplosionContext ctx) {
        if (pending.handledEmpty) return true;
        List<ExplosionEntityDamageComputer.EntityDamageSnapshot> units = pending.units;
        Entity[] refs = pending.refs;
        final int refCount = pending.refCount;
        int[] unitOfVictim = pending.unitOfVictim;
        boolean[] unitIsGroup = pending.unitIsGroup;
        final float doubleRadius = ctx.radius() * 2.0F;
        final double centerX = ctx.center().x;
        final double centerY = ctx.center().y;
        final double centerZ = ctx.center().z;
        List<ExplosionEntityDamageComputer.EntityDamageResult> results;
        final long workerStart = System.nanoTime();
        try {
            ++ENTITY_WORKER_BATCHES;
            results = NtWorker.mapBatched(NtThreadPool.getPool("Explosion"), units,
                    snapshot -> ExplosionEntityDamageComputer.computeEntityDamage(
                            snapshot, centerX, centerY, centerZ, doubleRadius, worldView),
                    NtWorker.autoBatchSize(units.size()), 5);
        } catch (RuntimeException e) {
            // Workers failed — the units captured on the main thread are still
            // valid, so compute them serially instead of re-running vanilla
            // hurtEntities (which would re-scan the entity sections).
            ++ENTITY_FALLBACKS;
            ExplosionStats.recordEntitySerialFallback();
            LOGGER.error("Explosion entity workers failed; computing damage serially", e);
            results = new ArrayList<>(units.size());
            for (int i = 0; i < units.size(); i++) {
                results.add(ExplosionEntityDamageComputer.computeEntityDamage(
                        units.get(i), centerX, centerY, centerZ, doubleRadius, worldView));
            }
        }
        final long workerNanos = System.nanoTime() - workerStart;
        final long applyStart = System.nanoTime();
        applyCaptureResults(results, refs, refCount, unitOfVictim, unitIsGroup, ctx);
        final long applyNanos = System.nanoTime() - applyStart;
        ExplosionStats.recordEntityStage(pending.captureNanos, workerNanos, applyNanos,
                refCount, pending.liveVictims, pending.dedupHits,
                units.size(), ENTITY_LAST_GROUPED_VICTIMS);

        logEntityPathCounters();
        return true;
    }

    /** Applies one blast's results in vanilla order: victims are visited in
     *  capture order and each still receives its own push; grouped victims only
     *  share the computed values, not the world writes. */
    private static void applyCaptureResults(
            List<ExplosionEntityDamageComputer.EntityDamageResult> results,
            Entity[] refs, int refCount, int[] unitOfVictim, boolean[] unitIsGroup,
            ExplosionContext ctx) {
        java.util.Arrays.fill(GROUP_SHARED_READY, 0, groupSize, false);
        long groupedVictims = 0;
        for (int i = 0; i < refCount; i++) {
            int unit = unitOfVictim[i];
            ExplosionEntityDamageComputer.EntityDamageResult r = results.get(unit);
            if (r == null) continue;
            Entity entity = refs[i];
            if (unitIsGroup[unit]) {
                applyGroupedDamage(r, entity, unit);
                groupedVictims++;
            } else {
                applyEntityDamage(r, entity, ctx);
            }
        }
        ENTITY_LAST_GROUPED_VICTIMS = groupedVictims;
    }

    /** Grouped victim apply: for an exact-class PrimedTnt victim the damage,
     *  bookkeep and onExplosionHit steps are all proven vanilla no-ops (final
     *  hurtServer -> false, non-projectile/non-player, Entity default empty
     *  onExplosionHit), so only the ordered push remains.
     *
     *  <p>The group key contains the pre-explosion deltaMovement, so every member
     *  of the group would compute the same vanilla {@code push} result
     *  ({@code oldDelta.add(kb)}). The new delta is built once per group and
     *  assigned to each member, preserving the per-victim write order and the
     *  finite filter: {@link #sharedPushDelta} returns null when vanilla push
     *  would write nothing, and {@code setDeltaMovement} applies vanilla's own
     *  finite guard for the value itself.</p> */
    private static void applyGroupedDamage(
            ExplosionEntityDamageComputer.EntityDamageResult result, Entity entity, int unit) {
        int slot = UNIT_GROUP_SLOT[unit];
        if (slot < 0) {
            // Defensive fallback: a grouped unit without a bound slot cannot share
            // the precomputed delta; the per-victim call is behaviourally identical.
            entity.push(result.kbX(), result.kbY(), result.kbZ());
            return;
        }
        if (!GROUP_SHARED_READY[slot]) {
            GROUP_SHARED_READY[slot] = true;
            GROUP_SHARED_DELTA[slot] = sharedPushDelta(
                    GROUP_OLD_DELTA_X[slot], GROUP_OLD_DELTA_Y[slot], GROUP_OLD_DELTA_Z[slot],
                    result.kbX(), result.kbY(), result.kbZ());
        }
        Vec3 sharedDelta = GROUP_SHARED_DELTA[slot];
        if (sharedDelta != null) {
            entity.setDeltaMovement(sharedDelta);
            entity.needsSync = true;
        }
    }

    /** Captured compute units plus the per-victim unit mapping and the
     *  capture-time entity references. Applying by reference (not by ID
     *  re-lookup) matches vanilla hurtEntities, which iterates its collected
     *  list and still damages an entity that an earlier hit in the same blast
     *  removed. */
    private record CapturedDamage(
            List<ExplosionEntityDamageComputer.EntityDamageSnapshot> units,
            Entity[] refs,
            int refCount,
            int[] unitOfVictim,
            boolean[] unitIsGroup,
            int liveVictims,
            int dedupHits) {}

    private static CapturedDamage captureEntityDamageSnapshots(
            ExplosionContext ctx, WorldReadViewImpl worldView,
            int x0, int y0, int z0, int x1, int y1, int z1, float doubleRadius) {
        AABB box = new AABB(x0, y0, z0, x1, y1, z1);
        double radiusSquare = (double) doubleRadius * doubleRadius;
        ServerExplosion self = ctx.self();
        final boolean isDefaultCalc = ctx.damageCalculator().getClass() == ExplosionDamageCalculator.class;
        // Tier A/B calculators only (the mixin gates the pipeline on
        // ExplosionEligibility). EntityBasedExplosionDamageCalculator
        // inherits every entity hook from the vanilla default implementation, so
        // both tiers have pure, side-effect-free entity damage hooks.
        final boolean pureEntityCalculator = isDefaultCalc
                || ctx.damageCalculator().getClass() == EntityBasedExplosionDamageCalculator.class;
        exposureDedupSize = 0;
        groupSize = 0;
        tntSampleSize = 0;
        // [0] = victims routed to the live vanilla exposure path,
        // [1] = exposure samples reused through the context-keyed dedup slot.
        final int[] captureStats = new int[2];

        // The flat view resolves collision shapes with the empty collision context,
        // which is vanilla-exact for every entity that cannot observe a
        // context-dependent shape. In 26.3 exactly three vanilla block categories
        // read the querying entity: scaffolding and powder snow (any entity), and
        // liquids (only a LivingEntity that can stand on the fluid — vanilla only
        // Strider). The fill classified those into flags, so the routing below is
        // per entity instead of per blast: a lava blast still sends TNT/items/
        // arrows/minecarts through the worker flat-view path (their liquid shape is
        // context-free by construction), while LivingEntity exposures stay on the
        // live vanilla path. Flags are computed inline during the fill (O(1) here)
        // instead of scanning the whole view per explosion (1.4% of tick at 348ms).
        final ExplosionFlatViewHelper.EntityContextFlags entityContextFlags = worldView.entityContextFlags();

        List<ExplosionEntityDamageComputer.EntityDamageSnapshot> units = CAPTURE_UNITS;
        units.clear();
        CAPTURE_REF_COUNT = 0;
        PRIMED_TNT_POWDER_KNOWN = false;
        final double centerX = ctx.center().x;
        final double centerY = ctx.center().y;
        final double centerZ = ctx.center().z;
        final boolean stateDependent = entityContextFlags.stateDependent();
        final boolean hasPowderSnow = entityContextFlags.hasPowderSnow();
        // Single pass over the entity sections: the predicate runs in place of
        // vanilla's NO_SPECTATORS selector, so the spatial query and the
        // snapshot capture share one traversal (vanilla's getEntities box →
        // spectator → hurtEntities ignoreExplosion → distance order is
        // preserved, all on the same entities). The predicate always returns
        // false, so no intermediate candidate list is materialised.
        ctx.level().getEntities(ctx.source(), box, entity -> {
            // Exact vanilla PrimedTnt inherits both vanilla filters unchanged:
            // Entity#isSpectator returns false and Entity#ignoreExplosion returns
            // false. Skipping the two virtual calls for that exact class is
            // vanilla-equivalent (subclasses keep the calls) and the 93k-TNT pile
            // runs this predicate for every entity of every blast.
            final boolean exactPrimedTnt = entity.getClass() == PrimedTnt.class;
            if (!exactPrimedTnt) {
                if (entity.isSpectator()) return false;
                if (entity.ignoreExplosion(self)) return false;
            }
            double feetX = entity.getX(), feetY = entity.getY(), feetZ = entity.getZ();
            // Inlined distanceToSqr with the hoisted center: one less virtual call
            // and record accessor per candidate, same arithmetic as vanilla.
            double dx = feetX - centerX;
            double dy = feetY - centerY;
            double dz = feetZ - centerZ;
            if (dx * dx + dy * dy + dz * dz > radiusSquare) return false;
            // Vanilla's chunk promotions land after hurtEntities, so a chunk this blast just
            // loaded is still HIDDEN for vanilla's capture. Skip entities that sat in such
            // chunks before the blast touched the world (ExplosionVisibilitySnapshot).
            // Ordered after the radius filter: this is our own pure filter, so the
            // result set is unchanged while far candidates skip the chunk lookup.
            if (ExplosionVisibilitySnapshot.hiddenAtCapture(entity)) return false;

            int refIndex = CAPTURE_REF_COUNT;
            if (refIndex == CAPTURE_REFS.length) {
                CAPTURE_REFS = java.util.Arrays.copyOf(CAPTURE_REFS, refIndex << 1);
            }
            CAPTURE_REFS[refIndex] = entity;
            CAPTURE_REF_COUNT = refIndex + 1;
            int victimIndex = refIndex;
            ensureVictimCapacity(CAPTURE_REF_COUNT);
            AABB bb = entity.getBoundingBox();
            final boolean isPrimedTnt = exactPrimedTnt || entity instanceof PrimedTnt;
            // PrimedTnt#hurtServer is final and returns false without side effects,
            // and the eligible calculators' entity hooks are inherited pure
            // implementations, so the whole damage path is a no-op for a primed-TNT
            // victim under the same source vanilla uses (the TNT itself, or null).
            // Skipping it is therefore vanilla-observable-equivalent; the knockback
            // remains live and observable.
            final boolean damageElided = isPrimedTnt && pureEntityCalculator
                    && (ctx.source() == null || ctx.source().getClass() == PrimedTnt.class);
            boolean shouldDamage;
            float knockbackMultiplier;
            float exposure = 0.0F;
            boolean exposurePreset = false;
            // Live-sample table slot for this victim: exact TNT table when
            // tntSample, generic exposure-dedup table otherwise; -1 = uncached.
            int liveSampleSlot = -1;
            boolean tntSample = false;
            double oldDeltaX = 0.0, oldDeltaY = 0.0, oldDeltaZ = 0.0;
            boolean liveExposure = stateDependent;
            if (!liveExposure) {
                // Short-circuit ordering matters: the powder-snow predicate (a type
                // tag / equipment read) must not run for entities the blast-wide
                // fallback already covers, nor in the common context-free case.
                liveExposure = entityContextFlags.requiresLiveExposure(
                        entity instanceof LivingEntity,
                        hasPowderSnow && powderSnowMayChangeShape(entity));
            }
            if (liveExposure) {
                captureStats[0]++;
                if (damageElided) {
                    shouldDamage = false;
                    knockbackMultiplier = 1.0F;
                } else {
                    shouldDamage = isDefaultCalc
                            ? true : ctx.damageCalculator().shouldDamageEntity(self, entity);
                    knockbackMultiplier = isDefaultCalc
                            ? 1.0F : ctx.damageCalculator().getKnockbackMultiplier(entity);
                }
                // Vanilla hurtEntities samples exposure only when it can affect
                // damage or knockback; with both inert the value is never read.
                // The flat-view worker path applies the same condition.
                if (shouldDamage || knockbackMultiplier != 0.0F) {
                    final boolean positionOnly = exactPrimedTnt
                            ? exactPrimedTntPositionOnly(entity, hasPowderSnow)
                            : exposureContextIsPositionOnly(entity, hasPowderSnow);
                    if (exactPrimedTnt && positionOnly) {
                        // Single-lookup fast path for the dominant dense-TNT victim:
                        // the live exposure and the group slot are cached together,
                        // keyed by (feet xyz, old delta xyz) - see TNT_SAMPLE_*.
                        Vec3 oldDelta = entity.getDeltaMovement();
                        oldDeltaX = oldDelta.x;
                        oldDeltaY = oldDelta.y;
                        oldDeltaZ = oldDelta.z;
                        liveSampleSlot = tntSampleLookup(feetX, feetY, feetZ,
                                oldDeltaX, oldDeltaY, oldDeltaZ);
                        if (liveSampleSlot >= 0) {
                            captureStats[1]++;
                            exposure = TNT_SAMPLE_EXPOSURE[liveSampleSlot];
                        } else {
                            exposure = computeContextAwareExposure(entity, centerX, centerY, centerZ);
                            liveSampleSlot = tntSampleStore(feetX, feetY, feetZ,
                                    oldDeltaX, oldDeltaY, oldDeltaZ, exposure);
                        }
                        tntSample = true;
                    } else if (positionOnly) {
                        boolean descending = entity.isDescending();
                        liveSampleSlot = exposureDedupLookup(bb, feetY, descending);
                        if (liveSampleSlot >= 0) {
                            captureStats[1]++;
                            exposure = EXPOSURE_DEDUP_VALUE[liveSampleSlot];
                        } else {
                            exposure = computeContextAwareExposure(entity, centerX, centerY, centerZ);
                            exposureDedupStore(bb, feetY, descending, exposure);
                        }
                    } else {
                        exposure = computeContextAwareExposure(entity, centerX, centerY, centerZ);
                    }
                    exposurePreset = true;
                }
            } else if (isDefaultCalc) {
                shouldDamage = true;
                knockbackMultiplier = 1.0F;
            } else if (damageElided) {
                shouldDamage = false;
                knockbackMultiplier = 1.0F;
            } else {
                shouldDamage = ctx.damageCalculator().shouldDamageEntity(self, entity);
                knockbackMultiplier = ctx.damageCalculator().getKnockbackMultiplier(entity);
            }
            double eyeY = isPrimedTnt ? feetY : feetY + entity.getEyeHeight();
            // Captured on the main thread so the worker applies it in the exact
            // vanilla product order (1-dist)*exposure*kbMult*(1-res).
            double kbRes = entity instanceof LivingEntity living
                    ? living.getAttributeValue(Attributes.EXPLOSION_KNOCKBACK_RESISTANCE)
                    : 0.0;

            // Grouping condition: exact vanilla PrimedTnt victim whose damage is
            // elided, on the live-exposure path with a preset sample. Then the
            // computed result only depends on (feet position, eye height, exposure)
            // and the apply step only needs the ordered push - every other
            // per-entity callback is a proven no-op. Subclasses stay own units.
            final boolean groupable = damageElided
                    && liveExposure
                    && exposurePreset
                    && exactPrimedTnt;
            int unit;
            if (groupable) {
                if (!tntSample) {
                    // Non-position-only exact TNT (falling / walk-on-powder): the
                    // generic group key still applies, now including the old delta.
                    Vec3 oldDelta = entity.getDeltaMovement();
                    oldDeltaX = oldDelta.x;
                    oldDeltaY = oldDelta.y;
                    oldDeltaZ = oldDelta.z;
                }
                int groupSlot;
                if (tntSample && liveSampleSlot >= 0) {
                    groupSlot = TNT_SAMPLE_GROUP_SLOT[liveSampleSlot];
                } else {
                    groupSlot = groupLookup(feetX, feetY, feetZ, eyeY, exposure,
                            oldDeltaX, oldDeltaY, oldDeltaZ);
                }
                if (groupSlot >= 0) {
                    VICTIM_UNITS[victimIndex] = GROUP_UNIT[groupSlot];
                    return false;
                }
                boolean asGroup = groupSize < GROUP_CAPACITY;
                unit = addComputeUnit(new ExplosionEntityDamageComputer.EntityDamageSnapshot(entity.getId(),
                        feetX, feetY, feetZ, eyeY,
                        bb.minX, bb.minY, bb.minZ, bb.maxX, bb.maxY, bb.maxZ,
                        shouldDamage, knockbackMultiplier, exposure, exposurePreset,
                        kbRes), asGroup);
                if (asGroup) {
                    if (tntSample && liveSampleSlot >= 0) {
                        TNT_SAMPLE_GROUP_SLOT[liveSampleSlot] =
                                bindGroupSlot(oldDeltaX, oldDeltaY, oldDeltaZ, unit);
                    } else {
                        groupStore(feetX, feetY, feetZ, eyeY, exposure,
                                oldDeltaX, oldDeltaY, oldDeltaZ, unit);
                    }
                }
            } else {
                unit = addComputeUnit(new ExplosionEntityDamageComputer.EntityDamageSnapshot(entity.getId(),
                        feetX, feetY, feetZ, eyeY,
                        bb.minX, bb.minY, bb.minZ, bb.maxX, bb.maxY, bb.maxZ,
                        shouldDamage, knockbackMultiplier, exposure, exposurePreset,
                        kbRes), false);
            }
            VICTIM_UNITS[victimIndex] = unit;
            return false;
        });
        return new CapturedDamage(units, CAPTURE_REFS, CAPTURE_REF_COUNT,
                VICTIM_UNITS, UNIT_IS_GROUP, captureStats[0], captureStats[1]);
    }

    private static void ensureVictimCapacity(int required) {
        if (required <= VICTIM_UNITS.length) return;
        int capacity = Math.max(required, VICTIM_UNITS.length * 2);
        VICTIM_UNITS = java.util.Arrays.copyOf(VICTIM_UNITS, capacity);
    }

    private static int addComputeUnit(
            ExplosionEntityDamageComputer.EntityDamageSnapshot unit, boolean grouped) {
        int index = CAPTURE_UNITS.size();
        CAPTURE_UNITS.add(unit);
        if (index >= UNIT_IS_GROUP.length) {
            int capacity = UNIT_IS_GROUP.length * 2;
            UNIT_IS_GROUP = java.util.Arrays.copyOf(UNIT_IS_GROUP, capacity);
            UNIT_GROUP_SLOT = java.util.Arrays.copyOf(UNIT_GROUP_SLOT, capacity);
        }
        UNIT_IS_GROUP[index] = grouped;
        UNIT_GROUP_SLOT[index] = -1;
        return index;
    }

    /**
     * Finds the group slot for a victim; the group key includes the old
     * deltaMovement so the apply step can share one post-push delta per group
     * (vanilla push is setDeltaMovement(old.add(kb)) + needsSync).
     */
    static int groupLookup(double feetX, double feetY, double feetZ, double eyeY, float exposure,
                           double oldDeltaX, double oldDeltaY, double oldDeltaZ) {
        for (int i = 0; i < groupSize; i++) {
            if (!GROUP_HAS_KEY[i]) continue;
            if (GROUP_FEET_X[i] == feetX && GROUP_FEET_Y[i] == feetY && GROUP_FEET_Z[i] == feetZ
                    && GROUP_EYE_Y[i] == eyeY && GROUP_EXPOSURE[i] == exposure
                    && GROUP_OLD_DELTA_X[i] == oldDeltaX
                    && GROUP_OLD_DELTA_Y[i] == oldDeltaY
                    && GROUP_OLD_DELTA_Z[i] == oldDeltaZ) {
                return i;
            }
        }
        return -1;
    }

    /** Stores a group keyed by the full captured values and binds its unit. */
    static void groupStore(double feetX, double feetY, double feetZ, double eyeY,
                           float exposure, double oldDeltaX, double oldDeltaY, double oldDeltaZ,
                           int unit) {
        if (groupSize >= GROUP_CAPACITY) return;
        int i = groupSize++;
        GROUP_FEET_X[i] = feetX;
        GROUP_FEET_Y[i] = feetY;
        GROUP_FEET_Z[i] = feetZ;
        GROUP_EYE_Y[i] = eyeY;
        GROUP_EXPOSURE[i] = exposure;
        GROUP_OLD_DELTA_X[i] = oldDeltaX;
        GROUP_OLD_DELTA_Y[i] = oldDeltaY;
        GROUP_OLD_DELTA_Z[i] = oldDeltaZ;
        GROUP_UNIT[i] = unit;
        GROUP_HAS_KEY[i] = true;
        UNIT_GROUP_SLOT[unit] = i;
    }

    /**
     * Binds an existing compute unit to a fresh group slot (the TNT fast path
     * already holds the group key in its own sample table). Returns the slot, or
     * -1 when the shared group table is full.
     */
    static int bindGroupSlot(double oldDeltaX, double oldDeltaY, double oldDeltaZ, int unit) {
        if (groupSize >= GROUP_CAPACITY) return -1;
        int slot = groupSize++;
        GROUP_OLD_DELTA_X[slot] = oldDeltaX;
        GROUP_OLD_DELTA_Y[slot] = oldDeltaY;
        GROUP_OLD_DELTA_Z[slot] = oldDeltaZ;
        GROUP_UNIT[slot] = unit;
        GROUP_HAS_KEY[slot] = false;
        UNIT_GROUP_SLOT[unit] = slot;
        return slot;
    }

    /** Test hook: compute unit recorded for a group slot. */
    static int groupUnit(int slot) {
        return GROUP_UNIT[slot];
    }

    /** Test hook: number of group slots used by the current/last capture. */
    static int groupCount() {
        return groupSize;
    }

    // ── Exact-PrimedTnt live sample table (dedup + group in one lookup) ──────

    /** Looks up the cached live sample for an exact PrimedTnt's
     *  {@code (feet xyz, old delta xyz)}; -1 when this context was not sampled. */
    static int tntSampleLookup(double feetX, double feetY, double feetZ,
                               double oldDeltaX, double oldDeltaY, double oldDeltaZ) {
        for (int i = 0; i < tntSampleSize; i++) {
            if (TNT_SAMPLE_FEET_X[i] == feetX && TNT_SAMPLE_FEET_Y[i] == feetY
                    && TNT_SAMPLE_FEET_Z[i] == feetZ
                    && TNT_SAMPLE_DELTA_X[i] == oldDeltaX
                    && TNT_SAMPLE_DELTA_Y[i] == oldDeltaY
                    && TNT_SAMPLE_DELTA_Z[i] == oldDeltaZ) {
                return i;
            }
        }
        return -1;
    }

    /** Caches one sampled live exposure; returns the slot or -1 when full. */
    static int tntSampleStore(double feetX, double feetY, double feetZ,
                              double oldDeltaX, double oldDeltaY, double oldDeltaZ, float exposure) {
        if (tntSampleSize >= TNT_SAMPLE_CAPACITY) return -1;
        int i = tntSampleSize++;
        TNT_SAMPLE_FEET_X[i] = feetX;
        TNT_SAMPLE_FEET_Y[i] = feetY;
        TNT_SAMPLE_FEET_Z[i] = feetZ;
        TNT_SAMPLE_DELTA_X[i] = oldDeltaX;
        TNT_SAMPLE_DELTA_Y[i] = oldDeltaY;
        TNT_SAMPLE_DELTA_Z[i] = oldDeltaZ;
        TNT_SAMPLE_EXPOSURE[i] = exposure;
        TNT_SAMPLE_GROUP_SLOT[i] = -1;
        return i;
    }

    /** Test hook: sampled exposure cached at a TNT sample slot. */
    static float tntSampleExposure(int slot) {
        return TNT_SAMPLE_EXPOSURE[slot];
    }

    /** Test hook: group slot bound to a TNT sample slot (-1 when unbound). */
    static int tntSampleGroupSlot(int slot) {
        return TNT_SAMPLE_GROUP_SLOT[slot];
    }

    /** Test hook: number of TNT sample slots used by the current/last capture. */
    static int tntSampleCount() {
        return tntSampleSize;
    }

    /**
     * Vanilla {@code Entity#push(double,double,double)} applied to a known old
     * delta: {@code setDeltaMovement(old.add(kb))} then {@code needsSync = true},
     * guarded by the same finite filter. Returns the new delta, or null when the
     * impulse is not finite (vanilla then writes nothing, including needsSync).
     * Package-private for the apply tests.
     */
    static Vec3 sharedPushDelta(double oldX, double oldY, double oldZ,
                                double kbX, double kbY, double kbZ) {
        if (!Double.isFinite(kbX) || !Double.isFinite(kbY) || !Double.isFinite(kbZ)) {
            return null;
        }
        return new Vec3(oldX + kbX, oldY + kbY, oldZ + kbZ);
    }

    /**
     * True when an exact-class PrimedTnt's live {@code getSeenPercent} exposure
     * depends only on its position/feet-Y/shift state - i.e. the generic
     * {@link #exposureContextIsPositionOnly} predicate reduces to the TNT case.
     * The powder-snow walkability lookup is memoised per capture (every exact
     * PrimedTnt shares the same type, and tags cannot change within a tick).
     */
    private static boolean exactPrimedTntPositionOnly(Entity entity, boolean hasPowderSnow) {
        if (entity.fallDistance > 2.5) return false;
        if (!hasPowderSnow) return true;
        if (!PRIMED_TNT_POWDER_KNOWN) {
            PRIMED_TNT_POWDER_WALKABLE = PowderSnowBlock.canEntityWalkOnPowderSnow(entity);
            PRIMED_TNT_POWDER_KNOWN = true;
        }
        return !PRIMED_TNT_POWDER_WALKABLE;
    }

    /**
     * True when vanilla's {@code getSeenPercent} exposure of this entity depends
     * only on its AABB, feet Y and shift-down flag - so two such entities at the
     * same spot always sample bit-identical exposure and can share one call.
     *
     * <p>For a non-living entity the collision context can only feed three vanilla
     * shape readers: liquids (need a {@code LivingEntity}), powder snow (needs
     * {@code fallDistance > 2.5}, a {@code FallingBlockEntity}, or the
     * walk-on-powder predicate) and scaffolding ({@code isAbove} on the entity
     * bottom + {@code isDescending}). {@code MinecartCollisionContext} overrides
     * {@code isAbove} for rail shapes, so minecarts stay conservative.</p>
     *
     * <p>{@code hasPowderSnow} comes from the flat-view fill and is already the
     * blast-wide routing flag used by {@link ExplosionFlatViewHelper.EntityContextFlags}.
     * When it is false the view contains no powder-snow block, so the walk-on-powder
     * predicate cannot affect any sampled shape and the entity-type tag lookup is
     * skipped (it was 18% of capture self-time on the 93k-TNT pile).</p>
     */
    private static boolean exposureContextIsPositionOnly(Entity entity, boolean hasPowderSnow) {
        if (entity.getClass() == PrimedTnt.class) {
            return exactPrimedTntPositionOnly(entity, hasPowderSnow);
        }
        if (!hasPowderSnow) {
            return !(entity instanceof LivingEntity)
                    && !(entity instanceof FallingBlockEntity)
                    && !(entity instanceof AbstractMinecart)
                    && !(entity.fallDistance > 2.5);
        }
        return !(entity instanceof LivingEntity)
                && !(entity instanceof FallingBlockEntity)
                && !(entity instanceof AbstractMinecart)
                && !(entity.fallDistance > 2.5)
                && !PowderSnowBlock.canEntityWalkOnPowderSnow(entity);
    }

    /** Returns the slot of an existing dedup group for this exact sample context,
     *  or -1 when this entity must sample exposure itself. */
    static int exposureDedupLookup(AABB bb, double feetY, boolean descending) {
        for (int i = 0; i < exposureDedupSize; i++) {
            if (EXPOSURE_DEDUP_FEET_Y[i] == feetY
                    && EXPOSURE_DEDUP_DESCENDING[i] == descending
                    && EXPOSURE_DEDUP_AABB[i * 6] == bb.minX
                    && EXPOSURE_DEDUP_AABB[i * 6 + 1] == bb.minY
                    && EXPOSURE_DEDUP_AABB[i * 6 + 2] == bb.minZ
                    && EXPOSURE_DEDUP_AABB[i * 6 + 3] == bb.maxX
                    && EXPOSURE_DEDUP_AABB[i * 6 + 4] == bb.maxY
                    && EXPOSURE_DEDUP_AABB[i * 6 + 5] == bb.maxZ) {
                return i;
            }
        }
        return -1;
    }

    /** Records one sampled exposure group; silently stops growing at the cap so a
     *  blast full of distinct non-living entities cannot unbound the scratch. */
    static void exposureDedupStore(AABB bb, double feetY, boolean descending, float exposure) {
        if (exposureDedupSize >= EXPOSURE_DEDUP_CAPACITY) return;
        int i = exposureDedupSize++;
        EXPOSURE_DEDUP_FEET_Y[i] = feetY;
        EXPOSURE_DEDUP_DESCENDING[i] = descending;
        EXPOSURE_DEDUP_AABB[i * 6] = bb.minX;
        EXPOSURE_DEDUP_AABB[i * 6 + 1] = bb.minY;
        EXPOSURE_DEDUP_AABB[i * 6 + 2] = bb.minZ;
        EXPOSURE_DEDUP_AABB[i * 6 + 3] = bb.maxX;
        EXPOSURE_DEDUP_AABB[i * 6 + 4] = bb.maxY;
        EXPOSURE_DEDUP_AABB[i * 6 + 5] = bb.maxZ;
        EXPOSURE_DEDUP_VALUE[i] = exposure;
    }

    private static void logEntityPathCounters() {
        long paths = ++WORKER_ENTITY_PATHS;
        if ((paths & (paths - 1)) == 0) {
            LOGGER.info("Explosion entity paths: active={}, workerBatches={}, fallbacks={}, units={}, groupedVictims={}",
                    paths, ENTITY_WORKER_BATCHES, ENTITY_FALLBACKS, ENTITY_LAST_UNITS, ENTITY_LAST_GROUPED_VICTIMS);
        }
    }

    // Apply target with the entity/context bound via main-thread fields — the
    // ExplosionEntityApplication.Target callbacks carry no entity parameter, so
    // the stage sets both before each apply. Serial on the main thread.
    private static ExplosionContext applyCtx;
    private static Entity applyEntity;

    private static final ExplosionEntityApplication.Target APPLY_TARGET = new ExplosionEntityApplication.Target() {
        @Override
        public void hurt(float damage) {
            applyEntity.hurtServer(applyCtx.level(), applyCtx.damageSource(), damage);
        }

        @Override
        public void push(Vec3 knockback) {
            applyEntity.push(knockback);
        }

        @Override
        public void bookkeep(Vec3 knockback) {
            if (applyEntity.getType().builtInRegistryHolder().is(EntityTypeTags.REDIRECTABLE_PROJECTILE)
                    && applyEntity instanceof Projectile projectile) {
                projectile.setOwner(applyCtx.damageSource().getEntity());
            } else if (applyEntity instanceof Player player && !player.isSpectator()
                    && (!player.isCreative() || !player.getAbilities().flying)) {
                applyCtx.hitPlayers().put(player, knockback);
            }
        }

        @Override
        public void onExplosionHit() {
            applyEntity.onExplosionHit(applyCtx.source());
        }
    };

    private static void applyEntityDamage(ExplosionEntityDamageComputer.EntityDamageResult result, Entity entity,
                                          ExplosionContext ctx) {
        // Uses the capture-time reference, not a by-ID re-lookup — vanilla
        // iterates its collected entity list and applies to every member even
        // if an earlier hit removed it.
        applyCtx = ctx;
        applyEntity = entity;
        ExplosionEntityApplication.apply(result, APPLY_TARGET);
    }

    /**
     * Drops the cross-blast static state that can reference a world: the last capture's
     * entity references and the apply-target context/entity. Called when the owning server
     * stops, so a client that leaves a single-player world does not retain that world's
     * {@code ServerLevel} and entities through these statics.
     *
     * <p>{@link #CAPTURE_UNITS} is left alone: it holds primitive-only records and the
     * next capture clears it anyway.</p>
     */
    public static void clearStaticState() {
        java.util.Arrays.fill(CAPTURE_REFS, 0, CAPTURE_REF_COUNT, null);
        CAPTURE_REF_COUNT = 0;
        applyCtx = null;
        applyEntity = null;
        clearExposureDedup();
        groupSize = 0;
        tntSampleSize = 0;
        java.util.Arrays.fill(GROUP_HAS_KEY, false);
        java.util.Arrays.fill(GROUP_SHARED_READY, false);
        java.util.Arrays.fill(GROUP_SHARED_DELTA, null);
    }

    /** Test/cleanup hook: drops the per-blast exposure dedup scratch. */
    static void clearExposureDedup() {
        exposureDedupSize = 0;
    }

    /** Test hook: sampled exposure of a stored dedup group. */
    static float exposureDedupValue(int slot) {
        return EXPOSURE_DEDUP_VALUE[slot];
    }

    // ── Main-thread entity helpers ───────────────────────────────────────────

    /**
     * True when a powder-snow block in the captured view could return a non-empty
     * collision shape for this entity's own {@code CollisionContext}, which means
     * the live per-entity {@code getSeenPercent} is required
     * ({@link ExplosionFlatViewHelper.EntityContextFlags}).
     *
     * <p>26.3's {@code PowderSnowBlock#getCollisionShape} returns
     * {@code Shapes.empty()} unless one of exactly three conditions holds: the
     * entity's fall distance is above 2.5, the entity is a
     * {@code FallingBlockEntity}, or the entity can walk on powder snow
     * ({@code EntityTypeTags.POWDER_SNOW_WALKABLE_MOBS} / leather boots). When all
     * three are false the live shape equals the flat view's empty-context shape for
     * every powder-snow block regardless of entity position, so the flat exposure is
     * bit-identical to vanilla and sampling it live would only add main-thread
     * work.</p>
     *
     * <p>Called on the main thread during capture, only when the view actually
     * contains powder snow ({@code hasPowderSnow} short-circuits the call).</p>
     */
    private static boolean powderSnowMayChangeShape(Entity entity) {
        if (entity.fallDistance > 2.5) {
            return true;
        }
        if (entity instanceof FallingBlockEntity) {
            return true;
        }
        return PowderSnowBlock.canEntityWalkOnPowderSnow(entity);
    }

    /** Vanilla-exact exposure: {@link net.minecraft.world.level.ServerExplosion#getSeenPercent}
     *  with the real entity context (scaffolding isAbove/isDescending, powder-snow
     *  fallDistance/boots are all resolved from the entity). Main-thread only —
     *  touches the entity, never run on workers. */
    private static float computeContextAwareExposure(
            Entity entity, double centerX, double centerY, double centerZ) {
        return net.minecraft.world.level.ServerExplosion.getSeenPercent(
                new Vec3(centerX, centerY, centerZ), entity);
    }
}

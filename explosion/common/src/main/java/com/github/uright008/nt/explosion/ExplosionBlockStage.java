package com.github.uright008.nt.explosion;

import com.github.uright008.nt.core.ChunkGrid;
import com.github.uright008.nt.core.NtThreadPool;
import com.github.uright008.nt.core.NtWorker;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/** Main-thread ray pipeline for one explosion: draw the vanilla-ordered ray
 *  powers, build the flat view, trace the 1352 rays on the worker pool (serial
 *  retrace on failure), fold the grid into a BlockPos list. Pure computation
 *  over an {@link ExplosionContext} — never touches a ServerExplosion. */
public final class ExplosionBlockStage {

    /** The exploded-position list plus the flat view the entity stage needs
     *  for its exposure DDA. Returning the view explicitly removes the
     *  "entity stage depends on the ray stage having run first" implicit
     *  ordering that a shared mixin field would hide. */
    public record Result(List<BlockPos> blocks, WorldReadViewImpl worldView) {}

    @FunctionalInterface
    public interface ResistanceCalculator {
        float apply(BlockPos pos, BlockState block, FluidState fluid, float baseResistance);
    }

    @FunctionalInterface
    public interface BlockExplodeDecider {
        boolean shouldExplode(BlockPos pos, BlockState block, float remainingPower);
    }

    // Reusable flat-view buffers. Explosions run serially on the main thread
    // and the worker phase is joined before any reuse, so static caches are
    // safe and avoid allocating three arrays (block states, shapes, box
    // table) per explosion — ~30k arrays/tick under sustained TNT chains.
    private static final AtomicReference<BlockState[]> FLAT_BLOCKS_CACHE = new AtomicReference<>();
    private static final AtomicReference<double[][]> SHAPE_BOXES_CACHE = new AtomicReference<>();
    private static final AtomicReference<float[]> RAY_POWERS_CACHE = new AtomicReference<>();
    // Captured entity-callback tables for entity-caused (Tier B) blasts, where
    // the source's getBlockExplosionResistance/shouldBlockExplode can read the
    // live Level (MinecartTNT's rail check). Filled on the main thread from the
    // captured flat view; workers read them read-only, so the live Level and the
    // entity never cross the worker boundary. Same four-question contract as the
    // buffers above: written on the main thread, read by workers + main-thread
    // serial retrace, workers joined before set-back, blasts serial on the main
    // thread make reuse race-free.
    private static final AtomicReference<float[]> ENTITY_RESISTANCE_DELTAS_CACHE = new AtomicReference<>();
    private static final AtomicReference<boolean[]> ENTITY_EXPLODE_DECISIONS_CACHE = new AtomicReference<>();
    // True when the source entity's class overrides getBlockExplosionResistance
    // or shouldBlockExplode. An entity inheriting the base Entity impls
    // (identity resistance + always-true explode) needs no capture — its
    // per-cell result equals the pure static Tier A path bit for bit, so the
    // serial main-thread capture pass can be skipped and regular TNT, creepers,
    // players etc. keep full parallel throughput. Keyed on the class (never a
    // world or an entity), so a static ClassValue is the right cross-blast
    // cache: the reflection runs once per entity type.
    private static final ClassValue<Boolean> ENTITY_OVERRIDES_EXPLOSION_CALLBACKS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return overridesCallback(type, "getBlockExplosionResistance",
                    Explosion.class, BlockGetter.class, BlockPos.class, BlockState.class, FluidState.class,
                    float.class)
                    || overridesCallback(type, "shouldBlockExplode",
                    Explosion.class, BlockGetter.class, BlockPos.class, BlockState.class, float.class);
        }
    };
    // One mutable pos per worker thread (traceRay is called ~1352× per
    // explosion); avoids allocating 11k+ MutableBlockPos per tick.
    private static final ThreadLocal<BlockPos.MutableBlockPos> WORKER_POS = ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    private static final Logger LOGGER = LoggerFactory.getLogger("native-threading:explosion:block");

    private static final ResistanceCalculator DEFAULT_RESISTANCE_CALC = (pos, block, fluid, baseRes) -> {
        if (!block.isAir() || !fluid.isEmpty()) {
            return (baseRes + 0.3F) * 0.3F;
        }
        return 0.0F;
    };

    private static final BlockExplodeDecider DEFAULT_EXPLODE_DECIDER = (pos, block, remainingPower) -> remainingPower > 0.0F;

    /** Tier D with {@code shouldBlockExplode == false}: vanilla's decider never
     *  adds a cell, so the result list stays empty while the ray RNG is still
     *  consumed exactly as vanilla does. */
    private static final BlockExplodeDecider NEVER_EXPLODE_DECIDER = (pos, block, remainingPower) -> false;

    private ExplosionBlockStage() {}

    /** True when {@code type} redeclares the named {@link Entity} callback
     *  (i.e. it would override the base implementation at runtime). A miss is
     *  treated as overridden — the safe direction, it only costs a capture. */
    private static boolean overridesCallback(Class<?> type, String name, Class<?>... paramTypes) {
        try {
            return type.getMethod(name, paramTypes).getDeclaringClass() != Entity.class;
        } catch (NoSuchMethodException e) {
            return true;
        }
    }

    /** True when the source entity's class overrides either explosion callback
     *  (cached per class — see {@link #ENTITY_OVERRIDES_EXPLOSION_CALLBACKS}). */
    static boolean overridesExplosionCallbacks(Class<?> type) {
        return ENTITY_OVERRIDES_EXPLOSION_CALLBACKS.get(type);
    }

    /** True when the source entity inherits the base {@link Entity}
     *  getBlockExplosionResistance / shouldBlockExplode implementations, whose
     *  per-cell result is bit-identical to the pure static Tier A path. */
    private static boolean usesBaseEntityCallbacks(Entity source) {
        return !overridesExplosionCallbacks(source.getClass());
    }

    /** Starts the block stage and submits its worker phase without waiting for it.
     *
     * <p>The caller may perform independent main-thread work (the entity capture)
     * before calling {@link Pending#join()}; that hides the worker pool's dispatch
     * and wake-up latency behind work the main thread had to do anyway. The phase
     * is still per-explosion and homogeneous (ray tracing only), and
     * {@link Pending#blocks()} is a lazy view that joins on first access, so any
     * consumer of the returned block list observes a fully joined result.</p>
     */
    public static Pending begin(ExplosionContext ctx, ChunkGrid chunkGrid) {
        final long captureStart = System.nanoTime();
        List<ExplosionRayParams.RayParam> rays = ExplosionRayParams.RAY_PARAMS;
        int rayCount = rays.size();
        int cpuCores = Runtime.getRuntime().availableProcessors();
        int numThreads = Math.min(NtThreadPool.getParallelism(), Math.min(cpuCores, Math.max(2, rayCount / 64)));

        float[] rayPowers = RAY_POWERS_CACHE.getAndSet(null);
        if (rayPowers == null || rayPowers.length < rayCount) rayPowers = new float[rayCount];
        final float radiusF = ctx.radius();
        // Random powers are drawn on the main thread, one nextFloat per ray,
        // in exactly the vanilla iteration order (xx→yy→zz over the 16³ grid
        // boundary). Reusing level.getRandom() keeps the drawn sequence
        // identical to vanilla; the worker rays consume these precomputed
        // values and never touch an RNG themselves, so no cross-thread RNG
        // access exists.
        for (int i = 0; i < rayCount; i++) {
            rayPowers[i] = radiusF * (0.7F + ctx.level().getRandom().nextFloat() * 0.6F);
        }
        final long rngNanos = System.nanoTime() - captureStart;

        final long fillStart = System.nanoTime();
        ExplosionRayBounds bounds = ExplosionRayBounds.forExplosion(ctx.center(), ctx.radius());
        final int minX = bounds.minX();
        final int minY = bounds.minY();
        final int minZ = bounds.minZ();
        final int maxX = bounds.maxX();
        final int maxY = bounds.maxY();
        final int maxZ = bounds.maxZ();
        final int strideY = maxX - minX + 1;
        final int strideZ = strideY * (maxY - minY + 1);
        final int gridSize = strideZ * (maxZ - minZ + 1);

        int perWorker = rayCount / numThreads;
        int extra = rayCount % numThreads;
        record RayRange(int start, int end, BitSet grid) {}
        // numThreads entries exactly — +1 avoids the final full-capacity grow.
        List<RayRange> ranges = new ArrayList<>(numThreads + 1);
        for (int t = 0; t < numThreads; t++) {
            int start = t * perWorker + Math.min(t, extra);
            int end = start + perWorker + (t < extra ? 1 : 0);
            if (start < end) ranges.add(new RayRange(start, end, new BitSet(gridSize)));
        }

        BlockState[] flatBlocks = FLAT_BLOCKS_CACHE.getAndSet(null);
        if (flatBlocks == null || flatBlocks.length < gridSize) flatBlocks = new BlockState[gridSize];
        final ExplosionFlatViewHelper.EntityContextFlags entityContextFlags =
                ExplosionFlatViewHelper.fillSectionedWithContext(flatBlocks, minX, minY, minZ, maxX, maxY, maxZ,
                        strideY, strideZ, chunkGrid);
        final long fillNanos = System.nanoTime() - fillStart;

        final long boxesStart = System.nanoTime();
        // Collision boxes are resolved on the main thread against the live level
        // and the real cell position. Static (!hasDynamicShape) states share the
        // per-BlockState box cache; dynamicShape states (moving piston, shulker
        // box, bamboo, ...) depend on their block entity and/or position and are
        // resolved per cell, never cached. Workers never touch BlockState
        // objects or the level; only the immutable box table crosses the
        // boundary and drives the exposure DDA.
        final WorldReadViewImpl worldView = new WorldReadViewImpl(
                flatBlocks,
                ExplosionShapeBoxes.flattenShapeBoxesReused(flatBlocks, ctx.level(),
                        minX, minY, minZ, strideY, strideZ, gridSize, SHAPE_BOXES_CACHE),
                minX, minY, minZ, maxX, maxY, maxZ, strideY, strideZ, entityContextFlags);
        final long boxesNanos = System.nanoTime() - boxesStart;

        final long tierStart = System.nanoTime();
        final ServerExplosion self = ctx.self();
        final boolean isDefaultCalc = ctx.damageCalculator().getClass() == ExplosionDamageCalculator.class;
        // Non-null only for entity-caused (Tier B) blasts: the source's
        // getBlockExplosionResistance/shouldBlockExplode decisions, captured on
        // the main thread against the flat view so workers never touch the live
        // Level or the entity (T2). null keeps the pure static Tier A path.
        final float[] entityResistanceDeltas;
        final boolean[] entityExplodeDecisions;
        final ResistanceCalculator resistanceCalc;
        final BlockExplodeDecider explodeDecider;

        if (isDefaultCalc) {
            entityResistanceDeltas = null;
            entityExplodeDecisions = null;
            resistanceCalc = DEFAULT_RESISTANCE_CALC;
            explodeDecider = DEFAULT_EXPLODE_DECIDER;
        } else if (ExplosionEligibility.isWindChargeDeathBlast(ctx.damageCalculator(),
                ctx.source() instanceof LivingEntity)) {
            // Tier D: the Wind Charged death explosion singleton. Its block rules
            // are vanilla SimpleExplosionDamageCalculator semantics, captured on
            // the main thread here (the singleton reads its immune tag once at
            // class-init; the capture mirrors the instance, not a fresh tag read).
            // Everything worker-side below is pure: captured block identities and
            // two constants, no registry/level/calculator access (T2).
            WindChargeExplosionRules.BlockRules rules = WindChargeExplosionRules.rules(ctx);
            entityResistanceDeltas = null;
            entityExplodeDecisions = null;
            if (rules.defaultResistance()) {
                resistanceCalc = DEFAULT_RESISTANCE_CALC;
            } else {
                final Block[] immuneBlocks = rules.immuneBlocks();
                resistanceCalc = (pos, block, fluid, baseRes) ->
                        WindChargeExplosionRules.resistancePowerCost(block, immuneBlocks);
            }
            explodeDecider = rules.explodesBlocks() ? DEFAULT_EXPLODE_DECIDER : NEVER_EXPLODE_DECIDER;
        } else if (ctx.damageCalculator() instanceof net.minecraft.world.level.EntityBasedExplosionDamageCalculator
                && ctx.source() != null) {
            // Tier B. The source entity's callbacks are arbitrary code that can
            // read the live Level — MinecartTNT checks level.getBlockState(pos.above())
            // for its rail exemption. Calling that on a worker deadlocks: an
            // off-main-thread chunk fetch blocks on the server thread's mailbox
            // while the main thread waits on the worker latch (5s timeout).
            // Capture the decisions here on the main thread via a captured
            // BlockGetter; workers then consume only these pure arrays.
            // Entities that inherit the base Entity callbacks (regular TNT,
            // creepers, players — identity resistance + always-true explode)
            // produce a capture identical to the pure static Tier A path, so
            // they skip the serial capture entirely and keep full parallelism.
            if (usesBaseEntityCallbacks(ctx.source())) {
                entityResistanceDeltas = null;
                entityExplodeDecisions = null;
                resistanceCalc = DEFAULT_RESISTANCE_CALC;
                explodeDecider = DEFAULT_EXPLODE_DECIDER;
            } else {
                entityResistanceDeltas = captureEntityResistanceDeltas(ctx, worldView, gridSize);
                entityExplodeDecisions = captureEntityExplodeDecisions(ctx, worldView, gridSize);
                resistanceCalc = null;
                explodeDecider = null;
            }
        } else {
            // Unreachable through the mixin — Tier C (custom calculator) is
            // excluded by ExplosionEligibility. A custom calculator is
            // an arbitrary mod callback and must never run on workers.
            entityResistanceDeltas = null;
            entityExplodeDecisions = null;
            final ExplosionDamageCalculator calc = ctx.damageCalculator();
            final ServerLevel level = ctx.level();
            resistanceCalc = (pos, block, fluid, baseRes) -> {
                Optional<Float> resistance = calc.getBlockExplosionResistance(self, level, pos, block, fluid);
                return resistance.map(r -> (r + 0.3F) * 0.3F).orElse(0.0F);
            };
            explodeDecider = (pos, block, remainingPower) ->
                    calc.shouldBlockExplode(self, level, pos, block, remainingPower);
        }

        final long tierNanos = System.nanoTime() - tierStart;
        final float[] pow = rayPowers;
        final double centerX = ctx.center().x, centerY = ctx.center().y, centerZ = ctx.center().z;
        final int worldMinY = ctx.level().getMinY(), worldMaxY = ctx.level().getMaxY();
        final float radius = ctx.radius();
        final long captureNanos = System.nanoTime() - captureStart;
        NtWorker.Phase<BitSet> worker = NtWorker.mapEachAsync(NtThreadPool.getPool("Explosion"),
                ranges, range -> {
                    for (int i = range.start; i < range.end; i++)
                        traceRay(rays.get(i), i, range.grid, minX, minY, minZ, maxX, maxY, maxZ,
                                worldView, strideY, strideZ, pow[i], radius,
                                centerX, centerY, centerZ, worldMinY, worldMaxY,
                                resistanceCalc, explodeDecider,
                                entityResistanceDeltas, entityExplodeDecisions);
                    return range.grid;
                }, 5);
        return new Pending(worker, worldView, rayPowers, flatBlocks, minX, minY, minZ, maxX, maxY, maxZ,
                strideY, strideZ, gridSize, rngNanos, fillNanos, boxesNanos, tierNanos,
                captureNanos, entityResistanceDeltas, entityExplodeDecisions,
                rays, pow, radius, centerX, centerY, centerZ, worldMinY, worldMaxY,
                resistanceCalc, explodeDecider);
    }

    /**
     * Outcome of {@link #begin}. Main-thread only: a blast is captured, started
     * and joined by the server thread, and the pending result is never shared.
     */
    public static final class Pending {

        private final NtWorker.Phase<BitSet> worker;
        private final WorldReadViewImpl worldView;
        private final float[] rayPowers;
        private final BlockState[] flatBlocks;
        private final int minX, minY, minZ, maxX, maxY, maxZ;
        private final int strideY, strideZ, gridSize;
        private final long rngNanos, fillNanos, boxesNanos, tierNanos, captureNanos;
        private final float[] entityResistanceDeltas;
        private final boolean[] entityExplodeDecisions;
        private final List<ExplosionRayParams.RayParam> rays;
        private final float[] pow;
        private final float radius;
        private final double centerX, centerY, centerZ;
        private final int worldMinY, worldMaxY;
        private final ResistanceCalculator resistanceCalc;
        private final BlockExplodeDecider explodeDecider;
        private Result result;

        private Pending(NtWorker.Phase<BitSet> worker, WorldReadViewImpl worldView,
                        float[] rayPowers, BlockState[] flatBlocks,
                        int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                        int strideY, int strideZ, int gridSize,
                        long rngNanos, long fillNanos, long boxesNanos, long tierNanos,
                        long captureNanos,
                        float[] entityResistanceDeltas, boolean[] entityExplodeDecisions,
                        List<ExplosionRayParams.RayParam> rays, float[] pow, float radius,
                        double centerX, double centerY, double centerZ,
                        int worldMinY, int worldMaxY,
                        ResistanceCalculator resistanceCalc, BlockExplodeDecider explodeDecider) {
            this.worker = worker;
            this.worldView = worldView;
            this.rayPowers = rayPowers;
            this.flatBlocks = flatBlocks;
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.strideY = strideY;
            this.strideZ = strideZ;
            this.gridSize = gridSize;
            this.rngNanos = rngNanos;
            this.fillNanos = fillNanos;
            this.boxesNanos = boxesNanos;
            this.tierNanos = tierNanos;
            this.captureNanos = captureNanos;
            this.entityResistanceDeltas = entityResistanceDeltas;
            this.entityExplodeDecisions = entityExplodeDecisions;
            this.rays = rays;
            this.pow = pow;
            this.radius = radius;
            this.centerX = centerX;
            this.centerY = centerY;
            this.centerZ = centerZ;
            this.worldMinY = worldMinY;
            this.worldMaxY = worldMaxY;
            this.resistanceCalc = resistanceCalc;
            this.explodeDecider = explodeDecider;
        }

        public WorldReadViewImpl worldView() {
            return worldView;
        }

        /**
         * Lazy block list: vanilla stores the return value of
         * {@code calculateExplodedPositions} and only reads it after
         * {@code hurtEntities}, so the join happens behind the entity capture.
         * Any earlier reader (e.g. another mod's injection) transparently joins
         * first, preserving ordering.
         */
        public List<BlockPos> blocks() {
            return new Blocks();
        }

        /** Lazy, mutable view of the joined list ({@code Util.shuffle} shuffles it
         *  in place after {@code hurtEntities}). Any access joins the phase first. */
        private final class Blocks extends java.util.AbstractList<BlockPos> {
            private List<BlockPos> delegate() {
                return join().blocks();
            }
            @Override public BlockPos get(int index) { return delegate().get(index); }
            @Override public int size() { return delegate().size(); }
            @Override public BlockPos set(int index, BlockPos element) { return delegate().set(index, element); }
            @Override public void add(int index, BlockPos element) { delegate().add(index, element); }
            @Override public BlockPos remove(int index) { return delegate().remove(index); }
        }

        public Result join() {
            if (result == null) result = finish();
            return result;
        }

        private Result finish() {
            final long joinStart = System.nanoTime();
            BitSet grid = new BitSet(gridSize);
            try {
                List<BitSet> workerGrids = worker.join();
                for (BitSet wg : workerGrids) grid.or(wg);
            } catch (RuntimeException e) {
                // Workers failed — recompute serially with the already-drawn ray
                // powers instead of falling back to vanilla. A vanilla fallback
                // would draw the 1352 nextFloat values AGAIN, advancing level
                // random twice (2724 steps vs vanilla's 1352) and shifting every
                // later RNG consumer (block drops, fire placement, shuffle).
                // Serial retrace costs the same as vanilla's own main-thread
                // pass and never re-draws the RNG. The captured tables are just
                // as valid serially — they never depended on the worker threads.
                LOGGER.error("Explosion ray workers failed; tracing rays serially", e);
                ExplosionStats.recordBlockSerialFallback();
                for (int i = 0; i < rays.size(); i++)
                    traceRay(rays.get(i), i, grid, minX, minY, minZ, maxX, maxY, maxZ,
                            worldView, strideY, strideZ, pow[i], radius,
                            centerX, centerY, centerZ, worldMinY, worldMaxY,
                            resistanceCalc, explodeDecider,
                            entityResistanceDeltas, entityExplodeDecisions);
            }
            final long workerNanos = System.nanoTime() - joinStart;

            List<BlockPos> result = new ArrayList<>(gridSize);
            for (int z = minZ; z <= maxZ; z++) {
                int zOff = (z - minZ) * strideZ;
                for (int y = minY; y <= maxY; y++) {
                    int yzOff = zOff + (y - minY) * strideY;
                    for (int x = minX; x <= maxX; x++)
                        if (grid.get(yzOff + (x - minX)))
                            result.add(new BlockPos(x, y, z));
                }
            }

            // Workers have joined; hand the buffers back for reuse.
            FLAT_BLOCKS_CACHE.set(flatBlocks);
            SHAPE_BOXES_CACHE.set(worldView.shapeBoxes());
            RAY_POWERS_CACHE.set(rayPowers);
            if (entityResistanceDeltas != null) ENTITY_RESISTANCE_DELTAS_CACHE.set(entityResistanceDeltas);
            if (entityExplodeDecisions != null) ENTITY_EXPLODE_DECISIONS_CACHE.set(entityExplodeDecisions);

            ExplosionStats.recordBlockCaptureBreakdown(rngNanos, fillNanos, boxesNanos, tierNanos);
            ExplosionStats.recordBlockStage(captureNanos, workerNanos);
            return new Result(result, worldView);
        }
    }

    /** Per-cell resistance delta {@code (adjustedRes + 0.3F) * 0.3F} for an
     *  entity-caused blast, evaluated on the MAIN thread against the captured
     *  flat view. Air/empty cells keep 0 (the worker only reads non-air cells).
     *  Vanilla subtracts this exact product at the same cells, and
     *  {@code calculateExplodedPositions} does not mutate the world, so the
     *  captured result is bit-identical to a live-level evaluation. */
    private static float[] captureEntityResistanceDeltas(
            ExplosionContext ctx, WorldReadViewImpl view, int gridSize) {
        float[] deltas = ENTITY_RESISTANCE_DELTAS_CACHE.getAndSet(null);
        if (deltas == null || deltas.length < gridSize) deltas = new float[gridSize];
        Entity source = ctx.source();
        ExplosionCapturedBlockGetter captured = new ExplosionCapturedBlockGetter(
                view, ctx.level().getMinY(), ctx.level().getHeight());
        BlockState[] states = view.states();
        int i = 0;
        for (int z = view.minZ(); z <= view.maxZ(); z++) {
            for (int y = view.minY(); y <= view.maxY(); y++) {
                for (int x = view.minX(); x <= view.maxX(); x++, i++) {
                    BlockState block = states[i];
                    FluidState fluid = block.getFluidState();
                    if (block.isAir() && fluid.isEmpty()) continue;
                    float baseRes = Math.max(block.getBlock().getExplosionResistance(),
                            fluid.getExplosionResistance());
                    float adjusted = source.getBlockExplosionResistance(ctx.self(), captured,
                            new BlockPos(x, y, z), block, fluid, baseRes);
                    deltas[i] = (adjusted + 0.3F) * 0.3F;
                }
            }
        }
        return deltas;
    }

    /** Per-cell {@code shouldBlockExplode} decision for an entity-caused blast,
     *  evaluated on the MAIN thread against the captured flat view. Filled for
     *  every cell (air included — vanilla calls shouldBlockExplode on every ray
     *  step with remainingPower > 0). No vanilla override depends on the power
     *  argument, so the decision is captured once per cell with a representative
     *  power of 1.0F. */
    private static boolean[] captureEntityExplodeDecisions(
            ExplosionContext ctx, WorldReadViewImpl view, int gridSize) {
        boolean[] decisions = ENTITY_EXPLODE_DECISIONS_CACHE.getAndSet(null);
        if (decisions == null || decisions.length < gridSize) decisions = new boolean[gridSize];
        Entity source = ctx.source();
        ExplosionCapturedBlockGetter captured = new ExplosionCapturedBlockGetter(
                view, ctx.level().getMinY(), ctx.level().getHeight());
        BlockState[] states = view.states();
        int i = 0;
        for (int z = view.minZ(); z <= view.maxZ(); z++) {
            for (int y = view.minY(); y <= view.maxY(); y++) {
                for (int x = view.minX(); x <= view.maxX(); x++, i++) {
                    decisions[i] = source.shouldBlockExplode(ctx.self(), captured,
                            new BlockPos(x, y, z), states[i], 1.0F);
                }
            }
        }
        return decisions;
    }

    /** Vanilla-exact march: float accumulation from the exact centre,
     *  flooring each step — identical to ServerExplosion.calculateExplodedPositions.
     *  Step uses the precomputed direction*0.3F (vanilla's 0.3F, not the
     *  double literal 0.3) so accumulation matches bit for bit. When the
     *  captured entity tables are present (Tier B), the per-cell resistance
     *  delta and explode decision come from those pure arrays; otherwise the
     *  Tier A static callbacks are used. */
    private static void traceRay(ExplosionRayParams.RayParam ray, int rayIndex,
                                 BitSet grid, int minX, int minY, int minZ,
                                 int maxX, int maxY, int maxZ, WorldReadViewImpl worldView,
                                 int strideY, int strideZ,
                                 float initialPower, float radius,
                                 double centerX, double centerY, double centerZ,
                                 int worldMinY, int worldMaxY,
                                 ResistanceCalculator resistanceCalc,
                                 BlockExplodeDecider explodeDecider,
                                 float[] resistanceDeltas, boolean[] explodeDecisions) {
        float remainingPower = initialPower;
        final int gMinX = minX, gMinY = minY, gMinZ = minZ;
        final int gMaxX = maxX, gMaxY = maxY, gMaxZ = maxZ;
        final int MAX = ExplosionRayCast.rayMaxSteps(radius);
        final int strideY_ = strideY, strideZ_ = strideZ;
        final BlockPos.MutableBlockPos pos = WORKER_POS.get();

        double xp = centerX, yp = centerY, zp = centerZ;
        final double sx = ray.stepX(), sy = ray.stepY(), sz = ray.stepZ();

        for (int s = 0; s < MAX && remainingPower > 0.0F; remainingPower -= 0.22500001F, s++) {
            int bx = net.minecraft.util.Mth.floor(xp);
            int by = net.minecraft.util.Mth.floor(yp);
            int bz = net.minecraft.util.Mth.floor(zp);
            pos.set(bx, by, bz);
            // Vanilla breaks on !level.isInWorldBounds(pos) — the build-height
            // check matters: cells above the world are read as AIR by the flat
            // view, so without this the ray would keep marching past the world
            // ceiling and set grid bits there (feeding createFire). x/z are
            // unbounded on servers, only y needs the check.
            if (by < worldMinY || by > worldMaxY) break;
            if (bx < gMinX || bx > gMaxX || by < gMinY || by > gMaxY || bz < gMinZ || bz > gMaxZ) break;
            int index = (bx - gMinX) + (by - gMinY) * strideY_ + (bz - gMinZ) * strideZ_;

            BlockState block = worldView.getBlockStateUnchecked(bx, by, bz);
            FluidState fluid = block.getFluidState();
            if (!block.isAir() || !fluid.isEmpty()) {
                if (resistanceDeltas != null) {
                    remainingPower -= resistanceDeltas[index];
                } else {
                    float baseRes = Math.max(block.getBlock().getExplosionResistance(),
                            fluid.getExplosionResistance());
                    remainingPower -= resistanceCalc.apply(pos, block, fluid, baseRes);
                }
            }
            if (remainingPower > 0.0F) {
                boolean explodes = explodeDecisions != null
                        ? explodeDecisions[index]
                        : explodeDecider.shouldExplode(pos, block, remainingPower);
                if (explodes) {
                    grid.set(index);
                }
            }
            xp += sx; yp += sy; zp += sz;
        }
    }
}

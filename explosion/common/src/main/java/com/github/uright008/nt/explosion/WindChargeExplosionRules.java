package com.github.uright008.nt.explosion;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.AbstractWindCharge;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Main-thread capture of the block rules of the Wind Charged death explosion's
 * damage calculator ({@link AbstractWindCharge#EXPLOSION_DAMAGE_CALCULATOR}).
 *
 * <p>Its {@code SimpleExplosionDamageCalculator} semantics are not the default
 * ones: when the immune tag is present, a cell costs zero power unless its block
 * is in {@code #blocks_wind_charge_explosions}, in which case it costs
 * {@code (3600000.0F + 0.3F) * 0.3F}; {@code shouldBlockExplode} is constant. We
 * must mirror the calculator instance instead of re-reading the tag ourselves:
 * the singleton reads the tag once at class-init and its fields never change
 * afterwards, so a later datapack reload may not be reflected in it.</p>
 *
 * <p>Static cache, four questions (C1/C3/C4): written by the server thread on the
 * first Tier D blast, inside a synchronized block; read by the server thread and
 * by workers, which only ever see the immutable {@link BlockRules} captured in
 * their closure; no join is needed because the rules are immutable and never
 * replaced; no race because publication is volatile and the {@link Block} identity
 * array is never mutated after publishing. The cache is world-independent (C2
 * does not apply) because it describes a JVM-lifetime singleton, not a level.</p>
 */
final class WindChargeExplosionRules {

    /** Vanilla: {@code (resistance.get() + 0.3F) * 0.3F}, evaluated in float order. */
    static final float IMMUNE_POWER_COST = (3600000.0F + 0.3F) * 0.3F;

    /** The calculator returns the raw 3600000 immune resistance; the fallback
     *  default-resistance rules return normal block resistances (max ~1200). */
    private static final float IMMUNE_RESISTANCE_THRESHOLD = 1.0E6F;

    private static final Block[] NO_IMMUNE_BLOCKS = new Block[0];

    /** Captured block-side calculator semantics for one blast.
     *
     *  @param defaultResistance true when the calculator's immune tag was absent
     *  at class-init, so it falls back to the default resistance rules; the block
     *  stage then reuses {@code DEFAULT_RESISTANCE_CALC} bit for bit
     *  @param immuneBlocks tag blocks when the tag was present; an empty array
     *  means an empty tag (every cell costs zero power) */
    record BlockRules(boolean explodesBlocks, boolean defaultResistance, Block[] immuneBlocks) {}

    private static volatile BlockRules cached;

    private WindChargeExplosionRules() {}

    /** Main-thread entry used by the block stage; captures the singleton's rules. */
    static BlockRules rules(ExplosionContext ctx) {
        BlockRules rules = cached;
        if (rules != null) return rules;
        synchronized (WindChargeExplosionRules.class) {
            rules = cached;
            if (rules == null) {
                rules = capture(AbstractWindCharge.EXPLOSION_DAMAGE_CALCULATOR, ctx.self(), ctx.level());
                cached = rules;
            }
        }
        return rules;
    }

    /** Package-private for the differential test: capture the rules of any exact
     *  {@code SimpleExplosionDamageCalculator} instance, including constructed
     *  immune sets that are not bound in the unit-test tag registry. The probe
     *  arguments are unused by the vanilla immune-tag branch and by the
     *  default-resistance fallback, so {@code null} is safe for tests. */
    static BlockRules capture(ExplosionDamageCalculator calculator,
                              @Nullable Explosion explosion, @Nullable BlockGetter level) {
        BlockState stone = Blocks.STONE.defaultBlockState();
        boolean explodesBlocks = calculator.shouldBlockExplode(
                explosion, level, BlockPos.ZERO, stone, 1.0F);

        // Distinguish the three field states without touching private fields:
        // stone's resistance is present with its normal value when the immune
        // tag was absent (default-resistance fallback), and empty when the tag
        // was present (stone is not a tag member).
        Optional<Float> stoneResistance = calculator.getBlockExplosionResistance(
                explosion, level, BlockPos.ZERO, stone, stone.getFluidState());
        boolean defaultResistance = stoneResistance.isPresent()
                && stoneResistance.get() < IMMUNE_RESISTANCE_THRESHOLD;

        Block[] immuneBlocks = NO_IMMUNE_BLOCKS;
        if (!defaultResistance) {
            List<Block> immune = new ArrayList<>();
            for (Block block : BuiltInRegistries.BLOCK) {
                BlockState state = block.defaultBlockState();
                Optional<Float> resistance = calculator.getBlockExplosionResistance(
                        explosion, level, BlockPos.ZERO, state, state.getFluidState());
                if (resistance.isPresent() && resistance.get() >= IMMUNE_RESISTANCE_THRESHOLD) {
                    immune.add(block);
                }
            }
            immuneBlocks = immune.toArray(NO_IMMUNE_BLOCKS);
        }
        return new BlockRules(explodesBlocks, defaultResistance, immuneBlocks);
    }

    /** Pure worker-safe rule: the power delta this cell subtracts before the
     *  vanilla ray-decay step. Only identity comparisons against blocks captured
     *  on the main thread — no registry, level or calculator access. */
    static float resistancePowerCost(BlockState block, Block[] immuneBlocks) {
        Block target = block.getBlock();
        for (Block candidate : immuneBlocks) {
            if (candidate == target) return IMMUNE_POWER_COST;
        }
        return 0.0F;
    }
}

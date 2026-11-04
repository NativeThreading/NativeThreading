package com.github.uright008.nt.explosion;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.SimpleExplosionDamageCalculator;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Differential tests for {@link WindChargeExplosionRules}: the captured worker
 * rule must reproduce {@link SimpleExplosionDamageCalculator}'s block decisions
 * bit for bit, for all three field states (immune tag present with members,
 * present but empty, absent).
 */
class WindChargeExplosionRulesTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** Vanilla's power subtraction for one cell, in vanilla float order. */
    private static float vanillaPowerCost(SimpleExplosionDamageCalculator calculator, BlockState state) {
        return calculator.getBlockExplosionResistance(null, null, BlockPos.ZERO, state, state.getFluidState())
                .map(resistance -> (resistance + 0.3F) * 0.3F)
                .orElse(0.0F);
    }

    @Test
    void immuneTagPresent_capturesMembersAndMatchesVanillaForEveryBlock() {
        HolderSet<Block> immune = HolderSet.direct(Blocks.OBSIDIAN.builtInRegistryHolder());
        SimpleExplosionDamageCalculator calculator = new SimpleExplosionDamageCalculator(
                true, false, Optional.empty(), Optional.of(immune));

        WindChargeExplosionRules.BlockRules rules = WindChargeExplosionRules.capture(calculator, null, null);

        assertThat(rules.explodesBlocks()).isTrue();
        assertThat(rules.defaultResistance()).isFalse();
        assertThat(rules.immuneBlocks()).containsExactly(Blocks.OBSIDIAN);
        for (Block block : BuiltInRegistries.BLOCK) {
            BlockState state = block.defaultBlockState();
            assertThat(WindChargeExplosionRules.resistancePowerCost(state, rules.immuneBlocks()))
                    .as("power cost of %s", BuiltInRegistries.BLOCK.getKey(block))
                    .isEqualTo(vanillaPowerCost(calculator, state));
        }
        assertThat(WindChargeExplosionRules.resistancePowerCost(
                Blocks.OBSIDIAN.defaultBlockState(), rules.immuneBlocks()))
                .isEqualTo(WindChargeExplosionRules.IMMUNE_POWER_COST)
                .isEqualTo(vanillaPowerCost(calculator, Blocks.OBSIDIAN.defaultBlockState()));
    }

    @Test
    void emptyImmuneSet_costsZeroForEveryBlock() {
        SimpleExplosionDamageCalculator calculator = new SimpleExplosionDamageCalculator(
                true, false, Optional.empty(), Optional.of(HolderSet.empty()));

        WindChargeExplosionRules.BlockRules rules = WindChargeExplosionRules.capture(calculator, null, null);

        assertThat(rules.defaultResistance()).isFalse();
        assertThat(rules.immuneBlocks()).isEmpty();
        for (Block block : BuiltInRegistries.BLOCK) {
            BlockState state = block.defaultBlockState();
            assertThat(WindChargeExplosionRules.resistancePowerCost(state, rules.immuneBlocks()))
                    .as("power cost of %s", BuiltInRegistries.BLOCK.getKey(block))
                    .isEqualTo(vanillaPowerCost(calculator, state));
        }
    }

    @Test
    void absentImmuneSet_fallsBackToDefaultResistanceRules() {
        SimpleExplosionDamageCalculator calculator = new SimpleExplosionDamageCalculator(
                true, false, Optional.empty(), Optional.empty());

        WindChargeExplosionRules.BlockRules rules = WindChargeExplosionRules.capture(calculator, null, null);

        assertThat(rules.explodesBlocks()).isTrue();
        assertThat(rules.defaultResistance()).isTrue();
        assertThat(rules.immuneBlocks()).isEmpty();
    }

    @Test
    void constantFalseExplodeDecision_isCaptured() {
        SimpleExplosionDamageCalculator calculator = new SimpleExplosionDamageCalculator(
                false, false, Optional.empty(), Optional.empty());

        WindChargeExplosionRules.BlockRules rules = WindChargeExplosionRules.capture(calculator, null, null);

        assertThat(rules.explodesBlocks()).isFalse();
    }
}

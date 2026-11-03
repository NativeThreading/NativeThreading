package com.github.uright008.nt.explosion;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for the exact-PrimedTnt fast path in {@link ExplosionEntityStage}:
 * one table caches both the live exposure sample and the bound group slot keyed
 * by {@code (feet xyz, old delta xyz)}, plus the shared post-push delta helper
 * that replaces per-victim {@code Entity#push} in the grouped apply.
 */
class ExplosionEntityStageTntSampleTest {

    @BeforeEach
    void reset() {
        ExplosionEntityStage.clearStaticState();
    }

    @Test
    void identicalTntContextSharesOneSample() {
        assertThat(ExplosionEntityStage.tntSampleLookup(32.0, 8.75, -192.5, 0.0, -0.0784, 0.0))
                .isEqualTo(-1);

        int slot = ExplosionEntityStage.tntSampleStore(32.0, 8.75, -192.5,
                0.0, -0.0784, 0.0, 1.0F);

        assertThat(slot).isEqualTo(0);
        assertThat(ExplosionEntityStage.tntSampleLookup(32.0, 8.75, -192.5, 0.0, -0.0784, 0.0))
                .isEqualTo(0);
        assertThat(ExplosionEntityStage.tntSampleExposure(0)).isEqualTo(1.0F);
        assertThat(ExplosionEntityStage.tntSampleGroupSlot(0)).isEqualTo(-1);
        assertThat(ExplosionEntityStage.tntSampleCount()).isEqualTo(1);
    }

    @Test
    void anyKeyComponentDifferenceMisses() {
        ExplosionEntityStage.tntSampleStore(32.0, 8.75, -192.5, 0.0, -0.0784, 0.0, 0.5F);

        assertThat(ExplosionEntityStage.tntSampleLookup(32.1, 8.75, -192.5, 0.0, -0.0784, 0.0))
                .as("different feetX").isEqualTo(-1);
        assertThat(ExplosionEntityStage.tntSampleLookup(32.0, 8.76, -192.5, 0.0, -0.0784, 0.0))
                .as("different feetY").isEqualTo(-1);
        assertThat(ExplosionEntityStage.tntSampleLookup(32.0, 8.75, -192.4, 0.0, -0.0784, 0.0))
                .as("different feetZ").isEqualTo(-1);
        assertThat(ExplosionEntityStage.tntSampleLookup(32.0, 8.75, -192.5, 0.01, -0.0784, 0.0))
                .as("different old delta x").isEqualTo(-1);
        assertThat(ExplosionEntityStage.tntSampleLookup(32.0, 8.75, -192.5, 0.0, -0.08, 0.0))
                .as("different old delta y").isEqualTo(-1);
        assertThat(ExplosionEntityStage.tntSampleLookup(32.0, 8.75, -192.5, 0.0, -0.0784, 0.01))
                .as("different old delta z").isEqualTo(-1);
    }

    @Test
    void tableStopsGrowingAtCapacity() {
        for (int i = 0; i < 20; i++) {
            ExplosionEntityStage.tntSampleStore(i, 0.0, 0.0, 0.0, 0.0, 0.0, 0.5F);
        }
        assertThat(ExplosionEntityStage.tntSampleCount()).isEqualTo(16);
        assertThat(ExplosionEntityStage.tntSampleLookup(15.0, 0.0, 0.0, 0.0, 0.0, 0.0))
                .isEqualTo(15);
        assertThat(ExplosionEntityStage.tntSampleLookup(16.0, 0.0, 0.0, 0.0, 0.0, 0.0))
                .isEqualTo(-1);
        assertThat(ExplosionEntityStage.tntSampleStore(21.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.5F))
                .isEqualTo(-1);
    }

    @Test
    void sharedPushDeltaMatchesVanillaPushArithmetic() {
        Vec3 expected = new Vec3(0.25, -0.5, 0.75).add(1.0, 2.0, 3.0);

        Vec3 shared = ExplosionEntityStage.sharedPushDelta(0.25, -0.5, 0.75, 1.0, 2.0, 3.0);

        assertThat(shared).isEqualTo(expected);
    }

    @Test
    void sharedPushDeltaRejectsNonFiniteImpulseLikeVanillaPush() {
        // Entity#push returns without writing anything (needsSync included) unless
        // all three impulse components are finite.
        assertThat(ExplosionEntityStage.sharedPushDelta(0.0, 0.0, 0.0,
                Double.NaN, 0.0, 0.0)).isNull();
        assertThat(ExplosionEntityStage.sharedPushDelta(0.0, 0.0, 0.0,
                0.0, Double.POSITIVE_INFINITY, 0.0)).isNull();
        assertThat(ExplosionEntityStage.sharedPushDelta(0.0, 0.0, 0.0,
                0.0, 0.0, Double.NEGATIVE_INFINITY)).isNull();
    }
}

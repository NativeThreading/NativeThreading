package com.github.uright008.nt.explosion;

import java.util.Arrays;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ExplosionEntityDamageComputationTest {

    @Test
    void computesDamageAndKnockbackFromPrimitiveSnapshot() {
        // exposurePreset=true: exposure comes from the snapshot, so the
        // worldView is never consulted — pass null to keep this a pure
        // primitive test (no Minecraft Blocks/registries bootstrap).
        ExplosionEntityDamageComputer.EntityDamageSnapshot snapshot = new ExplosionEntityDamageComputer.EntityDamageSnapshot(
                42, 2.0, 0.0, 0.0, 0.0,
                1.5, -0.5, -0.5, 2.5, 0.5, 0.5,
                true, 1.0F, 1.0F, true, 0.0);

        ExplosionEntityDamageComputer.EntityDamageResult result = ExplosionEntityDamageComputer.computeEntityDamage(
                snapshot, 0.0, 0.0, 0.0, 4.0F, null);

        assertThat(result.entityId()).isEqualTo(42);
        assertThat(result.damage()).isEqualTo(11.5F);
        assertThat(result.kbX()).isEqualTo(0.5);
        assertThat(result.kbY()).isZero();
        assertThat(result.kbZ()).isZero();
    }

    @Test
    void noDamageCalculator_computesOnlyKnockback() {
        // Tier D (Wind Charged death explosion): SimpleExplosionDamageCalculator
        // with damagesEntities=false forces shouldDamage=false, while the default
        // knockback multiplier stays 1.0. Vanilla still samples exposure (because
        // knockbackMultiplier != 0) and pushes; only hurtServer is skipped.
        ExplosionEntityDamageComputer.EntityDamageSnapshot snapshot = new ExplosionEntityDamageComputer.EntityDamageSnapshot(
                7, 2.0, 0.0, 0.0, 0.0,
                1.5, -0.5, -0.5, 2.5, 0.5, 0.5,
                false, 1.0F, 1.0F, true, 0.0);

        ExplosionEntityDamageComputer.EntityDamageResult result = ExplosionEntityDamageComputer.computeEntityDamage(
                snapshot, 0.0, 0.0, 0.0, 4.0F, null);

        // dist = 2 / 4 = 0.5; power = (1 - 0.5) * 1.0 * 1.0 * 1.0.
        assertThat(result.damage()).isZero();
        assertThat(result.kbX()).isEqualTo(0.5);
        assertThat(result.kbY()).isZero();
        assertThat(result.kbZ()).isZero();
    }

    @Test
    void zeroKnockbackMultiplier_skipsExposureAndProducesZeroPush() {
        // Vanilla: exposure = !shouldDamage && knockbackMultiplier == 0 ? 0 : getSeenPercent.
        // The worker must mirror that short-circuit; a creative-flying player under
        // a Wind Charged death explosion is the in-game case. worldView=null proves
        // the exposure sampler is not consulted.
        ExplosionEntityDamageComputer.EntityDamageSnapshot snapshot = new ExplosionEntityDamageComputer.EntityDamageSnapshot(
                8, 1.0, 0.0, 0.0, 0.0,
                0.5, -0.5, -0.5, 1.5, 0.5, 0.5,
                false, 0.0F, 1.0F, false, 0.0);

        ExplosionEntityDamageComputer.EntityDamageResult result = ExplosionEntityDamageComputer.computeEntityDamage(
                snapshot, 0.0, 0.0, 0.0, 4.0F, null);

        assertThat(result.damage()).isZero();
        assertThat(result.kbX()).isZero();
        assertThat(result.kbY()).isZero();
        assertThat(result.kbZ()).isZero();
    }

    @Test
    void workerRecordsContainNoLiveEntities() {
        assertThat(Arrays.stream(ExplosionEntityDamageComputer.EntityDamageSnapshot.class.getRecordComponents())
                .map(component -> component.getType()))
                .allMatch(type -> type != Entity.class
                        && type != Level.class
                        && type != BlockState.class
                        && type != VoxelShape.class);
        assertThat(Arrays.stream(ExplosionEntityDamageComputer.EntityDamageResult.class.getRecordComponents())
                .map(component -> component.getType()))
                .allMatch(type -> type != Entity.class
                        && type != Level.class
                        && type != BlockState.class
                        && type != VoxelShape.class);
    }
}

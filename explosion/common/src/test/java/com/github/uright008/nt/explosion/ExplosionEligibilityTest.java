package com.github.uright008.nt.explosion;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.AbstractWindCharge;
import net.minecraft.world.level.EntityBasedExplosionDamageCalculator;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.SimpleExplosionDamageCalculator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ExplosionEligibilityTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // ── Tier routing ──

    @Test
    void defaultCalculator_resolvesToTierA_staticWorldReadView() {
        assertThat(ExplosionEligibility.resolveTier(new ExplosionDamageCalculator(), true))
                .isEqualTo(ExplosionEligibility.Tier.A);
    }

    @Test
    void entityBasedCalculator_resolvesToTierB_cachedGeometryRebuild() {
        assertThat(ExplosionEligibility.resolveTier(new EntityBasedExplosionDamageCalculator(null), true))
                .isEqualTo(ExplosionEligibility.Tier.B);
    }

    @Test
    void customCalculator_resolvesToTierC_vanillaFallback() {
        assertThat(ExplosionEligibility.resolveTier(new CustomExplosionDamageCalculator(), true))
                .isEqualTo(ExplosionEligibility.Tier.C);
    }

    @Test
    void windChargeDeathExplosion_resolvesToTierD() {
        assertThat(ExplosionEligibility.resolveTier(
                AbstractWindCharge.EXPLOSION_DAMAGE_CALCULATOR, true))
                .isEqualTo(ExplosionEligibility.Tier.D);
    }

    @Test
    void windChargeBreezeBlastWithNonLivingSource_staysTierC() {
        // Same singleton, but BreezeWindCharge passes the projectile as the
        // source; that path is intentionally not enabled yet.
        assertThat(ExplosionEligibility.resolveTier(
                AbstractWindCharge.EXPLOSION_DAMAGE_CALCULATOR, false))
                .isEqualTo(ExplosionEligibility.Tier.C);
    }

    @Test
    void otherSimpleCalculatorInstance_staysTierC() {
        // Datapack `explode` effects construct fresh Simple calculators; only
        // the pinned vanilla singleton may enter Tier D.
        SimpleExplosionDamageCalculator datapackLike = new SimpleExplosionDamageCalculator(
                true, false, Optional.empty(), Optional.empty());
        assertThat(ExplosionEligibility.resolveTier(datapackLike, true))
                .isEqualTo(ExplosionEligibility.Tier.C);
    }

    @Test
    void tierA_allowsWorkersExecution() {
        assertThat(ExplosionEligibility.Tier.A.allowsWorkers()).isTrue();
    }

    @Test
    void tierB_allowsWorkersExecution() {
        assertThat(ExplosionEligibility.Tier.B.allowsWorkers()).isTrue();
    }

    @Test
    void tierC_doesNotAllowParallelExecution() {
        assertThat(ExplosionEligibility.Tier.C.allowsWorkers()).isFalse();
    }

    @Test
    void tierD_allowsWorkersExecution() {
        assertThat(ExplosionEligibility.Tier.D.allowsWorkers()).isTrue();
    }

    private static final class CustomExplosionDamageCalculator extends ExplosionDamageCalculator {}
}

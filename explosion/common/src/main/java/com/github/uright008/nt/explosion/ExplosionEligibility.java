package com.github.uright008.nt.explosion;

import net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.AbstractWindCharge;
import net.minecraft.world.level.EntityBasedExplosionDamageCalculator;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.SimpleExplosionDamageCalculator;

/** Routes one ServerExplosion to the pipeline tier that can reproduce its
 *  vanilla semantics. Pure routing only: no world access, no RNG, no capture. */
public final class ExplosionEligibility {

    private ExplosionEligibility() {}

    public enum Tier {
        /** Vanilla base calculator: pure static block rules, no entity-caused
         *  callbacks. Block + entity stages share the common pipeline. */
        A,
        /** Entity-based vanilla calculator; the source entity's per-cell
         *  callbacks are captured on the main thread (Tier B). */
        B,
        /** Mod/custom calculator: arbitrary callbacks that must stay on the
         *  main thread, so the blast runs vanilla. */
        C,
        /** Known vanilla singleton {@code AbstractWindCharge.EXPLOSION_DAMAGE_CALCULATOR}
         *  with a living source: the Wind Charged death explosion. The entity
         *  stage is unchanged (the calculator hooks are inherited vanilla
         *  implementations already invoked on the main thread during capture);
         *  the block stage swaps the default resistance rules for
         *  {@link WindChargeExplosionRules}, whose semantics differ: only
         *  {@code #blocks_wind_charge_explosions} cells consume power and
         *  {@code shouldBlockExplode} is constant, so all other cells cost zero. */
        D;

        public boolean allowsWorkers() {
            return this != C;
        }
    }

    public static Tier resolveTier(ExplosionDamageCalculator calculator, boolean sourceIsLivingEntity) {
        Class<?> type = calculator.getClass();
        if (type == ExplosionDamageCalculator.class) return Tier.A;
        if (type == EntityBasedExplosionDamageCalculator.class) return Tier.B;
        // Class check first: no other calculator (and in particular no other
        // SimpleExplosionDamageCalculator instance created by a datapack
        // `explode` effect) may enter Tier D. Identity then pins the known
        // vanilla singleton, so its fields are fixed for the JVM lifetime and
        // never depend on a later datapack reload.
        if (type == SimpleExplosionDamageCalculator.class
                && isWindChargeDeathBlast(calculator, sourceIsLivingEntity)) {
            return Tier.D;
        }
        return Tier.C;
    }

    /** True for the Wind Charged death explosion: vanilla's
     *  {@code WindChargedMobEffect.onMobRemoved} passes the shared
     *  {@code AbstractWindCharge.EXPLOSION_DAMAGE_CALCULATOR} singleton with the
     *  dying mob as the explosion source.
     *
     *  <p>The same singleton is also passed by {@code BreezeWindCharge}, whose
     *  source is the projectile and whose blasts are small; that path stays
     *  vanilla until a profile shows the block-phase dispatch is hidden by the
     *  entity capture. Gating on the living source keeps Tier D scoped to the
     *  death-effect workload the pipeline was extended for.</p> */
    public static boolean isWindChargeDeathBlast(ExplosionDamageCalculator calculator, boolean sourceIsLivingEntity) {
        return sourceIsLivingEntity && calculator == AbstractWindCharge.EXPLOSION_DAMAGE_CALCULATOR;
    }
}

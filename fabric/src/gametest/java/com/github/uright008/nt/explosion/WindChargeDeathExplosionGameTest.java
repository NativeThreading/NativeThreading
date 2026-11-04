package com.github.uright008.nt.explosion;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.monster.Silverfish;
import net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.AbstractWindCharge;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

/**
 * End-to-end gametests for the Wind Charged death explosion (Tier D).
 *
 * <p>Vanilla's {@code WindChargedMobEffect.onMobRemoved} runs
 * {@code level.explode(mob, null, AbstractWindCharge.EXPLOSION_DAMAGE_CALCULATOR, ...)}
 * from inside {@code LivingEntity.remove}, i.e. before the corpse leaves the
 * entity sections. {@code /kill} removes immediately, so killing N mobs in one
 * tick produces N same-tick blasts whose victim set still contains every
 * not-yet-removed corpse: the total victim count is {@code N*(N+1)/2} including
 * one pearl victim per blast ({@code N*(N-1)/2} corpses + {@code N} pearl hits).</p>
 *
 * <p>The pipeline must handle every blast and reproduce that victim set; the
 * test asserts the runtime counters (which only Tier A/B/D blasts reach) and that
 * the pearl actually received the knockback. Exact numeric parity per blast is
 * not asserted here because each blast's radius is drawn from the mob's own RNG;
 * the block-rule differential and the entity-stage differentials are covered by
 * {@link WindChargeExplosionRulesTest} and the existing parity tests.</p>
 */
public final class WindChargeDeathExplosionGameTest {

    private static final int VICTIM_COUNT = 64;
    private static final BlockPos CENTER = new BlockPos(4, 2, 4);

    private static void forceLoadChunk(GameTestHelper helper, BlockPos localPos) {
        BlockPos abs = helper.absolutePos(localPos);
        helper.getLevel().setChunkForced(
                SectionPos.blockToSectionCoord(abs.getX()),
                SectionPos.blockToSectionCoord(abs.getZ()),
                true);
    }

    private static void clearEntities(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        List<Entity> entities = new ArrayList<>();
        level.getAllEntities().forEach(entities::add);
        entities.forEach(Entity::discard);
    }

    // Own batch: GameTestBatchFactory groups batches by (test environment,
    // dimension), and the nether dimension is otherwise unused here. That keeps
    // the global ExplosionStats counters read below free of concurrent tests'
    // explosions (other overworld/end tests run in separate, sequential batches).
    @GameTest(maxTicks = 100, padding = 40, dimension = "minecraft:the_nether")
    public void windChargedMassDeathRunsThroughPipeline(GameTestHelper helper) {
        boolean original = ExplosionConfig.isEnabled();
        ThrownEnderpearl[] pearlRef = new ThrownEnderpearl[1];
        helper.startSequence()
                .thenExecute(() -> {
                    clearEntities(helper);
                    forceLoadChunk(helper, CENTER);
                    ServerLevel level = helper.getLevel();
                    BlockPos abs = helper.absolutePos(CENTER);
                    double x = abs.getX() + 0.5;
                    double y = abs.getY();
                    double z = abs.getZ() + 0.5;

                    ExplosionConfig.setEnabled(true);
                    ExplosionStats.reset();

                    List<Silverfish> silverfish = new ArrayList<>(VICTIM_COUNT);
                    for (int i = 0; i < VICTIM_COUNT; i++) {
                        Silverfish mob = EntityTypes.SILVERFISH.create(level, EntitySpawnReason.LOAD);
                        if (mob == null) throw new IllegalStateException("cannot spawn silverfish");
                        mob.setNoGravity(true);
                        mob.setNoAi(true);
                        mob.setPos(x, y, z);
                        mob.addEffect(new MobEffectInstance(MobEffects.WIND_CHARGED, 200, 0, false, false));
                        level.addFreshEntity(mob);
                        silverfish.add(mob);
                    }

                    ThrownEnderpearl pearl = EntityTypes.ENDER_PEARL.create(level, EntitySpawnReason.LOAD);
                    if (pearl == null) throw new IllegalStateException("cannot spawn ender pearl");
                    pearl.setNoGravity(true);
                    pearl.setPos(x, y, z);
                    level.addFreshEntity(pearl);
                    pearlRef[0] = pearl;

                    // /kill on a LivingEntity is damage: the corpse removal (and
                    // therefore every Wind Charged blast) happens 20 ticks later.
                    // All deaths start in this one tick, so all blasts land in the
                    // same later tick.
                    for (Silverfish mob : silverfish) {
                        mob.kill(level);
                    }
                })
                .thenIdle(22)
                .thenExecute(() -> {
                    long expectedBlasts = VICTIM_COUNT;
                    long expectedVictims = (long) VICTIM_COUNT * (VICTIM_COUNT + 1L) / 2L;
                    assertStats(expectedBlasts, expectedVictims);
                    int alive = 0;
                    for (Entity entity : helper.getLevel().getAllEntities()) {
                        if (entity instanceof Silverfish) alive++;
                    }
                    if (alive != 0) {
                        helper.fail("silverfish corpses were not removed: " + alive + " left");
                    }
                    ThrownEnderpearl pearl = pearlRef[0];
                    if (pearl == null || pearl.getDeltaMovement().lengthSqr() <= 0.0) {
                        helper.fail("pearl received no knockback from the wind charged blasts");
                    }
                })
                .thenExecute(() -> {
                    ExplosionConfig.setEnabled(original);
                    helper.succeed();
                });
    }

    @GameTest(maxTicks = 100, padding = 40, dimension = "minecraft:the_nether")
    public void windChargeBlockRulesMatchVanillaWithBoundTags(GameTestHelper helper) {
        helper.startSequence()
                .thenExecute(() -> {
                    // The gametest server has loaded the vanilla block tag; the
                    // calculator singleton read it at class-init, so the capture
                    // must see the immune mode, not the default-resistance fallback.
                    WindChargeExplosionRules.BlockRules rules = WindChargeExplosionRules.capture(
                            AbstractWindCharge.EXPLOSION_DAMAGE_CALCULATOR, null, helper.getLevel());
                    if (rules.defaultResistance()) {
                        helper.fail("wind charge calculator captured the default-resistance fallback");
                    }
                    if (!rules.explodesBlocks()) {
                        helper.fail("wind charge calculator should explode blocks");
                    }
                    expectImmune(rules, Blocks.BARRIER);
                    expectImmune(rules, Blocks.BEDROCK);

                    for (Block block : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
                        BlockState state = block.defaultBlockState();
                        float vanilla = AbstractWindCharge.EXPLOSION_DAMAGE_CALCULATOR
                                .getBlockExplosionResistance(null, helper.getLevel(),
                                        BlockPos.ZERO, state, state.getFluidState())
                                .map(resistance -> (resistance + 0.3F) * 0.3F)
                                .orElse(0.0F);
                        float captured = WindChargeExplosionRules.resistancePowerCost(
                                state, rules.immuneBlocks());
                        if (Float.compare(vanilla, captured) != 0) {
                            helper.fail("wind charge block rule differs for "
                                    + net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block)
                                    + ": vanilla=" + vanilla + " captured=" + captured);
                        }
                    }
                })
                .thenExecute(helper::succeed);
    }

    private static void expectImmune(WindChargeExplosionRules.BlockRules rules, Block block) {
        for (Block candidate : rules.immuneBlocks()) {
            if (candidate == block) return;
        }
        throw new IllegalStateException("expected immune block " + block + " in captured tag");
    }

    private static void assertStats(long expectedBlasts, long expectedVictims) {
        List<String> lines = ExplosionStats.lines();
        String blasts = lines.get(0);
        long blockBlasts = Long.parseLong(between(blasts, "block=", " "));
        long entityBlasts = Long.parseLong(between(blasts, "entity=", ","));
        if (blockBlasts != expectedBlasts || entityBlasts != expectedBlasts) {
            throw new IllegalStateException("expected " + expectedBlasts + " blasts, got "
                    + blasts);
        }
        if (!blasts.contains("serial fallbacks: block=0 entity=0")) {
            throw new IllegalStateException("unexpected serial fallback: " + blasts);
        }

        String victims = lines.get(1);
        long total = Long.parseLong(between(victims, "total=", " "));
        if (total != expectedVictims) {
            throw new IllegalStateException("expected " + expectedVictims
                    + " victim instances, got " + victims);
        }
        String units = lines.get(2);
        long unitCount = Long.parseLong(between(units, "units: ", " "));
        if (unitCount != expectedVictims) {
            throw new IllegalStateException("expected one unit per victim instance, got " + units);
        }
    }

    private static String between(String line, String start, String end) {
        int from = line.indexOf(start);
        int to = line.indexOf(end, from + start.length());
        if (from < 0 || to < 0) throw new IllegalStateException("unexpected stats line: " + line);
        return line.substring(from + start.length(), to);
    }
}

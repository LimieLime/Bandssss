package nan;

import com.mojang.authlib.GameProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.util.Mth;
import net.minecraft.util.Unit;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A server-side fake player driven by NanArmy. */
public class NanPlayer extends ServerPlayer {
    public enum Role { HUNTER, GUARD, ARCHER }

    /** Guards and archers (when meleeing) only fight things this close to the summoner. */
    public static final double GUARD_RANGE = 7.0;
    /** Archers will shoot things this close to the summoner. */
    public static final double ARCHER_RANGE = 24.0;

    public final UUID armyId;
    public NanArmy army;
    public Role role = Role.HUNTER;
    public volatile LivingEntity target;
    public volatile Vec3 home;
    /** Position of whoever this Nan protects (summoner or an ally). */
    public volatile Vec3 ward;
    public boolean dying;
    public boolean queued;
    public boolean removedFlag;
    public final double jitterA = (Math.random() - 0.5) * 0.35;
    public final double jitterR = (Math.random() - 0.5) * 0.8;

    // fight / food
    private int windup;
    private int eatCooldown;
    private int lastHit;
    private int lastShot;
    private boolean eating;
    protected int wantSlot;

    // spawn position fix (login mods like to yank fake players to spawn)
    private Vec3 spawnPos;
    protected int spawnFix = 40;
    private boolean loginDone;

    // navigation
    private List<BlockPos> path;
    private int pathIdx;
    private BlockPos pathGoal;
    private int nextPathTick;
    private boolean pathFailed;
    private Vec3 lastPos;
    private int stuckTicks;

    // mining / pillaring
    private BlockPos mining;
    private int mineProgress;
    private int mineNeeded;
    private boolean miningTick;
    private BlockPos pillarBase;
    private boolean pillarTick;

    protected NanPlayer(MinecraftServer server, ServerLevel level, GameProfile profile, UUID armyId) {
        super(server, level, profile, ClientInformation.createDefault());
        this.armyId = armyId;
    }

    public static NanPlayer spawn(MinecraftServer server, ServerLevel level, Vec3 pos, NanArmy army, Role role) {
        GameProfile profile = NanMod.config().profile(UUID.randomUUID());
        NanPlayer n = new NanPlayer(server, level, profile, army.id);
        n.army = army;
        n.role = role;
        join(server, level, pos, n, profile);
        return n;
    }

    protected static void join(MinecraftServer server, ServerLevel level, Vec3 pos, NanPlayer n, GameProfile profile) {
        n.spawnPos = pos;

        NanMod.silent = true;
        try {
            server.getPlayerList().placeNewPlayer(new FakeConnection(), n,
                    new CommonListenerCookie(profile, 0, n.clientInformation(), false));
        } finally {
            NanMod.silent = false;
        }
        n.gameMode.changeGameModeForPlayer(GameType.SURVIVAL);
        try {
            n.teleportTo(level, pos.x, pos.y + 0.1, pos.z, Set.of(), (float) (Math.random() * 360), 0f, true);
        } catch (Exception e) {
            e.printStackTrace();
        }
        if (n.distanceToSqr(pos.x, pos.y, pos.z) > 25) {
            n.setPos(pos.x, pos.y + 0.1, pos.z);
        }
        n.setHealth(n.getMaxHealth());
        n.equip();
        for (NanArmy.EffectSpec e : n.army == null ? List.<NanArmy.EffectSpec>of() : n.army.effects) {
            n.addEffect(new MobEffectInstance(e.effect(), MobEffectInstance.INFINITE_DURATION, e.amp(), false, false, false));
        }
    }

    public void onDeath() {
        queueRemoval();
    }

    public void queueRemoval() {
        dying = true;
        target = null;
        if (!queued) {
            queued = true;
            NanArmy.REMOVAL.add(this);
        }
    }

    // ---------- gear ----------

    private ItemStack gear(Item item, String... enchants) {
        ItemStack s = new ItemStack(item);
        var lookup = level().registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        for (String e : enchants) {
            final String want = "minecraft:" + e;
            lookup.listElements().filter(h -> h.getRegisteredName().equals(want)).findFirst()
                    .ifPresent(h -> s.enchant(h, h.value().getMaxLevel()));
        }
        s.set(DataComponents.UNBREAKABLE, Unit.INSTANCE);
        return s;
    }

    protected void equip() {
        setItemSlot(EquipmentSlot.HEAD, gear(Items.NETHERITE_HELMET, "protection", "unbreaking", "mending", "respiration", "aqua_affinity"));
        setItemSlot(EquipmentSlot.CHEST, gear(Items.NETHERITE_CHESTPLATE, "protection", "unbreaking", "mending"));
        setItemSlot(EquipmentSlot.LEGS, gear(Items.NETHERITE_LEGGINGS, "protection", "unbreaking", "mending"));
        setItemSlot(EquipmentSlot.FEET, gear(Items.NETHERITE_BOOTS, "protection", "feather_falling", "depth_strider", "soul_speed", "unbreaking", "mending"));
        setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.TOTEM_OF_UNDYING));

        getInventory().setItem(0, gear(Items.NETHERITE_SWORD, "sharpness", "unbreaking", "mending", "sweeping_edge", "fire_aspect", "looting"));
        getInventory().setItem(1, new ItemStack(Items.GOLDEN_APPLE, 64));
        getInventory().setItem(2, gear(Items.NETHERITE_AXE, "sharpness", "efficiency", "unbreaking", "mending"));
        getInventory().setItem(3, gear(Items.NETHERITE_PICKAXE, "efficiency", "unbreaking", "mending", "fortune"));
        getInventory().setItem(4, gear(Items.NETHERITE_SHOVEL, "efficiency", "unbreaking", "mending"));
        getInventory().setItem(5, gear(Items.NETHERITE_HOE, "efficiency", "unbreaking", "mending"));
        if (role == Role.ARCHER) {
            getInventory().setItem(6, gear(Items.BOW, "power", "infinity", "unbreaking", "punch"));
        }
        getInventory().setSelectedSlot(0);
    }

    /** Wear the same armor trims as the summoner so armies can be told apart. */
    void copyTrims(ServerPlayer owner) {
        for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            var trim = owner.getItemBySlot(slot).get(DataComponents.TRIM);
            if (trim != null) getItemBySlot(slot).set(DataComponents.TRIM, trim);
        }
    }

    // ---------- ticking ----------

    @Override
    public void tick() {
        if (!loginDone && tickCount >= 3) {
            loginDone = true;
            String pw = NanMod.config().loginPassword;
            if (pw != null && !pw.isBlank()) {
                try {
                    MinecraftServer srv = ((ServerLevel) level()).getServer();
                    srv.getCommands().performPrefixedCommand(createCommandSourceStack(), "register " + pw + " " + pw);
                    srv.getCommands().performPrefixedCommand(createCommandSourceStack(), "login " + pw);
                } catch (Exception ignored) {
                }
            }
        }
        if (spawnFix > 0 && spawnPos != null) {
            spawnFix--;
            if (distanceToSqr(spawnPos.x, spawnPos.y, spawnPos.z) > 25) {
                try {
                    teleportTo((ServerLevel) level(), spawnPos.x, spawnPos.y + 0.1, spawnPos.z, Set.of(), getYRot(), 0f, true);
                } catch (Exception e) {
                    setPos(spawnPos.x, spawnPos.y + 0.1, spawnPos.z);
                }
            }
        }
        if (!dying) {
            try {
                think();
            } catch (Exception ignored) {
            }
        }
        MinecraftServer server = ((ServerLevel) level()).getServer();
        if (server.getTickCount() % 10 == 0) {
            connection.resetPosition();
            ((ServerLevel) level()).getChunkSource().move(this);
        }
        try {
            super.tick();
            doTick();
        } catch (NullPointerException ignored) {
        }
    }

    protected void lookAt(Vec3 p) {
        double dx = p.x - getX();
        double dy = p.y - getEyeY();
        double dz = p.z - getZ();
        float yaw = (float) (Mth.atan2(dz, dx) * 57.29577951308232) - 90f;
        float pitch = (float) -(Mth.atan2(dy, Math.sqrt(dx * dx + dz * dz)) * 57.29577951308232);
        setYRot(yaw);
        setXRot(pitch);
        setYHeadRot(yaw);
        setYBodyRot(yaw);
    }

    protected void think() {
        zza = 0;
        xxa = 0;
        setJumping(false);
        wantSlot = 0;
        miningTick = false;
        pillarTick = false;
        if (tickCount % 100 == 0) getFoodData().setFoodLevel(20);
        if (isInWater() || isInLava()) setJumping(true);

        if (eating) {
            if (isUsingItem()) {
                setSprinting(false);
                return;
            }
            eating = false;
            getInventory().setSelectedSlot(0);
            eatCooldown = 60;
        }
        if (eatCooldown > 0) eatCooldown--;
        if (eatCooldown == 0 && getHealth() < 12f && !isUsingItem() && !getInventory().getItem(1).isEmpty()) {
            getInventory().setSelectedSlot(1);
            startUsingItem(InteractionHand.MAIN_HAND);
            eating = true;
            return;
        }

        LivingEntity t = target;
        if (t != null && (!t.isAlive() || t.level() != level() || (t instanceof NanPlayer enemy && enemy.dying))) {
            target = null;
            t = null;
        }

        if (t != null && role == Role.ARCHER && wantsToShoot(t)) {
            shoot(t);
        } else if (t != null && inRange(t)) {
            fight(t);
        } else {
            follow();
        }

        if (!miningTick) {
            mining = null;
            mineProgress = 0;
        }
        if (!pillarTick) pillarBase = null;
        getInventory().setSelectedSlot(wantSlot);
    }

    private boolean inRange(LivingEntity t) {
        if (role == Role.HUNTER || army == null) return true;
        return t.position().distanceTo(ward != null ? ward : army.ownerPos) <= GUARD_RANGE;
    }

    // ---------- combat ----------

    /** Chase = sprint jump (pathfinding). Close = short wind-up, then jump-crit spam. */
    protected void fight(LivingEntity t) {
        double d = distanceTo(t);
        if (d > 4.5) {
            windup = 0;
            navigate(t.position(), true, true);
            return;
        }

        lookAt(t.position().add(0, t.getBbHeight() * 0.5, 0));
        setSprinting(false);
        if (windup < 10) {
            windup++;
            zza = d > 2.5 ? 1f : 0.2f;
            return;
        }

        if (d > 2.6) zza = 1f;
        else if (d < 1.2) zza = -0.3f;
        setJumping(onGround());

        if (getAttackStrengthScale(0.5f) >= 0.95f && d <= 3.3) {
            boolean falling = !onGround() && fallDistance > 0 && getDeltaMovement().y < 0;
            if (falling || tickCount - lastHit > 14) {
                attack(t);
                swing(InteractionHand.MAIN_HAND);
                lastHit = tickCount;
            }
        }
    }

    /** Archers shoot when the enemy is too high to reach (or we can't path to it) and we can see it. */
    private boolean wantsToShoot(LivingEntity t) {
        double dy = t.getY() - getY();
        boolean high = dy > 3.0;
        boolean cantReach = pathFailed && distanceTo(t) > 4.5;
        if (!(high || cantReach)) return false;
        if (army != null && t.position().distanceTo(ward != null ? ward : army.ownerPos) > ARCHER_RANGE) return false;
        return distanceTo(t) <= 32 && hasLineOfSight(t);
    }

    protected void shoot(LivingEntity t) {
        setSprinting(false);
        wantSlot = 6;
        Vec3 aim = t.position().add(0, t.getBbHeight() * 0.6, 0);
        lookAt(aim);
        if (getInventory().getSelectedSlot() != 6) return;
        if (tickCount - lastShot < 20) return;
        lastShot = tickCount;

        ServerLevel lvl = (ServerLevel) level();
        var arrow = EntityType.ARROW.create(lvl, EntitySpawnReason.TRIGGERED);
        if (arrow == null) return;
        arrow.setOwner(this);
        arrow.setPos(getX(), getEyeY() - 0.1, getZ());
        double dx = aim.x - getX();
        double dz = aim.z - getZ();
        double dy = aim.y - arrow.getY();
        double hd = Math.sqrt(dx * dx + dz * dz);
        arrow.shoot(dx, dy + hd * 0.04, dz, 3.0f, 1.0f);
        arrow.setCritArrow(true);
        lvl.addFreshEntity(arrow);
        swing(InteractionHand.MAIN_HAND);
    }

    // ---------- movement ----------

    /** No target: walk to our spot around the summoner. Sprint-jump when we fall behind. */
    private void follow() {
        windup = 0;
        Vec3 h = home;
        if (h == null) {
            setSprinting(false);
            return;
        }
        double dx = h.x - getX();
        double dz = h.z - getZ();
        double hd = Math.sqrt(dx * dx + dz * dz);
        double dy = h.y - getY();
        if (hd <= 0.8 && Math.abs(dy) < 2.5) {
            setSprinting(false);
            return;
        }
        boolean far = hd > 7;
        boolean allowBreak = hd > 6 || Math.abs(dy) > 3;
        navigate(h, far, allowBreak);
    }

    private static boolean solidMineable(ServerLevel lvl, BlockPos pos) {
        if (!lvl.hasChunkAt(pos)) return false;
        BlockState s = lvl.getBlockState(pos);
        return !s.isAir()
                && !s.getCollisionShape(lvl, pos).isEmpty()
                && s.getDestroySpeed(lvl, pos) >= 0
                && !s.hasBlockEntity();
    }

    /**
     * Walk to goalPos along an A* path. If that fails (wall, or the goal is too high/low)
     * and allowBreak is on: mine through, pillar up with end stone, or dig down.
     */
    protected void navigate(Vec3 goalPos, boolean sprint, boolean allowBreak) {
        ServerLevel lvl = (ServerLevel) level();
        BlockPos goal = BlockPos.containing(goalPos);
        double dx = goalPos.x - getX();
        double dz = goalPos.z - getZ();
        double hd = Math.sqrt(dx * dx + dz * dz);
        double dy = goalPos.y - getY();

        if (lastPos != null && position().distanceToSqr(lastPos) < 0.0004) stuckTicks++;
        else stuckTicks = Math.max(0, stuckTicks - 2);
        lastPos = position();

        if (tickCount >= nextPathTick || pathGoal == null || pathGoal.distSqr(goal) > 9 || stuckTicks == 25) {
            if (NanPathing.budget > 0) {
                NanPathing.budget--;
                NanPathing.Result r = NanPathing.find(lvl, blockPosition(), goal);
                path = r.nodes();
                pathIdx = 0;
                pathGoal = goal;
                pathFailed = !r.complete();
                nextPathTick = tickCount + 30 + (int) (Math.random() * 20);
            } else {
                nextPathTick = tickCount + 2;
            }
        }

        boolean pathEnded = path == null || pathIdx >= path.size();
        boolean blocked = allowBreak && (pathFailed || stuckTicks > 40);
        if (blocked && (pathEnded || stuckTicks > 40) && handleBlocked(goalPos, hd, dy)) return;

        Vec3 wp = goalPos;
        if (path != null && pathIdx < path.size()) {
            Vec3 c = Vec3.atBottomCenterOf(path.get(pathIdx));
            if (Math.hypot(c.x - getX(), c.z - getZ()) < 0.6 && Math.abs(c.y - getY()) < 1.6) {
                pathIdx++;
                if (pathIdx < path.size()) c = Vec3.atBottomCenterOf(path.get(pathIdx));
            }
            if (pathIdx < path.size()) wp = c;
        }

        lookAt(new Vec3(wp.x, getEyeY(), wp.z));
        if (sprint) {
            setSprinting(true);
            zza = 1f;
            setJumping(onGround());
        } else {
            setSprinting(false);
            zza = 0.45f;
        }
        if (wp.y > getY() + 0.6 || horizontalCollision) setJumping(onGround());
    }

    private boolean handleBlocked(Vec3 goalPos, double hd, double dy) {
        setSprinting(false);
        if (dy > 2.5 && hd < 7) {
            pillar();
            return true;
        }
        if (dy < -2.5 && hd < 7) {
            return mineBelow();
        }
        return tunnel(goalPos);
    }

    private void pillar() {
        ServerLevel lvl = (ServerLevel) level();
        pillarTick = true;
        BlockPos feet = blockPosition();
        BlockPos ceiling = feet.above(2);
        if (solidMineable(lvl, ceiling)) {
            mineBlock(ceiling);
            return;
        }
        if (onGround()) {
            pillarBase = feet;
            setJumping(true);
        } else if (pillarBase != null && getY() >= pillarBase.getY() + 1.0) {
            BlockState st = lvl.getBlockState(pillarBase);
            if (army != null && (st.isAir() || st.canBeReplaced())) {
                army.placeBlock(lvl, pillarBase, Blocks.END_STONE.defaultBlockState());
            }
            pillarBase = pillarBase.above();
        }
    }

    private boolean mineBelow() {
        ServerLevel lvl = (ServerLevel) level();
        BlockPos below = blockPosition().below();
        if (solidMineable(lvl, below)) {
            mineBlock(below);
            return true;
        }
        return false;
    }

    private boolean tunnel(Vec3 goalPos) {
        ServerLevel lvl = (ServerLevel) level();
        double dx = goalPos.x - getX();
        double dz = goalPos.z - getZ();
        int sx = 0;
        int sz = 0;
        if (Math.abs(dx) >= Math.abs(dz)) sx = (int) Math.signum(dx);
        else sz = (int) Math.signum(dz);
        if (sx == 0 && sz == 0) return false;

        BlockPos aheadFeet = blockPosition().offset(sx, 0, sz);
        BlockPos aheadHead = aheadFeet.above();
        if (solidMineable(lvl, aheadHead)) {
            mineBlock(aheadHead);
            return true;
        }
        if (solidMineable(lvl, aheadFeet)) {
            mineBlock(aheadFeet);
            return true;
        }
        return false;
    }

    private void mineBlock(BlockPos pos) {
        ServerLevel lvl = (ServerLevel) level();
        BlockState st = lvl.getBlockState(pos);
        miningTick = true;
        wantSlot = 3;
        lookAt(Vec3.atCenterOf(pos));
        if (!pos.equals(mining)) {
            mining = pos;
            mineProgress = 0;
            mineNeeded = Mth.clamp((int) (st.getDestroySpeed(lvl, pos) * 3) + 2, 3, 60);
        }
        if (getInventory().getSelectedSlot() != 3) return;
        if (mineProgress % 3 == 0) swing(InteractionHand.MAIN_HAND);
        mineProgress++;
        if (mineProgress >= mineNeeded) {
            if (army != null) army.breakBlock(lvl, pos);
            mining = null;
            mineProgress = 0;
            nextPathTick = 0; // re-path now that something changed
        }
    }
}

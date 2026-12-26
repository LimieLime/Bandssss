package nan;

import com.mojang.authlib.GameProfile;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/** The body of a bandit. Everything worth saving lives in its record. */
public class Bandit extends NanPlayer {
    static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};

    Bandits.Rec rec;
    Bandits.Squad squad;

    private Bandit(MinecraftServer server, ServerLevel level, GameProfile profile) {
        super(server, level, profile, UUID.randomUUID());
    }

    static Bandit create(MinecraftServer server, ServerLevel level, Vec3 pos, Bandits.Squad squad, Bandits.Rec rec) {
        GameProfile profile = new GameProfile(UUID.randomUUID(), rec.name);
        Bandit b = new Bandit(server, level, profile);
        b.squad = squad;
        b.rec = rec;
        join(server, level, pos, b, profile);
        b.setHealth(Math.max(1f, rec.health));
        return b;
    }

    @Override
    protected void equip() {
        for (int i = 0; i < 4; i++) setItemSlot(ARMOR[i], Bandits.decode(level().registryAccess(), rec.gear[i]));
        getInventory().setItem(0, Bandits.decode(level().registryAccess(), rec.gear[4]));
        getInventory().setItem(6, Bandits.decode(level().registryAccess(), rec.gear[5]));
        getInventory().setSelectedSlot(0);
    }

    /** Killing a bandit drops its gear and everything it stole. */
    @Override
    public void onDeath() {
        if (!queued) {
            ServerLevel lvl = (ServerLevel) level();
            sweepLoot();
            for (int i = 0; i < 6; i++) {
                ItemStack s = Bandits.decode(lvl.registryAccess(), rec.gear[i]);
                if (!s.isEmpty()) spawnAtLocation(lvl, s);
            }
            for (var json : rec.loot) {
                ItemStack s = Bandits.decode(lvl.registryAccess(), json);
                if (!s.isEmpty()) spawnAtLocation(lvl, s);
            }
            rec.loot.clear();
            rec.dead = true;
        }
        super.onDeath();
    }

    /** Anything picked up off the ground counts as stolen. */
    private void sweepLoot() {
        for (int i = 1; i < 36; i++) {
            if (i == 6) continue;
            ItemStack s = getInventory().getItem(i);
            if (s.isEmpty()) continue;
            var json = Bandits.encode(level().registryAccess(), s);
            if (json != null) {
                rec.loot.add(json);
                getInventory().setItem(i, ItemStack.EMPTY);
            }
        }
    }

    @Override
    protected void think() {
        zza = 0;
        xxa = 0;
        setJumping(false);
        wantSlot = 0;
        if (isInWater() || isInLava()) setJumping(true);
        if (tickCount % 10 == 0) sweepLoot();

        LivingEntity t = squad.target;
        switch (squad.state) {
            case SNEAK -> {
                setShiftKeyDown(true);
                if (t != null) {
                    navigate(t.position(), false, false);
                    setSprinting(false);
                    zza = 0.3f;
                }
            }
            case FIGHT -> {
                stand();
                if (t != null) attackTarget(t);
            }
            case GUARD -> {
                stand();
                if (t != null) {
                    attackTarget(t);
                } else {
                    double a = (getId() % 8) * Math.PI / 4;
                    walkTo(new Vec3(squad.cx + 0.5 + Math.cos(a) * 3, squad.cy, squad.cz + 0.5 + Math.sin(a) * 3), false);
                }
            }
            case ASK -> {
                setSprinting(false);
                setShiftKeyDown(false);
                if (t != null) {
                    lookAt(t.getEyePosition());
                    if (squad.stateAge < 8) zza = -0.4f;
                }
            }
            case LINGER -> {
                setSprinting(false);
                setShiftKeyDown(true);
                if (t != null && distanceTo(t) < 7) flee(t);
                else if (t != null) lookAt(t.getEyePosition());
            }
            case FLEE -> {
                stand();
                if (t != null) flee(t);
            }
            case HAUL -> {
                stand();
                walkTo(new Vec3(squad.cx + 0.5, squad.cy, squad.cz + 0.5), true);
            }
        }
        getInventory().setSelectedSlot(wantSlot);
    }

    private void walkTo(Vec3 p, boolean sprint) {
        if (position().distanceTo(p) > 2) navigate(p, sprint, false);
        else setSprinting(false);
    }

    private void attackTarget(LivingEntity t) {
        if (rec.archer && distanceTo(t) > 6 && hasLineOfSight(t)) {
            shoot(t);
        } else if (squad.tactics && distanceTo(t) > 6) {
            double a = (getId() % 6) * Math.PI / 3;
            navigate(t.position().add(Math.cos(a) * 4, 0, Math.sin(a) * 4), true, false);
        } else {
            fight(t);
        }
    }

    private void stand() {
        setShiftKeyDown(false);
        if (tickCount > 10) spawnFix = 0;
    }

    private void flee(LivingEntity t) {
        Vec3 away = position().subtract(t.position()).multiply(1, 0, 1).normalize().scale(12);
        setShiftKeyDown(false);
        spawnFix = 0;
        navigate(position().add(away), true, false);
    }
}

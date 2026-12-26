package nan;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** One summoned army (one rod). Also holds the static manager. */
public final class NanArmy {
    public record EffectSpec(Holder<MobEffect> effect, int amp) {}

    private record Change(ServerLevel level, BlockPos pos, BlockState old, boolean placed) {}

    private static final class Pearl {
        final ThrownEnderpearl entity;
        final ServerLevel level;
        int age;
        Pearl(ThrownEnderpearl e, ServerLevel l) { entity = e; level = l; }
    }

    private static final String BASE_EFFECTS = "invisibility,strength:2,speed:2";
    private static final double SAFE_RADIUS = 2.5;
    private static final double SCAN_RADIUS = 60.0;
    private static final int MAX_CHANGES = 30000;

    /** summoner -> players they allied (one-way). Cleared on server restart. */
    static final Map<UUID, Set<UUID>> ALLIES = new HashMap<>();
    static final Map<UUID, NanArmy> ARMIES = new HashMap<>();
    static final ArrayDeque<NanPlayer> REMOVAL = new ArrayDeque<>();

    final UUID id;
    final UUID ownerId;
    final int total;
    final List<EffectSpec> effects;
    final int archerCount;
    final int guardCount;
    /** Updated every tick; Nan read it for guard/archer range checks. */
    Vec3 ownerPos = Vec3.ZERO;

    private int spawned;
    private int pending;
    private int age;
    private final List<NanPlayer> nans = new ArrayList<>();
    private final List<Pearl> pearls = new ArrayList<>();
    private final List<Change> changes = new ArrayList<>();
    private final Random rnd = new Random();

    private NanArmy(UUID id, UUID ownerId, int total, boolean archers, List<EffectSpec> effects) {
        this.id = id;
        this.ownerId = ownerId;
        this.total = total;
        this.pending = total;
        this.effects = effects;
        this.archerCount = archers ? Math.min(10, total / 3) : 0;
        this.guardCount = Math.min(5, (total - archerCount) / 2);
    }

    // ---------- API ----------

    public static void summon(ServerPlayer owner, UUID rodId, int amount, boolean archers, String extraEffects) {
        vanish(rodId);
        String all = extraEffects == null || extraEffects.isBlank() ? BASE_EFFECTS : BASE_EFFECTS + "," + extraEffects;
        NanArmy a = new NanArmy(rodId, owner.getUUID(), amount, archers, parseEffects(all));
        a.ownerPos = owner.position();
        ARMIES.put(rodId, a);
    }

    /** True if this army must never attack e: its summoner, an ally, or one of their Nan. */
    private boolean friendly(LivingEntity e) {
        UUID u = e instanceof NanPlayer np && np.army != null ? np.army.ownerId : e.getUUID();
        return u.equals(ownerId) || ALLIES.getOrDefault(ownerId, Set.of()).contains(u);
    }

    /** Summoner first, then online allies in the same world. */
    private List<ServerPlayer> wards(ServerPlayer owner) {
        List<ServerPlayer> out = new ArrayList<>();
        out.add(owner);
        for (UUID u : ALLIES.getOrDefault(ownerId, Set.of())) {
            ServerPlayer p = owner.level().getServer().getPlayerList().getPlayer(u);
            if (p != null && p.isAlive() && p.level() == owner.level()) out.add(p);
        }
        return out;
    }

    public static void vanish(UUID rodId) {
        NanArmy a = ARMIES.remove(rodId);
        if (a != null) a.dismiss();
    }

    public static List<EffectSpec> parseEffects(String s) {
        List<EffectSpec> out = new ArrayList<>();
        if (s == null || s.isBlank()) return out;
        for (String raw : s.split(",")) {
            String part = raw.trim().toLowerCase(Locale.ROOT);
            if (part.isEmpty()) continue;
            int amp = 0;
            String name = part;
            int colon = part.lastIndexOf(':');
            if (colon > 0 && part.substring(colon + 1).matches("\\d+")) {
                amp = Math.max(0, Integer.parseInt(part.substring(colon + 1)) - 1);
                name = part.substring(0, colon);
            }
            if (!name.contains(":")) name = "minecraft:" + name;
            final String wanted = name;
            Holder<MobEffect> h = BuiltInRegistries.MOB_EFFECT.listElements()
                    .filter(r -> r.getRegisteredName().equals(wanted))
                    .findFirst().orElse(null);
            if (h == null) throw new IllegalArgumentException("Unknown effect: " + wanted);
            out.add(new EffectSpec(h, amp));
        }
        return out;
    }

    // ---------- block changes (mined / placed by Nan, restored when they vanish) ----------

    void breakBlock(ServerLevel lvl, BlockPos pos) {
        BlockState old = lvl.getBlockState(pos);
        if (changes.size() < MAX_CHANGES) changes.add(new Change(lvl, pos.immutable(), old, false));
        lvl.destroyBlock(pos, false);
    }

    void placeBlock(ServerLevel lvl, BlockPos pos, BlockState state) {
        BlockState old = lvl.getBlockState(pos);
        if (changes.size() < MAX_CHANGES) changes.add(new Change(lvl, pos.immutable(), old, true));
        lvl.setBlock(pos, state, 3);
    }

    private void restoreChanges() {
        for (int i = changes.size() - 1; i >= 0; i--) {
            Change c = changes.get(i);
            try {
                if (!c.level().hasChunkAt(c.pos())) continue;
                BlockState now = c.level().getBlockState(c.pos());
                if (c.placed()) {
                    if (now.is(Blocks.END_STONE)) c.level().setBlock(c.pos(), c.old(), 3);
                } else if (now.isAir() || now.canBeReplaced()) {
                    c.level().setBlock(c.pos(), c.old(), 3);
                }
            } catch (Exception ignored) {
            }
        }
        changes.clear();
    }

    // ---------- manager ----------

    public static void tickAll(MinecraftServer server) {
        NanPathing.budget = 4;
        for (int i = 0; i < 250 && !REMOVAL.isEmpty(); i++) removeNow(server, REMOVAL.poll());
        if (ARMIES.isEmpty()) return;
        Iterator<NanArmy> it = ARMIES.values().iterator();
        while (it.hasNext()) {
            NanArmy a = it.next();
            if (!a.tick(server)) it.remove();
        }
    }

    public static void shutdown(MinecraftServer server) {
        for (NanArmy a : new ArrayList<>(ARMIES.values())) a.dismiss();
        ARMIES.clear();
        while (!REMOVAL.isEmpty()) removeNow(server, REMOVAL.poll());
    }

    private static void removeNow(MinecraftServer server, NanPlayer n) {
        if (n == null || n.removedFlag) return;
        n.removedFlag = true;
        UUID u = n.getUUID();
        try {
            server.getPlayerList().remove(n);
        } catch (Exception e) {
            n.discard();
        }
        cleanFiles(server, u);
    }

    /** Fake players still get playerdata/advancements/stats written on removal; clean those up. */
    private static void cleanFiles(MinecraftServer server, UUID u) {
        Path root = server.getWorldPath(LevelResource.ROOT);
        String[] dirs = {"playerdata", "players/data", "players/advancements", "players/stats", "advancements", "stats"};
        String[] exts = {".dat", ".dat_old", ".json"};
        for (String d : dirs) {
            for (String e : exts) {
                try {
                    Files.deleteIfExists(root.resolve(d).resolve(u + e));
                } catch (Exception ignored) {
                }
            }
        }
    }

    // ---------- per-army ----------

    private void dismiss() {
        for (Pearl p : pearls) p.entity.discard();
        pearls.clear();
        pending = 0;
        for (NanPlayer n : nans) n.queueRemoval();
        nans.clear();
        restoreChanges();
    }

    private boolean tick(MinecraftServer server) {
        ServerPlayer owner = server.getPlayerList().getPlayer(ownerId);
        if (owner == null || owner.isRemoved()) {
            dismiss();
            return false;
        }
        age++;
        ownerPos = owner.position();
        ServerLevel lvl = (ServerLevel) owner.level();
        dropPearls(owner, lvl);
        landPearls(server, owner);
        nans.removeIf(n -> n.dying || n.isRemoved());
        if (age % 5 == 0) updateHomes(owner);
        if (age % 10 == 0) retarget(owner, lvl);
        return true;
    }

    private void dropPearls(ServerPlayer owner, ServerLevel lvl) {
        if (pending <= 0) return;
        int perTick = Math.max(1, Math.min(60, total / 20));
        int n = Math.min(pending, perTick);
        for (int i = 0; i < n; i++) {
            ThrownEnderpearl p = new ThrownEnderpearl(EntityType.ENDER_PEARL, lvl);
            double x = owner.getX() + (rnd.nextDouble() - 0.5) * 6;
            double z = owner.getZ() + (rnd.nextDouble() - 0.5) * 6;
            double y = Math.min(owner.getY() + 32, lvl.getMaxY() - 2);
            p.setPos(x, y, z);
            double ang = rnd.nextDouble() * Math.PI * 2;
            double sp = 0.15 + rnd.nextDouble() * 0.75;
            p.setDeltaMovement(Math.cos(ang) * sp, -0.1 - rnd.nextDouble() * 0.2, Math.sin(ang) * sp);
            lvl.addFreshEntity(p);
            pearls.add(new Pearl(p, lvl));
        }
        pending -= n;
    }

    private void landPearls(MinecraftServer server, ServerPlayer owner) {
        Iterator<Pearl> it = pearls.iterator();
        while (it.hasNext()) {
            Pearl p = it.next();
            p.age++;
            if (p.entity.isRemoved() || !p.entity.isAlive()) {
                spawnNan(server, p.level, p.entity.position());
                it.remove();
            } else if (p.age > 300) {
                p.entity.discard();
                spawnNan(server, (ServerLevel) owner.level(), owner.position());
                it.remove();
            }
        }
    }

    private NanPlayer.Role nextRole() {
        int k = spawned++;
        if (k < archerCount) return NanPlayer.Role.ARCHER;
        if (k < archerCount + guardCount) return NanPlayer.Role.GUARD;
        return NanPlayer.Role.HUNTER;
    }

    private void spawnNan(MinecraftServer server, ServerLevel lvl, Vec3 pos) {
        try {
            NanPlayer n = NanPlayer.spawn(server, lvl, pos, this, nextRole());
            n.ward = ownerPos;
            ServerPlayer owner = server.getPlayerList().getPlayer(ownerId);
            if (owner != null) n.copyTrims(owner);
            nans.add(n);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private static int ringCapacity(double r) {
        return Math.max(6, (int) (2 * Math.PI * r / 2.0));
    }

    /**
     * Idle spots. Guards + archers hug the summoner on an inner ring, hunters stand on outer rings.
     */
    private void updateHomes(ServerPlayer owner) {
        List<ServerPlayer> wards = wards(owner);
        int[] inners = new int[wards.size()];
        int guardIdx = 0;
        int archerIdx = 0;
        int outerIdx = 0;
        for (NanPlayer n : nans) {
            boolean inner = n.role != NanPlayer.Role.HUNTER;
            // guards and archers are split evenly between summoner and allies
            int w = 0;
            if (n.role == NanPlayer.Role.GUARD) w = guardIdx++ % wards.size();
            else if (n.role == NanPlayer.Role.ARCHER) w = archerIdx++ % wards.size();
            ServerPlayer ward = wards.get(w);
            n.ward = ward.position();
            int idx = inner ? inners[w]++ : outerIdx++;
            double baseR = inner ? 3.8 : 7.0;

            int layer = 0;
            double r = baseR;
            int cap = ringCapacity(r);
            while (idx >= cap) {
                idx -= cap;
                layer++;
                r = baseR + layer * 2.4;
                cap = ringCapacity(r);
            }
            double ang = idx * (2 * Math.PI / cap) + layer * 0.6 + n.jitterA;
            double rr = r + n.jitterR;
            n.home = new Vec3(ward.getX() + Math.cos(ang) * rr, ward.getY(), ward.getZ() + Math.sin(ang) * rr);

            if (n.target == null && (n.level() != owner.level() || n.distanceToSqr(ward) > 64 * 64)) {
                try {
                    n.teleportTo((ServerLevel) owner.level(), n.home.x, n.home.y, n.home.z, Set.of(), n.getYRot(), 0f, true);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private boolean recent(ServerPlayer owner, int ts) {
        return owner.tickCount - ts < 200;
    }

    private static double nearest(List<ServerPlayer> wards, LivingEntity t) {
        double best = Double.MAX_VALUE;
        for (ServerPlayer w : wards) best = Math.min(best, t.distanceTo(w));
        return best;
    }

    private void retarget(ServerPlayer owner, ServerLevel lvl) {
        List<ServerPlayer> wards = wards(owner);
        Set<LivingEntity> found = new LinkedHashSet<>();

        // players, including enemy Nan
        for (ServerPlayer p : lvl.players()) {
            if (friendly(p) || p.isSpectator() || p.isCreative() || !p.isAlive()) continue;
            if (p instanceof NanPlayer np && np.dying) continue;
            double d = nearest(wards, p);
            if (d <= SCAN_RADIUS && d > SAFE_RADIUS) found.add(p);
        }

        for (ServerPlayer w : wards) {
            AABB box = w.getBoundingBox().inflate(SCAN_RADIUS);
            found.addAll(lvl.getEntitiesOfClass(Mob.class, box, m -> m.isAlive() && agro(m, wards)));

            // whoever hurt them or got hurt by them, even inside the safe zone
            LivingEntity hb = w.getLastHurtByMob();
            if (hb != null && hb.isAlive() && !friendly(hb) && recent(w, w.getLastHurtByMobTimestamp())) found.add(hb);
            LivingEntity hm = w.getLastHurtMob();
            if (hm != null && hm.isAlive() && !friendly(hm) && recent(w, w.getLastHurtMobTimestamp())) found.add(hm);
        }

        if (found.isEmpty()) {
            for (NanPlayer n : nans) n.target = null;
            return;
        }

        // closer targets first
        List<LivingEntity> targets = new ArrayList<>(found);
        targets.sort(Comparator.comparingDouble(t -> nearest(wards, t)));

        List<NanPlayer> hunters = new ArrayList<>();
        for (NanPlayer n : nans) if (n.role == NanPlayer.Role.HUNTER) hunters.add(n);
        assignEven(hunters, targets);

        // guards and archers only care about targets near whoever they're protecting
        for (ServerPlayer w : wards) {
            List<NanPlayer> guards = new ArrayList<>();
            List<NanPlayer> archers = new ArrayList<>();
            for (NanPlayer n : nans) {
                if (n.ward == null || n.ward.distanceToSqr(w.position()) > 4) continue;
                if (n.role == NanPlayer.Role.GUARD) guards.add(n);
                else if (n.role == NanPlayer.Role.ARCHER) archers.add(n);
            }

            List<LivingEntity> near = new ArrayList<>();
            List<LivingEntity> shootable = new ArrayList<>();
            for (LivingEntity t : targets) {
                if (t.distanceTo(w) <= NanPlayer.GUARD_RANGE) near.add(t);
                if (t.distanceTo(w) <= NanPlayer.ARCHER_RANGE) shootable.add(t);
            }
            assignEven(guards, near);
            shootable.sort(Comparator
                    .comparingInt((LivingEntity t) -> t.getY() - w.getY() > 3.0 ? 0 : 1)
                    .thenComparingDouble(t -> t.distanceToSqr(w)));
            assignEven(archers, shootable);
        }
    }

    /** n Nan over t targets: 10 Nan: 1 target = 10, 2 = 5/5, 3 = 3/3/4. */
    private static void assignEven(List<NanPlayer> ns, List<LivingEntity> ts) {
        if (ts.isEmpty()) {
            for (NanPlayer n : ns) n.target = null;
            return;
        }
        int n = ns.size();
        int t = ts.size();
        int base = n / t;
        for (int i = 0; i < n; i++) {
            int ti = base == 0 ? i : Math.min(t - 1, i / base);
            ns.get(i).target = ts.get(ti);
        }
    }

    private boolean agro(Mob m, List<ServerPlayer> wards) {
        LivingEntity tg = m.getTarget();
        if (tg instanceof ServerPlayer sp && wards.contains(sp)) return true;
        return tg instanceof NanPlayer np && np.armyId.equals(id);
    }
}

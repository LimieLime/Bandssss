package nan;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.serialization.JsonOps;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Raids, camps, loot hauling and saving. */
public final class Bandits {
    enum State { SNEAK, FIGHT, ASK, LINGER, FLEE, HAUL, GUARD }
    enum Threat { WEAK, MID, MID_HIGH, HIGH }
    enum Kind { RAID, CAMP, HAUL }

    static final class Rec {
        String name;
        boolean leader, archer, dead;
        double x, y, z;
        float health = 20;
        JsonElement[] gear = new JsonElement[6];
        List<JsonElement> loot = new ArrayList<>();
        transient Bandit body;
    }

    static final class Squad {
        Kind kind;
        State state;
        String dim;
        String targetId;
        int cx, cy, cz;
        boolean built, asked, tactics;
        Threat judged;
        int age, stateAge;
        List<Rec> members = new ArrayList<>();
        List<JsonElement> pending = new ArrayList<>();
        transient LivingEntity target;

        void go(State s) {
            if (state != s) {
                state = s;
                stateAge = 0;
            }
        }

        BlockPos center() {
            return new BlockPos(cx, cy, cz);
        }
    }

    static final class Data {
        List<Squad> squads = new ArrayList<>();
        int raidMinutes = 30;
        long savedAt;
        boolean disabled;
    }

    private static final String[] NAMES = {
            "Banditking", "Codmaster", "xX_Looter_Xx", "StabbyJoe", "LootGoblin", "ToteTaker",
            "SneakyPete", "DiamondDan", "YoinkLord", "Mugsy", "RatKing77", "NotABandit",
            "Pickpocket", "GrabNGo", "CopperCarl", "ShadyShawn", "TreeHider", "MineNowMine"
    };
    private static final Random RND = new Random();
    private static final Gson GSON = new Gson();
    private static final Map<UUID, Integer> LAST_RAID = new HashMap<>();
    private static final double NEAR = 96;
    private static Data data = new Data();

    // ---------- setup ----------

    public static void register(CommandDispatcher<CommandSourceStack> d) {
        d.register(Commands.literal("bandit")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("off").executes(c -> toggle(c.getSource(), true)))
                .then(Commands.literal("on").executes(c -> toggle(c.getSource(), false)))
                .then(Commands.literal("rate")
                        .then(Commands.argument("minutes", IntegerArgumentType.integer(1, 1000))
                                .executes(c -> {
                                    data.raidMinutes = IntegerArgumentType.getInteger(c, "minutes");
                                    save(c.getSource().getServer());
                                    c.getSource().sendSuccess(() -> Component.literal(
                                            "Raids about every " + data.raidMinutes + " minutes per player"), true);
                                    return 1;
                                })))
                .then(Commands.literal("camp")
                        .executes(c -> {
                            if (data.disabled) return refuse(c.getSource());
                            ServerPlayer p = c.getSource().getPlayerOrException();
                            Vec3 at = p.position().add(p.getViewVector(1f).multiply(1, 0, 1).normalize().scale(20));
                            newCamp((ServerLevel) p.level(), BlockPos.containing(at));
                            c.getSource().sendSuccess(() -> Component.literal("Camp placed ahead of you"), false);
                            return 1;
                        }))
                .then(Commands.argument("player", EntityArgument.player())
                        .executes(c -> {
                            if (data.disabled) return refuse(c.getSource());
                            ServerPlayer p = EntityArgument.getPlayer(c, "player");
                            if (raid(c.getSource().getServer(), p)) return 1;
                            c.getSource().sendFailure(Component.literal("Couldn't raid them (already raided, or no room)"));
                            return 0;
                        })));
    }

    private static int refuse(CommandSourceStack src) {
        src.sendFailure(Component.literal("Bandits are off. Use /bandit on"));
        return 0;
    }

    /** Off: every bandit disappears and nothing new spawns. Camps and stolen loot are kept. */
    private static int toggle(CommandSourceStack src, boolean off) {
        data.disabled = off;
        if (off) {
            for (Squad s : data.squads) s.members.forEach(Bandits::despawn);
            data.squads.removeIf(s -> s.kind == Kind.RAID && s.members.stream().allMatch(r -> r.loot.isEmpty()));
        }
        save(src.getServer());
        src.sendSuccess(() -> Component.literal("Bandits are now " + (off ? "OFF" : "ON")), true);
        return 1;
    }

    /** Called once from NanMod. */
    public static void init() {
        ServerLifecycleEvents.SERVER_STARTED.register(Bandits::load);
        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> answer(sender, message.signedContent()));
    }

    private static Path file(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("bandits.json");
    }

    private static void load(MinecraftServer server) {
        data = new Data();
        LAST_RAID.clear();
        try {
            if (Files.exists(file(server))) {
                Data d = GSON.fromJson(Files.readString(file(server)), Data.class);
                if (d != null) data = d;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        // thieves kept walking while the server was off
        if (data.savedAt > 0) {
            double blocks = (System.currentTimeMillis() - data.savedAt) / 1000.0 * 4;
            for (Squad s : data.squads) {
                if (s.kind == Kind.HAUL) s.members.forEach(r -> advance(s, r, blocks));
            }
        }
    }

    private static void save(MinecraftServer server) {
        try {
            for (Squad s : data.squads) s.members.forEach(Bandits::remember);
            data.savedAt = System.currentTimeMillis();
            Files.writeString(file(server), GSON.toJson(data));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static void shutdown(MinecraftServer server) {
        save(server);
        for (Squad s : data.squads) s.members.forEach(Bandits::despawn);
    }

    // ---------- items ----------

    static JsonElement encode(HolderLookup.Provider reg, ItemStack s) {
        if (s.isEmpty()) return null;
        return ItemStack.CODEC.encodeStart(reg.createSerializationContext(JsonOps.INSTANCE), s).result().orElse(null);
    }

    static ItemStack decode(HolderLookup.Provider reg, JsonElement json) {
        if (json == null || json.isJsonNull()) return ItemStack.EMPTY;
        return ItemStack.CODEC.parse(reg.createSerializationContext(JsonOps.INSTANCE), json).result().orElse(ItemStack.EMPTY);
    }

    private static ItemStack enchant(HolderLookup.Provider reg, Item item, String id, int lvl) {
        ItemStack s = new ItemStack(item);
        String want = "minecraft:" + id;
        reg.lookupOrThrow(Registries.ENCHANTMENT).listElements()
                .filter(h -> h.getRegisteredName().equals(want)).findFirst()
                .ifPresent(h -> s.enchant(h, lvl));
        return s;
    }

    private static Rec roll(HolderLookup.Provider reg, String name, boolean leader, boolean archer) {
        Rec r = new Rec();
        r.name = name;
        r.leader = leader;
        r.archer = archer;
        Item[] copper = {Items.COPPER_HELMET, Items.COPPER_CHESTPLATE, Items.COPPER_LEGGINGS, Items.COPPER_BOOTS};
        Item[] iron = {Items.IRON_HELMET, Items.IRON_CHESTPLATE, Items.IRON_LEGGINGS, Items.IRON_BOOTS};
        Item[] diamond = {Items.DIAMOND_HELMET, Items.DIAMOND_CHESTPLATE, Items.DIAMOND_LEGGINGS, Items.DIAMOND_BOOTS};
        Item[] netherite = {Items.NETHERITE_HELMET, Items.NETHERITE_CHESTPLATE, Items.NETHERITE_LEGGINGS, Items.NETHERITE_BOOTS};
        double roll = RND.nextDouble();
        Item[] set;
        ItemStack weapon;
        double chance = 1;
        boolean shiny = false;
        if (leader) {
            set = roll < 0.75 ? diamond : iron;
            shiny = true;
            weapon = enchant(reg, Items.DIAMOND_SWORD, "sharpness", roll < 0.75 ? 3 : 1);
        } else if (roll < 0.60) {
            set = copper;
            chance = 0.35;
            weapon = new ItemStack(RND.nextBoolean() ? Items.STONE_SWORD : Items.COPPER_SWORD);
        } else if (roll < 0.92) {
            set = iron;
            chance = 0.7;
            weapon = new ItemStack(Items.IRON_SWORD);
        } else {
            set = diamond;
            chance = 0.7;
            shiny = true;
            weapon = enchant(reg, Items.DIAMOND_SWORD, "sharpness", 2);
        }
        int rare = leader && RND.nextDouble() < 0.08 ? RND.nextInt(5) : -1;
        for (int i = 0; i < 4; i++) {
            if (RND.nextDouble() > chance) continue;
            Item item = i == rare ? netherite[i] : set[i];
            r.gear[i] = encode(reg, shiny ? enchant(reg, item, "protection", 2) : new ItemStack(item));
        }
        r.gear[4] = encode(reg, rare == 4 ? new ItemStack(Items.NETHERITE_SWORD) : weapon);
        if (archer) r.gear[5] = encode(reg, new ItemStack(Items.BOW));
        return r;
    }

    private static List<String> freeNames(MinecraftServer server) {
        List<String> names = new ArrayList<>(List.of(NAMES));
        for (Squad s : data.squads) for (Rec r : s.members) names.remove(r.name);
        names.removeIf(n -> server.getPlayerList().getPlayerByName(n) != null);
        Collections.shuffle(names, RND);
        return names;
    }

    // ---------- creating squads ----------

    private static boolean real(ServerPlayer p) {
        return !(p instanceof NanPlayer) && !p.isSpectator();
    }

    private static boolean playerNear(ServerLevel lvl, double x, double z, double range) {
        for (ServerPlayer p : lvl.players()) {
            if (real(p) && Math.hypot(p.getX() - x, p.getZ() - z) < range) return true;
        }
        return false;
    }

    static boolean raid(MinecraftServer server, ServerPlayer t) {
        if (t instanceof NanPlayer) return false;
        String id = t.getUUID().toString();
        for (Squad s : data.squads) if (s.kind == Kind.RAID && id.equals(s.targetId)) return false;

        ServerLevel lvl = (ServerLevel) t.level();
        List<String> names = freeNames(server);
        int size = Math.min(names.size(), 3 + RND.nextInt(3));
        Squad squad = new Squad();
        squad.kind = Kind.RAID;
        squad.state = State.SNEAK;
        squad.dim = lvl.dimension().toString();
        squad.targetId = id;
        squad.target = t;
        for (int i = 0; i < size; i++) {
            Vec3 pos = hiddenSpot(lvl, t);
            if (pos == null) continue;
            boolean leader = squad.members.isEmpty();
            Rec r = roll(lvl.registryAccess(), names.get(i), leader, !leader && size >= 4 && squad.members.size() == 1);
            r.x = pos.x;
            r.y = pos.y;
            r.z = pos.z;
            if (spawn(server, lvl, squad, r)) {
                squad.members.add(r);
                server.getPlayerList().broadcastSystemMessage(
                        Component.translatable("multiplayer.player.joined", r.name).withStyle(ChatFormatting.YELLOW), false);
            }
        }
        if (squad.members.isEmpty()) return false;
        data.squads.add(squad);
        LAST_RAID.put(t.getUUID(), server.getTickCount());
        return true;
    }

    private static Squad newCamp(ServerLevel lvl, BlockPos at) {
        MinecraftServer server = lvl.getServer();
        Squad s = new Squad();
        s.kind = Kind.CAMP;
        s.state = State.GUARD;
        s.dim = lvl.dimension().toString();
        s.cx = at.getX();
        s.cy = at.getY();
        s.cz = at.getZ();
        List<String> names = freeNames(server);
        int size = Math.min(names.size(), 3 + RND.nextInt(2));
        for (int i = 0; i < size; i++) {
            Rec r = roll(lvl.registryAccess(), names.get(i), i == 0, i == 1);
            r.x = s.cx + 0.5 + RND.nextInt(5) - 2;
            r.y = s.cy;
            r.z = s.cz + 0.5 + RND.nextInt(5) - 2;
            s.members.add(r);
        }
        data.squads.add(s);
        return s;
    }

    private static Vec3 hiddenSpot(ServerLevel lvl, ServerPlayer t) {
        Vec3 look = t.getViewVector(1f);
        double back = Math.atan2(-look.z, -look.x);
        Vec3 fallback = null;
        for (int tries = 0; tries < 40; tries++) {
            double a = back + (RND.nextDouble() - 0.5) * 2.4;
            double d = 12 + RND.nextDouble() * 8;
            BlockPos base = BlockPos.containing(t.getX() + Math.cos(a) * d, t.getY(), t.getZ() + Math.sin(a) * d);
            for (int dy = 6; dy >= -6; dy--) {
                BlockPos p = base.above(dy);
                if (!NanPathing.passable(lvl, p) || !NanPathing.passable(lvl, p.above())) continue;
                if (lvl.getBlockState(p.below()).getCollisionShape(lvl, p.below()).isEmpty()) continue;
                Vec3 spot = Vec3.atBottomCenterOf(p);
                HitResult hit = lvl.clip(new ClipContext(t.getEyePosition(), spot.add(0, 1.2, 0),
                        ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, t));
                if (hit.getType() != HitResult.Type.MISS) return spot;
                if (fallback == null) fallback = spot;
                break;
            }
        }
        return fallback;
    }

    // ---------- bodies ----------

    private static boolean spawn(MinecraftServer server, ServerLevel lvl, Squad s, Rec r) {
        try {
            r.body = Bandit.create(server, lvl, new Vec3(r.x, r.y, r.z), s, r);
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    private static void remember(Rec r) {
        if (r.body == null || r.body.dying) return;
        r.x = r.body.getX();
        r.y = r.body.getY();
        r.z = r.body.getZ();
        r.health = r.body.getHealth();
    }

    private static void despawn(Rec r) {
        if (r.body == null) return;
        remember(r);
        r.body.queueRemoval();
        r.body = null;
    }

    private static void advance(Squad s, Rec r, double blocks) {
        double dx = s.cx + 0.5 - r.x;
        double dz = s.cz + 0.5 - r.z;
        double d = Math.hypot(dx, dz);
        if (d <= blocks) {
            r.x = s.cx + 0.5;
            r.z = s.cz + 0.5;
            r.y = s.cy;
        } else {
            r.x += dx / d * blocks;
            r.z += dz / d * blocks;
        }
    }

    // ---------- ticking ----------

    public static void tickAll(MinecraftServer server) {
        if (data.disabled) return;
        int now = server.getTickCount();
        if (now % 1200 == 0) minute(server);
        for (Squad s : new ArrayList<>(data.squads)) {
            try {
                if (!tick(server, s)) data.squads.remove(s);
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        if (now % 600 == 0) save(server);
    }

    private static void minute(MinecraftServer server) {
        for (ServerPlayer p : new ArrayList<>(server.getPlayerList().getPlayers())) {
            if (!real(p) || p.isCreative()) continue;
            ServerLevel lvl = (ServerLevel) p.level();
            int cooldown = Math.min(20, data.raidMinutes) * 1200;
            int last = LAST_RAID.getOrDefault(p.getUUID(), -cooldown);
            int odds = Math.max(1, data.raidMinutes - cooldown / 1200);
            if (server.getTickCount() - last >= cooldown && RND.nextInt(odds) == 0) raid(server, p);

            // camps show up out in the world, never too close to each other
            boolean crowded = data.squads.stream().anyMatch(s -> s.kind == Kind.CAMP
                    && s.dim.equals(lvl.dimension().toString())
                    && Math.hypot(s.cx - p.getX(), s.cz - p.getZ()) < 400);
            if (!crowded && lvl == server.overworld() && RND.nextInt(10) == 0) {
                double a = RND.nextDouble() * Math.PI * 2;
                double d = 150 + RND.nextInt(150);
                newCamp(lvl, BlockPos.containing(p.getX() + Math.cos(a) * d, p.getY(), p.getZ() + Math.sin(a) * d));
            }
        }
    }

    private static ServerLevel level(MinecraftServer server, String dim) {
        for (ServerLevel l : server.getAllLevels()) if (l.dimension().toString().equals(dim)) return l;
        return null;
    }

    private static boolean tick(MinecraftServer server, Squad s) {
        ServerLevel lvl = level(server, s.dim);
        if (lvl == null) return false;
        boolean leaderDown = s.members.stream().anyMatch(r -> r.dead && r.leader);
        s.members.removeIf(r -> r.dead);
        for (Rec r : s.members) if (r.body != null && r.body.isRemoved()) r.body = null;

        if (s.kind == Kind.CAMP) return tickCamp(server, lvl, s);
        if (s.members.isEmpty()) return false;
        if (s.kind == Kind.HAUL) return tickHaul(server, lvl, s);
        return tickRaid(server, lvl, s, leaderDown);
    }

    private static boolean tickRaid(MinecraftServer server, ServerLevel lvl, Squad s, boolean leaderDown) {
        ServerPlayer t = server.getPlayerList().getPlayer(UUID.fromString(s.targetId));
        if (t == null) { // logged off: wait for them
            s.members.forEach(Bandits::despawn);
            return true;
        }
        s.target = t;
        if (!t.isAlive()) {
            steal(server, lvl, s, t);
            return false;
        }
        for (Rec r : s.members) {
            if (r.body == null && playerNear(lvl, r.x, r.z, NEAR)) spawn(server, lvl, s, r);
        }
        List<Bandit> bodies = bodies(s);
        boolean lost = t.isCreative() || t.isSpectator() || t.level() != lvl
                || (!bodies.isEmpty() && bodies.stream().allMatch(b -> b.distanceTo(t) > 80));
        s.age++;
        s.stateAge++;

        if (lost || leaderDown || s.age > 20 * 180) s.go(State.FLEE);
        if (s.state == State.FLEE) {
            if (lost || s.stateAge > 100) {
                leave(lvl, s);
                return false;
            }
            return true;
        }

        if (surrendered(lvl, t) && bodies.stream().anyMatch(b -> b.distanceTo(t) < 12)) {
            if (RND.nextDouble() < 0.15) {
                Bandit greedy = bodies.stream().min(Comparator.comparingDouble(b -> b.distanceTo(t))).orElse(null);
                if (greedy != null && greedy.distanceTo(t) < 4) greedy.attack(t);
            }
            steal(server, lvl, s, t);
            return false;
        }

        if (rodCheck(s, t, bodies)) return true;

        if (s.age % 10 == 0 || s.judged == null) {
            Threat now = assess(t);
            if (s.judged == null || now.ordinal() > s.judged.ordinal()) {
                s.judged = now;
                s.tactics = now != Threat.WEAK;
                double brave = now == Threat.HIGH ? 0.1 : now == Threat.MID_HIGH ? 0.5 : 1.0;
                if (RND.nextDouble() >= brave) s.go(State.LINGER);
            }
        }

        boolean attacked = bodies.stream().anyMatch(b -> b.hurtTime > 0);
        if (s.state == State.SNEAK) {
            boolean spotted = s.age > 20 && bodies.stream().anyMatch(b -> seenBy(t, b));
            boolean close = bodies.stream().anyMatch(b -> b.distanceTo(t) < 5);
            if (spotted || close || attacked || s.age > 20 * 30) s.go(State.FIGHT);
        } else if (s.state == State.LINGER) {
            if (bodies.stream().anyMatch(b -> b.hurtTime > 0 && b.distanceTo(t) < 5)) s.go(State.FIGHT);
            else if (s.stateAge > 200) s.go(State.FLEE);
        }
        return true;
    }

    private static boolean tickCamp(MinecraftServer server, ServerLevel lvl, Squad s) {
        boolean near = playerNear(lvl, s.cx, s.cz, NEAR);
        if (!near) {
            s.members.forEach(Bandits::despawn);
            return !s.members.isEmpty() || !s.pending.isEmpty();
        }
        if (!lvl.hasChunkAt(s.center())) return true;
        if (!s.built && !build(lvl, s)) { // bad spot: move it, keeping its bandits and loot
            double a = RND.nextDouble() * Math.PI * 2;
            s.cx += (int) (Math.cos(a) * 120);
            s.cz += (int) (Math.sin(a) * 120);
            for (Rec r : s.members) {
                r.x = s.cx + 0.5;
                r.z = s.cz + 0.5;
            }
            return true;
        }
        deposit(lvl, s);
        if (s.members.isEmpty()) return false; // camp wiped out, the chest stays
        for (Rec r : s.members) if (r.body == null) spawn(server, lvl, s, r);

        s.age++;
        s.stateAge++;
        if (s.age % 10 == 0 && s.state != State.ASK && s.state != State.LINGER) {
            Vec3 c = Vec3.atCenterOf(s.center());
            LivingEntity best = null;
            double bd = 20 * 20;
            List<LivingEntity> options = new ArrayList<>(lvl.getEntitiesOfClass(Monster.class,
                    new net.minecraft.world.phys.AABB(s.center()).inflate(16)));
            for (ServerPlayer p : lvl.players()) {
                if (!(p instanceof Bandit) && !p.isCreative() && !p.isSpectator()) options.add(p);
            }
            for (LivingEntity e : options) {
                double d = e.distanceToSqr(c);
                if (e.isAlive() && d < bd) {
                    best = e;
                    bd = d;
                }
            }
            s.target = best;
        }
        if (s.target != null && (!s.target.isAlive() || s.target.level() != lvl)) {
            s.target = null;
            s.go(State.GUARD);
        }
        if (s.target instanceof ServerPlayer p && rodCheck(s, p, bodies(s))) return true;
        if (s.state == State.LINGER && s.stateAge > 200) s.go(State.GUARD);
        if (s.state == State.LINGER && bodies(s).stream().anyMatch(b -> b.hurtTime > 0)) s.go(State.GUARD);
        if (s.age % 1200 == 0) s.asked = false;
        return true;
    }

    private static boolean tickHaul(MinecraftServer server, ServerLevel lvl, Squad s) {
        Squad camp = data.squads.stream().filter(c -> c.kind == Kind.CAMP && c.dim.equals(s.dim)
                && c.cx == s.cx && c.cz == s.cz).findFirst().orElse(null);
        if (camp == null) camp = nearestCamp(lvl, s.cx, s.cz);
        s.cx = camp.cx;
        s.cy = camp.cy;
        s.cz = camp.cz;
        for (Rec r : new ArrayList<>(s.members)) {
            if (r.body != null) remember(r);
            if (playerNear(lvl, r.x, r.z, NEAR)) {
                if (r.body == null) {
                    BlockPos p = BlockPos.containing(r.x, r.y, r.z);
                    if (!lvl.hasChunkAt(p)) continue;
                    r.y = lvl.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, p.getX(), p.getZ());
                    spawn(server, lvl, s, r);
                }
            } else {
                despawn(r);
                advance(s, r, 0.2);
            }
            if (Math.hypot(r.x - s.cx - 0.5, r.z - s.cz - 0.5) < 3) {
                despawn(r);
                camp.pending.addAll(r.loot);
                r.loot.clear();
                s.members.remove(r);
                if (camp.members.size() < 8) camp.members.add(r);
            }
        }
        return !s.members.isEmpty();
    }

    private static Squad nearestCamp(ServerLevel lvl, double x, double z) {
        Squad best = null;
        for (Squad s : data.squads) {
            if (s.kind == Kind.CAMP && s.dim.equals(lvl.dimension().toString())
                    && (best == null || Math.hypot(s.cx - x, s.cz - z) < Math.hypot(best.cx - x, best.cz - z))) best = s;
        }
        if (best != null) return best;
        double a = RND.nextDouble() * Math.PI * 2;
        return newCamp(lvl, BlockPos.containing(x + Math.cos(a) * 180, 80, z + Math.sin(a) * 180));
    }

    private static List<Bandit> bodies(Squad s) {
        List<Bandit> out = new ArrayList<>();
        for (Rec r : s.members) if (r.body != null && !r.body.dying) out.add(r.body);
        return out;
    }

    /** The squad heads home. */
    private static void leave(ServerLevel lvl, Squad s) {
        if (s.members.isEmpty()) return;
        Rec first = s.members.get(0);
        if (first.body != null) remember(first);
        Squad camp = nearestCamp(lvl, first.x, first.z);
        Squad haul = new Squad();
        haul.kind = Kind.HAUL;
        haul.state = State.HAUL;
        haul.dim = s.dim;
        haul.cx = camp.cx;
        haul.cy = camp.cy;
        haul.cz = camp.cz;
        haul.members = s.members;
        for (Rec r : haul.members) if (r.body != null) r.body.squad = haul;
        data.squads.add(haul);
    }

    private static void steal(MinecraftServer server, ServerLevel lvl, Squad s, ServerPlayer t) {
        if (s.members.isEmpty()) return;
        Rec thief = s.members.stream().min(Comparator.comparingDouble(
                r -> t.distanceToSqr(r.x, r.y, r.z))).get();
        if (t.level() == lvl) {
            for (ItemEntity item : lvl.getEntitiesOfClass(ItemEntity.class, t.getBoundingBox().inflate(8))) {
                JsonElement json = encode(lvl.registryAccess(), item.getItem());
                if (json != null) {
                    thief.loot.add(json);
                    item.discard();
                }
            }
        }
        leave(lvl, s);
    }

    private static boolean surrendered(ServerLevel lvl, ServerPlayer t) {
        for (int i = 0; i < t.getInventory().getContainerSize(); i++) {
            if (!t.getInventory().getItem(i).isEmpty()) return false;
        }
        return !lvl.getEntitiesOfClass(ItemEntity.class, t.getBoundingBox().inflate(8)).isEmpty();
    }

    // ---------- camp blocks ----------

    private static boolean build(ServerLevel lvl, Squad s) {
        int y = lvl.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, s.cx, s.cz);
        BlockPos c = new BlockPos(s.cx, y, s.cz);
        if (!lvl.getBlockState(c.below()).getFluidState().isEmpty()) return false; // no camps on water or lava
        if (nearPlayerBuild(lvl, c)) return false;
        s.cy = y;
        place(lvl, c, Blocks.CAMPFIRE);
        place(lvl, c.offset(3, 0, 0), Blocks.CHEST);
        place(lvl, c.offset(-3, 0, 2), Blocks.CRAFTING_TABLE);
        for (int side : new int[]{-4, 4}) { // two little tents
            for (int x = -1; x <= 1; x++) {
                place(lvl, c.offset(x - 1, 0, side), Blocks.BROWN_WOOL);
                place(lvl, c.offset(x - 1, 1, side), Blocks.BROWN_WOOL);
                place(lvl, c.offset(x - 1, 2, side - Integer.signum(side)), Blocks.BROWN_WOOL);
            }
        }
        for (Rec r : s.members) r.y = y;
        s.pending.add(encode(lvl.registryAccess(), new ItemStack(Items.BREAD, 4 + RND.nextInt(8))));
        s.pending.add(encode(lvl.registryAccess(), new ItemStack(Items.IRON_INGOT, 2 + RND.nextInt(6))));
        if (RND.nextDouble() < 0.2) s.pending.add(encode(lvl.registryAccess(), new ItemStack(Items.DIAMOND, 1 + RND.nextInt(3))));
        s.built = true;
        return true;
    }

    /** Lots of crafted blocks within 48 blocks means someone lives here. */
    private static boolean nearPlayerBuild(ServerLevel lvl, BlockPos c) {
        String[] signs = {"planks", "glass", "brick", "concrete", "torch", "lantern", "_bed", "chest", "furnace",
                "crafting_table", "_door", "_stairs", "_slab", "fence", "wool", "barrel", "anvil", "enchanting"};
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        int found = 0;
        for (int x = -48; x <= 48; x++) {
            for (int z = -48; z <= 48; z++) {
                p.set(c.getX() + x, c.getY(), c.getZ() + z);
                if (!lvl.hasChunkAt(p)) continue;
                for (int y = -16; y <= 16; y++) {
                    p.set(c.getX() + x, c.getY() + y, c.getZ() + z);
                    var state = lvl.getBlockState(p);
                    if (state.isAir()) continue;
                    String id = state.getBlock().toString();
                    for (String sign : signs) {
                        if (id.contains(sign)) {
                            if (++found >= 30) return true;
                            break;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static void place(ServerLevel lvl, BlockPos p, net.minecraft.world.level.block.Block block) {
        if (lvl.getBlockState(p).canBeReplaced()) lvl.setBlock(p, block.defaultBlockState(), 3);
    }

    /** Move stolen loot into the chest. A broken chest gets put back; overflow waits. */
    private static void deposit(ServerLevel lvl, Squad s) {
        if (s.pending.isEmpty()) return;
        BlockPos p = s.center().offset(3, 0, 0);
        if (!(lvl.getBlockEntity(p) instanceof ChestBlockEntity)) place(lvl, p, Blocks.CHEST);
        if (!(lvl.getBlockEntity(p) instanceof ChestBlockEntity chest)) return;
        for (int i = 0; i < chest.getContainerSize() && !s.pending.isEmpty(); i++) {
            if (chest.getItem(i).isEmpty()) chest.setItem(i, decode(lvl.registryAccess(), s.pending.remove(0)));
        }
        chest.setChanged();
    }

    // ---------- the orbital cannon question ----------

    private static boolean rodCheck(Squad s, ServerPlayer t, List<Bandit> bodies) {
        if (s.state == State.ASK) {
            if (bodies.stream().anyMatch(b -> b.hurtTime > 0)) {
                if (RND.nextBoolean()) randomReaction(s, t, bodies);
                else resume(s);
            } else if (s.stateAge > 160) {
                react(s, t, bodies, RND.nextBoolean());
            }
            if (s.kind == Kind.CAMP) return true;
            return s.state == State.ASK;
        }
        boolean rod = t.getMainHandItem().is(Items.FISHING_ROD) || t.getOffhandItem().is(Items.FISHING_ROD);
        if (!rod || s.asked || s.state == State.LINGER || bodies.stream().noneMatch(b -> b.distanceTo(t) < 16)) return false;
        s.asked = true;
        s.go(State.ASK);
        say(speaker(bodies), t, "is that an orbital cannon?");
        return true;
    }

    private static Bandit speaker(List<Bandit> bodies) {
        return bodies.stream().filter(b -> b.rec.leader).findFirst().orElse(bodies.get(0));
    }

    private static void say(Bandit b, ServerPlayer t, String text) {
        Component msg = Component.literal("<" + b.rec.name + "> " + text);
        for (ServerPlayer p : ((ServerLevel) t.level()).players()) {
            if (real(p) && p.distanceTo(t) < 48) p.sendSystemMessage(msg);
        }
    }

    private static void resume(Squad s) {
        s.go(s.kind == Kind.CAMP ? State.GUARD : State.FIGHT);
    }

    private static boolean weakArmor(ServerPlayer t) {
        double total = 0;
        for (var slot : Bandit.ARMOR) total += armor(t.getItemBySlot(slot));
        return total < 8;
    }

    private static void react(Squad s, ServerPlayer t, List<Bandit> bodies, boolean saidYes) {
        if (bodies.isEmpty()) return;
        Bandit who = speaker(bodies);
        if (RND.nextDouble() < 0.08) {
            say(who, t, RND.nextBoolean() ? "awh hell no" : "fuck no I'm out of here");
            s.go(State.LINGER);
        } else if (saidYes) {
            double backOff = weakArmor(t) ? 0.3 : 0.85;
            if (RND.nextDouble() < backOff) s.go(State.LINGER);
            else {
                say(who, t, "bros bluffing");
                resume(s);
            }
        } else if (RND.nextDouble() < 0.15) {
            say(who, t, "I ain't taking no chances bro");
            s.go(State.LINGER);
        } else {
            resume(s);
        }
    }

    private static void randomReaction(Squad s, ServerPlayer t, List<Bandit> bodies) {
        if (bodies.isEmpty()) return;
        Bandit who = speaker(bodies);
        int k = RND.nextInt(4);
        if (k == 0) say(who, t, "awh hell no");
        if (k == 1) say(who, t, "I ain't taking no chances bro");
        if (k == 2) say(who, t, "bros bluffing");
        if (k == 2) resume(s);
        else s.go(State.LINGER);
    }

    private static void answer(ServerPlayer sender, String text) {
        List<String> words = Arrays.asList(text.toLowerCase(Locale.ROOT).replace("'", "").split("[^a-z]+"));
        boolean no = words.stream().anyMatch(w -> List.of("no", "nah", "nope", "not", "isnt", "aint").contains(w));
        boolean yes = !no && words.stream().anyMatch(w -> List.of("yes", "ye", "yea", "yeah", "yep", "ya", "yuh", "yessir").contains(w));
        if (!no && !yes) return;
        for (Squad s : data.squads) {
            if (s.state == State.ASK && s.target == sender) react(s, sender, bodies(s), yes);
        }
    }

    private static boolean seenBy(ServerPlayer t, Bandit b) {
        Vec3 to = b.getEyePosition().subtract(t.getEyePosition());
        return to.length() < 20 && t.getViewVector(1f).dot(to.normalize()) > 0.75 && t.hasLineOfSight(b);
    }

        // ---------- threat ----------

    private static Threat assess(ServerPlayer t) {
        long backup = ((ServerLevel) t.level()).players().stream()
                .filter(p -> p != t && !(p instanceof Bandit) && p.isAlive() && p.distanceTo(t) < 16)
                .count();
        if (backup >= 3) return Threat.HIGH;

        double score = 0;
        for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            score += armor(t.getItemBySlot(slot));
        }
        score += Math.max(weapon(t.getMainHandItem()), weapon(t.getOffhandItem()));
        if (t.getMainHandItem().is(Items.TOTEM_OF_UNDYING) || t.getOffhandItem().is(Items.TOTEM_OF_UNDYING)) score += 2;

        if (score < 8) return Threat.WEAK;
        if (score < 12) return Threat.MID;
        if (score < 18) return Threat.MID_HIGH;
        return Threat.HIGH;
    }

    private static double armor(ItemStack s) {
        if (s.isEmpty() || s.is(Items.ELYTRA)) return 0;
        String id = s.getItem().toString();
        double v = id.contains("netherite") ? 4 : id.contains("diamond") ? 3 : id.contains("iron") ? 2
                : id.contains("leather") ? 0.5 : 1;
        return s.isEnchanted() ? v + 0.5 : v;
    }

    private static double weapon(ItemStack s) {
        if (s.isEmpty()) return 0;
        String id = s.getItem().toString();
        double v;
        if (s.is(Items.MACE)) v = 8;
        else if (s.is(Items.TNT_MINECART) || s.is(Items.END_CRYSTAL)) v = 6;
        else if (s.is(Items.BOW) || s.is(Items.CROSSBOW) || s.is(Items.TRIDENT)) v = 3;
        else if (id.endsWith("_sword") || id.endsWith("_axe")) {
            v = id.contains("netherite") ? 4 : id.contains("diamond") ? 3 : id.contains("iron") ? 2 : 1;
        } else return 0;
        return s.isEnchanted() ? v + 1 : v;
    }
}

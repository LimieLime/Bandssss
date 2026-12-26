package nan;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.util.Locale;

/**
 * /nan [amount] [yes|no archers] [inf] [effects]
 * effects = comma separated, e.g. resistance:2,fire_resistance,regeneration:3  (number = effect level)
 * "archer" is optional, so the old form  /nan 50 resistance:2  still works.
 */
public final class NanCommand {
    public static final int DEFAULT_AMOUNT = 30;
    public static final int MAX_AMOUNT = 5000;

    public static void register(CommandDispatcher<CommandSourceStack> d) {
        java.util.function.Predicate<CommandSourceStack> op = Commands.hasPermission(Commands.LEVEL_GAMEMASTERS);
        d.register(Commands.literal("nan")
                .executes(c -> {
                    if (!op.test(c.getSource())) {
                        c.getSource().sendFailure(Component.literal("Only operators can get a Nan Rod. Try /nan ally <player>"));
                        return 0;
                    }
                    return give(c, DEFAULT_AMOUNT, "");
                })
                .then(allyCommand("ally", true))
                .then(allyCommand("unally", false))
                .then(Commands.argument("amount", IntegerArgumentType.integer(1, MAX_AMOUNT))
                        .requires(op)
                        .executes(c -> give(c, IntegerArgumentType.getInteger(c, "amount"), ""))
                        .then(Commands.argument("options", StringArgumentType.greedyString())
                                .executes(c -> give(c,
                                        IntegerArgumentType.getInteger(c, "amount"),
                                        StringArgumentType.getString(c, "options"))))));
    }

    /** Usable by everyone: it only changes who YOUR Nan leave alone. */
    private static LiteralArgumentBuilder<CommandSourceStack> allyCommand(String name, boolean add) {
        return Commands.literal(name)
                .then(Commands.argument("player", StringArgumentType.word())
                        .suggests((c, b) -> SharedSuggestionProvider.suggest(c.getSource().getOnlinePlayerNames(), b))
                        .executes(c -> ally(c, StringArgumentType.getString(c, "player"), add)));
    }

    private static int ally(CommandContext<CommandSourceStack> c, String name, boolean add) throws CommandSyntaxException {
        CommandSourceStack src = c.getSource();
        ServerPlayer player = src.getPlayerOrException();
        ServerPlayer other = src.getServer().getPlayerList().getPlayerByName(name);
        if (other == null || other instanceof NanPlayer || other == player) {
            src.sendFailure(Component.literal("Pick another online player"));
            return 0;
        }
        var set = NanArmy.ALLIES.computeIfAbsent(player.getUUID(), k -> new java.util.HashSet<>());
        if (add) set.add(other.getUUID());
        else set.remove(other.getUUID());
        src.sendSuccess(() -> Component.literal(add
                ? "Your Nan will now protect " + name
                : name + " is no longer your ally"), false);
        return 1;
    }

    private static int give(CommandContext<CommandSourceStack> c, int amount, String options) throws CommandSyntaxException {
        CommandSourceStack src = c.getSource();
        ServerPlayer player = src.getPlayerOrException();

        boolean archers = false;
        boolean infinite = false;
        String trimmed = options.trim();
        String[] parts = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
        int i = 0;
        for (; i < parts.length; i++) {
            String p = parts[i].toLowerCase(Locale.ROOT);
            if (p.equals("yes") || p.equals("true") || p.equals("archer") || p.equals("archers")) archers = true;
            else if (p.equals("no") || p.equals("false")) archers = false;
            else if (p.equals("infinite") || p.equals("inf")) infinite = true;
            else break;
        }
        String effects = String.join("", java.util.Arrays.copyOfRange(parts, i, parts.length));

        try {
            NanArmy.parseEffects(effects);
        } catch (IllegalArgumentException e) {
            src.sendFailure(Component.literal(e.getMessage()));
            return 0;
        }
        final boolean withArchers = archers;
        final boolean isInfinite = infinite;
        player.getInventory().placeItemBackInInventory(NanRod.create(amount, withArchers, isInfinite, effects));
        src.sendSuccess(() -> Component.literal("Gave a Nan Rod (" + amount + " Nan"
                + (withArchers ? ", with archers" : "") + (isInfinite ? ", infinite" : "") + ")"), false);
        return 1;
    }
}

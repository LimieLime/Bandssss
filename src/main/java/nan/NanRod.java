package nan;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Unit;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** The rod is a plain fishing rod with custom data, so vanilla clients need nothing installed. */
public final class NanRod {
    private static final Map<UUID, Integer> LAST_USE = new HashMap<>();

    public static ItemStack create(int amount, boolean archers, boolean infinite, String effects) {
        CompoundTag t = new CompoundTag();
        t.putBoolean("nan_rod", true);
        t.putInt("amount", amount);
        t.putBoolean("archers", archers);
        t.putBoolean("infinite", infinite);
        t.putString("effects", effects);
        t.putString("rod_id", UUID.randomUUID().toString());
        t.putInt("phase", 0);

        ItemStack s = new ItemStack(Items.FISHING_ROD);
        s.set(DataComponents.CUSTOM_DATA, CustomData.of(t));
        s.set(DataComponents.CUSTOM_NAME, Component.literal("Nan Rod").withStyle(ChatFormatting.DARK_PURPLE));
        s.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        s.set(DataComponents.UNBREAKABLE, Unit.INSTANCE);
        return s;
    }

    public static InteractionResult onUse(Player player, Level level, InteractionHand hand) {
        if (!(player instanceof ServerPlayer sp)) return InteractionResult.PASS;
        ItemStack stack = sp.getItemInHand(hand);
        if (stack.getItem() != Items.FISHING_ROD) return InteractionResult.PASS;
        CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
        if (cd == null) return InteractionResult.PASS;
        CompoundTag t = cd.copyTag();
        if (!t.getBooleanOr("nan_rod", false)) return InteractionResult.PASS;

        // guard against double fire of the same click
        Integer last = LAST_USE.get(sp.getUUID());
        if (last != null && sp.tickCount >= last && sp.tickCount - last < 10) return InteractionResult.SUCCESS;
        LAST_USE.put(sp.getUUID(), sp.tickCount);

        UUID rodId;
        try {
            rodId = UUID.fromString(t.getStringOr("rod_id", ""));
        } catch (IllegalArgumentException e) {
            rodId = UUID.randomUUID();
        }

        if (t.getIntOr("phase", 0) == 0) {
            NanArmy.summon(sp, rodId,
                    t.getIntOr("amount", NanCommand.DEFAULT_AMOUNT),
                    t.getBooleanOr("archers", false),
                    t.getStringOr("effects", ""));
            t.putInt("phase", 1);
            stack.set(DataComponents.CUSTOM_DATA, CustomData.of(t));
        } else {
            NanArmy.vanish(rodId);
            if (t.getBooleanOr("infinite", false)) {
                t.putInt("phase", 0);
                stack.set(DataComponents.CUSTOM_DATA, CustomData.of(t));
            } else {
                stack.shrink(1);
            }
        }
        return InteractionResult.SUCCESS;
    }
}

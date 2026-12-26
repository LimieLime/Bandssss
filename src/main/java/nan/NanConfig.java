package nan;

import com.google.common.collect.ImmutableMultimap;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * config/nan.json
 * Paste the "value" and "signature" of a black skin (e.g. generated on mineskin.org) to give every Nan that skin.
 * Left empty = default Steve/Alex skins.
 */
public class NanConfig {
    public String skinValue = "";
    public String skinSignature = "";
    /** Password the Nan use to register/login with a login mod. Any 12+ character string works. */
    public String loginPassword = "NanBot-Login-Pw-9f3a";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static NanConfig load() {
        Path p = FabricLoader.getInstance().getConfigDir().resolve("nan.json");
        try {
            if (Files.exists(p)) {
                NanConfig c = GSON.fromJson(Files.readString(p), NanConfig.class);
                if (c != null) return c;
            }
            NanConfig c = new NanConfig();
            Files.writeString(p, GSON.toJson(c));
            return c;
        } catch (Exception e) {
            e.printStackTrace();
            return new NanConfig();
        }
    }

    public GameProfile profile(UUID id) {
        if (skinValue == null || skinValue.isBlank()) return new GameProfile(id, "Nan");
        Property prop = (skinSignature == null || skinSignature.isBlank())
                ? new Property("textures", skinValue)
                : new Property("textures", skinValue, skinSignature);
        return new GameProfile(id, "Nan", new PropertyMap(ImmutableMultimap.of("textures", prop)));
    }
}

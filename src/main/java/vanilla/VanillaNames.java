package vanilla;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Mojang-name to obfuscated-name translation for the 1.21.11 base.
 *
 * 26.x ships unobfuscated (net.minecraft.server.level.ServerPlayer and
 * friends), but 1.21.11 - the newest release that still runs on
 * Java 21 - ships obfuscated: only net.minecraft.server.Main and
 * MinecraftServer keep their names, everything else is a short code
 * (ServerPlayer = axg, PlayerList.placeNewPlayer = a, ...). The table
 * below is the subset of the official 1.21.11 server mappings this
 * code touches, extracted from piston-data server.txt
 * (sha1 5621e9253f05fd57872bbe7f8ddf5f9a7d525955).
 *
 * Reflection helpers always try the Mojang name first, so the same
 * code keeps working on an unobfuscated base; the obfuscated name is
 * only a fallback candidate. Member lookup is keyed by the declaring
 * class's Mojang name (recovered through the reverse class map), so
 * generic names like "remove" or "name" are never translated on
 * unrelated (netty / JDK) objects.
 */
final class VanillaNames {
    private VanillaNames() {
    }

    /** Mojang class name -> obfuscated class name (1.21.11). */
    private static final Map<String, String> CLASS_OBF = new HashMap<>();
    /** Obfuscated class name -> Mojang class name. */
    private static final Map<String, String> CLASS_MOJANG = new HashMap<>();
    /** "MojangClass#method" -> obfuscated method name. */
    private static final Map<String, String> METHOD_OBF = new HashMap<>();
    /** "MojangClass#field" -> obfuscated field name. */
    private static final Map<String, String> FIELD_OBF = new HashMap<>();
    /** "MojangClass#CONSTANT" -> obfuscated enum constant name. */
    private static final Map<String, String> ENUM_OBF = new HashMap<>();

    static {
        cls("net.minecraft.network.Connection", "wu");
        cls("net.minecraft.network.chat.Component", "yh");
        cls("net.minecraft.network.protocol.PacketFlow", "aaz");
        cls("net.minecraft.network.protocol.status.ServerStatus", "alq");
        cls("net.minecraft.network.protocol.status.ServerStatus$Players", "alq$b");
        cls("net.minecraft.server.level.ClientInformation", "awp");
        cls("net.minecraft.server.level.ParticleStatus", "awx");
        cls("net.minecraft.server.level.ServerLevel", "axf");
        cls("net.minecraft.server.level.ServerPlayer", "axg");
        cls("net.minecraft.server.network.CommonListenerCookie", "axu");
        cls("net.minecraft.server.network.ServerCommonPacketListenerImpl", "ayf");
        cls("net.minecraft.server.network.ServerConnectionListener", "ayh");
        cls("net.minecraft.server.network.ServerGamePacketListenerImpl", "ayi");
        cls("net.minecraft.server.players.NameAndId", "bbx");
        cls("net.minecraft.server.players.PlayerList", "bbz");
        cls("net.minecraft.util.Util", "bhs");
        cls("net.minecraft.world.entity.Entity", "cgk");
        cls("net.minecraft.world.entity.HumanoidArm", "chb");
        cls("net.minecraft.world.entity.player.Abilities", "ddi");
        cls("net.minecraft.world.entity.player.ChatVisiblity", "ddj");
        cls("net.minecraft.world.entity.player.Player", "ddm");
        cls("net.minecraft.world.level.GameType", "dwl");
        cls("net.minecraft.core.BlockPos", "is");
        cls("net.minecraft.core.Vec3i", "jy");
        cls("net.minecraft.world.level.storage.LevelData$RespawnData", "fne$a");

        String server = "net.minecraft.server.MinecraftServer";
        field(server, "status", "J");
        field(server, "serverThread", "ak");
        method(server, "overworld", "N");
        method(server, "getPlayerCount", "R");
        method(server, "getPlayerList", "aj");
        method(server, "getConnection", "ak");
        method(server, "invalidateStatus", "at");

        method("net.minecraft.server.level.ServerLevel", "getRespawnData", "C");
        String respawn = "net.minecraft.world.level.storage.LevelData$RespawnData";
        method(respawn, "pos", "b");
        method(respawn, "yaw", "d");
        method(respawn, "pitch", "e");
        method("net.minecraft.core.Vec3i", "getX", "u");
        method("net.minecraft.core.Vec3i", "getY", "v");
        method("net.minecraft.core.Vec3i", "getZ", "w");

        String playerList = "net.minecraft.server.players.PlayerList";
        method(playerList, "placeNewPlayer", "a");
        method(playerList, "remove", "b");
        method(playerList, "getPlayers", "t");
        method(playerList, "getMaxPlayers", "n");

        String listener = "net.minecraft.server.network.ServerConnectionListener";
        method(listener, "getConnections", "e");
        field(listener, "channels", "d");
        field(listener, "connections", "e");

        field("net.minecraft.network.Connection", "address", "l");
        field("net.minecraft.network.Connection", "channel", "k");

        String player = "net.minecraft.server.level.ServerPlayer";
        field(player, "connection", "g");
        field(player, "allowsListing", "du");
        method(player, "setGameMode", "a");
        method(player, "resetLastActionTime", "J");

        String basePlayer = "net.minecraft.world.entity.player.Player";
        method(basePlayer, "nameAndId", "gJ");
        method(basePlayer, "getAbilities", "gL");
        method(basePlayer, "getPlainTextName", "aq");
        method("net.minecraft.world.entity.Entity", "snapTo", "b");
        field("net.minecraft.world.entity.player.Abilities", "invulnerable", "a");

        String gameListener = "net.minecraft.server.network.ServerGamePacketListenerImpl";
        method(gameListener, "markClientLoaded", "x");
        field(gameListener, "awaitingPositionFromClient", "H");
        field(gameListener, "clientIsFloating", "K");
        field(gameListener, "aboveGroundTickCount", "L");
        String commonListener = "net.minecraft.server.network.ServerCommonPacketListenerImpl";
        field(commonListener, "keepAlivePending", "k");
        field(commonListener, "keepAliveTime", "j");
        field(commonListener, "closed", "n");
        field(commonListener, "latency", "o");

        method("net.minecraft.util.Util", "getMillis", "c");

        String nameAndId = "net.minecraft.server.players.NameAndId";
        method(nameAndId, "createOffline", "a");
        method(nameAndId, "id", "a");
        method(nameAndId, "name", "b");

        String status = "net.minecraft.network.protocol.status.ServerStatus";
        method(status, "description", "a");
        method(status, "players", "b");
        method(status, "version", "c");
        method(status, "favicon", "d");
        method(status, "enforcesSecureChat", "e");
        String players = "net.minecraft.network.protocol.status.ServerStatus$Players";
        method(players, "max", "a");
        method(players, "online", "b");
        method(players, "sample", "c");

        enumConst("net.minecraft.world.entity.player.ChatVisiblity", "FULL", "a");
        enumConst("net.minecraft.world.entity.HumanoidArm", "RIGHT", "b");
        enumConst("net.minecraft.server.level.ParticleStatus", "MINIMAL", "c");
        enumConst("net.minecraft.network.protocol.PacketFlow", "SERVERBOUND", "a");
        enumConst("net.minecraft.world.level.GameType", "SURVIVAL", "a");
    }

    private static void cls(String mojang, String obf) {
        CLASS_OBF.put(mojang, obf);
        CLASS_MOJANG.put(obf, mojang);
    }

    private static void method(String mojangClass, String name, String obf) {
        METHOD_OBF.put(mojangClass + "#" + name, obf);
    }

    private static void field(String mojangClass, String name, String obf) {
        FIELD_OBF.put(mojangClass + "#" + name, obf);
    }

    private static void enumConst(String mojangClass, String name, String obf) {
        ENUM_OBF.put(mojangClass + "#" + name, obf);
    }

    /** Obfuscated class name for a Mojang name, or null when unmapped. */
    static String obfuscatedClass(String mojangName) {
        return CLASS_OBF.get(mojangName);
    }

    /** Mojang class name for a runtime class, or null when unmapped. */
    static String mojangClass(Class<?> type) {
        String name = type.getName();
        if (CLASS_OBF.containsKey(name) || name.startsWith("net.minecraft.")) {
            return name;
        }
        return CLASS_MOJANG.get(name);
    }

    /**
     * Obfuscated method candidates for {@code name} on {@code type}
     * (hierarchy included), as [declaring runtime class name, obfuscated
     * name] pairs in lookup order. The declaring class matters: short
     * obfuscated names collide across the hierarchy (the listener's
     * keepAlivePending is field k in the superclass, but the subclass
     * also has an unrelated static final k), so a candidate must only
     * be looked up on the class that declares it.
     */
    static List<String[]> methodCandidates(Class<?> type, String name) {
        return candidates(type, name, METHOD_OBF);
    }

    /** Field-name counterpart of {@link #methodCandidates}. */
    static List<String[]> fieldCandidates(Class<?> type, String name) {
        return candidates(type, name, FIELD_OBF);
    }

    private static List<String[]> candidates(Class<?> type, String name,
                                             Map<String, String> table) {
        List<String[]> out = new ArrayList<>();
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            String mojang = mojangClass(current);
            if (mojang == null) continue;
            String obf = table.get(mojang + "#" + name);
            if (obf != null && !obf.equals(name)) {
                out.add(new String[]{current.getName(), obf});
            }
        }
        return out;
    }

    /** Obfuscated enum constant name, or null when unmapped. */
    static String enumConstant(String mojangClass, String constant) {
        return ENUM_OBF.get(mojangClass + "#" + constant);
    }
}

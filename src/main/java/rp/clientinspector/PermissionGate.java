package rp.clientinspector;

import com.mojang.authlib.GameProfile;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;

import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * The only class that references the permissions API (jar-in-jarred fabric-permissions-api 0.3.1).
 * Without a provider (LuckPerms etc.) the checks fall back to the given defaults.
 */
public final class PermissionGate {
	/** /clientinspector commands. Default: op level 2. */
	public static final String ADMIN = "clientinspector.admin";
	/** Receives in-game alerts. Default: op level 2. */
	public static final String ALERTS = "clientinspector.alerts";
	/** Never kicked or banned by Client Inspector (still logged and alerted). Default: nobody. */
	public static final String BYPASS = "clientinspector.bypass";

	/** The operator level that has the admin and alerts nodes without a permission provider. */
	private static final int OP_LEVEL = 2;

	private PermissionGate() {
	}

	public static Predicate<CommandSourceStack> admin() {
		return Permissions.require(ADMIN, OP_LEVEL);
	}

	public static boolean canSeeAlerts(ServerPlayer player) {
		return Permissions.check(player, ALERTS, OP_LEVEL);
	}

	public static boolean hasBypass(ServerPlayer player) {
		return Permissions.check(player, BYPASS, false);
	}

	/** Offline lookup for the configuration phase (LuckPerms answers from its cache or storage). */
	public static CompletableFuture<Boolean> hasBypass(GameProfile profile) {
		return Permissions.check(profile, BYPASS, false);
	}
}

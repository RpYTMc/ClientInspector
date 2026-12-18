package rp.clientinspector;

import com.mojang.authlib.GameProfile;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.entity.Entity;

import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * The only class that references the permissions API (jar-in-jarred fabric-permissions-api 0.7.2).
 * Without a provider (LuckPerms etc.) the checks fall back to the given defaults.
 *
 * <p>Since 26.4 a command requirement has to be one of the game's own permission checks or a Fabric
 * API permission predicate; a plain predicate such as {@code Permissions.require} makes the server
 * refuse to load its commands. So the admin check is wrapped in a Fabric API predicate and still asks
 * the permissions API for the same node with the same default.
 */
public final class PermissionGate {
	/** /clientinspector commands. Default: op level 2. */
	public static final String ADMIN = "clientinspector.admin";
	/** Receives in-game alerts. Default: op level 2. */
	public static final String ALERTS = "clientinspector.alerts";
	/** Never kicked or banned by Client Inspector (still logged and alerted). Default: nobody. */
	public static final String BYPASS = "clientinspector.bypass";

	private PermissionGate() {
	}

	public static Predicate<CommandSourceStack> admin() {
		return PermissionPredicates.custom(PermissionGate::isAdmin, false);
	}

	/** The command source when there is one, else the entity that is typing; a bare parse context only has its level. */
	private static boolean isAdmin(PermissionContext context) {
		CommandSourceStack source = context.get(PermissionContext.COMMAND_SOURCE_STACK);
		if (source != null) {
			return Permissions.check(source, ADMIN, PermissionLevel.GAMEMASTERS);
		}
		Entity entity = context.get(PermissionContext.ENTITY);
		if (entity != null) {
			return Permissions.check(entity, ADMIN, PermissionLevel.GAMEMASTERS);
		}
		return context.permissionLevel().isEqualOrHigherThan(PermissionLevel.GAMEMASTERS);
	}

	public static boolean canSeeAlerts(ServerPlayer player) {
		return Permissions.check(player, ALERTS, PermissionLevel.GAMEMASTERS);
	}

	public static boolean hasBypass(ServerPlayer player) {
		return Permissions.check(player, BYPASS, false);
	}

	/** Offline lookup for the configuration phase (LuckPerms answers from its cache or storage). */
	public static CompletableFuture<Boolean> hasBypass(GameProfile profile) {
		return Permissions.check(profile, BYPASS, false);
	}
}

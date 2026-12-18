package rp.clientinspector.action;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.UserBanListEntry;
import rp.clientinspector.ClientInspector;
import rp.clientinspector.ClientInspectorConfig;
import rp.clientinspector.PermissionGate;
import rp.clientinspector.audit.ProfileStore;
import rp.clientinspector.rules.CompanionState;
import rp.clientinspector.rules.Rule;
import rp.clientinspector.rules.RuleAction;
import rp.clientinspector.rules.RuleCategory;
import rp.clientinspector.session.BrandNormalizer;
import rp.clientinspector.session.ClientSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Turns a matched rule into log lines, staff alerts, webhook posts, commands, bans and kicks.
 * The kick itself runs on the calling thread through the supplied callback (configuration-phase
 * disconnects are legal from the netty thread); everything else is handed to the server thread.
 */
public final class ActionExecutor {
	private final Supplier<ClientInspectorConfig> config;
	private final ProfileStore profiles;
	private final Map<String, Long> lastAlert = new ConcurrentHashMap<>();

	public ActionExecutor(Supplier<ClientInspectorConfig> config, ProfileStore profiles) {
		this.config = config;
		this.profiles = profiles;
	}

	/**
	 * @param kick   disconnects the client with the given text; may be invoked on the calling thread
	 * @param server the server, used to hop to the main thread for everything but the kick
	 */
	public void execute(ClientSession session, Rule rule, MinecraftServer server, Consumer<Component> kick) {
		ClientInspectorConfig cfg = config.get();
		boolean wantsKick = rule.actions.contains(RuleAction.KICK);
		boolean wantsBan = rule.actions.contains(RuleAction.BAN);
		boolean wantsCommand = rule.actions.contains(RuleAction.COMMAND);
		boolean protectedPlayer = session.bypass();
		boolean enforce = (wantsKick || wantsBan) && !cfg.monitor_only && !protectedPlayer && !session.kicked();
		String suppressed = null;
		if ((wantsKick || wantsBan || wantsCommand) && !enforce && !session.kicked()) {
			suppressed = protectedPlayer ? "bypass (op or permission)" : cfg.monitor_only ? "monitor_only" : null;
		}

		String kickText = Placeholders.apply(Placeholders.firstNonBlank(rule.kick_message, cfg.messages.kick), session, rule);
		String banReason = Placeholders.apply(Placeholders.firstNonBlank(rule.ban_reason, cfg.messages.ban), session, rule);

		if (enforce) {
			session.markKicked();
			if (wantsBan) {
				// The ban entry must be written on the server thread; vanilla then refuses the next login.
				server.execute(() -> ban(server, session, banReason, cfg.ban_source));
				kick.accept(Component.literal(banReason));
			} else {
				kick.accept(Component.literal(kickText));
			}
		}

		final String suppressedReason = suppressed;
		final boolean enforced = enforce;
		Runnable rest = () -> {
			boolean cooldown = onCooldown(session, rule, cfg);
			boolean notified = false;
			if (rule.actions.contains(RuleAction.LOG) || (rule.actions.contains(RuleAction.ALERT) && cfg.alerts.console)) {
				log(session, rule, enforced, wantsBan, suppressedReason);
			}
			if (rule.actions.contains(RuleAction.ALERT) && cfg.alerts.in_game && !cooldown) {
				alert(server, session, rule, cfg, enforced, wantsBan, suppressedReason);
				notified = true;
			}
			if (rule.actions.contains(RuleAction.WEBHOOK) && !cfg.alerts.webhook_url.isBlank() && !cooldown) {
				webhook(session, rule, cfg, enforced, wantsBan, suppressedReason);
				notified = true;
			}
			if (wantsCommand && !protectedPlayer && !cfg.monitor_only) {
				for (String command : rule.commands) {
					String resolved = Placeholders.applyForCommand(command, session, rule);
					try {
						server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), resolved);
					} catch (RuntimeException e) {
						ClientInspector.LOGGER.error("Rule '{}' command failed: {}", rule.id, resolved, e);
					}
				}
			} else if (wantsCommand && !rule.commands.isEmpty()) {
				ClientInspector.LOGGER.info("Rule '{}' commands not run for {} ({})", rule.id, session.name(),
						suppressedReason == null ? "no reason" : suppressedReason);
			}
			if (notified) {
				markAlerted(session, rule);
			}
		};
		if (server.isSameThread()) {
			rest.run();
		} else {
			server.execute(rest);
		}
	}

	private static void ban(MinecraftServer server, ClientSession session, String reason, String source) {
		NameAndId entry = new NameAndId(session.uuid(), session.name());
		if (server.getPlayerList().getBans().isBanned(entry)) {
			return;
		}
		server.getPlayerList().getBans().add(new UserBanListEntry(entry, null, source, null, reason));
		ServerPlayer online = server.getPlayerList().getPlayer(session.uuid());
		if (online != null) {
			online.connection.disconnect(Component.translatable("multiplayer.disconnect.banned"));
		}
	}

	private boolean onCooldown(ClientSession session, Rule rule, ClientInspectorConfig cfg) {
		if (cfg.alerts.cooldown_seconds <= 0) {
			return false;
		}
		Long last = lastAlert.get(session.uuid() + "|" + rule.id);
		return last != null && System.currentTimeMillis() - last < cfg.alerts.cooldown_seconds * 1000L;
	}

	private void markAlerted(ClientSession session, Rule rule) {
		lastAlert.put(session.uuid() + "|" + rule.id, System.currentTimeMillis());
		if (lastAlert.size() > 5000) {
			long cutoff = System.currentTimeMillis() - 24L * 3600_000L;
			lastAlert.entrySet().removeIf(e -> e.getValue() < cutoff);
		}
	}

	private static String outcome(Rule rule, boolean enforced, boolean ban, String suppressed) {
		if (enforced) {
			return ban ? "BANNED" : "KICKED";
		}
		if (suppressed != null) {
			return "not enforced: " + suppressed;
		}
		return logOnly(rule) ? "logged" : "alert only";
	}

	/** True for rules whose only action is LOG (the LEGIT entries): nobody is alerted, nothing is enforced. */
	private static boolean logOnly(Rule rule) {
		return rule.actions.stream().allMatch(a -> a == RuleAction.LOG);
	}

	private static final String MATCH_LINE = "{} ({}) matched rule '{}' [{} {}, {}]: brand='{}', channels={}, resolved={} -> {}";

	private void log(ClientSession session, Rule rule, boolean enforced, boolean ban, String suppressed) {
		Object[] args = {session.name(), session.uuid(), rule.id, rule.category, rule.name, rule.confidence,
				Placeholders.displayBrand(session.brand()), session.channels().size(), session.resolvedKeys(),
				outcome(rule, enforced, ban, suppressed)};
		if (rule.category == RuleCategory.LEGIT || logOnly(rule)) {
			ClientInspector.LOGGER.info(MATCH_LINE, args);
		} else {
			ClientInspector.LOGGER.warn(MATCH_LINE, args);
		}
	}

	private void alert(MinecraftServer server, ClientSession session, Rule rule, ClientInspectorConfig cfg,
			boolean enforced, boolean ban, String suppressed) {
		ChatFormatting colour = colour(rule.category);
		Component text = Component.literal(cfg.messages.alert_prefix).withStyle(ChatFormatting.DARK_AQUA)
				.append(Component.literal(session.name()).withStyle(ChatFormatting.WHITE))
				.append(Component.literal(" -> ").withStyle(ChatFormatting.GRAY))
				.append(Component.literal(rule.name).withStyle(colour))
				.append(Component.literal(" (" + rule.category.name().toLowerCase() + ", " + rule.confidence + ")").withStyle(ChatFormatting.GRAY))
				.append(Component.literal(" brand=" + Placeholders.displayBrand(session.brand())).withStyle(ChatFormatting.GRAY))
				.append(Component.literal(" " + outcome(rule, enforced, ban, suppressed)).withStyle(enforced ? ChatFormatting.RED : ChatFormatting.YELLOW));
		for (ServerPlayer staff : server.getPlayerList().getPlayers()) {
			if (PermissionGate.canSeeAlerts(staff) && !profiles.alertsMuted(staff.getUUID())) {
				staff.sendSystemMessage(text);
			}
		}
	}

	private void webhook(ClientSession session, Rule rule, ClientInspectorConfig cfg, boolean enforced, boolean ban, String suppressed) {
		List<DiscordWebhook.Field> fields = new ArrayList<>();
		fields.add(new DiscordWebhook.Field("Player", "`" + session.name() + "`", true));
		fields.add(new DiscordWebhook.Field("Rule", rule.name + " (" + rule.id + ")", true));
		fields.add(new DiscordWebhook.Field("Confidence", rule.confidence, true));
		fields.add(new DiscordWebhook.Field("Brand", "`" + Placeholders.displayBrand(session.brand()).replace("`", "'") + "`", true));
		fields.add(new DiscordWebhook.Field("Loader", BrandNormalizer.loader(session.brand()), true));
		fields.add(new DiscordWebhook.Field("Outcome", outcome(rule, enforced, ban, suppressed), true));
		if (!session.resolvedKeys().isEmpty()) {
			fields.add(new DiscordWebhook.Field("Resolved keys", clip(String.join(", ", session.resolvedKeys()), 1000), false));
		}
		if (session.companion() != CompanionState.NONE) {
			fields.add(new DiscordWebhook.Field("Client part", session.companion() + ", " + session.reportedMods().size() + " mods reported", true));
		}
		if (!rule.reported_mods_any.isEmpty()) {
			fields.add(new DiscordWebhook.Field("Reported", "`" + Placeholders.reported(session, rule).replace("`", "'") + "`", true));
		}
		if (!session.mismatchReasons().isEmpty()) {
			fields.add(new DiscordWebhook.Field("Mismatch", clip(String.join("\n", session.mismatchReasons()), 1000), false));
		}
		String channels = clip(String.join(", ", session.channels()), 1000);
		fields.add(new DiscordWebhook.Field("Channels (" + session.channels().size() + ")", channels, false));
		DiscordWebhook.send(cfg.alerts.webhook_url, "Client Inspector: " + rule.category.name().toLowerCase() + " detected",
				session.name() + " matched **" + rule.name + "**", webhookColour(rule.category), fields);
	}

	private static String clip(String value, int max) {
		return value.length() > max ? value.substring(0, max - 3) + "..." : value;
	}

	private static ChatFormatting colour(RuleCategory category) {
		return switch (category) {
			case HACK -> ChatFormatting.RED;
			case SPOOF -> ChatFormatting.GOLD;
			case DISALLOWED -> ChatFormatting.YELLOW;
			case LEGIT -> ChatFormatting.GREEN;
			case INFO -> ChatFormatting.GRAY;
		};
	}

	private static int webhookColour(RuleCategory category) {
		return switch (category) {
			case HACK -> 0xE53935;
			case SPOOF -> 0xFB8C00;
			case DISALLOWED -> 0xFDD835;
			case LEGIT -> 0x43A047;
			case INFO -> 0x9E9E9E;
		};
	}
}

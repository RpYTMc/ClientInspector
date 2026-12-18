package rp.clientinspector.test;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.tutorial.TutorialSteps;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Fabric API has no client game test module for 1.21.1, so this does the small part of it the test
 * needs: it runs the test on its own thread next to a real client, starts a dedicated server in the
 * same process, connects the client to it over TCP, opens a singleplayer world, and runs code on
 * the client thread and on a server's thread.
 *
 * <p>The dedicated server is the game's own: {@code net.minecraft.server.Main} with a
 * {@code server.properties} written here. Only its shutdown differs, see
 * {@link rp.clientinspector.test.mixin.DedicatedServerMixin}.
 */
final class ClientTestDriver {
	private static final Logger LOGGER = LoggerFactory.getLogger("clientinspector-test");

	private static final String WORLD_NAME = "clientinspector-test";
	private static final String LOCALHOST = "127.0.0.1";
	/** How long a call into the client or a server thread may take before the test gives up. */
	private static final long THREAD_TIMEOUT_SECONDS = 60;
	private static final long SERVER_START_TIMEOUT_SECONDS = 180;
	/** A failed test must end the game even when a thread no longer answers. */
	private static final long FAILED_EXIT_TIMEOUT_SECONDS = 60;

	private Minecraft client;
	private final AtomicLong clientTicks = new AtomicLong();
	private volatile CompletableFuture<DedicatedServer> startingServer;

	private ClientTestDriver() {
	}

	/**
	 * Call from the mod initializer. Runs the test once the client has started. The game closes when
	 * the test is done; a failed test exits with code 1, which fails the Gradle task.
	 */
	static void start(Consumer<ClientTestDriver> test) {
		ClientTestDriver driver = new ClientTestDriver();

		ClientTickEvents.END_CLIENT_TICK.register(driver::endClientTick);
		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			CompletableFuture<DedicatedServer> starting = driver.startingServer;
			if (starting != null && server instanceof DedicatedServer dedicated) {
				starting.complete(dedicated);
			}
		});
		ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
			driver.client = client;

			// The test must not depend on the window having focus or on first-run screens, and it should stay quiet.
			client.options.pauseOnLostFocus = false;
			client.options.onboardAccessibility = false;
			client.options.tutorialStep = TutorialSteps.NONE;
			client.options.getSoundSourceOptionInstance(SoundSource.MASTER).set(0.0);

			Thread thread = new Thread(() -> driver.run(test), "Test thread");
			thread.setDaemon(true);
			thread.start();
		});
	}

	private void endClientTick(Minecraft client) {
		clientTicks.incrementAndGet();
		// Nothing here needs the mouse, so it can stay with whoever is at the PC.
		if (client.mouseHandler.isMouseGrabbed()) {
			client.mouseHandler.releaseMouse();
		}
	}

	private void run(Consumer<ClientTestDriver> test) {
		try {
			// The first screen after the loading overlay.
			waitFor(c -> c.getOverlay() == null && c.screen != null, 6000);
			String firstScreen = computeOnClient(c -> c.screen.getClass().getSimpleName());
			LOGGER.info("[gametest] client started, first screen {}", firstScreen);

			test.accept(this);

			LOGGER.info("[gametest] all tests passed, closing the game");
			client.execute(client::stop);
		} catch (Throwable t) {
			LOGGER.error("[gametest] FAILED", t);
			Thread lastResort = new Thread(() -> {
				try {
					Thread.sleep(TimeUnit.SECONDS.toMillis(FAILED_EXIT_TIMEOUT_SECONDS));
				} catch (InterruptedException ignored) {
					// halt anyway
				}
				Runtime.getRuntime().halt(1);
			}, "Test exit");
			lastResort.setDaemon(true);
			lastResort.start();
			// A non-zero exit code makes the Gradle task fail. A running dedicated server stops in its shutdown hook.
			System.exit(1);
		}
	}

	// ------------------------------------------------------------------ dedicated server

	/**
	 * Starts a dedicated server in this process, in the game folder, and returns once it accepts
	 * connections. Offline mode, a flat world, a free port on the loopback address; the given
	 * properties are written on top of those.
	 */
	DedicatedServer startDedicatedServer(Properties custom) {
		Properties properties = new Properties();
		// The development client has no account to authenticate.
		properties.setProperty("online-mode", "false");
		// Reachable from this machine only.
		properties.setProperty("server-ip", LOCALHOST);
		properties.setProperty("server-port", String.valueOf(freePort()));
		properties.setProperty("level-type", "minecraft:flat");
		properties.setProperty("spawn-protection", "0");
		// The watchdog halts the whole process, here the client too, when a tick takes too long.
		properties.setProperty("max-tick-time", "-1");
		properties.putAll(custom);
		// The server reads server.properties and eula.txt from the working directory, like a real one.
		try (Writer writer = Files.newBufferedWriter(Path.of("server.properties"))) {
			properties.store(writer, null);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}

		CompletableFuture<DedicatedServer> starting = new CompletableFuture<>();
		startingServer = starting;
		try {
			// Loads the world on this thread, starts the server thread and returns.
			net.minecraft.server.Main.main(new String[] {"nogui"});
			DedicatedServer server = starting.get(SERVER_START_TIMEOUT_SECONDS, TimeUnit.SECONDS);
			LOGGER.info("[gametest] dedicated server started on {}", address(server));
			return server;
		} catch (ExecutionException | TimeoutException e) {
			throw new AssertionError("the dedicated server did not start within " + SERVER_START_TIMEOUT_SECONDS + " seconds", e);
		} catch (InterruptedException e) {
			throw new AssertionError("interrupted while the dedicated server started", e);
		} finally {
			startingServer = null;
		}
	}

	/** Stops the server the way the stop command does and waits until its thread has ended. */
	void stopDedicatedServer(DedicatedServer server) {
		Thread serverThread = server.getRunningThread();
		server.halt(false);
		try {
			serverThread.join(TimeUnit.SECONDS.toMillis(THREAD_TIMEOUT_SECONDS));
		} catch (InterruptedException e) {
			throw new AssertionError("interrupted while the dedicated server stopped", e);
		}
		if (serverThread.isAlive()) {
			throw new AssertionError("the dedicated server did not stop within " + THREAD_TIMEOUT_SECONDS + " seconds");
		}
	}

	static String address(DedicatedServer server) {
		return LOCALHOST + ":" + server.getPort();
	}

	private static int freePort() {
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName(LOCALHOST))) {
			return socket.getLocalPort();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	// ------------------------------------------------------------------ connections and worlds

	/** Starts connecting to the server, as the multiplayer screen does, and returns at once. */
	void startConnecting(DedicatedServer server) {
		String address = address(server);
		runOnClient(c -> ConnectScreen.startConnecting(c.screen, c, ServerAddress.parseString(address),
				new ServerData("Test server", address, ServerData.Type.OTHER), false, null));
	}

	/** Connects to the server and waits until the client is in its world. */
	void connect(DedicatedServer server) {
		startConnecting(server);
		waitForWorld();
	}

	/** Leaves the server the way the pause menu's disconnect button does. */
	void disconnect() {
		runOnClient(c -> {
			if (c.level == null) {
				throw new AssertionError("the client lost the server before the test disconnected");
			}
			c.level.disconnect();
			c.disconnect();
			c.setScreen(new TitleScreen());
		});
		waitFor(c -> c.level == null, 200);
	}

	/** Creates and joins a new creative superflat singleplayer world. */
	void createSingleplayerWorld() {
		runOnClient(c -> {
			GameRules rules = new GameRules();
			rules.getRule(GameRules.RULE_DOMOBSPAWNING).set(false, null);
			LevelSettings settings = new LevelSettings(WORLD_NAME, GameType.CREATIVE, false, Difficulty.PEACEFUL, true, rules,
					WorldDataConfiguration.DEFAULT);
			c.createWorldOpenFlows().createFreshLevel(WORLD_NAME, settings, new WorldOptions(0L, false, false),
					registries -> registries.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(WorldPresets.FLAT).value()
							.createWorldDimensions(),
					c.screen);
		});
		waitForWorld();
	}

	/** Saves and leaves the singleplayer world; the integrated server has stopped when this returns. */
	void closeSingleplayerWorld() {
		runOnClient(c -> {
			if (c.level == null || c.getSingleplayerServer() == null) {
				throw new AssertionError("no singleplayer world is open");
			}
			c.level.disconnect();
			c.disconnect(new GenericMessageScreen(Component.translatable("menu.savingLevel")));
			c.setScreen(new TitleScreen());
		});
		waitFor(c -> c.level == null && c.getSingleplayerServer() == null, 200);
	}

	MinecraftServer singleplayerServer() {
		MinecraftServer server = client.getSingleplayerServer();
		if (server == null) {
			throw new AssertionError("no singleplayer world is open");
		}
		return server;
	}

	/** Waits until the client has a world and no screen in front of it; fails at once when it is disconnected instead. */
	private void waitForWorld() {
		long end = clientTicks.get() + 2400;
		while (true) {
			String disconnected = computeOnClient(c -> c.screen instanceof DisconnectedScreen ? c.screen.getNarrationMessage().getString() : null);
			if (disconnected != null) {
				throw new AssertionError("the client was disconnected: " + disconnected);
			}
			if (computeOnClient(c -> c.level != null && c.player != null && c.screen == null)) {
				return;
			}
			if (clientTicks.get() >= end) {
				throw new AssertionError("the client was not in a world within 2400 ticks");
			}
			waitTicks(1);
		}
	}

	/** Waits until the chunks around the player are built and drawn, and stay that way for 20 ticks. */
	void waitForChunksRender() {
		long end = clientTicks.get() + 1200;
		int calmTicks = 0;
		while (calmTicks < 20) {
			boolean drawn = computeOnClient(c -> c.level != null && c.levelRenderer.countRenderedSections() > 0
					&& c.levelRenderer.hasRenderedAllSections());
			calmTicks = drawn ? calmTicks + 1 : 0;
			if (clientTicks.get() >= end) {
				throw new AssertionError("the chunks were not drawn within 1200 ticks");
			}
			waitTicks(1);
		}
	}

	// ------------------------------------------------------------------ waiting

	/** Waits for this many client ticks. */
	void waitTicks(int ticks) {
		long target = clientTicks.get() + ticks;
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ticks * 50L) + TimeUnit.SECONDS.toNanos(THREAD_TIMEOUT_SECONDS);
		while (clientTicks.get() < target) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("the client stopped ticking");
			}
			try {
				Thread.sleep(5);
			} catch (InterruptedException e) {
				throw new AssertionError("interrupted while waiting", e);
			}
		}
	}

	/** Waits until the condition holds on the client, checked once per tick, for at most this many ticks. */
	void waitFor(Predicate<Minecraft> condition, int timeoutTicks) {
		long end = clientTicks.get() + timeoutTicks;
		while (!computeOnClient(condition::test)) {
			if (clientTicks.get() >= end) {
				throw new AssertionError("the expected state was not reached within " + timeoutTicks + " ticks");
			}
			waitTicks(1);
		}
	}

	void waitForScreen(Class<? extends Screen> screen) {
		waitFor(c -> screen.isInstance(c.screen), 1200);
	}

	// ------------------------------------------------------------------ client and server threads

	void runOnClient(Consumer<Minecraft> action) {
		join(client.submit(() -> action.accept(client)));
	}

	<T> T computeOnClient(Function<Minecraft, T> function) {
		return join(client.submit(() -> function.apply(client)));
	}

	void setScreen(Supplier<Screen> screen) {
		runOnClient(c -> c.setScreen(screen.get()));
	}

	static void runOnServer(MinecraftServer server, Consumer<MinecraftServer> action) {
		join(server.submit(() -> action.accept(server)));
	}

	static <T> T computeOnServer(MinecraftServer server, Function<MinecraftServer, T> function) {
		return join(server.submit(() -> function.apply(server)));
	}

	private static <T> T join(CompletableFuture<T> future) {
		try {
			return future.get(THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (ExecutionException | CompletionException e) {
			Throwable cause = e.getCause() != null ? e.getCause() : e;
			if (cause instanceof Error error) {
				throw error;
			}
			if (cause instanceof RuntimeException runtime) {
				throw runtime;
			}
			throw new AssertionError(cause);
		} catch (TimeoutException e) {
			throw new AssertionError("the game did not answer within " + THREAD_TIMEOUT_SECONDS + " seconds", e);
		} catch (InterruptedException e) {
			throw new AssertionError("interrupted while waiting", e);
		}
	}
}

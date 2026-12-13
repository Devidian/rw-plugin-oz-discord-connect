/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package de.omegazirkel.risingworld;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

import org.apache.hc.client5.http.async.methods.SimpleHttpRequest;
import org.apache.hc.client5.http.async.methods.SimpleHttpResponse;
import org.apache.hc.client5.http.entity.mime.HttpMultipartMode;
import org.apache.hc.client5.http.entity.mime.MultipartEntityBuilder;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.Method;
import com.google.gson.Gson;

import de.omegazirkel.risingworld.discordconnect.AdminRestartBridge;
import de.omegazirkel.risingworld.discordconnect.ChatShortcutParser;
import de.omegazirkel.risingworld.discordconnect.DiscordColors;
import de.omegazirkel.risingworld.discordconnect.DiscordConnectPluginInfoStatusProvider;
import de.omegazirkel.risingworld.discordconnect.DiscordChatMessage;
import de.omegazirkel.risingworld.discordconnect.DiscordChatConnection;
import de.omegazirkel.risingworld.discordconnect.DiscordCommandRequest;
import de.omegazirkel.risingworld.discordconnect.DiscordCommandResult;
import de.omegazirkel.risingworld.discordconnect.DiscordCommandService;
import de.omegazirkel.risingworld.discordconnect.DiscordThreadRegistry;
import de.omegazirkel.risingworld.discordconnect.JdaDiscordClient;
import de.omegazirkel.risingworld.discordconnect.PluginSettings;
import de.omegazirkel.risingworld.discordconnect.ui.DiscordConnectPlayerPluginData;
import de.omegazirkel.risingworld.discordconnect.ui.DiscordConnectPlayerPluginSettings;
import de.omegazirkel.risingworld.tools.Colors;
import de.omegazirkel.risingworld.tools.DiagnosticThreadFactory;
import de.omegazirkel.risingworld.tools.I18n;
import de.omegazirkel.risingworld.tools.ExternalDataConsent;
import de.omegazirkel.risingworld.tools.ExternalDataConsent.Purpose;
import de.omegazirkel.risingworld.tools.OZLogger;
import de.omegazirkel.risingworld.tools.PlayerSettings;
import de.omegazirkel.risingworld.tools.ServerThreadDispatcher;
import de.omegazirkel.risingworld.tools.bridge.AdvancedChatBridge;
import de.omegazirkel.risingworld.tools.db.SQLiteConnectionFactory;
import de.omegazirkel.risingworld.tools.settings.PlayerPluginAdminSettings;
import de.omegazirkel.risingworld.tools.ui.AssetManager;
import de.omegazirkel.risingworld.tools.ui.MenuItem;
import de.omegazirkel.risingworld.tools.ui.PlayerPluginSettingsOverlay;
import de.omegazirkel.risingworld.tools.ui.PluginInfoStatusProviders;
import de.omegazirkel.risingworld.tools.ui.PluginMenuManager;
import de.omegazirkel.risingworld.tools.ui.PluginShortcutVisibility;
import net.risingworld.api.Plugin;
import net.risingworld.api.Server;
import net.risingworld.api.events.player.PlayerChatEvent;
import net.risingworld.api.events.player.PlayerCommandEvent;
import net.risingworld.api.events.player.PlayerSpawnEvent;
import net.risingworld.api.objects.Player;
import net.risingworld.api.utils.Vector3f;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;

/**
 *
 * @author Maik "Devidian" Laschober
 */
class DiscordConnectRuntime extends Plugin {
	static final String pluginCMD = "dc";
	private static final String CHAT_CHANNEL_KEY = "discord";

	public static OZLogger logger() {
		return OZLogger.getInstance("OZ.DiscordConnect");
	}

	static final Colors c = Colors.getInstance();
	private static I18n t = null;
	private static PluginSettings s = null;
	private volatile JdaDiscordClient discordClient;
	private final DiscordChatConnection chatConnection = new DiscordChatConnection();
	private volatile String botIntegrationState = "unknown";
	private volatile ChatConfig chatConfig;

	private record ChatConfig(boolean enabled, URI webhook, long channelId, String incomingChannel, String syntax) { }
	private record ChatRoute(JdaDiscordClient bot, long connectionEpoch, ChatConfig config) { }
	private DiscordCommandService commandService;
	private CloseableHttpAsyncClient webhookHttpClient;
	private String activeBotToken;
	public static String name;
	public static Connection sqliteCon;
	public static PlayerSettings playerSettings;
	private de.omegazirkel.risingworld.tools.privacy.PlayerErasureService.Registration erasureRegistration;
	private ServerThreadDispatcher serverThreadDispatcher;
	private ThreadPoolExecutor discordTransportExecutor;
	private DiscordThreadRegistry threadRegistry;
	private AutoCloseable discordConsentRegistration;

	static Plugin pluginGlobalIntercom = null;
	private AdminRestartBridge restartBridge;

	// Timer
	Timer activityTimer;
	TimerTask activityTask;
	static String lastActivity = "";

	public String requestRestartFromDiscord() {
		return restartBridge == null ? "unavailable" : restartBridge.requestFromDiscord();
	}

	public String requestRestartFromPlayer(Player player) {
		return restartBridge == null ? "unavailable" : restartBridge.requestFromPlayer(player);
	}

	public void notifyRestartStatus(String state) {
		switch (state) {
			case "queued" -> statusNotification("tc.status.restart.flag");
			case "forced" -> statusNotification("tc.status.restart.forced");
			case "started" -> statusNotification("tc.status.restart.started");
			default -> logger().warn("Unknown restart status: " + state);
		}
	}

	public String getBotLanguage() {
		return s.botLang;
	}

	public String getStatusUserName() {
		String username = s.statusUsername;
		if (s.useServerName) {
			username = Server.getName();
		}
		return username;
	}

	public I18n getTranslator() {
		return t;
	}

	@Override
	public void onEnable() {
		name = this.getDescription("name");
		DiscordConnect.instance = (DiscordConnect) this; // for timer
		initializeTimers();
		serverThreadDispatcher = new ServerThreadDispatcher(this);
		restartBridge = new AdminRestartBridge(this);
		discordTransportExecutor = new ThreadPoolExecutor(
				1,
				1,
				0L,
				TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(256),
				new DiagnosticThreadFactory("OZDiscordConnect", "Discord transport", "OZDiscordConnect-Transport",
						true, logger()::debug),
				(task, executor) -> logger().warn("Discord transport queue is full or shutting down; message dropped"));
		webhookHttpClient = HttpAsyncClients.createDefault();
		webhookHttpClient.start();
		// Register event listener
		t = I18n.getInstance(this);
			s = PluginSettings.getInstance((DiscordConnect) this);
		sqliteCon = SQLiteConnectionFactory.open(this);
		try {
			threadRegistry = new DiscordThreadRegistry(Path.of(getPath() == null ? "." : getPath(), "discord-threads.json"));
		} catch (IOException ex) {
			logger().error("Discord thread registry unavailable: " + ex.getMessage());
		}
		playerSettings = new PlayerSettings(sqliteCon);
		erasureRegistration = de.omegazirkel.risingworld.tools.privacy.PlayerErasureService.register(
				"discord-local", request -> {
					playerSettings.erasePlayer(request.playerDbId());
					return true;
				});
		// lookup connected plugins
		pluginGlobalIntercom = getPluginByName("OZ - Global Intercom");
		if (pluginGlobalIntercom != null) {
			logger().info("ℹ️ Global Intercom found! ID: " + pluginGlobalIntercom.getID());
		}
		s.initSettings();
		discordConsentRegistration = de.omegazirkel.risingworld.tools.ExternalDataConsent.registerPurpose(
				Purpose.DISCORD, () -> currentChatRoute() != null, false);
			commandService = new DiscordCommandService((DiscordConnect) this);
		this.initialize();
		if (!AdvancedChatBridge.register(this, CHAT_CHANNEL_KEY, "§", "Discord", "📢",
				this::routeAdvancedChat, this::isChatRoutingAvailable)) {
			logger().warn("Discord chat prefix registration failed; using standalone Discord routing");
		}
		this.statusNotification("tc.status.enabled");

		// register plugin settings
		AssetManager.loadIconFromPlugin(this, "oz-discord-connect");
		AssetManager.loadIconFromPlugin(this, "discord-logo");
		PlayerPluginSettingsOverlay.registerPlayerPluginSettings(new DiscordConnectPlayerPluginSettings(getDescription("version")));
		PlayerPluginSettingsOverlay.registerPlayerPluginData(new DiscordConnectPlayerPluginData(getDescription("version")));
		PlayerPluginSettingsOverlay.registerPlayerPluginAdminSettings(
				new PlayerPluginAdminSettings(name, getDescription("version"), () -> s.adminSettingsEntries(),
						() -> {
							s.initSettings();
							initialize();
						}));
			PluginInfoStatusProviders
						.registerProvider(new DiscordConnectPluginInfoStatusProvider(
								(DiscordConnect) this, getDescription("version")));
			PluginShortcutVisibility.register(name, DiscordConnectPlayerPluginSettings::shortcutVisible);
			PluginMenuManager.registerPluginMenu(new MenuItem(name, "oz-discord-connect",
					"Discord Connect", this::openPluginMenu));
			logger().info("✅ " + this.getName() + " Plugin is enabled version:" + this.getDescription("version"));

	}

	private void openPluginMenu(Player player) {
		List<MenuItem> items = new ArrayList<>();
		items.add(new MenuItem("oz-discord-connect", t.get("tc.menu.info.status", player), p -> {
			p.hideRadialMenu(true);
			PluginInfoStatusProviders.show(p, name);
		}));
		if (s.joinDiscord != null && !s.joinDiscord.isBlank())
			items.add(new MenuItem("discord-logo", t.get("tc.menu.join.discord", player),
					p -> p.connectToDiscord("https://discord.gg/" + s.joinDiscord)));
		items.add(MenuItem.closeMenu(player));
		PluginMenuManager.showMenu(player, items);
	}

	/** Explicit bot configuration state. Connection loss never relinquishes chat ownership. */
	public String getDiscordBotIntegrationState() {
		return botIntegrationState;
	}

	public boolean isChatRoutingAvailable() {
		return currentChatRoute() != null;
	}

	private void initialize() {
		chatConfig = null;
		chatConnection.reset();
		botIntegrationState = !s.botConfigurationKnown ? "unknown" : s.botEnable ? "active" : "inactive";
		if (!"active".equals(botIntegrationState)) {
			if (activityTask != null) {
				activityTask.cancel();
				activityTask = null;
			}
			stopDiscordClient();
			logger().warn("Discord bot is disabled");
			return;
		}
		if (discordClient == null || !s.botToken.equals(activeBotToken)) {
			stopDiscordClient();
			activeBotToken = s.botToken;
				JdaDiscordClient client = new JdaDiscordClient((DiscordConnect) this);
			discordClient = client;
			submitDiscordTransport(() -> {
				try {
					client.start();
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					logger().warn("JDA startup interrupted");
					handleDiscordClientStartFailure(client);
				} catch (RuntimeException ex) {
					logger().error("JDA startup failed: " + ex.getMessage());
					handleDiscordClientStartFailure(client);
				}
			});
		}

		chatConfig = new ChatConfig(s.postChat, configuredChatWebhook(), s.chatChannelId,
				s.botChatChannelName, s.discordChatSyntax);

		// Start activity update timer
		if (activityTask != null) {
			activityTask.cancel();
		}
		activityTask = new TimerTask() {
			@Override
			public void run() {
				dispatchServer(() -> {
					refreshChatConsent();
					updateDiscordActivity();
				});
			}
		};
		activityTimer.schedule(activityTask, 0, 1000);
	}

	private URI configuredChatWebhook() {
		URI webhook = s.webHookChatUrl;
		return webhook == null || webhook.toString().isBlank() ? null : webhook;
	}

	private ChatRoute currentChatRoute() {
		JdaDiscordClient bot = discordClient;
		ChatConfig config = chatConfig;
		if (config == null || !config.enabled() || bot == null || !bot.isReady()) return null;
		long epoch = bot.connectionEpoch();
		if (!bot.canReceiveChat(config.channelId(), config.incomingChannel())) return null;
		boolean canSend = config.webhook() == null ? bot.canSendChat(config.channelId())
				: chatConnection.webhookReady(config.webhook(), bot, epoch);
		if (!canSend || bot != discordClient || epoch != bot.connectionEpoch()
				|| config != chatConfig || !bot.isReady()) return null;
		return new ChatRoute(bot, epoch, config);
	}

	private void refreshChatConsent() {
		ChatConfig config = chatConfig;
		if (config != null && config.enabled()) chatConnection.refresh(config.webhook(), discordClient, webhookHttpClient);
		if (currentChatRoute() == null) return;
		for (Player player : Server.getAllPlayers()) notifyPendingChatConsent(player);
	}

	private void notifyPendingChatConsent(Player player) {
		ExternalDataConsent.notifyPending(player, Purpose.DISCORD, getDescription("name"),
				t.get("tc.chat.consent.required", player));
	}

	private void submitPlayerChat(ChatRoute route, int dbId, String name, String content, byte[] image, String language) {
		submitDiscordTransport(() -> {
			ChatRoute live = currentChatRoute();
			if (live == null || live.bot() != route.bot() || live.connectionEpoch() != route.connectionEpoch()
					|| live.config() != route.config() || !ExternalDataConsent.isGranted(dbId, Purpose.DISCORD)) return;
			if (route.config().webhook() != null) {
				sendDiscordMessageToWebHookNow(name, content, route.config().webhook(), image);
			} else {
				String formatted = route.config().syntax()
						.replace("**PH_PLAYER**", name)
						.replace("**PH_LANGUAGE**", language)
						.replace("**PH_MESSAGE**", content);
				sendDiscordMessageToTextChannelNow(route.bot(), formatted, route.config().channelId(), image);
			}
		});
	}

	private void updateDiscordActivity() {
				if (s.botEnable && discordClient != null && discordClient.isReady()) {
					String currentActivity = "Running, " + Server.getPlayerCount() + " of " + Server.getMaxPlayerCount()
							+ " players";
					if (Server.getPlayerCount() == 0)
						currentActivity = "Running, waiting for players!";
					if (!currentActivity.equals(lastActivity)) {
						discordClient.updateActivity(currentActivity);
						lastActivity = currentActivity;
						logger().debug("Updated Discord activity to: " + currentActivity);
					}
				}
	}

	/**
	 *
	 */
	@Override
	public void onDisable() {
		AdvancedChatBridge.unregister(this);
		botIntegrationState = "unknown";
		chatConfig = null;
		chatConnection.reset();
		if (erasureRegistration != null) erasureRegistration.close();
		try { if (discordConsentRegistration != null) discordConsentRegistration.close(); }
		catch (Exception ex) { logger().warn("Discord consent registration cleanup failed: " + ex.getMessage()); }
		logger().warn("⚠️ Disabling " + this.getName() + " ...");
		if (serverThreadDispatcher != null) {
			serverThreadDispatcher.close();
		}
		shutdownTimers();
		if (name != null) {
			PluginShortcutVisibility.unregister(name);
			PluginInfoStatusProviders.unregisterProvider(name);
		}
		this.statusNotification("tc.status.disabled");
		stopDiscordClient();
		shutdownDiscordTransport();
		closeWebhookHttpClient();
		commandService = null;
		closeDatabase();
		DiscordConnect.instance = null;
	}

	private void stopDiscordClient() {
		JdaDiscordClient client = discordClient;
		discordClient = null;
		activeBotToken = null;
		if (client != null) {
			client.stopAccepting();
			submitDiscordTransport(client::close);
		}
	}

	private void handleDiscordClientStartFailure(JdaDiscordClient client) {
		client.close();
		if (discordClient == client) {
			discordClient = null;
			activeBotToken = null;
		}
	}

	private void closeWebhookHttpClient() {
		CloseableHttpAsyncClient client = webhookHttpClient;
		webhookHttpClient = null;
		if (client != null) {
			try {
				client.close();
			} catch (IOException ex) {
				logger().warn("Failed to close Discord webhook HTTP client: " + ex.getMessage());
			}
		}
	}

	void initializeTimers() {
		shutdownTimers();
		activityTimer = new Timer("OZDiscordConnect-ActivityTimer", true);
	}

	void shutdownTimers() {
		if (activityTask != null) {
			activityTask.cancel();
			activityTask = null;
		}
		if (activityTimer != null) {
			activityTimer.cancel();
			activityTimer.purge();
			activityTimer = null;
		}
	}

	private void closeDatabase() {
		if (sqliteCon != null) {
			try {
				sqliteCon.close();
			} catch (SQLException ex) {
				logger().warn("Failed to close Discord Connect database connection: " + ex.getMessage());
			}
			sqliteCon = null;
		}
		logger().warn("❌ " + this.getName() + " disabled.");
	}

	public void onPlayerCommand(PlayerCommandEvent event) {
		Player player = event.getPlayer();
		String lang = de.omegazirkel.risingworld.OZTools.getPlayerLanguage(player);
		String commandLine = event.getCommand();
		Vector3f pos = player.getPosition();

		String[] cmdParts = commandLine.split(" ", 2);
		String command = cmdParts[0];

		if (command.equals("/" + pluginCMD)) {
			// Invalid number of arguments (0)
			if (cmdParts.length < 2) {
				player.sendTextMessage(c.error + this.getName() + ":>" + c.text
						+ t.get("tc.msg.cmd.err.arguments", lang).replace("PH_CMD", c.error + command + c.text)
								.replace("PH_COMMAND_HELP", c.command + "/" + pluginCMD + " help\n" + c.text));
				return;
			}

			String option = cmdParts[1];

			switch (option) {
				case "restart":
					player.sendTextMessage(t.get("tc.restart.result." + requestRestartFromPlayer(player), player));
					break;
				case "info":
					PluginInfoStatusProviders.show(player, name);
					break;
				case "help":
					String helpMessage = t.get("tc.cmd.help", lang)
							.replace("PH_CMD_SUPPORT", c.command + "/support TEXT" + c.text)
							.replace("PH_CMD_HELP", c.command + "/" + pluginCMD + " help" + c.text)
							.replace("PH_CMD_RESTART", c.command + "/" + pluginCMD + " restart" + c.text)
							.replace("PH_CMD_INFO", c.command + "/" + pluginCMD + " info" + c.text)
							.replace("PH_CMD_STATUS", c.command + "/" + pluginCMD + " status" + c.text)
							.replace("PH_CMD_JOIN", c.command + "/joinDiscord" + c.text);
					player.sendTextMessage(c.okay + this.getName() + ":> " + c.text + helpMessage);
					break;
				case "status":
					PluginInfoStatusProviders.show(player, name);
					break;
				default:
					break;
			}

		} else if (command.equals("/support")) {
			if (cmdParts.length < 2) {
				return;
			}
			String message = cmdParts[1];
			if (!de.omegazirkel.risingworld.tools.ExternalDataConsent.isGranted(
					player, de.omegazirkel.risingworld.tools.ExternalDataConsent.Purpose.DISCORD)) {
				player.sendTextMessage(t.get("tc.support.consent.required", lang));
				return;
			}

			if (s.postSupport) {
				String supportMessage = "```" + player.getName() + ": " + message
						.replace("+screennogui", "🖼️")
						.replace("+screen", "🖼️")
						.replace("+sng ", "🖼️ ")
						.replace("+s ", "🖼️ ")
						+ (s.addTeleportCommand ? "\nTeleport command:> goto " + pos.x + " " + pos.y + " " + pos.z : "")
						+ "```";
				Boolean screenshotWithoutGui = message.contains("+screennogui") || message.contains("+sng ");
				if (s.supportScreenshot) {

					int playerResolutionX = player.getScreenResolutionX();
					float sizeFactor = 1.0f;
					if (playerResolutionX > s.maxScreenWidth) {
						sizeFactor = (s.maxScreenWidth * 1f / playerResolutionX * 1f);
					}
					logger().debug("Taking screenshot with factor " + sizeFactor);
					final int playerDbId = player.getDbID();
					final String playerLanguage = de.omegazirkel.risingworld.OZTools.getPlayerLanguage(player);
					player.createScreenshot(sizeFactor, 1, !screenshotWithoutGui, (BufferedImage bimg) -> {
						if (!de.omegazirkel.risingworld.tools.ExternalDataConsent.isGranted(
								playerDbId, de.omegazirkel.risingworld.tools.ExternalDataConsent.Purpose.DISCORD)) return;
						final ByteArrayOutputStream os = new ByteArrayOutputStream();
						try {
							ImageIO.write(bimg, "jpg", os);
							this.sendDiscordSupportMessage("SupportTicket", supportMessage, os.toByteArray(),
									playerLanguage);
							dispatchServer(() -> {
								Player onlinePlayer = Server.getPlayerByDbID(playerDbId);
								if (onlinePlayer != null) {
									onlinePlayer.sendTextMessage(
											c.okay + this.getName() + ":>" + c.text + t.get("tc.support.success", lang));
								}
							});
						} catch (Exception e) {
							// throw new UncheckedIOException(ioe);
							logger().error(e.toString());
						}
					});
				} else {
					this.sendDiscordSupportMessage("SupportTicket", supportMessage, de.omegazirkel.risingworld.OZTools.getPlayerLanguage(player));
					player.sendTextMessage(c.okay + this.getName() + ":>" + c.text + t.get("tc.support.success", lang));
				}
			} else {
				player.sendTextMessage(
						c.error + this.getName() + ":>" + c.text + t.get("tc.support.notavailable", lang));
			}
		} else if (command.equals("/joinDiscord")) {
			if (s.joinDiscord.isEmpty()) {
				player.sendTextMessage(c.error + this.getName() + ":>" + c.text + t.get("tc.cmd.joindiscord.na", lang));
			} else {
				player.connectToDiscord("https://discord.gg/" + s.joinDiscord);
			}
		}

	}

	/**
	 *
	 * @param event
	 */
	public void onPlayerChat(PlayerChatEvent event) {

		if (event.isCancelled() || AdvancedChatBridge.skipNative(CHAT_CHANNEL_KEY, event)) return;
		ChatRoute route = currentChatRoute();
		if (route == null) return;
		String message = event.getChatMessage();
		String noColorText = DiscordColors.stripTags(message);
		pluginGlobalIntercom = getPluginByName("OZ - Global Intercom");
		if (pluginGlobalIntercom != null) {
			if (noColorText.startsWith("#%")) noColorText = noColorText.substring(2);
			else if (isGlobalIntercomMessage(event.getPlayer(), message)) return;
		}
		if (noColorText.isBlank()) return;
		event.setCancelled(true);
		routeOutgoingChat(route, event.getPlayer(), noColorText, false);
	}

	private boolean routeAdvancedChat(Player player, String message) {
		ChatRoute route = currentChatRoute();
		return route != null && routeOutgoingChat(route, player, DiscordColors.stripTags(message), true);
	}

	private boolean routeOutgoingChat(ChatRoute route, Player player, String noColorText, boolean advancedChat) {
		if (!ExternalDataConsent.isGranted(player, Purpose.DISCORD)) {
			player.sendTextMessage(t.get("tc.chat.consent.required", player));
			return false;
		}
		if (noColorText.isBlank()) return true;

		String teleportCommand = "`goto " + player.getPosition().toString().replaceAll("[,()]", "") + "`";
		ChatShortcutParser.Result shortcuts = ChatShortcutParser.parse(noColorText, teleportCommand);
		noColorText = shortcuts.message();
		// check for teleport shortcut

		// check for screenshot shortcut
		Boolean screenshotWithoutGui = shortcuts.screenshotWithoutGui();
		Boolean hasScreenshot = shortcuts.hasScreenshot();

		if (s.allowScreenshots == true && hasScreenshot == true) {
			int playerResolutionX = player.getScreenResolutionX();
			float sizeFactor = 1.0f;
			if (playerResolutionX > s.maxScreenWidth) {
				sizeFactor = (s.maxScreenWidth * 1f / playerResolutionX * 1f);
			}
			final String textToSend = noColorText;
			final String playerName = player.getName();
			final int playerDbId = player.getDbID();
			final String playerLanguage = de.omegazirkel.risingworld.OZTools.getPlayerLanguage(player);
			logger().debug("Taking screenshot with factor " + sizeFactor);
			player.createScreenshot(sizeFactor, 1, !screenshotWithoutGui, (BufferedImage bimg) -> {
				if (!de.omegazirkel.risingworld.tools.ExternalDataConsent.isGranted(
						playerDbId, Purpose.DISCORD)) return;
				final ByteArrayOutputStream os = new ByteArrayOutputStream();
				try {
					ImageIO.write(bimg, "jpg", os);
					submitPlayerChat(route, playerDbId, playerName, textToSend, os.toByteArray(), playerLanguage);
				} catch (Exception e) {
					// throw new UncheckedIOException(ioe);
					logger().error(e.toString());
				}
			});
		} else {
			if (hasScreenshot == true) {
				logger().warn("⚠️ Screenshot taking not enabled");
			}
			submitPlayerChat(route, player.getDbID(), player.getName(), noColorText, null,
					de.omegazirkel.risingworld.OZTools.getPlayerLanguage(player));
		}
		if (advancedChat) {
			String color = player.isAdmin() ? s.colorLocalAdmin : s.colorLocalOther;
			AdvancedChatBridge.sendFromPlayer(CHAT_CHANNEL_KEY, player, noColorText, color,
					recipient -> ExternalDataConsent.isGranted(recipient, Purpose.DISCORD));
		} else {
			broadcastChatMessage(player, noColorText);
		}
		return true;
	}

	private boolean isGlobalIntercomMessage(Player player, String message) {
		try {
			Object result = pluginGlobalIntercom.getClass()
					.getMethod("isGIMessage", Player.class, String.class)
					.invoke(pluginGlobalIntercom, player, message);
			return Boolean.TRUE.equals(result);
		} catch (ReflectiveOperationException ex) {
			logger().warn("Global Intercom does not provide isGIMessage(Player, String); chat filtering disabled: "
					+ ex.getMessage());
			pluginGlobalIntercom = null;
			return false;
		}
	}

	/**
	 *
	 * @param eventPlayer
	 * @param noColorText
	 */
	private void broadcastChatMessage(Player eventPlayer, String noColorText) {
		Player[] players = Server.getAllPlayers();
		for (Player player : players) {
			if (!de.omegazirkel.risingworld.tools.ExternalDataConsent.isGranted(player,
					de.omegazirkel.risingworld.tools.ExternalDataConsent.Purpose.DISCORD)) continue;
			String color = s.colorLocalOther;
			if (player.getUID() == eventPlayer.getUID()) {
				color = s.colorLocalSelf;
			} else if (eventPlayer.isAdmin()) {
				color = s.colorLocalAdmin;
			}

			String group = "";

			if (s.showGroup) {
				group = " (" + eventPlayer.getPermissionGroup() + ")";
			}

			player.sendTextMessage(
					Colors.chatLine(DiscordColors.tag(color), s.defaultChatPrefix.replace("**PH_LANGUAGE**", de.omegazirkel.risingworld.OZTools.getPlayerLanguage(eventPlayer))
							+ eventPlayer.getName() + group, noColorText));
		}
	}

	/**
	 *
	 * @param event
	 */
	public void onPlayerSpawn(PlayerSpawnEvent event) {
		if (currentChatRoute() != null) notifyPendingChatConsent(event.getPlayer());
		if (s.sendPluginWelcome) {
			Player player = event.getPlayer();
			String lang = de.omegazirkel.risingworld.OZTools.getPlayerLanguage(player);
			player.sendTextMessage(t.get("tc.msg.plugin.welcome", lang)
					.replace("PH_PLUGIN_NAME", getDescription("name"))
					.replace("PH_PLUGIN_CMD", pluginCMD)
					.replace("PH_PLUGIN_VERSION", getDescription("version")));
		}
	}

	/**
	 *
	 * @param event
	 */

	/**
	 *
	 * @param event
	 */

	public void sendDiscordMessageToTextChannel(String message, long channelId) {
		sendDiscordMessageToTextChannel(message, channelId, null);
	}

	/**
	 * use this to send a message to a discord channel from other plugins than
	 * DiscordConnect
	 * 
	 * @param message
	 * @param channelId
	 * @param image
	 */
	public void sendDiscordMessageToTextChannel(String message, long channelId, byte[] image) {
		byte[] imageCopy = image == null ? null : Arrays.copyOf(image, image.length);
		JdaDiscordClient client = discordClient;
		submitDiscordTransport(() -> sendDiscordMessageToTextChannelNow(client, message, channelId, imageCopy));
	}

	/** Topic-aware public API. A blank topic retains direct channel delivery. */
	public void sendDiscordMessageToTextChannel(String message, long channelId, byte[] image, String topic) {
		final String normalized;
		try {
			normalized = DiscordThreadRegistry.normalize(topic);
		} catch (IllegalArgumentException ex) {
			logger().error("Invalid Discord topic for channel " + channelId + ": " + ex.getMessage());
			return;
		}
		if (normalized == null) {
			sendDiscordMessageToTextChannel(message, channelId, image);
			return;
		}
		byte[] imageCopy = image == null ? null : Arrays.copyOf(image, image.length);
		submitDiscordTransport(() -> {
			JdaDiscordClient client = discordClient;
			if (channelId <= 0 || client == null || threadRegistry == null) {
				logger().error("Cannot route Discord topic '" + normalized + "' in channel " + channelId
						+ ": channel, bot, or registry unavailable");
				return;
			}
			try {
				ThreadChannel thread = client.resolveThread(channelId, normalized, threadRegistry);
				try {
					client.sendThreadMessage(thread, message, imageCopy);
				} catch (ErrorResponseException ex) {
					if (ex.getErrorResponse() == ErrorResponse.UNKNOWN_CHANNEL) {
						threadRegistry.remove(channelId, normalized);
					}
					throw ex;
				}
			} catch (IOException | RuntimeException ex) {
				logger().error("Discord topic delivery failed for channel " + channelId + " and topic '"
						+ normalized + "': " + ex.getMessage());
			}
		});
	}

	private void sendDiscordMessageToTextChannelNow(JdaDiscordClient client, String message, long channelId, byte[] image) {
		if (channelId == 0) {
			logger().warn("⚠️ channelId = 0, set channelId in plugin settings or deactivate this channel");
			return;
		}
		if (client == null) {
			logger().warn("Cannot send direct Discord channel message while bot is disabled");
			return;
		}
		client.sendChannelMessage(channelId, message, image);
	}

	/**
	 *
	 * @param username
	 * @param text
	 * @param channel
	 * @param image
	 */
	private void sendDiscordMessageToWebHook(String username, String text, URI channel, byte[] image) {
		byte[] imageCopy = image == null ? null : Arrays.copyOf(image, image.length);
		submitDiscordTransport(() -> sendDiscordMessageToWebHookNow(username, text, channel, imageCopy));
	}

	/** Optional webhook route to the same persistent thread identity as bot messages. */
	public void sendDiscordMessageToWebHook(String username, String text, URI webhookUrl, byte[] image,
			long parentChannelId, String topic) {
		final String normalized;
		try {
			normalized = DiscordThreadRegistry.normalize(topic);
		} catch (IllegalArgumentException ex) {
			logger().error("Invalid Discord webhook topic for channel " + parentChannelId + ": " + ex.getMessage());
			return;
		}
		byte[] imageCopy = image == null ? null : Arrays.copyOf(image, image.length);
		submitDiscordTransport(() -> {
			if (normalized == null) {
				sendDiscordMessageToWebHookNow(username, text, webhookUrl, imageCopy);
				return;
			}
			JdaDiscordClient client = discordClient;
			if (parentChannelId <= 0 || client == null || threadRegistry == null || webhookUrl == null) {
				logger().error("Cannot route Discord webhook topic '" + normalized + "' in channel "
						+ parentChannelId + ": channel, bot, registry, or webhook unavailable");
				return;
			}
			try {
				long threadId = client.resolveThread(parentChannelId, normalized, threadRegistry).getIdLong();
				if (webhookUrl.getRawFragment() != null || (webhookUrl.getRawQuery() != null
						&& Arrays.stream(webhookUrl.getRawQuery().split("&"))
								.anyMatch(part -> part.equals("thread_id") || part.startsWith("thread_id=")))) {
					throw new IllegalArgumentException("Webhook URL already selects a thread or has a fragment");
				}
				String separator = webhookUrl.getRawQuery() == null ? "?" : "&";
				URI routedUrl = URI.create(webhookUrl + separator + "thread_id=" + threadId);
				sendDiscordMessageToWebHookNow(username, text, routedUrl, imageCopy);
			} catch (IOException | RuntimeException ex) {
				logger().error("Discord webhook topic delivery failed for channel " + parentChannelId
						+ " and topic '" + normalized + "': " + ex.getMessage());
			}
		});
	}

	private void sendDiscordMessageToWebHookNow(String username, String text, URI channel, byte[] image) {
		if (channel == null || channel.toString().isBlank()) {
			logger().error("⚠️ Cant send message to webhook <channel:" +
					channel + "> <text:" + text + "> <username:" + username + ">");
			return;
		}
		// Username Validation
		username = username.replaceAll("[@:`]", "");
		if (username.length() < 2)
			username += "__";
		if (username.length() > 32)
			username = username.substring(0, 31);

		java.util.Map<String, String> json = new java.util.HashMap<>();
		json.put("content", text);
		json.put("username", username);

		if (s.overrideAvatar) {
			String avatarUrl = "https://api.adorable.io/avatars/128/" + username.replace(" ", "%20");
			json.put("avatar_url", avatarUrl);
		}

		CloseableHttpAsyncClient client = webhookHttpClient;
		if (client == null) {
			logger().warn("Discord webhook HTTP client is unavailable");
			return;
		}
		try {

			// ---------- send text message ----------
			SimpleHttpRequest post = SimpleHttpRequest.create(Method.POST, channel);
			post.setBody(new Gson().toJson(json), ContentType.APPLICATION_JSON);

			CompletableFuture<SimpleHttpResponse> textFuture = new CompletableFuture<>();

			client.execute(post, new FutureCallback<>() {
				@Override
				public void completed(SimpleHttpResponse result) {
					int status = result.getCode();
					if (status < 200 || status >= 300) {
						logger().error("Discord text webhook failed with HTTP " + status + ": " + result.getBodyText());
					} else if (status != 204) {
						logger().debug("Discord text response: " + status + "\n" + result.getBodyText());
					}
					textFuture.complete(result);
				}

				@Override
				public void failed(Exception ex) {
					logger().error("Discord text failed: " + ex.getMessage());
					textFuture.completeExceptionally(ex);
				}

				@Override
				public void cancelled() {
					logger().error("Discord text request cancelled");
					textFuture.cancel(true);
				}
			});

			// ---------- Optional: Image ----------
			CompletableFuture<SimpleHttpResponse> imageFuture = new CompletableFuture<>();

			if (image != null) {
				try {
					// random boundary generation (required for multipart)
					String boundary = "----BOUNDARY_" + System.currentTimeMillis();

					// Multipart Body
					MultipartEntityBuilder builder = MultipartEntityBuilder.create()
							.setMode(HttpMultipartMode.STRICT)
							.setBoundary(boundary)
							.addTextBody("username", username,
									ContentType.TEXT_PLAIN.withCharset(StandardCharsets.UTF_8));

					if (s.overrideAvatar) {
						builder.addTextBody(
								"avatar_url",
								"https://api.adorable.io/avatars/128/" + username.replace(" ", "%20"),
								ContentType.TEXT_PLAIN.withCharset(StandardCharsets.UTF_8));
					}

					builder.addBinaryBody("file", image, ContentType.IMAGE_JPEG, "screenshot.jpg");

					HttpEntity multipart = builder.build();

					// Entity to ByteArray
					ByteArrayOutputStream baos = new ByteArrayOutputStream();
					multipart.writeTo(baos);
					byte[] bodyBytes = baos.toByteArray();

					// Request aufbauen
					SimpleHttpRequest req = SimpleHttpRequest.create("POST", channel);
					req.setHeader("Content-Type", "multipart/form-data; boundary=" + boundary);
					req.setBody(bodyBytes, ContentType.MULTIPART_FORM_DATA);

					// Request ausführen
					client.execute(req, new FutureCallback<>() {
						@Override
						public void completed(SimpleHttpResponse result) {
							int status = result.getCode();
							if (status < 200 || status >= 300) {
								logger().error("Discord image webhook failed with HTTP " + status + ": " + result.getBodyText());
							} else if (status != 204) {
								logger().debug("Discord image response: " + status + "\n" + result.getBodyText());
							}
							imageFuture.complete(result);
						}

						@Override
						public void failed(Exception ex) {
							logger().error("Discord image failed: " + ex.getMessage());
							imageFuture.completeExceptionally(ex);
						}

						@Override
						public void cancelled() {
							logger().error("Discord image request cancelled");
							imageFuture.cancel(true);
						}
					});

				} catch (Exception ex) {
					logger().error("Error building multipart request: " + ex.getMessage());
					imageFuture.completeExceptionally(ex);
				}
			} else {
				imageFuture.complete(null);
			}

			// ---------- optional wait ----------
			CompletableFuture.allOf(textFuture, imageFuture).get();

		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		} catch (Exception ex) {
			logger().error("Discord webhook request failed: " + ex.getMessage());
			ex.printStackTrace();
		}
	}

	private void submitDiscordTransport(Runnable task) {
		ThreadPoolExecutor executor = discordTransportExecutor;
		if (executor == null || executor.isShutdown()) {
			logger().warn("Discord transport is unavailable; message dropped");
			return;
		}
		executor.execute(() -> {
			try {
				task.run();
			} catch (RuntimeException ex) {
				logger().error("Discord transport failed: " + ex.getMessage());
			}
		});
	}

	private void shutdownDiscordTransport() {
		ThreadPoolExecutor executor = discordTransportExecutor;
		discordTransportExecutor = null;
		if (executor == null) {
			return;
		}
		executor.shutdown();
		try {
			if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
				executor.shutdownNow();
			}
		} catch (InterruptedException ex) {
			executor.shutdownNow();
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * 
	 * @param username
	 * @param text
	 */
	public void sendDiscordChatMessage(String username, String text, String language) {
		this.sendDiscordChatMessage(username, text, null, language);
	}

	/**
	 * 
	 * @param username
	 * @param text
	 * @param image
	 */
	public void sendDiscordChatMessage(String username, String text, byte[] image, String language) {
		if (s.webHookChatUrl != null && !s.webHookChatUrl.toString().isBlank())
			this.sendDiscordMessageToWebHook(username, text, s.webHookChatUrl, image);
		else if (s.chatChannelId != 0 && discordClient != null) {
			String message = s.discordChatSyntax
					.replace("**PH_PLAYER**", username)
					.replace("**PH_MESSAGE**", text)
					.replace("**PH_LANGUAGE**", language);
			sendDiscordMessageToTextChannel(message, s.chatChannelId, image);
		} else {
			logger().error("❌ Unable to send chat message: " + text);
		}
	}

	/**
	 *
	 * @param username
	 * @param text
	 * @param language
	 */
	private void sendDiscordSupportMessage(String username, String text, String language) {
		this.sendDiscordSupportMessage(username, text, null, language);
	}

	/**
	 * 
	 * @param username
	 * @param text
	 * @param image
	 */
	private void sendDiscordSupportMessage(String username, String text, byte[] image, String language) {
		if (s.webHookSupportUrl != null && !s.webHookSupportUrl.toString().isBlank())
			this.sendDiscordMessageToWebHook(username, text, s.webHookSupportUrl, image);
		else if (s.supportChannelId != 0 && discordClient != null) {
			String message = s.discordChatSyntax
					.replace("**PH_PLAYER**", username)
					.replace("**PH_MESSAGE**", text)
					.replace("**PH_LANGUAGE**", language);
			this.sendDiscordMessageToTextChannel(message, s.supportChannelId, image);
		} else {
			logger().error("❌ Unable to send support message: " + text);
		}
	}

	/**
	 * public API for status channel
	 *
	 * @param username
	 * @param text
	 */
	public void sendDiscordStatusMessage(String text) {
		if (s.webHookStatusUrl != null && !s.webHookStatusUrl.toString().isBlank())
			this.sendDiscordMessageToWebHook(getStatusUserName(), text, s.webHookStatusUrl, null);
		else if (s.statusChannelId != 0 && discordClient != null) {
			this.sendDiscordMessageToTextChannel(text, s.statusChannelId);
		} else {
			logger().error("❌ Unable to send status message: " + text);
		}
	}

	/**
	 * public API for event channel
	 *
	 * @param username
	 * @param text
	 */
	public void sendDiscordEventMessage(String text) {
		if (s.webHookEventUrl != null && !s.webHookEventUrl.toString().isBlank())
			this.sendDiscordMessageToWebHook(getStatusUserName(), text, s.webHookEventUrl, null);
		else if (s.eventChannelId != 0 && discordClient != null) {
			this.sendDiscordMessageToTextChannel(text, s.eventChannelId);
		} else {
			logger().error("❌ Unable to send event message: " + text);
		}
	}

	/**
	 *
	 * @param times
	 */
	public boolean dispatchServer(Runnable task) {
		return serverThreadDispatcher != null && serverThreadDispatcher.dispatch(task);
	}

	public boolean dispatchDiscordChat(DiscordChatMessage message) {
		JdaDiscordClient bot = discordClient;
		return bot != null && dispatchDiscordChat(bot, bot.connectionEpoch(), message);
	}

	public boolean dispatchDiscordChat(JdaDiscordClient bot, long connectionEpoch, DiscordChatMessage message) {
		ChatConfig config = chatConfig;
		return dispatchServer(() -> {
			ChatRoute route = currentChatRoute();
			if (route == null || route.bot() != bot || route.connectionEpoch() != connectionEpoch
					|| route.config() != config) return;
			if (!message.channelName().equalsIgnoreCase(config.incomingChannel())
					&& message.channelId() != config.channelId()) {
				return;
			}
			String color = message.admin() && s.showGroup ? s.colorLocalAdmin : s.colorLocalDiscord;
			if (renderWithAdvancedChat(message.displayName(), message.content(), color)) return;
			String group = message.admin() && s.showGroup ? " (discord/admin)" : "";
			for (Player player : Server.getAllPlayers()) {
				if (de.omegazirkel.risingworld.tools.ExternalDataConsent.isGranted(player,
						de.omegazirkel.risingworld.tools.ExternalDataConsent.Purpose.DISCORD)) {
					player.sendTextMessage(Colors.chatLine(DiscordColors.tag(color), s.defaultChatPrefix.replace("**PH_LANGUAGE**", "discord")
							+ message.displayName() + group, message.content()));
				}
			}
		});
	}

	private boolean renderWithAdvancedChat(String name, String message, String color) {
		return AdvancedChatBridge.sendToChannel(CHAT_CHANNEL_KEY, name, message, null, color,
				player -> ExternalDataConsent.isGranted(player, Purpose.DISCORD));
	}

	public boolean dispatchDiscordCommand(DiscordCommandRequest request) {
		return dispatchServer(() -> {
			DiscordCommandService service = commandService;
			if (service == null) {
				sendDiscordCommandResult(DiscordCommandResult.text(request.responseToken(), "Plugin is disabled"));
				return;
			}
			sendDiscordCommandResult(service.execute(request));
		});
	}

	private void sendDiscordCommandResult(DiscordCommandResult result) {
		submitDiscordTransport(() -> {
			JdaDiscordClient client = discordClient;
			if (client != null) {
				client.sendResult(result);
			}
		});
	}

	/**
	 *
	 * @param i18nIndex
	 * @param playerName
	 */
	private void broadcastMessage(String i18nIndex, String playerName) {
		for (Player player : Server.getAllPlayers()) {
			try {
				String lang = de.omegazirkel.risingworld.OZTools.getPlayerLanguage(player);
				player.sendTextMessage(c.warning + this.getName() + ":> " + c.text
						+ t.get(i18nIndex, lang).replace("PH_PLAYER", playerName));
			} catch (Exception e) {
				logger().error(e.getLocalizedMessage());
				e.printStackTrace();
			}
		}
	}

	/**
	 *
	 * @param i18nIndex
	 * @param number
	 */
	private void broadcastMessage(String i18nIndex, int number) {
		for (Player player : Server.getAllPlayers()) {
			try {
				String lang = de.omegazirkel.risingworld.OZTools.getPlayerLanguage(player);
				player.sendTextMessage(c.warning + this.getName() + ":> " + c.text
						+ t.get(i18nIndex, lang).replace("PH_NUMBER", number + ""));
			} catch (Exception e) {
				logger().error(e.getLocalizedMessage());
				e.printStackTrace();
			}
		}
	}

	/**
	 *
	 * @param i18nIndex
	 */
	private void broadcastMessage(String i18nIndex) {
		this.broadcastMessage(i18nIndex, "");
	}

	public void onSettingsChanged(Path settingsPath) {
		if (s.reportSettingsChanged) {
			this.sendDiscordStatusMessage(t.get("tc.update.settings", s.botLang));
		}
		s.initSettings(settingsPath.toString());
		this.initialize();
	}

	public void statusNotification(String message) {
		if (s.reportServerStatus) {
			String messageText = t.get(message, s.botLang)
					.replace("PH_PLUGIN_NAME", this.getDescription("name"))
					.replace("PH_PLUGIN_VERSION", this.getDescription("version"))
					.replace("PH_PLAYER_COUNT", Server.getPlayerCount() + "");
			// Direct channel sends are queued behind an in-progress JDA startup.
			if (canSendStatusNotification(
					s.webHookStatusUrl != null && !s.webHookStatusUrl.toString().isBlank(),
					s.botEnable,
					discordClient != null)) {

				this.sendDiscordStatusMessage(messageText);
			} else {
				logger().warn("Could not send: " + messageText);
			}
		}
	}

	static boolean canSendStatusNotification(boolean webhookConfigured, boolean botEnabled, boolean clientPresent) {
		return webhookConfigured || (botEnabled && clientPresent);
	}

	private void updateDiscordActivity(String activity) {
		JdaDiscordClient client = discordClient;
		if (client != null) {
			client.updateActivity(activity);
		}
	}
}

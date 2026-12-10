package de.omegazirkel.risingworld.discordconnect;

import java.time.Duration;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.dv8tion.jda.api.Permission;

import de.omegazirkel.risingworld.DiscordConnect;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.events.ExceptionEvent;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.events.StatusChangeEvent;
import net.dv8tion.jda.api.events.guild.GuildReadyEvent;
import net.dv8tion.jda.api.events.guild.GuildUnavailableEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.SessionDisconnectEvent;
import net.dv8tion.jda.api.events.session.SessionResumeEvent;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.FileUpload;

public final class JdaDiscordClient implements EventListener, AutoCloseable {
    private final DiscordConnect plugin;
    private final PluginSettings settings;
    private final Map<String, InteractionHook> responses = new ConcurrentHashMap<>();
    private volatile JDA jda;
    private volatile String ownerId;
    private volatile boolean accepting;
    private final AtomicLong connectionEpoch = new AtomicLong();

    public JdaDiscordClient(DiscordConnect plugin) {
        this.plugin = plugin;
        this.settings = PluginSettings.getInstance();
    }

    public void start() throws InterruptedException {
        accepting = true;
        JDA connection = JDABuilder.createLight(settings.botToken,
                GatewayIntent.GUILD_MESSAGES, GatewayIntent.MESSAGE_CONTENT)
                .addEventListeners(this)
                .build();
        jda = connection;
        connection.awaitReady();
        ownerId = connection.retrieveApplicationInfo().complete().getOwner().getId();
        connection.getGuilds().forEach(CommandRegistry::syncCommands);
        updateActivity("Running, waiting for players!");
        DiscordConnect.logger().info("JDA Discord client is ready");
    }

    public boolean isReady() {
        JDA connection = jda;
        return accepting && connection != null && connection.getStatus() == JDA.Status.CONNECTED;
    }

    public long connectionEpoch() { return connectionEpoch.get(); }

    public boolean canReceiveChat(long channelId, String channelName) {
        JDA connection = jda;
        if (connection == null || !isReady()) return false;
        return connection.getTextChannels().stream()
                .filter(channel -> channel.getIdLong() == channelId || channel.getName().equalsIgnoreCase(channelName))
                .anyMatch(channel -> !connection.getUnavailableGuilds().contains(channel.getGuild().getId())
                        && channel.getGuild().getSelfMember().hasPermission(channel, Permission.VIEW_CHANNEL));
    }

    public boolean canSendChat(long channelId) {
        JDA connection = jda;
        if (connection == null || !isReady() || channelId <= 0) return false;
        TextChannel channel = connection.getTextChannelById(channelId);
        return channel != null && !connection.getUnavailableGuilds().contains(channel.getGuild().getId())
                && channel.canTalk();
    }

    public void stopAccepting() {
        accepting = false;
    }

    public void updateActivity(String activity) {
        JDA connection = jda;
        if (connection != null) {
            connection.getPresence().setActivity(Activity.playing(activity));
        }
    }

    public void sendChannelMessage(long channelId, String message, byte[] image) {
        JDA connection = jda;
        if (connection == null) {
            DiscordConnect.logger().warn("Cannot send Discord channel message while JDA is stopped");
            return;
        }
        TextChannel channel = connection.getTextChannelById(channelId);
        if (channel == null) {
            DiscordConnect.logger().error("Discord text channel " + channelId + " was not found");
            return;
        }
        if (image == null) {
            channel.sendMessage(message).complete();
        } else {
            channel.sendMessage(message).addFiles(FileUpload.fromData(image, "screenshot.jpg")).complete();
        }
    }

    /** Runs on Discord Connect's serial transport worker. */
    public ThreadChannel resolveThread(long parentChannelId, String topic, DiscordThreadRegistry registry) throws IOException {
        JDA connection = jda;
        if (connection == null || !isReady()) throw new IllegalStateException("Discord bot is unavailable");
        TextChannel parent = connection.getTextChannelById(parentChannelId);
        if (parent == null) throw new IllegalStateException("Discord text channel " + parentChannelId + " was not found");

        Long savedId = registry.get(parentChannelId, topic);
        if (savedId != null) {
            ThreadChannel cached = connection.getThreadChannelById(savedId);
            if (cached != null && cached.isPublic() && cached.getParentChannel().getIdLong() == parentChannelId) {
                return prepareThread(cached);
            }
        }

        List<ThreadChannel> threads = new ArrayList<>();
        parent.getGuild().retrieveActiveThreads().complete().stream()
                .filter(thread -> thread.isPublic() && thread.getParentChannel().getIdLong() == parentChannelId)
                .forEach(threads::add);
        parent.retrieveArchivedPublicThreadChannels().iterator().forEachRemaining(threads::add);

        ThreadChannel selected = DiscordThreadSelector.select(threads, savedId, topic,
                ThreadChannel::getIdLong, ThreadChannel::getName);
        if (savedId != null) {
            if (threads.stream().noneMatch(thread -> thread.getIdLong() == savedId)) {
                DiscordConnect.logger().warn("Discord thread " + savedId + " for channel " + parentChannelId
                        + " and topic '" + topic + "' was deleted; recovering by name");
                registry.remove(parentChannelId, topic);
            }
        }
        if (selected == null) {
            selected = parent.createThreadChannel(topic).complete();
            registry.put(parentChannelId, topic, selected.getIdLong());
        } else if (savedId == null || savedId != selected.getIdLong()) {
            registry.put(parentChannelId, topic, selected.getIdLong());
        }
        return prepareThread(selected);
    }

    private static ThreadChannel prepareThread(ThreadChannel thread) {
        if (thread.isLocked()) throw new IllegalStateException("Discord thread " + thread.getId() + " is locked");
        if (thread.isArchived()) thread.getManager().setArchived(false).complete();
        if (!thread.isJoined()) thread.join().complete();
        return thread;
    }

    public void sendThreadMessage(ThreadChannel thread, String message, byte[] image) {
        if (image == null) thread.sendMessage(message).complete();
        else thread.sendMessage(message).addFiles(FileUpload.fromData(image, "screenshot.jpg")).complete();
    }

    public void sendResult(DiscordCommandResult result) {
        InteractionHook hook = responses.remove(result.responseToken());
        if (hook == null) {
            DiscordConnect.logger().warn("Discord interaction expired or was already answered");
            return;
        }
        try {
            if (result.fileContent() == null) {
                hook.editOriginal(result.content()).complete();
            } else {
                hook.editOriginal(result.content())
                        .setFiles(FileUpload.fromData(result.fileContent(), result.fileName()))
                        .complete();
            }
        } catch (RuntimeException ex) {
            DiscordConnect.logger().warn("Failed to answer Discord interaction: " + ex.getMessage());
        }
    }

    @Override
    public void onEvent(GenericEvent event) {
        if (event instanceof MessageReceivedEvent message) {
            onMessage(message);
        } else if (event instanceof SlashCommandInteractionEvent command) {
            onCommand(command);
        } else if (event instanceof GuildReadyEvent ready && accepting) {
            CommandRegistry.syncCommands(ready.getGuild());
            DiscordConnect.logger().info("Discord guild available: " + ready.getGuild().getName());
        } else if (event instanceof GuildUnavailableEvent unavailable) {
            DiscordConnect.logger().warn("Discord guild unavailable: " + unavailable.getGuild().getName());
        } else if (event instanceof ReadyEvent) {
            DiscordConnect.logger().info("Discord connection ready");
        } else if (event instanceof SessionResumeEvent) {
            DiscordConnect.logger().info("Discord connection reconnected");
        } else if (event instanceof SessionDisconnectEvent) {
            DiscordConnect.logger().warn("Discord connection disconnected");
        } else if (event instanceof StatusChangeEvent status && status.getOldStatus() == JDA.Status.CONNECTED) {
            connectionEpoch.incrementAndGet();
        } else if (event instanceof ExceptionEvent exception) {
            Throwable cause = exception.getCause();
            DiscordConnect.logger().warn("JDA callback exception: " + (cause == null ? "unknown" : cause.getMessage()));
        }
    }

    private void onMessage(MessageReceivedEvent event) {
        if (!accepting || !event.isFromGuild() || !(event.getChannel() instanceof TextChannel) || event.getAuthor().isBot()) {
            return;
        }
        Guild guild = event.getGuild();
        DiscordChatMessage message = new DiscordChatMessage(
                event.getMessage().getContentDisplay(),
                event.getAuthor().getId(),
                event.getMember() == null ? event.getAuthor().getName() : event.getMember().getEffectiveName(),
                isAdmin(event.getAuthor().getId()),
                guild.getIdLong(),
                guild.getName(),
                event.getChannel().getIdLong(),
                event.getChannel().getName());
        plugin.dispatchDiscordChat(this, connectionEpoch(), message);
    }

    private void onCommand(SlashCommandInteractionEvent event) {
        if (!accepting) {
            event.reply("Plugin is disabled").setEphemeral(true).queue();
            return;
        }
        if (!event.isFromGuild()) {
            event.reply("Commands are only available in a server").setEphemeral(true).queue();
            return;
        }
        event.deferReply(true).queue(hook -> {
            String token = UUID.randomUUID().toString();
            responses.put(token, hook);
            Map<String, String> options = event.getOptions().stream()
                    .collect(java.util.stream.Collectors.toUnmodifiableMap(
                            option -> option.getName().toLowerCase(),
                            option -> option.getAsString()));
            DiscordCommandRequest request = new DiscordCommandRequest(
                    token,
                    event.getName().toLowerCase(),
                    options,
                    event.getUser().getId(),
                    event.getMember() == null ? event.getUser().getName() : event.getMember().getEffectiveName(),
                    isAdmin(event.getUser().getId()),
                    event.getGuild().getIdLong(),
                    event.getGuild().getName());
            if (!plugin.dispatchDiscordCommand(request)) {
                sendResult(DiscordCommandResult.text(token, "Plugin is shutting down or its command queue is full"));
            }
        }, error -> DiscordConnect.logger().warn("Failed to defer Discord command: " + error.getMessage()));
    }

    private boolean isAdmin(String userId) {
        return userId.equals(ownerId) || settings.botAdminIds.contains(userId);
    }

    @Override
    public void close() {
        stopAccepting();
        responses.values().forEach(hook -> hook.editOriginal("Plugin was disabled before the command completed").queue());
        responses.clear();
        JDA connection = jda;
        jda = null;
        if (connection == null) {
            return;
        }
        connection.getPresence().setActivity(Activity.playing("Shutting down..."));
        connection.shutdown();
        try {
            if (!connection.awaitShutdown(Duration.ofSeconds(5))) {
                connection.shutdownNow();
                connection.awaitShutdown(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ex) {
            connection.shutdownNow();
            Thread.currentThread().interrupt();
        }
        DiscordConnect.logger().info("JDA Discord client stopped");
    }
}

package de.omegazirkel.risingworld.discordconnect;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.apache.hc.client5.http.async.methods.SimpleHttpRequest;
import org.apache.hc.client5.http.async.methods.SimpleHttpResponse;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.Method;
import org.apache.hc.core5.util.Timeout;

import com.google.gson.JsonParser;

/** Confirms both directions before public chat is gated on consent. */
public final class DiscordChatConnection {
    private static final long PROBE_INTERVAL = Duration.ofSeconds(10).toNanos();
    private static final long PROBE_VALIDITY = Duration.ofSeconds(16).toNanos();

    private record Probe(URI url, JdaDiscordClient client, long epoch, long startedAt) { }

    private Probe probe;
    private Probe confirmed;

    public synchronized void reset() {
        probe = null;
        confirmed = null;
    }

    public synchronized void refresh(URI url, JdaDiscordClient bot, CloseableHttpAsyncClient http) {
        if (url == null || bot == null || !bot.isReady() || http == null) return;
        long now = System.nanoTime();
        long epoch = bot.connectionEpoch();
        if (matches(url, bot, epoch) && now - probe.startedAt() < PROBE_INTERVAL) return;
        Probe current = new Probe(url, bot, epoch, now);
        probe = current;
        SimpleHttpRequest request = SimpleHttpRequest.create(Method.GET, url);
        request.setConfig(RequestConfig.custom().setResponseTimeout(Timeout.of(4, TimeUnit.SECONDS)).build());
        try {
            http.execute(request, new FutureCallback<>() {
                @Override public void completed(SimpleHttpResponse response) {
                    confirm(current, isIncomingWebhook(response));
                }
                @Override public void failed(Exception error) { confirm(current, false); }
                @Override public void cancelled() { confirm(current, false); }
            });
        } catch (RuntimeException ex) {
            confirm(current, false);
        }
    }

    public synchronized boolean webhookReady(URI url, JdaDiscordClient bot, long epoch) {
        return confirmed != null && confirmed.client() == bot && confirmed.epoch() == epoch
                && confirmed.url().equals(url) && System.nanoTime() - confirmed.startedAt() < PROBE_VALIDITY;
    }

    private boolean matches(URI url, JdaDiscordClient bot, long epoch) {
        return probe != null && probe.client() == bot && probe.epoch() == epoch && probe.url().equals(url);
    }

    private synchronized void confirm(Probe completed, boolean ready) {
        if (probe == completed) confirmed = ready ? completed : null;
    }

    static boolean isIncomingWebhook(SimpleHttpResponse response) {
        if (response.getCode() != 200) return false;
        try {
            return JsonParser.parseString(response.getBodyText()).getAsJsonObject().get("type").getAsInt() == 1;
        } catch (RuntimeException ex) {
            return false;
        }
    }
}

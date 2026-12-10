package de.omegazirkel.risingworld.discordconnect;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.apache.hc.client5.http.async.methods.SimpleHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.junit.Test;

public class DiscordChatConnectionTest {
    @Test
    public void verifiesIncomingWebhookBeforeGatingChat() {
        assertTrue(DiscordChatConnection.isIncomingWebhook(response(200, "{\"type\":1}")));
        assertFalse(DiscordChatConnection.isIncomingWebhook(response(401, "{\"type\":1}")));
        assertFalse(DiscordChatConnection.isIncomingWebhook(response(200, "{\"type\":2}")));
        assertFalse(DiscordChatConnection.isIncomingWebhook(response(200, "{}")));
        assertFalse(DiscordChatConnection.isIncomingWebhook(response(200, "")));
    }

    private static SimpleHttpResponse response(int status, String body) {
        SimpleHttpResponse response = new SimpleHttpResponse(status);
        response.setBody(body, ContentType.APPLICATION_JSON);
        return response;
    }
}

package io.kestra.plugin.zendesk.tickets;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class ZendeskProxyTest {
    private static final String PROXY_USER = "proxy-user";
    private static final String PROXY_PASSWORD = "s3cr3t-proxy-pw";
    private static final String TICKET_JSON = "{\"ticket\":{\"id\":42,\"url\":\"http://stub/api/v2/tickets/42.json\"}}";

    @Inject
    private RunContextFactory runContextFactory;

    private HttpServer stub;
    private HttpServer proxy;
    private final AtomicInteger stubCalls = new AtomicInteger();
    private final AtomicInteger proxyAuthenticatedCalls = new AtomicInteger();
    private final AtomicInteger proxyRejectedCalls = new AtomicInteger();

    @BeforeEach
    void startServers() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            stubCalls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            var bytes = TICKET_JSON.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        stub.start();

        var expected = "Basic " + Base64.getEncoder()
            .encodeToString((PROXY_USER + ":" + PROXY_PASSWORD).getBytes(StandardCharsets.UTF_8));

        proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            var auth = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
            if (!expected.equals(auth)) {
                proxyRejectedCalls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"test\"");
                exchange.sendResponseHeaders(407, -1);
                exchange.close();
                return;
            }
            proxyAuthenticatedCalls.incrementAndGet();

            // Forward the absolute-form request to the stub.
            var upstream = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + stub.getAddress().getPort() + exchange.getRequestURI().getPath()))
                .POST(HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()))
                .header("Content-Type", "application/json")
                .build();
            try (var client = HttpClient.newHttpClient()) {
                var response = client.send(upstream, HttpResponse.BodyHandlers.ofByteArray());
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(response.statusCode(), response.body().length);
                exchange.getResponseBody().write(response.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        proxy.start();
    }

    @AfterEach
    void stopServers() {
        stub.stop(0);
        proxy.stop(0);
    }

    private Create.CreateBuilder<?, ?> task(ProxyConfiguration proxyConfiguration) {
        return Create.builder()
            .domain(Property.ofValue("http://127.0.0.1:" + stub.getAddress().getPort()))
            .oauthToken(Property.ofValue("oauth-token"))
            .subject(Property.ofValue("Proxy test"))
            .description("Created through a proxy")
            .proxy(proxyConfiguration);
    }

    private ProxyConfiguration proxyConfiguration(String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(proxy.getAddress().getPort()))
            .username(Property.ofValue(PROXY_USER))
            .password(Property.ofValue(password))
            .build();
    }

    @Test
    void shouldCreateTicketThroughAuthenticatedProxy() throws Exception {
        var output = task(proxyConfiguration(PROXY_PASSWORD)).build().run(runContextFactory.of());

        assertThat(output.getId(), is(42L));
        assertThat(proxyAuthenticatedCalls.get(), is(1));
        assertThat(stubCalls.get(), is(1));
    }

    @Test
    void shouldFailWithProxyAuthenticationRequiredOnWrongPassword() {
        var exception = assertThrows(
            Exception.class,
            () -> task(proxyConfiguration("wrong-password")).build().run(runContextFactory.of())
        );

        assertThat(exception.getMessage(), containsString("407"));
        assertThat(exception.getMessage(), not(containsString("wrong-password")));
        assertThat(exception.getMessage(), not(containsString(PROXY_PASSWORD)));
        assertThat(stubCalls.get(), is(0));
    }

    @Test
    void shouldCallDirectlyWithoutProxy() throws Exception {
        var output = task(null).build().run(runContextFactory.of());

        assertThat(output.getId(), is(42L));
        assertThat(stubCalls.get(), is(1));
        assertThat(proxyAuthenticatedCalls.get() + proxyRejectedCalls.get(), is(0));
    }
}

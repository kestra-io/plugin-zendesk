package io.kestra.plugin.zendesk.tickets;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.utils.TestsUtils;
import jakarta.inject.Inject;
import jakarta.inject.Named;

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

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    private HttpServer stub;
    private HttpServer proxy;
    private final AtomicInteger stubCalls = new AtomicInteger();
    private final AtomicInteger proxyAuthenticatedCalls = new AtomicInteger();
    private final AtomicInteger proxyRejectedCalls = new AtomicInteger();
    private final AtomicInteger stubStatus = new AtomicInteger();
    private final AtomicReference<String> stubBody = new AtomicReference<>();

    @BeforeEach
    void startServers() throws IOException {
        stubStatus.set(201);
        stubBody.set(TICKET_JSON);
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            stubCalls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            var bytes = stubBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(stubStatus.get(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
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
            .id(IdUtils.create())
            .type(Create.class.getName())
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
    void shouldFailWithProxyAuthenticationRequiredOnWrongPassword() throws Exception {
        var logs = new CopyOnWriteArrayList<LogEntry>();
        var receive = TestsUtils.receive(logQueue, either -> logs.add(either.getLeft()));

        var task = task(proxyConfiguration("wrong-password")).build();
        var exception = assertThrows(
            Exception.class,
            () -> task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()))
        );
        receive.blockLast(Duration.ofMillis(500));

        assertThat(exception.getMessage(), containsString("HTTP 407"));
        assertThat(exception.getMessage(), containsString("`proxy.username` and `proxy.password`"));
        for (var log : logs) {
            assertThat(log.getMessage(), not(containsString("wrong-password")));
            assertThat(log.getMessage(), not(containsString(PROXY_PASSWORD)));
        }
        assertThat(exception.getMessage(), not(containsString("wrong-password")));
        assertThat(exception.getMessage(), not(containsString(PROXY_PASSWORD)));
        assertThat(stubCalls.get(), is(0));
    }

    @Test
    void shouldTruncateLongErrorBodyAndHintAtCredentials() {
        stubStatus.set(401);
        stubBody.set("x".repeat(2000));

        var exception = assertThrows(
            Exception.class,
            () -> task(null).build().run(runContextFactory.of())
        );

        assertThat(exception.getMessage(), containsString("HTTP 401"));
        assertThat(exception.getMessage(), containsString("`username`/`token` or `oauthToken`"));
        assertThat(exception.getMessage(), containsString("x".repeat(500) + "..."));
        assertThat(exception.getMessage(), not(containsString("x".repeat(501))));
    }

    @Test
    void shouldNotPrintNullForEmptyErrorBody() {
        stubStatus.set(502);
        stubBody.set("");

        var exception = assertThrows(
            Exception.class,
            () -> task(null).build().run(runContextFactory.of())
        );

        assertThat(exception.getMessage(), containsString("HTTP 502"));
        assertThat(exception.getMessage(), not(containsString("null")));
        assertThat(exception.getMessage(), not(containsString("Response:")));
    }

    @Test
    void shouldFailWithActionableMessageOnEmptyCreatedBody() {
        stubBody.set("");

        var exception = assertThrows(
            Exception.class,
            () -> task(null).build().run(runContextFactory.of())
        );

        assertThat(exception.getMessage(), containsString("HTTP 201 with an empty body"));
        assertThat(exception.getMessage(), containsString("`domain`"));
    }

    @Test
    void shouldCallDirectlyWithoutProxy() throws Exception {
        var output = task(null).build().run(runContextFactory.of());

        assertThat(output.getId(), is(42L));
        assertThat(stubCalls.get(), is(1));
        assertThat(proxyAuthenticatedCalls.get() + proxyRejectedCalls.get(), is(0));
    }
}

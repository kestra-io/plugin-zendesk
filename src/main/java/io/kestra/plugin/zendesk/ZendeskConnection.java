package io.kestra.plugin.zendesk;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import io.kestra.core.models.annotations.PluginProperty;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class ZendeskConnection extends Task {

    protected final static ObjectMapper mapper = JacksonMapper.ofJson();

    private static final int MAX_ERROR_BODY_LENGTH = 500;

    public static final String ZENDESK_URL_FORMAT = "%s/api/v2/tickets.json";

    @Schema(
        title = "Zendesk domain URL",
        description = "Base domain of the Zendesk instance; `https://` is added if missing and trailing slash is removed."
    )
    @NotNull
    @PluginProperty(group = "connection")
    private Property<String> domain;

    @Schema(
        title = "Zendesk username",
        description = "Account email used with an API token for basic authentication."
    )
    @PluginProperty(group = "connection")
    private Property<String> username;

    @Schema(
        title = "Zendesk API token",
        description = "API token for basic auth; pair it with `username`. Used only when `oauthToken` is not set."
    )
    @PluginProperty(group = "connection", secret = true)
    @ToString.Exclude
    private Property<String> token;

    @Schema(
        title = "Zendesk OAuth token",
        description = "Bearer token alternative to username/token; send as Authorization: Bearer. Takes precedence over `username`/`token` when both are set."
    )
    @PluginProperty(group = "connection", secret = true)
    @ToString.Exclude
    private Property<String> oauthToken;

    @Schema(
        title = "Proxy",
        description = """
            HTTP or SOCKS proxy used to reach Zendesk. Set `type` (`HTTP`, `SOCKS` or `DIRECT`), `address` and `port`, \
            and optionally `username` and `password` for Basic proxy authentication. \
            When set, it overrides the worker's system proxy."""
    )
    @PluginProperty(group = "connection")
    private ProxyConfiguration proxy;

    public <T> T makeCall(RunContext runContext, String body, Class<T> clazz) throws Exception {
        var configuration = HttpConfiguration.builder()
            .proxy(this.proxy)
            .allowFailed(Property.ofValue(true))
            .build();

        try (var client = HttpClient.builder().runContext(runContext).configuration(configuration).build()) {
            var url = ZENDESK_URL_FORMAT.formatted(
                normaliseBase(runContext.render(this.domain).as(String.class).orElseThrow())
            );

            var request = HttpRequest.builder()
                .uri(URI.create(url))
                .method("POST")
                .addHeader("Authorization", getAuthorizationHeader(runContext))
                .body(
                    HttpRequest.StringRequestBody.builder()
                        .content(body)
                        .contentType("application/json")
                        .charset(StandardCharsets.UTF_8)
                        .build()
                )
                .build();

            var response = client.request(request, String.class);
            var status = response.getStatus().getCode();

            if (status != 201) {
                throw new IOException(errorMessage(status, response.getBody()));
            }

            if (response.getBody() == null || response.getBody().isBlank()) {
                throw new IOException(
                    "Zendesk returned HTTP 201 with an empty body. Check that `domain` points to the Zendesk API and not to a proxy or gateway page."
                );
            }

            return mapper.readValue(response.getBody(), clazz);
        }
    }

    private static String errorMessage(int status, String body) {
        var message = new StringBuilder("Failed to create ticket (HTTP " + status + ").");

        if (body != null && !body.isBlank()) {
            var trimmed = body.strip();
            var excerpt = trimmed.length() > MAX_ERROR_BODY_LENGTH
                ? trimmed.substring(0, MAX_ERROR_BODY_LENGTH) + "..."
                : trimmed;
            message.append(" Response: ").append(excerpt);
        }

        if (status == 407) {
            message.append(" Check `proxy.username` and `proxy.password`.");
        } else if (status == 401 || status == 403) {
            message.append(" Check the Zendesk credentials (`username`/`token` or `oauthToken`).");
        }

        return message.toString();
    }

    String getAuthorizationHeader(RunContext runContext) throws IllegalVariableEvaluationException {
        var renderedOauthToken = runContext.render(this.oauthToken).as(String.class);
        var renderedToken = runContext.render(this.token).as(String.class);
        if (renderedOauthToken.isPresent() && !renderedOauthToken.get().isEmpty()) {
            return "Bearer " + renderedOauthToken.get();
        } else if (renderedToken.isPresent() && !renderedToken.get().isEmpty()) {
            return "Basic " + Base64
                .getEncoder()
                .encodeToString(
                    "%s/token:%s"
                        .formatted(runContext.render(this.username).as(String.class).orElse(null), renderedToken.get())
                        .getBytes()
                );
        }

        throw new IllegalArgumentException("Authentication details are missing");
    }

    protected static String normaliseBase(String base) {
        String withScheme = base.startsWith("http://") || base.startsWith("https://") ? base : "https://" + base;
        return withScheme.endsWith("/") ? withScheme.substring(0, withScheme.length() - 1) : withScheme;
    }

}

package io.kestra.plugin.zendesk;

import org.junit.jupiter.api.Test;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.zendesk.tickets.Create;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class ZendeskConnectionTest {

    @Inject
    private RunContextFactory runContextFactory;

    @Test
    void shouldAddTheSchemeAndDropAnyTrailingSlash() {
        assertThat(ZendeskConnection.normaliseBase("acme.zendesk.com"), is("https://acme.zendesk.com"));
        assertThat(ZendeskConnection.normaliseBase("acme.zendesk.com/"), is("https://acme.zendesk.com"));
        assertThat(ZendeskConnection.normaliseBase("http://localhost:8080/"), is("http://localhost:8080"));
    }

    @Test
    void oauthTokenTakesPrecedenceOverUsernameAndToken() throws Exception {
        var task = Create.builder()
            .domain(Property.ofValue("acme.zendesk.com"))
            .username(Property.ofValue("agent@example.com"))
            .token(Property.ofValue("api-token"))
            .oauthToken(Property.ofValue("oauth-token"))
            .build();

        assertThat(task.getAuthorizationHeader(runContextFactory.of()), is("Bearer oauth-token"));
    }

    @Test
    void usernameAndTokenAreUsedForBasicAuthWhenNoOauthTokenIsSet() throws Exception {
        var task = Create.builder()
            .domain(Property.ofValue("acme.zendesk.com"))
            .username(Property.ofValue("agent@example.com"))
            .token(Property.ofValue("api-token"))
            .build();

        // base64("agent@example.com/token:api-token")
        assertThat(task.getAuthorizationHeader(runContextFactory.of()), is("Basic YWdlbnRAZXhhbXBsZS5jb20vdG9rZW46YXBpLXRva2Vu"));
    }

    @Test
    void emptyOauthTokenFallsBackToBasicAuth() throws Exception {
        var task = Create.builder()
            .domain(Property.ofValue("acme.zendesk.com"))
            .username(Property.ofValue("agent@example.com"))
            .token(Property.ofValue("api-token"))
            .oauthToken(Property.ofValue(""))
            .build();

        // base64("agent@example.com/token:api-token")
        assertThat(task.getAuthorizationHeader(runContextFactory.of()), is("Basic YWdlbnRAZXhhbXBsZS5jb20vdG9rZW46YXBpLXRva2Vu"));
    }

    @Test
    void missingCredentialsThrowAnError() {
        var task = Create.builder()
            .domain(Property.ofValue("acme.zendesk.com"))
            .build();

        var exception = assertThrows(
            IllegalArgumentException.class,
            () -> task.getAuthorizationHeader(runContextFactory.of())
        );
        assertThat(exception.getMessage(), is("Authentication details are missing"));
    }
}

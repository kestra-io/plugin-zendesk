package io.kestra.plugin.zendesk.tickets;

import java.util.*;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.annotations.TicketingField;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.TicketingTaskInterface;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.zendesk.ZendeskConnection;
import io.kestra.plugin.zendesk.models.Ticket;
import io.kestra.plugin.zendesk.models.TicketRequest;
import io.kestra.plugin.zendesk.models.TicketResponse;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Create a Zendesk ticket",
    description = "Calls `/api/v2/tickets.json` with basic auth (username + API token) or OAuth bearer. Renders templated fields with the current RunContext. Fails if Zendesk does not return HTTP 201."
)
@Plugin(
    examples = {
        @Example(
            title = "Create Zendesk ticket using username and token.",
            full = true,
            code = """
                id: zendesk_flow
                namespace: company.team

                tasks:
                  - id: create_ticket
                    type: io.kestra.plugin.zendesk.tickets.Create
                    domain: mycompany.zendesk.com
                    username: my_email@example.com
                    token: "{{ secret('ZENDESK_TOKEN') }}"
                    subject: "Increased 5xx in Demo Service"
                    description: |
                      "The number of 5xx has increased beyond the threshold for Demo service."
                    priority: NORMAL
                    ticketType: INCIDENT
                    assigneeId: 1
                    tags:
                      - bug
                      - workflow
                """
        ),
        @Example(
            title = "Create Zendesk ticket using OAuth token.",
            full = true,
            code = """
                id: zendesk_flow
                namespace: company.team

                tasks:
                  - id: create_ticket
                    type: io.kestra.plugin.zendesk.tickets.Create
                    domain: mycompany.zendesk.com
                    oauthToken: "{{ secret('ZENDESK_OAUTH_TOKEN') }}"
                    subject: "Increased 5xx in Demo Service"
                    description: |
                      "The number of 5xx has increased beyond the threshold for Demo service."
                    priority: NORMAL
                    ticketType: INCIDENT
                    assigneeId: 1
                    tags:
                      - bug
                      - workflow
                """
        ),
        @Example(
            title = "Create a ticket when any Kestra workflow fails or ends with a warning.",
            full = true,
            code = """
                id: create_ticket_on_failure
                namespace: company.team

                tasks:
                  - id: create_ticket
                    type: io.kestra.plugin.zendesk.tickets.Create
                    domain: mycompany.zendesk.com
                    oauthToken: "{{ secret('ZENDESK_OAUTH_TOKEN') }}"
                    subject: Workflow failed
                    description: |
                      "{{ execution.id }} has failed on {{ taskrun.startDate }}.
                      See the link below for more details."
                    priority: NORMAL
                    ticketType: INCIDENT
                    assigneeId: 1
                    tags:
                      - bug
                      - workflow
                triggers:
                  - id: on_failure
                    type: io.kestra.plugin.core.trigger.Flow
                    states:
                      - FAILED
                      - WARNING
                """
        ),
        @Example(
            title = "Create a Zendesk ticket through an authenticated HTTP proxy.",
            full = true,
            code = """
                id: zendesk_proxy_flow
                namespace: company.team

                tasks:
                  - id: create_ticket
                    type: io.kestra.plugin.zendesk.tickets.Create
                    domain: mycompany.zendesk.com
                    oauthToken: "{{ secret('ZENDESK_OAUTH_TOKEN') }}"
                    proxy:
                      type: HTTP
                      address: proxy.example.com
                      port: 3128
                      username: proxy_user
                      password: "{{ secret('PROXY_PASSWORD') }}"
                    subject: "Increased 5xx in Demo Service"
                    description: |
                      "The number of 5xx has increased beyond the threshold for Demo service."
                """
        )
    }
)
public class Create extends ZendeskConnection implements RunnableTask<Create.Output>, TicketingTaskInterface {

    @Getter
    @RequiredArgsConstructor
    public enum Priority {
        URGENT(),
        HIGH(),
        NORMAL(),
        LOW();

        @Override
        public String toString() {
            return super.toString().toLowerCase();
        }
    }

    @Getter
    @RequiredArgsConstructor
    public enum Type {
        PROBLEM(),
        INCIDENT(),
        QUESTION(),
        TASK();

        @Override
        public String toString() {
            return super.toString().toLowerCase();
        }
    }

    @Schema(
        title = "Ticket subject line",
        description = "Short summary shown in Zendesk; rendered from the RunContext."
    )
    @PluginProperty(group = "main")
    @TicketingField(role = TicketingField.Role.CASE_TITLE)
    private Property<String> subject;

    @Schema(
        title = "Ticket description",
        description = "Body of the ticket; templated via RunContext and supports multiline text."
    )
    @PluginProperty(dynamic = true, group = "main")
    @TicketingField(role = TicketingField.Role.CASE_DESCRIPTION)
    private String description;

    @Schema(
        title = "Priority",
        description = "Optional Zendesk priority. Allowed values: URGENT, HIGH, NORMAL, LOW. Leave blank to use Zendesk's default."
    )
    @PluginProperty(group = "advanced")
    @TicketingField(role = TicketingField.Role.CASE_SEVERITY, valueMap = {@TicketingField.Mapping(from = "CRITICAL", to = "URGENT"), @TicketingField.Mapping(from = "HIGH", to = "HIGH"), @TicketingField.Mapping(from = "MEDIUM", to = "NORMAL"), @TicketingField.Mapping(from = "LOW", to = "LOW")})
    private Property<Priority> priority;

    @Schema(
        title = "Ticket type",
        description = "Optional Zendesk type. Allowed values: PROBLEM, INCIDENT, QUESTION, TASK."
    )
    @PluginProperty(group = "advanced")
    private Property<Type> ticketType;

    @Schema(
        title = "Assignee ID",
        description = "Numeric Zendesk assignee ID; omit to leave unassigned."
    )
    @PluginProperty(group = "advanced")
    private Property<Long> assigneeId;

    @Schema(
        title = "Ticket tags",
        description = "List of tags to apply to the ticket; rendered from the RunContext."
    )
    @PluginProperty(group = "advanced")
    private Property<List<String>> tags;

    @Override
    public Create.Output run(RunContext runContext) throws Exception {
        String rDomain = normaliseBase(runContext.render(this.getDomain()).as(String.class).orElseThrow());

        Ticket.TicketBuilder request = Ticket.builder()
            .subject(runContext.render(this.subject).as(String.class).orElse(null))
            .description(runContext.render(this.description))
            .priority(runContext.render(this.priority).as(Priority.class).map(Priority::toString).orElse(null))
            .type(runContext.render(this.ticketType).as(Create.Type.class).map(Create.Type::toString).orElse(null))
            .tags(runContext.render(this.tags).asList(String.class));

        runContext.render(assigneeId).as(Long.class).ifPresent(request::assigneeId);

        String requestBody = mapper.writeValueAsString(new TicketRequest(request.build()));

        Ticket response = makeCall(runContext, requestBody, TicketResponse.class).getTicket();

        return Output.builder()
            .id(response.getId())
            .url(Optional.ofNullable(response.getUrl()).orElse(String.format("%s/api/v2/tickets/%d.json", rDomain, response.getId())))
            .webUrl(String.format("%s/agent/tickets/%d", rDomain, response.getId()))
            .build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {

        @Schema(
            title = "Ticket API URL"
        )
        private final String url;

        @Schema(
            title = "Ticket URL",
            description = "Link that opens the ticket in the Zendesk agent interface."
        )
        @TicketingField(role = TicketingField.Role.TICKET_URL)
        private final String webUrl;

        @Schema(
            title = "Ticket ID"
        )
        @TicketingField(role = TicketingField.Role.TICKET_KEY)
        private final Long id;

    }

}

# How to use the Zendesk plugin

Create support tickets in Zendesk from Kestra flows.

## Authentication

Set `domain` to your Zendesk account URL. For API token auth, set `username` (your account email) and `token`. For OAuth, set `oauthToken` instead — it is used as a bearer token and takes precedence over `username`/`token`. Store secrets in [secrets](https://kestra.io/docs/concepts/secret) and set connection properties on each task.

To reach Zendesk through a proxy, set `proxy` on the task with `type` (`HTTP`, `SOCKS` or `DIRECT`), `address` and `port`, and optionally `username` and `password` for proxy authentication (store the password as a secret). A task-level `proxy` overrides the worker's system proxy. The worker's system proxy (`kestra.tasks.http.use-system-proxy`) is only applied when running on Kestra 2.0.12 or later.

## Tasks

`tickets.Create` creates a support ticket — set `subject` and `description` (required). Optionally set `priority` (`LOW`, `NORMAL`, `HIGH`, or `URGENT`), `ticketType` (`PROBLEM`, `INCIDENT`, `QUESTION`, or `TASK`), `assigneeId`, and `tags`. The output includes the ticket `id` and `url`.

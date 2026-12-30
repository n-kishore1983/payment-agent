# Payment Agent

A Spring Boot AI agent that processes payments through [Stripe](https://stripe.com/docs/api/payment_intents) and
exposes the capability to other agents over the [Agent2Agent (A2A) protocol](https://a2a-protocol.org/) and to MCP
clients over the [Model Context Protocol](https://modelcontextprotocol.io/) (Streamable HTTP). Requests are
handled by a Spring AI `ChatClient` backed by OpenAI `gpt-4o`, which calls payment tools; the same tools are also
exposed directly over MCP. Each successful payment is
also embedded and stored in a [Chroma](https://www.trychroma.com/) vector store so it can be looked up and described later.

It is one of the remote agents orchestrated by [a2a-client](https://github.com/n-kishore1983/a2a-client), alongside
[flight-search-agent](https://github.com/n-kishore1983/flight-search-agent).

## Design

```mermaid
flowchart LR
    Host[A2A client / host agent] -->|A2A JSON-RPC| Executor[DefaultAgentExecutor]
    Executor --> Chat[Spring AI ChatClient]
    Chat <-->|prompt and tool calls| OpenAI[OpenAI gpt-4o]
    Chat -->|payment tools| Tools[PaymentTools]
    Tools -->|create payment intents| Stripe[Stripe API]
    Tools <-->|store and search payments by metadata| Chroma[(Chroma vector store)]
```

1. A host agent discovers this agent through its agent card at `/.well-known/agent-card.json`.
2. The host sends a text message over A2A JSON-RPC, e.g. a charge with booking metadata.
3. The model calls `createPayment`, which creates and confirms a Stripe payment intent.
4. The Stripe response (id, creation time, amount, currency, status and metadata) is stored as a document in Chroma.
5. Later questions about a `pi_...` id use `getPaymentDetails`, which finds the stored payment with a metadata
   filter and returns its booking id, route, passenger count, amount and currency.

## Agent card

| Field | Value |
|---|---|
| Name | Payment Agent |
| Skill | `create_payment` – creates and confirms a payment intent for an amount, currency and payment method |
| Protocol version | 0.3.0 |
| Transport | JSON-RPC |
| Streaming / push notifications | Not supported |

Example prompt:

- `Charge 5.00 GBP using pm_card_visa for flight booking flight-booking-id-123`

## Tools

### `createPayment`

| Parameter | Required | Description |
|---|---|---|
| `amount` | Yes | Amount in the smallest currency unit, e.g. `500` for 5.00 |
| `currency` | Yes | ISO currency code, e.g. `gbp` |
| `paymentMethod` | Yes | Stripe payment method id, e.g. `pm_card_visa` |
| `metadata` | No | Key/value pairs such as `flight_booking_id`, `pax_count`, `route` |

Returns the raw Stripe JSON response, or the Stripe error message.

### `getPaymentDetails`

| Parameter | Required | Description |
|---|---|---|
| `paymentId` | Yes | Stripe payment intent id, e.g. `pi_...` |

Returns a `PaymentResponse` with booking id, route, passenger count, amount and currency.

### `searchPayments`

Searches payment documents in the configured Chroma collection using metadata filters, not vector similarity
or the Stripe API. All supplied criteria are combined with AND; at least one is required. Matches are exact and
case-sensitive.

| Parameter | Required | Description |
|---|---|---|
| `startDate` | No | Inclusive UTC creation date, `YYYY-MM-DD` |
| `endDate` | No | Inclusive UTC creation date, `YYYY-MM-DD` |
| `metadata` | No | Key/value pairs to match, e.g. `{"flight_booking_id":"BK1"}` |
| `currency` | No | Currency code, e.g. `gbp` |
| `status` | No | PaymentIntent status, e.g. `succeeded` |
| `limit` | No | Results per page, 1–100; defaults to 10 |
| `page` | No | `nextPage` offset from a previous response using the same criteria and limit |

Returns `payments` containing id, creation time (Unix seconds), amount (smallest currency unit), currency,
status and metadata, plus `hasMore` and `nextPage` for pagination. Only payments successfully stored in Chroma
are searchable, and the details reflect the stored payment creation response, not subsequent Stripe updates.
Previously stored documents do not have a creation timestamp and cannot match a date filter; without one,
their `created` value is null. Existing documents with custom metadata that used a reserved payment field
(`payment_intent_id`, `created`, `amount`, `currency` or `status`) may have overwritten that field and cannot
be reliably searched by that custom key. The same applies to old custom keys beginning with `stripe_metadata:`,
which is now reserved for internal storage. New payments store these custom keys separately. Pagination uses
offsets, so additions or deletions between requests can cause omissions or duplicates.

## Tech stack

- Java 21, Spring Boot 4.1
- Spring AI 2.0 (OpenAI chat and embedding models, tool calling, Chroma vector store)
- Spring AI A2A server (`spring-ai-a2a-server-autoconfigure` 0.3.0)
- Stripe Payment Intents API
- Lombok

## Requirements

- Java 21
- An OpenAI API key
- A Stripe secret key (use a test-mode key, e.g. `sk_test_...`)
- A running Chroma instance on `localhost:8000`

## Configuration

| Environment variable | Purpose |
|---|---|
| `OPENAI_API_KEY` | OpenAI chat model and `text-embedding-3-small` embeddings |
| `STRIPE_API_KEY` | Stripe secret key |

Other settings live in `src/main/resources/application.yaml` (Chroma collection `payment-documents`). Set
`app.agent.url` to override the URL advertised in the agent card.

## Run

```bash
export OPENAI_API_KEY=your_openai_key
export STRIPE_API_KEY=sk_test_your_key

docker run -d -p 127.0.0.1:8000:8000 chromadb/chroma

./mvnw spring-boot:run
```

The agent listens on `http://localhost:8086/payment-agent/a2a/`.

Check the agent card:

```bash
curl http://localhost:8086/payment-agent/a2a/.well-known/agent-card.json
```

## MCP server

The same payment tools are exposed over MCP using the Streamable HTTP transport:

| Field | Value |
|---|---|
| Endpoint | `http://localhost:8086/payment-agent/a2a/mcp` |
| Server name | `payment-agent` |
| Tools | `createPayment`, `getPaymentDetails`, `searchPayments` |

Point any MCP client that supports Streamable HTTP at the endpoint above (the MCP endpoint shares the app's
servlet context path `/payment-agent/a2a/`). To use the legacy SSE transport instead, set
`spring.ai.mcp.server.protocol: sse`, which serves `/sse` and `/mcp/message` under the same context path.

## Tests

```bash
./mvnw verify
```

Live LLM response evaluation tests (`PaymentLlmEvaluatorTest`, using Spring AI `RelevancyEvaluator` and
`FactCheckingEvaluator`) run against a local Ollama model managed by Testcontainers (`OllamaContainer`), so they do not
consume OpenAI tokens. They require Docker and are skipped automatically when Docker is unavailable:

```bash
./mvnw test -Dtest=PaymentLlmEvaluatorTest

# Optional: override the Ollama model (default: llama3.2)
OLLAMA_MODEL=qwen2.5:7b ./mvnw test -Dtest=PaymentLlmEvaluatorTest
```

## Project structure

```text
src/main/java/com/learning/
├── PaymentAgentApplication.java   # entry point
├── configs/
│   ├── AgentCardConfig.java       # A2A agent card and skill
│   └── AppConfig.java             # ChatClient, tools, AgentExecutor, embedding model
├── domain/
│   └── PaymentResponse.java       # payment lookup result
└── services/
    └── PaymentTools.java          # payment creation, lookup and search tools
```

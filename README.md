# Payment Agent

A Spring Boot AI agent that processes payments through [Stripe](https://stripe.com/docs/api/payment_intents) and
exposes the capability to other agents over the [Agent2Agent (A2A) protocol](https://a2a-protocol.org/). Requests are
handled by a Spring AI `ChatClient` backed by OpenAI `gpt-4o`, which calls payment tools. Each successful payment is
also embedded and stored in a [Chroma](https://www.trychroma.com/) vector store so it can be looked up and described later.

It is one of the remote agents orchestrated by [a2a-client](https://github.com/n-kishore1983/a2a-client), alongside
[flight-search-agent](https://github.com/n-kishore1983/flight-search-agent).

## Design

```mermaid
flowchart LR
    Host[A2A client / host agent] -->|A2A JSON-RPC| Executor[DefaultAgentExecutor]
    Executor --> Chat[Spring AI ChatClient]
    Chat <-->|prompt and tool calls| OpenAI[OpenAI gpt-4o]
    Chat -->|createPayment / getPaymentDetails| Tools[PaymentTools]
    Tools -->|POST /v1/payment_intents| Stripe[Stripe API]
    Tools <-->|store and search payments| Chroma[(Chroma vector store)]
```

1. A host agent discovers this agent through its agent card at `/.well-known/agent-card.json`.
2. The host sends a text message over A2A JSON-RPC, e.g. a charge with booking metadata.
3. The model calls `createPayment`, which creates and confirms a Stripe payment intent.
4. The Stripe response (id, amount, currency, status and metadata) is stored as a document in Chroma.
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
    └── PaymentTools.java          # createPayment and getPaymentDetails tools
```

# Tracing

Staffix traces through OpenTelemetry, as a **session plugin**: a component registered on the engine and attached to
sessions by instance id, like the [metrics](monitoring.md). Once a session names it:

- **every message the session receives gets a span**, from its bytes off the socket until it is logged and stored;
- **that span is current while your application handles the message**, so the spans you open become its children;
- **your application opens spans of its own** through the session's `FixTracer`;
- **the trace context can travel with the message** in a FIX field, so a trace continues at the counterparty.

Spans leave the process on the exporter's own thread. What stays on the message path is creating them; see
[What it costs](#what-it-costs).

## Turning it on

Three artifacts: the plugin, a sender for the spans, and the API the plugin builds on, which comes with it.

| module | what it does |
|--------|--------------|
| `staffix-monitoring-tracing-otlp-impl` | the `OtelTracing` plugin and the `FixTracer` API |
| `staffix-monitoring-tracing-otlp-sender` | sends the spans over OTLP/HTTP |
| `staffix-monitoring-tracing-otlp-sender-grpc` | sends the spans over OTLP/gRPC |
| `staffix-monitoring-tracing-otlp-spring-boot` | the `staffix.tracing.otel` properties |

**One sender is required.** Without one the engine fails at start with "No HttpSenderProvider found". Which HTTP
client a sender publishes through is covered in [Choosing an HTTP client](http-clients.md#traces).

Declare the plugin in [a components store](getting-started.md#the-engine) of the engine:

```java
FixEngineBuilder.builder()
        .componentsStore(MemoryComponentsStoreSettings.builder()
                .fixSessionsPlugin(OtelTracingSettings.builder()
                        .instanceId("tracing")
                        .otlpEndpointUrl("http://localhost:4318")
                        .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_NAME, "my-service")
                        .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_INSTANCE_ID, "acceptor")
                        .build())
                .build())
        // …
```

then name it from each session to trace:

```java
FixSessionSettings.builder()
        .fixSessionId(sessionId)
        .fixSessionPluginsInstanceId(OtelTracing.class, "tracing")
        .build();
```

A session that does not name it is not traced and pays nothing. Under Spring Boot:

```properties
staffix.tracing.otel.instances.tracing.otlp-endpoint-url=http://localhost:4318
staffix.tracing.otel.instances.tracing.resource-attributes.[service.name]=my-service
staffix.sessions-settings-stores-memory.instances.SHARED.sessions[0].fix-session-plugins-instance-ids.[org.lolaf.staffix.tracing.otlp.OtelTracing]=tracing
```

## What the engine traces

One span per received message, admin messages included, named `fix-msg-decoding`:

| point | when |
|---|---|
| start | the session starts decoding the message |
| event `fix-msg-decoding-terminated` | your decoder's `onDecoded` (or `onDecodingFailed`) has returned |
| end | the engine is done with the message: logged and stored |

The time between the event and the end is the message logger and the message store.

Its attributes are the ones the [metrics](monitoring.md#the-engines-meters) are tagged with, so a span and a timer of
the same session are found by the same values:

| attribute | value |
|---|---|
| `network.protocol.name` | `fix` |
| `fix.eid` | the engine id |
| `fix.iid` | the acceptor or initiator id |
| `fix.sn`, `fix.sg` | the session name and group |
| `fix.mt` | MsgType(35) |

**The span is current on the I/O thread from its start to its end.** Everything your decoder does in between runs
inside it: a span you open there is its child, and a message you send from there carries it to the counterparty when
[propagation](#across-organisations-w3c-trace-context) is on.

Sent messages get no span of their own. A send is traced by your span around it, or by the inbound span it answers.

## Your own spans: the `FixTracer`

The session hands your application a `FixTracer`, an OpenTelemetry `Tracer` bound to the plugin that traces the
session:

```java
FixTracer tracer = fixSession.getPluginContext(FixTracer.class)
        .orElse(VoidFixTracer.getInstance());
```

Ask for it from `FixApplication.onSessionCreated(…)` onwards: plugins do not exist yet during `setup(…)`. With no
tracing on the session, `VoidFixTracer` creates spans that do nothing, so the code is the same either way.

Inside a decoder, `currentSpan()` is the engine's span for the message being handled:

```java
@Override
public void onDecoded(FixSession fixSession, boolean possDupFlag, boolean possResend) {
    tracer.currentSpan().addEvent("request decoded");
    Span pricing = tracer.spanBuilder("pricing").startSpan();
    try (Scope ignored = pricing.makeCurrent()) {
        price(request);
        fixSession.send(responseEncoder, null);
    } finally {
        pricing.end();
    }
}
```

Since `pricing` is current when the response is built, its context is the one the response carries. A span started
and not made current would be a child of the engine's span, and the response would carry the engine's span instead.

The tracer works from any thread. A message sent from an application thread carries whatever span is current on that
thread when you call `begin()` on the encoder, not what is current on the I/O thread that later writes it.

The [`advanced-monitoring`](../examples/advanced-monitoring) example adds events to the engine's span and opens a span
around each response.

## Turning it off at runtime

Tracing every message is rarely what you want for long: it is switched on to investigate, then off again. Each
session's `FixTracer` does that on its own:

```java
tracer.disable();   // no spans for this session, the engine's included
tracer.enable();
tracer.isEnabled();
```

While disabled, every span it builds is a void one, and the engine's span carries no context to send. The
session keeps the plugin, so turning it back on needs no restart. There is no admin API operation for it: call it from
your application, from whatever control surface it already has.

## Across organisations: W3C trace context

With propagation on, a trace crosses the FIX connection. The plugin writes the
[W3C `traceparent`](https://www.w3.org/TR/trace-context/) of the current span into a user-defined field of each
outgoing message, and reads it from incoming ones:

```java
OtelTracingSettings.builder()
        .instanceId("tracing")
        .otlpEndpointUrl("http://localhost:4318")
        .w3cTracePropagationEnabled(true)
        .w3cTraceFieldCode(7777)   // the default
        .build();
```

**Sending.** An application message gets the field when a valid span is current on the thread that called `begin()`
on its encoder. The span is captured there and the field is written by the I/O thread as it encodes the message, so a
message built on one thread and written on another still carries the right context. Admin messages never carry it, and
`tracestate` is not carried.

**Receiving.** The incoming context becomes a **link** on the engine's span, not its parent. The span is already
started when the field is decoded, and OpenTelemetry cannot change a started span's parent. In a trace viewer, follow
the link from the receiving span to the sending one. A value that is not a valid `traceparent` adds no link and logs a
warning; the message itself is processed as usual.

**Both sides must agree on it.** The field is outside every dictionary, so:

- the receiving session must accept user-defined fields: set `allowUserDefinedFields(true)` in its
  [validation settings](configuring-sessions.md#validation), or the message is rejected;
- both sides must use the same `w3cTraceFieldCode`, in the user-defined range 5000 to 39999;
- a counterparty that does not run staffix receives the field too, and must accept it. Turn propagation on only for
  counterparties that expect it: it is a plugin setting, so register a second instance without it for the others.

A decoder that maps the same tag itself keeps its mapping, and the plugin's is ignored.

## Sampling and export

| setting | default | what it decides |
|---|---|---|
| `otlpEndpointUrl` | *required* | the collector; `/v1/traces` is appended when missing |
| `otlpEndpointType` | `HTTP` | `HTTP` or `GRPC`; needs the matching sender |
| `headers` | none | sent with every export, an authorization token for instance |
| `resourceAttributes` | none | attached to every span, such as `service.name` |
| `sampler` | records every span | which spans are recorded |
| `executorService` | its own single thread | runs the exporter's client; a supplied one is not shut down at stop |
| `batchSpanProcessorCustomizer` | queue 2048, batch 512, every 5 s, 10 s timeout | how spans are batched before export |
| `httpSpanExporterCustomizer`, `grpcSpanExporterCustomizer` | 1 s timeout, retries | the exporter, after staffix has configured it |
| `sdkTracerProviderCustomizer` | none | the OpenTelemetry tracer provider, after staffix has configured it |

The sampler, the executor and the customizers are the names of [objects registered on the engine](getting-started.md#objects-of-your-application).

**Sampling is OpenTelemetry's.** To trace a share of the messages rather than all of them, register a `Sampler`, for
instance `Sampler.traceIdRatioBased(0.01)`. A span the sampler drops is still created, but is not recorded or
exported.

**The batch queue drops when full.** Spans are exported in batches on the exporter's thread. A queue that fills up
faster than the collector takes it loses spans rather than blocking the session.

**Sending spans elsewhere as well.** `sdkTracerProviderCustomizer` reaches the tracer provider itself, so another
span processor or exporter, a logging one for instance, goes there.

At stop, the plugin flushes the spans it still holds before closing the exporter.

Each has a Spring Boot property naming a bean: `sampler-bean`,
`batch-span-processor-customizer-bean`, `http-span-exporter-customizer-bean`, `grpc-span-exporter-customizer-bean`,
`sdk-tracer-provider-customizer-bean` and `executor-service-bean`.

## What it costs

Tracing is not free on the message path, and is not meant to be always on at full rate:

- **Creating a span allocates**, in the OpenTelemetry SDK. The engine's own path allocates nothing; a traced session
  does, once per received message and once per span your application opens.
- **Making the span current** is a thread-local swap, twice per received message.
- **Propagation** formats the `traceparent` into each traced outgoing message, and parses it out of each incoming
  message that carries it.
- **Export** runs on the exporter's thread: the message path only queues the finished span.

A disabled `FixTracer` and a session that does not name the plugin cost none of the above. To keep tracing on
permanently, sample it.

## With the plugin wrappers

The [async and throttling wrappers](monitoring.md#keeping-monitoring-off-the-message-path) take any session plugin,
but neither suits tracing:

- **Not behind the async wrapper.** Its callbacks are replayed on another thread, so the engine's span would no longer
  be current while your application handles the message, and the outgoing field cannot be written, as the encoder
  cannot cross threads: each traced message goes out without it, with an error in the log. Tracing needs no such
  wrapper anyway, since its export is already off the message path.
- **Sample with the sampler, not the throttling wrapper.** A message the wrapper drops gets no span and, when it goes
  out, no trace context, so the counterparty's side of its trace is lost too.

## Writing your own

`FixTracer` is the API your application codes against, but it lives in `staffix-monitoring-tracing-otlp-impl`, not
in `staffix-api`, and extends OpenTelemetry's `Tracer`. There is no tracing contract in `staffix-api` the way
[`FixSessionsMonitoringManager`](monitoring.md#your-own-metrics-backend) is one for metrics.

Two ways to trace differently:

- **Keep `OtelTracing`, change where the spans go.** Anything OpenTelemetry can export to is reached through
  `sdkTracerProviderCustomizer` and the exporter customizers. Your application code does not change.
- **Write your own plugin.** It is a `FixSessionsPlugin` like any other; see [Session plugins](session-plugins.md).
  Sessions select it by its own class. To keep application code written against `FixTracer` working, make its
  per-session plugin answer `isForPluginContext(FixTracer.class)` and return a `FixTracer` from
  `getPluginContext()`. The shipped plugin shows the two hooks that matter: `onDecoderSetup` maps an incoming
  trace-context field without the application knowing, and `getMessageEncodingToken` captures the producing thread's
  span for the I/O thread to write into the message.

## Somewhere to send it

The [Grafana stack](monitoring.md#somewhere-to-send-it) in the repository has Tempo behind its collector:
`otlpEndpointUrl("http://localhost:4318")` sends spans there. The
[`advanced-monitoring`](../examples/advanced-monitoring) example runs two sessions with propagation on, so each
request's trace links the initiator's spans to the acceptor's.

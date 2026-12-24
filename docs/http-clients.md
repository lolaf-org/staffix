# Choosing an HTTP client

Four components push data over HTTP: the [OTLP message logger](stores-and-loggers.md#message-loggers), OTLP
[metrics](monitoring.md) and [traces](tracing.md), and the
[Alertmanager publisher](alerting.md#the-alertmanager-publisher). All of them publish through a staffix `HttpSender`,
which comes in one module per HTTP client library, so an application carries only the client it picked.

The default is the JDK's own client, because it needs nothing on the classpath. It is not the best choice for a
production collector reached over HTTPS.

## The three clients

| module                      | allocation per export, plaintext | over TLS    | time, plaintext | over TLS    | jars added | weight | Java | gRPC |
|-----------------------------|----------------------------------|-------------|-----------------|-------------|------------|--------|------|------|
| `staffix-http-client-jdk`   | 17 KB                            | 56 KB       | 86 µs           | 83 µs       | none       | 0      | 11   | no   |
| `staffix-http-client-okhttp`| 8.2 KB                           | **13.2 KB** | **30 µs**       | **40 µs**   | 4          | 2.9 MB | 11   | yes  |
| `staffix-http-client-jetty` | **5.9 KB**                       | 28 KB       | 33 µs           | 64 µs       | 12         | 2.2 MB | 17   | yes  |

One 16 KB export against a local receiver. The `jdk` times vary widely from one export to the next. The
[`http-clients` README](../http-clients/README.md) has the measurements at other payload sizes, over HTTP/2 and over
gRPC, and how they were taken.

- **A collector over HTTPS: `okhttp`.** It allocates about a quarter of what `jdk` does, and the gap widens with the
  export size. It brings the Kotlin runtime (1.7 MB of its 2.9 MB) onto the classpath.
- **A plaintext collector, an in-cluster sidecar for instance, on Java 17: `jetty`.** The cheapest on plaintext at any
  payload size, and not a good choice over TLS.
- **No dependency at all: `jdk`.** Fine for a plaintext collector at a 10-second export interval.

## Plugging one in

Every sender is built from `HttpSenderSettings` (endpoint, headers, timeouts, TLS, proxy), so an `HttpSenderFactory` is a
constructor reference such as `OkHttpSender::new`, with the client's module on the classpath.
[Register it on the engine](getting-started.md#objects-of-your-application), and name it in the component's settings:

```java
ObjectRef<HttpSenderFactory> okHttp = ObjectRef.of("okhttp", HttpSenderFactory.class);

FixEngineBuilder.builder()
        .registerObject(okHttp, OkHttpSender::new)
        .componentsStore(MemoryComponentsStoreSettings.builder()
                .fixMessagesLogger(OtlpMessagesLoggerSettings.builder()
                        .otlpEndpointUrl("https://collector:4318")
                        .httpSenderFactory(okHttp)
                        .build())
                .build())
        // …
```

| component | Java setting | Spring Boot property |
|---|---|---|
| OTLP message logger | `httpSenderFactory` on `OtlpMessagesLoggerSettings` | `http-sender-factory-bean` |
| OTLP metrics | `httpSenderFactory` on `OtlpMicrometerMonitoringManagerSettings` | `http-sender-factory-bean` |
| Alertmanager publisher | `httpSenderFactory` on `AlertmanagerAlertsPublisherSettings` | `http-sender-factory-bean` |
| traces | see [below](#traces) | `http-span-exporter-customizer-bean` |

A Spring Boot property names an `HttpSenderFactory` bean. The `sslContext`, `proxySelector` and `authenticator` of
`HttpSenderSettings` name registered objects too.

Senders speak HTTP/1.1 unless built with `HttpVersion.HTTP_2`, a constructor argument (so a factory lambda rather than a
constructor reference). HTTP/2 costs more on an OTLP export, one small request answered by an empty body: ask for it
only when the collector requires it. On a plaintext connection it fails against an HTTP/1.1 collector rather than
falling back.

### Traces

Traces go through OpenTelemetry's exporters, which find their transport through a `ServiceLoader`.
`staffix-monitoring-tracing-otlp-sender` registers staffix's, so putting it on the classpath is the whole
configuration: exports then use `jdk`. To use another client, name a class with a public no-argument constructor
implementing `HttpSenderFactory`:

```bash
-Dorg.lolaf.staffix.otlp.httpSenderFactory=com.example.OkHttpSenderFactory
```

[`JettyOtlpHttpSenderFactory`](../examples/examples-core/src/main/java/org/lolaf/staffix/examples/JettyOtlpHttpSenderFactory.java)
in the examples is one. A factory built by your container instead goes through OpenTelemetry's `setComponentLoader`,
in the bean `http-span-exporter-customizer-bean` names; see the
[sender's README](../monitoring/tracing-otlp/tracing-otlp-sender/README.md#when-the-factory-is-a-bean).

The sender retries as OpenTelemetry's own does: 5 attempts, waiting up to about 8 seconds in all, while a batch of
spans gets 10 seconds before the SDK gives up on it. Raise the two together.

## gRPC

Only `okhttp` and `jetty` speak gRPC: it reports its outcome in HTTP/2 trailers, which the JDK client cannot read.
Over gRPC there is no default client, and a missing one stops the engine at start.

| component | how |
|---|---|
| OTLP message logger | `transport(OtlpTransport.GRPC)` and `grpcSenderFactory`, naming a `GrpcSenderFactory` such as `OkHttpGrpcSender::new` (Spring Boot: `transport`, `grpc-sender-factory-bean`) |
| traces | add `staffix-monitoring-tracing-otlp-sender-grpc` and name the factory with `-Dorg.lolaf.staffix.otlp.grpcSenderFactory=…`, or pass it in the bean `grpc-span-exporter-customizer-bean` names |
| metrics | not available: Micrometer's OTLP registry has no gRPC path |

gRPC is not faster than OTLP over HTTP: choose it when it is what the collector accepts.

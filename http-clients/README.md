# HTTP clients

One `HttpSender` abstraction, the POST of a byte array to a fixed endpoint that the OTLP logger, the OTLP metrics and
the Alertmanager publisher need, and one module per HTTP client behind it. Which one to pick, and how to plug it in:
[Choosing an HTTP client](https://staffix.lolaf.org/http-clients/) ([source](../docs/http-clients.md)).

[`HttpSender`](../api/src/main/java/org/lolaf/staffix/api/http/HttpSender.java) binds the endpoint, the content type and
the fixed headers once, at construction, so an implementation pools its connection and resolves its address a single
time. `send` returns the status of a successful exchange and throws `HttpResponseException`, carrying the status and the
body, on anything else; a body is only read on that failing branch.

## The modules

| module                           | what it is                                                                                                       |
|----------------------------------|------------------------------------------------------------------------------------------------------------------|
| [`jdk`](jdk)                     | `java.net.http.HttpClient`. No dependency. Cannot implement `GrpcSender`: its responses expose no HTTP/2 trailers |
| [`okhttp`](okhttp)               | OkHttp. Cheapest over TLS. Also implements `GrpcSender`                                                          |
| [`jetty`](jetty)                 | Jetty's `HttpClient`. Cheapest on plaintext, needs Java 17. Also implements `GrpcSender`                         |
| [`http-test-kit`](http-test-kit) | `AbstractHttpSenderTest`, the contract every implementation meets, and the stub server it runs against           |
| [`grpc-test-kit`](grpc-test-kit) | `AbstractGrpcSenderTest` and a stub gRPC endpoint on HTTP/2, which can send trailers                             |

A client module's test class extends the kits it can meet and adds only what is peculiar to that client: a behaviour
that differs between two clients is a bug, and asserting the same things against all of them is how it surfaces.
Settings a client cannot honour exactly are documented on its implementation class.

## Measurements

The comparison at a 16 KB payload is on the site page. Allocation (`gc.alloc.rate.norm`, bytes per publish) at other
payload sizes, from `OtlpHttpSenderBenchmark`:

| payload | `jetty`, plaintext | `okhttp`, plaintext | `jdk`, plaintext | `okhttp`, TLS | `jetty`, TLS | `jdk`, TLS |
|---------|--------------------|---------------------|------------------|---------------|--------------|------------|
| 16 KB   | **5.7 KB**         | 8.2 KB              | 16.8 KB          | **13.2 KB**   | 27.9 KB      | 55.9 KB    |
| 64 KB   | **5.8 KB**         | 8.3 KB              | 16.4 KB          | **20.5 KB**   | 84.1 KB      | 111.2 KB   |
| 128 KB  | **5.7 KB**         | 8.2 KB              | 16.9 KB          | **30.1 KB**   | 159.0 KB     | 184.1 KB   |

On plaintext every client is flat in the payload; over TLS each pays for the encryption buffers, `okhttp` least.

**HTTP/2 on plain OTLP/HTTP**, same benchmark, 16 KB, HTTP/1.1 to HTTP/2:

| client   | transport | allocation      |       | latency           |       |
|----------|-----------|-----------------|-------|-------------------|-------|
| `okhttp` | plaintext | 8.4 KB → 9.8 KB   | 1.17× | 31.2 µs → 41.0 µs | 1.32× |
| `okhttp` | TLS       | 13.3 KB → 18.5 KB | 1.39× | 42.1 µs → 59.0 µs | 1.40× |
| `jetty`  | plaintext | 5.8 KB → 8.8 KB   | 1.51× | 32.0 µs → 40.9 µs | 1.28× |
| `jetty`  | TLS       | 27.9 KB → 33.0 KB | 1.18× | 52.0 µs → 60.7 µs | 1.17× |

An OTLP export is one small POST answered by an empty body, so multiplexing buys nothing. On cleartext `HTTP_2` is
prior knowledge and fails against an HTTP/1.1 collector; over TLS it is an ALPN preference with HTTP/1.1 behind it.
`jdk`'s `JDK_HTTP_CLIENT_H2` arm measures a refused negotiation, not HTTP/2.

**gRPC**, from `OtlpGrpcSenderBenchmark`, allocation per publish on the same client and receiver:

| client   | transport | HTTP/1.1 | HTTP/2  | gRPC    | gRPC / HTTP/2 |
|----------|-----------|----------|---------|---------|---------------|
| `okhttp` | plaintext | 7.3 KB   | 9.7 KB  | 19.6 KB | **2.02×**     |
| `okhttp` | TLS       | 12.3 KB  | 19.0 KB | 28.8 KB | **1.52×**     |
| `jetty`  | plaintext | 4.8 KB   | 8.2 KB  | 8.6 KB  | **1.04×**     |
| `jetty`  | TLS       | 26.8 KB  | 33.1 KB | 35.5 KB | **1.07×**     |

Most of what gRPC seems to cost is HTTP/2's cost. On `okhttp` the rest is its HTTP/2 receive path, which allocates
about 10 KB more to take in a framed message and its trailers than an empty 200. This benchmark reports allocation
only: its MockWebServer receiver costs about 170 µs per exchange, which swamps any timing.

How it was measured: JMH, `@Fork(2)`, the receiver in a JVM of its own over loopback, JDK 21.

```bash
./mvnw clean install -pl benchmarks -am
java -jar benchmarks/target/benchmarks.jar OtlpHttpSenderBenchmark -prof gc
```

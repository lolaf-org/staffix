# Getting started

Staffix runs on Java 11 and later, and is published on
[Maven Central](https://central.sonatype.com/namespace/org.lolaf.staffix) under the group id `org.lolaf.staffix`.

## Run the quickstart

The quickstart is the smallest complete Staffix program: an acceptor and an initiator in one process, a QuoteRequest
sent and a Quote sent back. From a clone of the repository:

```bash
./mvnw package -DskipTests -pl examples/quickstart -am
cd examples/quickstart
./QuickstartExample.sh
```

Among the engine's own log lines, the program prints:

```
acceptor: default.acceptor-session:VERSION_44:acceptor->initiator logged on
initiator: default.initiator-session:VERSION_44:initiator->acceptor logged on, sending a QuoteRequest
acceptor: QuoteRequest quickstart-1 for EUR/USD
initiator: Quote quickstart-1-1 bid 101.25
```

The whole program is
[`QuickstartExample`](../examples/quickstart/src/main/java/org/lolaf/staffix/examples/quickstart/QuickstartExample.java),
under 300 lines with nothing hidden in a base class. The rest of this page walks through it.

## Add Staffix to a project

The engine in its latest version, and one implementation of each part it needs: an application factory, a message
store, a message logger and a session settings store. The in-memory ones below need nothing on disk; [Stores and
loggers](stores-and-loggers.md) and [Session settings stores](session-settings-stores.md) list the others.

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.lolaf.staffix</groupId>
            <artifactId>staffix-bom</artifactId>
            <version>${staffix.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>org.lolaf.staffix</groupId>
        <artifactId>staffix-impl</artifactId>
    </dependency>
    <dependency>
        <groupId>org.lolaf.staffix</groupId>
        <artifactId>staffix-application-factory-simple</artifactId>
    </dependency>
    <dependency>
        <groupId>org.lolaf.staffix</groupId>
        <artifactId>staffix-components-store-memory-impl</artifactId>
    </dependency>
    <dependency>
        <groupId>org.lolaf.staffix</groupId>
        <artifactId>staffix-messages-store-memory-impl</artifactId>
    </dependency>
    <dependency>
        <groupId>org.lolaf.staffix</groupId>
        <artifactId>staffix-messages-logger-slf4j-impl</artifactId>
    </dependency>
    <dependency>
        <groupId>org.lolaf.staffix</groupId>
        <artifactId>staffix-sessions-settings-store-memory-impl</artifactId>
    </dependency>
</dependencies>
```

`staffix-bom` puts every Staffix artifact on the same version: add the others the same way, without a version.
Staffix logs through SLF4J, so add the binding your application uses; the quickstart uses `slf4j-simple`.

The encoders for the FIX version you speak are generated into your build by a Maven plugin, from the dictionary the
matching `staffix-fix-*` artifact carries. A BOM does not reach plugins, so they keep their version:

```xml
<plugin>
    <groupId>org.lolaf.staffix</groupId>
    <artifactId>staffix-fix-encoders-generator-maven-plugin</artifactId>
    <version>${staffix.version}</version>
    <configuration>
        <dictionaryFile>classpath:FIX44.xml</dictionaryFile>
        <sourcesOutputDirectory>${project.build.directory}/generated-sources/fix</sourcesOutputDirectory>
        <packageName>com.example.fix44</packageName>
    </configuration>
    <executions>
        <execution>
            <goals>
                <goal>code-generator</goal>
            </goals>
        </execution>
    </executions>
    <dependencies>
        <dependency>
            <groupId>org.lolaf.staffix</groupId>
            <artifactId>staffix-fix-44</artifactId>
            <version>${staffix.version}</version>
        </dependency>
    </dependencies>
</plugin>
```

`mvn compile` then generates `com.example.fix44`: an encoder per message, a class per field, the message types.
Another FIX version, FIX 5.0 and later's extra dependency, and a counterparty's own dictionary are in [FIX versions and
dictionaries](fix-versions-and-dictionaries.md).

### Packaging as a single jar

Each Staffix jar names its components in a file of the same name,
`META-INF/services/org.lolaf.staffix.api.components.ComponentFactory`. A build that unpacks the dependencies into one
jar must merge these files, or only one survives and the engine fails at start with `Unable to find any SPI instance for
target settings class`. With `maven-shade-plugin`, add its transformer:

```xml
<transformers>
    <transformer implementation="org.apache.maven.plugins.shade.resource.ServicesResourceTransformer"/>
</transformers>
```

A Spring Boot executable jar keeps its dependencies as separate jars, and needs nothing.

## The shape of a program

### Sessions

A session is identified by its FIX version and CompID pair, and described by its settings. Its settings name, by
instance id, the store, logger and application the engine uses for it:

```java
FixSessionId sessionId = FixSessionId.of(FixRegularVersion.VERSION_44, FixSessionId.FixSessionIdBuilder.builder()
        .name("initiator-session")
        .senderCompID("initiator")
        .targetCompID("acceptor")
        .build());

FixSessionSettings settings = FixSessionSettings.builder()
        .fixSessionId(sessionId)
        .fixSessionType(FixSession.FixSessionType.INITIATOR)
        .fixMessageStoreInstanceId("initiator")
        .fixMessageLoggerInstanceId("initiator")
        .fixApplicationFactoryInstanceId("initiator")
        .fixApplicationInstanceId(sessionId.getQualifiedName())
        .resetSeqNumOnLogon(true)
        .build();
```

`resetSeqNumOnLogon(true)` lets the quickstart run again and again without state; [Configuring a
session](configuring-sessions.md) covers the settings a real session needs.

### The engine

The engine holds the components the sessions name, each registered under its instance id:

```java
FixEngine engine = FixEngineBuilder.builder()
        .instanceId("quickstart-engine")
        .componentsStore(MemoryComponentsStoreSettings.builder()
                .fixMessagesStore(MemoryMessageStoreSettings.builder().instanceId("initiator").build())
                .fixMessagesLogger(Slf4jMessagesLoggerSettings.builder().instanceId("initiator").build())
                .build())
        .fixApplicationFactory(SimpleApplicationFactorySettings.builder()
                .instanceId("initiator")
                .application(sessionId.getQualifiedName(), new InitiatorApplication())
                .build())
        .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder()
                .instanceId("initiator")
                .fixSessionSetting(settings)
                .build())
        .build().instance().start();
```

The message stores, message loggers, [messages pipelines](stores-and-loggers.md#taking-io-off-the-session-thread),
[alerts publishers](alerting.md) and [session plugins](session-plugins.md) are declared in a
[**components store**](components-stores.md). The one in memory holds what you declare in code, and an engine without
any does not start. An engine may have several, each under an instance id of its own; the ids of the components of one
kind are then unique across them all.

The quickstart registers the acceptor's components the same way, under `acceptor`. Then an initiator dials, and an
acceptor listens for the sessions of the settings stores it targets:

```java
FixInitiator initiator = engine.newInitiator(FixInitiatorBuilder.builder()
        .instanceId("initiator")
        .mainTarget(FixInitiatorTarget.builder()
                .fixSessionId(sessionId)
                .connectAddress(new InetSocketAddress("localhost", 7101))
                .build())
        .build()).start();

FixAcceptor acceptor = engine.newAcceptor(FixAcceptorBuilder.builder()
        .instanceId("acceptor")
        .bindAddress(new InetSocketAddress("localhost", 7101))
        .targetFixSessionsSettingsStoreInstancesIds(List.of("acceptor"))
        .build()).start();
```

When the Quote arrives, it stops them, then the engine:

```java
initiator.stop();
acceptor.stop();
engine.stop(Deadline.of(Duration.ofSeconds(5)));
```

[Acceptors and initiators](acceptors-and-initiators.md) covers reconnection, TLS, I/O threads and what stopping does.

### Objects of your application

A component's settings hold only data. What they need from your application, such as a `DataSource`, an `SSLContext` or a
function, is registered on the engine under a name, and the settings give that name with an `ObjectRef`:

```java
ObjectRef<DataSource> ordersDb = ObjectRef.of("orders-db", DataSource.class);

FixEngineBuilder.builder()
        .registerObject(ordersDb, dataSource)
        .componentsStore(MemoryComponentsStoreSettings.builder()
                .fixMessagesStore(JdbcMessageStoreSettings.builder()
                        .dataSource(ordersDb)
                        .build())
                .build())
        // …
```

The engine is not built when a name is missing or gives an object of another type: the error lists every one. A name is
unique among all the objects of the engine, whatever their type. The engine never closes the objects it is given.

This is for message stores, message loggers, messages pipelines, alerts publishers, session plugins and session settings
stores. Application factories, high availability and the admin API take the objects themselves.

Two more things can be said when registering an object, both optional:

```java
ObjectRef<DataSource> ordersDb = ObjectRef.of("orders-db", DataSource.class)
        .describedAs("Orders database, messages schema")
        .forComponents(JdbcMessageStoreSettings.class);
```

- `describedAs` tells an operator what the object is, where a tool offers it beside its name.
- `forComponents` keeps it for the components of these settings classes, one or several, or of a whole kind with an
  interface such as `FixMessagesStoreSettings`. The settings of any other component that name it are refused, when the
  engine is built and when a component is [changed at runtime](runtime-administration.md). It keeps the database of one
  store from being given to another. Without it, any component's settings may name the object.

In [Spring Boot](spring-boot.md#beans-named-by-components), the names are those of your beans. With another dependency
injection framework, implement `ObjectRegistry` over its container and pass it to `FixEngineBuilder.objectRegistry`: the
engine asks it for the names that `registerObject` was not given.

### The application

A `FixApplication` handles a session: it says which messages it sends, returns a decoder for each message it
receives, and is called back as the session comes up and goes down. The quickstart's initiator sends a QuoteRequest
once logged on and reads the Quote that comes back:

```java
final class InitiatorApplication implements FixApplication {

    @Override
    public FixApiVersion getFixApiVersion() {
        return FixApiVersion.of("myExampleFixAPI", SemVer.of(1, 0, 0));
    }

    @Override
    public FixDictionaryId getDictionaryId() {
        return FixDictionaryId.of(FixRegularVersion.VERSION_44);
    }

    @Override
    public List<FixMessageDecoder> setup(FixSessionSettings settings, FixSession session,
                                         Set<MessageType> encodedMessagesTypes) {
        encodedMessagesTypes.add(MessageTypes.QuoteRequest);
        return List.of(new QuoteDecoder());
    }

    @Override
    public void onLogon(FixSession session, DecodedFixMessage logon) {
        QuoteRequestEncoder quoteRequest = session.newEncoder(QuoteRequestEncoder.class);
        quoteRequest.begin()
                .setQuoteReqID("quickstart-1")
                .addNoRelatedSym(1)
                .setSymbol("EUR/USD");
        session.send(quoteRequest, null);
    }

    @Setter
    private static final class QuoteDecoder implements FixMessageDecoder {

        private String quoteId;
        private double bidPx;

        @Override
        public MessageType getMessageType() {
            return MessageTypes.Quote;
        }

        @Override
        public void mapFieldsForDecoding(FixFieldsDecoderMapper mapper, FieldsRegistry fieldsRegistry) {
            mapper.mapStringField(QuoteID.get(), this::setQuoteId, null)
                    .mapDoubleField(BidPx.get(), this::setBidPx, 0d);
        }

        @Override
        public void onDecoded(FixSession session, boolean possDupFlag, boolean possResend) {
            log.info("Quote {} bid {}", quoteId, bidPx);
        }
    }
}
```

The decoder maps the two fields it needs onto setters (Lombok's `@Setter` writes them); the rest of the Quote is
never parsed. [Decoding a message](decoding-messages.md) explains how, and [Threading model](threading-model.md) which
thread runs each callback.

## JVM flags

The quickstart runs without any JVM flag, and says so at startup with a warning per missing flag. For anything you
measure, pass the flags in [Tuning for latency](tuning-for-latency.md#1-jvm-flags); `QuickstartExample.sh` already
does.

## Next

- [Examples](examples.md): the other runnable programs, and which one shows what.
- [Threading model](threading-model.md): the one thread your callbacks run on, and what that allows.
- [Writing a FixApplication](fix-application.md): every callback, in the order a session calls them, and logon checks.
- [Configuring a session](configuring-sessions.md): sequence numbers, heartbeats, schedules and validation.
- [Acceptors and initiators](acceptors-and-initiators.md): reconnection, TLS, I/O threads and stopping.
- [Stores and loggers](stores-and-loggers.md): persistence that survives a restart.
- [Spring Boot](spring-boot.md): the same engine declared in `application.properties`.

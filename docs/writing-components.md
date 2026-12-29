# Writing your own components

Every pluggable part of Staffix is built the same way. You write a settings class, which carries the component's
`instanceId`, and a factory that turns those settings into the component. A `ServiceLoader` file names the factory.
The engine is handed the settings, finds the factory whose `getSettingsClass()` is exactly the settings' class, and
builds the component. Sessions then select it by its instance id.

| component              | settings interface                 | `META-INF/services/` file                                                                  | Spring Boot contributor                       | start from                                                                    |
|------------------------|------------------------------------|--------------------------------------------------------------------------------------------|-----------------------------------------------|-------------------------------------------------------------------------------|
| message store          | `FixMessagesStoreSettings`         | `org.lolaf.staffix.api.stores.FixMessagesStoreSettings$FixMessagesStoreFactory`            | `FixMessagesStoreSettingsContributor`         | `MemoryMessagesStore`, below                                                  |
| message logger         | `FixMessagesLoggerSettings`        | `org.lolaf.staffix.api.logging.FixMessagesLoggerSettings$FixMessagesLoggerFactory`         | `FixMessagesLoggerSettingsContributor`        | `Slf4jMessagesLogger`                                                         |
| messages pipeline      | `MessagesPipelineSettings`         | `org.lolaf.staffix.api.pipeline.MessagesPipelines$MessagesPipelinesFactory`                | `MessagesPipelineSettingsContributor`         | `AsyncMessagesPipelines`                                                      |
| session settings store | `FixSessionsSettingsStoreSettings` | `org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings$FixSessionsStoreFactory`   | `FixSessionsSettingsStoreSettingsContributor` | [Session settings stores](session-settings-stores.md#writing-your-own-store)  |
| components store       | `ComponentsStoreSettings`          | `org.lolaf.staffix.api.components.ComponentsStoreSettings$ComponentsStoreFactory`          | `ComponentsStoreSettingsContributor`          | `MemoryComponentsStore`                                                       |
| session plugin         | `FixSessionsPluginSettings`        | `org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings$FixSessionsPluginFactory` | `FixSessionsPluginSettingsContributor`        | [Session plugins](session-plugins.md)                                         |
| alerts publisher       | `FixAlertsPublisherSettings`       | `org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings$FixAlertsPublisherFactory`      | `FixAlertsPublisherSettingsContributor`       | [Alerting](alerting.md#writing-a-publisher)                                   |
| admin API exporter     | `AdminApiExporterSettings`         | `org.lolaf.staffix.api.admin.AdminApiExporter$AdminApiExporterFactory`                     | `AdminApiExporterSettingsContributor`         | [Runtime administration](runtime-administration.md#writing-your-own-exporter) |

**Forget the services file and the engine fails at start** with `Unable to find any SPI instance for target settings
class`. The match is exact, so a subclass of your settings needs a factory of its own.

The rest of this page writes a message store, the component with the most to get right, and the only one with a test
kit.

## A message store

### The settings

```java
@Getter
@Builder
public class RedisMessageStoreSettings implements FixMessagesStoreSettings {

    @Builder.Default
    private final String instanceId = DEFAULT_INSTANCE_ID;
    private final @Nullable ObjectRef<StoredMessageFilter> messageFilter;
    private final String redisUrl;
}
```

Settings hold only data: what comes from the application's code is named with an `ObjectRef`, never held. Here,
`messageFilter` names a filter excluding the messages not worth storing, those that will never be resent.
`resourceCheckInterval` and `alertClearDelay` have defaults on the interface; see
[When a store or logger fails](stores-and-loggers.md#when-a-store-or-logger-fails).

Declare what a setting accepts with the annotations of `org.lolaf.staffix.api.metadata`: `@Positive` and
`@PositiveOrZero` (a number or a `Duration`), `@Min`, `@Max`, `@PowerOfTwo`, `@NotNull`, `@NotBlank`, `@NotEmpty` and
`@Pattern`. Here
`redisUrl` would be `@NotBlank`. The engine checks them before it creates any component, on nested settings too, and
refuses to be built with a message naming every invalid setting, and every object that is not registered.

### The store and its factory

A `FixMessagesStore` serves every session that names it, and hands each its own `FixSessionMessagesStore`:

```java
public class RedisMessagesStore extends Startable.SimpleStartable<FixMessagesStore> implements FixMessagesStore {

    private final RedisMessageStoreSettings settings;
    private final StoredMessageFilter messageFilter;
    private final Map<FixSessionId, FixSessionMessagesStore> sessions;

    RedisMessagesStore(RedisMessageStoreSettings settings, ObjectRegistry objects) {
        this.settings = settings;
        this.messageFilter = objects.getOptional(settings.getMessageFilter()).orElse(StoredMessageFilter.NONE);
        this.sessions = new ConcurrentHashMap<>();
    }

    @Override
    public FixSessionMessagesStore getStore(FixSessionId sessionId, Probes probes) {
        return sessions.computeIfAbsent(sessionId, id -> new RedisFixSessionMessagesStore(settings, messageFilter, id));
    }

    @Override
    public String getInstanceId() {
        return settings.getInstanceId();
    }

    // startMe, stopMe: open and close the connection

    public static class Factory implements FixMessagesStoreSettings.FixMessagesStoreFactory<RedisMessageStoreSettings> {

        @Override
        public Class<RedisMessageStoreSettings> getSettingsClass() {
            return RedisMessageStoreSettings.class;
        }

        @Override
        public FixMessagesStore newInstance(RedisMessageStoreSettings settings, ObjectRegistry objects) {
            return new RedisMessagesStore(settings, objects);
        }
    }
}
```

and `src/main/resources/META-INF/services/org.lolaf.staffix.api.stores.FixMessagesStoreSettings$FixMessagesStoreFactory`
holds the line `com.example.RedisMessagesStore$Factory`.

`objects` gives the objects of the application that settings name with an `ObjectRef`, such as a `DataSource`:
`objects.get(settings.getDataSource())` for a required one, `objects.getOptional(...)` for one that may be unset. Look
them
up here, once, rather than for each message. They
are [registered on the engine](getting-started.md#objects-of-your-application)
with `FixEngineBuilder.registerObject`; in Spring Boot, a bean is
named by its bean name and an SSL bundle by `ssl-bundle:<name>`. In a test,
`ObjectRegistry.of(Map.of("orders-db", dataSource))` holds what the settings name, and `ObjectRegistry.empty()` nothing.

`probes` is where a store adds what is worth watching, such as a queue depth (see [Alerting](alerting.md)).

### The session's store

`FixSessionMessagesStore` is where the contract is. It is written to for every message, on the session's I/O thread, or
on the [async pipeline](stores-and-loggers.md#taking-io-off-the-session-thread)'s threads for a session going through
it. Resend requests read it on a thread of their own:

- **The sequence number getters read memory and never fail**: `getIncomingSeqNum`, `getOutgoingSeqNum`, and
  `getNextOutgoingSeqNum`, which returns the outgoing number and increments it. The session relies on them while the
  storage is down too.
- **Every write updates memory before persisting**: `storeNextIncomingSeqNum`, `storeNextOutgoingSeqNum`,
  `resetSequenceNumbers` (back to 1, deleting the messages). A failed write then still leaves the getters right.
- **`storeMessageSent(seqNum, message)` also moves the outgoing number** to `seqNum + 1`. Copy the buffer: it is
  reused once the call returns.
- **`find(from, to, consumer)` streams** the stored messages in ascending order, stopping when the consumer returns
  `false`. The range comes from the peer's ResendRequest and can be wide, so never read it all into memory. A failure
  throws `StoreException`, and the session logs out rather than answer with a gap.
- **`filter`** applies the filter the settings name. Session-level messages other than Reject never reach the
  store, whatever it answers.
- **`isUnderlyingStorageResourceAvailable`** never throws: the engine calls it to learn when a failed storage is back.

Optional methods, all with defaults:

| method                                     | override it when                                                                                                                                                                                                     |
|--------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `getShortName`                             | the class name does not tell what the store is: a short name for the logs and alerts, such as `JDBC`                                                                                                                 |
| `getUnderlyingStorageResourceDescription`  | to name the resource in alerts and logs                                                                                                                                                                              |
| `getStorageIdentity`                       | the store should be [replicated in a high availability pair](high-availability.md): equal on two engines only when they share the storage; or [replaced](#changing-it-while-the-engine-runs) without losing messages |
| `isSameStorageAs`, on the store as a whole | that identity can be set by hand, and may then hide that a replacement stores elsewhere                                                                                                                              |
| `getPendingWrites`, `getLostWrites`        | the store accepts writes it has not persisted yet, or may give up on some                                                                                                                                            |
| `onSessionMeters`                          | the store records meters of its own                                                                                                                                                                                  |

To be batched by the [async pipeline](async-queue-tuning.md#reading-the-queue), implement
`BatchingFixSessionMessagesStore` as well: `storeSentFixMessages` takes many messages at once and, unlike
`storeMessageSent`, does not move the outgoing number; `storeSentFixMessagesAndSeqNums` can make messages and numbers
one transaction.

### Testing it

`staffix-messages-store-test-kit` runs the shipped stores' contract tests against yours:

```xml
<dependency>
    <groupId>org.lolaf.staffix</groupId>
    <artifactId>staffix-messages-store-test-kit</artifactId>
    <classifier>tests</classifier>
    <scope>test</scope>
</dependency>
```

| extend                                                 | implement                                       | checks                                                                                                                         |
|--------------------------------------------------------|-------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------|
| `AbstractMessagesStoreTest`                            | `createStore()`                                 | starting, stopping, a store per session                                                                                        |
| `AbstractFixSessionMessagesStoreTest<T>`               | `createSessionStore(sessionId, messagesFilter)` | sequence numbers, storing, ranges, resets, restarts, filtering, batching, reads while the session writes                       |
| `AbstractAllocationFreeFixSessionMessagesStoreTest<T>` | the same                                        | that storing a message and moving either sequence number allocate nothing once warm; for a store written on the session thread |

```java
class TestRedisFixSessionMessagesStore extends AbstractFixSessionMessagesStoreTest<RedisFixSessionMessagesStore> {

    @Override
    protected RedisFixSessionMessagesStore createSessionStore(FixSessionId sessionId,
                                                              StoredMessageFilter messagesFilter) {
        return new RedisFixSessionMessagesStore(RedisMessageStoreSettings.builder()
                .redisUrl(REDIS_URL)
                .build(), messagesFilter, sessionId);
    }
}
```

Each test is a `protected` method: override one to adapt it, keeping `@Test`, or without `@Test` to skip it for a
store that cannot meet it.

## Changing it while the engine runs

A message store, logger, messages pipeline, alerts publisher or session plugin can be
[added, replaced or removed](components-stores.md#changing-components-while-the-engine-runs) while the engine runs. The
engine starts and stops yours as at any other time, which asks two things of it:

- **Two instances of the same id may run at once.** A replacement starts before the old one stops, which waits for the
  last session using it. Do not hold alone what the other needs, such as a port, a file lock or an MBean name.
- **`stop` releases everything**, threads and connections included: the application goes on without it.

To be described by a [file](components-stores.md#the-file-store), its settings class needs a public static `builder()`
with a method per field, named as the field, which Lombok's `@Builder` gives. Annotate secrets with `@Secret`.

### Describing it for tools

`staffix-component-metadata-maven-plugin` describes your settings in your jar, as Staffix does for its own components:
each setting's type, limits, default, whether it is required or a secret, and its javadoc as the help text. A tool can
then
offer a form for it. A component without this description works the same, but no form can be made for it.

```xml
<plugin>
    <groupId>org.lolaf.staffix</groupId>
    <artifactId>staffix-component-metadata-maven-plugin</artifactId>
    <version>${staffix.version}</version>
    <executions>
        <execution>
            <goals>
                <goal>generate-component-metadata</goal>
            </goals>
        </execution>
    </executions>
</plugin>
```

Building with it needs Java 17 or later; the component can still target Java 11. The build fails if a setting holds
code,
which no form can edit, is named `type` or `schemaVersion`, which a component's document uses itself, or if a default
breaks
its own limits. A setting is required when it has no default and is
`@NotNull`, `@NotBlank` or `@NotEmpty`, or when its package is `@NullMarked` (JSpecify) and it is not `@Nullable`.

To say more, such as what the component is for, add a `RedisMessageStoreSettings.guide.yaml` under
`src/main/resources`, in the package of the settings class. Only its `summary` is required:

```yaml
summary: >-
  Keeps the messages in Redis, for engines that already run one.
production:
  - Take the address from an environment variable.
failures:
  - symptom: Every session restarts at sequence 1.
    fix: The server lost its data. Turn on its persistence.
```

## Registering it

In [a components store](getting-started.md#the-engine) of the engine, as message loggers, messages pipelines, alerts
publishers and session plugins are, then by instance id on the sessions:

```java
FixEngineBuilder.builder()
        .

componentsStore(MemoryComponentsStoreSettings.builder()
                .

fixMessagesStore(RedisMessageStoreSettings.builder()
                        .

instanceId("redis")
                        .

redisUrl("redis://localhost:6379")
                        .

build())
        .

build())
        // …

        FixSessionSettings.

builder()
        .

fixMessageStoreInstanceId("redis")
// …
```

### In Spring Boot

A contributor bean adds your settings to those the starter builds from properties, keyed by instance id. Bind your own
properties with `@ConfigurationProperties`, and turn each entry into settings:

```java
@ConfiguresComponent(RedisMessageStoreSettings.class)
@Data
@ConfigurationProperties(prefix = "myapp.messages-stores-redis")
public class RedisMessagesStoreProps {
    private Map<String, RedisStoreEntryProps> instances = new LinkedHashMap<>();
}

public class RedisMessagesStoreContributor implements FixMessagesStoreSettingsContributor {

    private final RedisMessagesStoreProps props;

    public RedisMessagesStoreContributor(RedisMessagesStoreProps props) {
        this.props = props;
    }

    @Override
    public void contribute(Map<String, FixMessagesStoreSettings> registry) {
        props.getInstances().forEach((id, entry) -> Contributions.add(registry, id, RedisMessageStoreSettings.builder()
                .instanceId(id)
                .redisUrl(entry.getRedisUrl())
                .build(), "myapp.messages-stores-redis.instances." + id));
    }
}
```

Declare the contributor as a `@Bean` of an `@AutoConfiguration` listed in
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`. A session then names
`fix-message-store-instance-id=<id>` as for a shipped store. `@ConfiguresComponent`, from `staffix-api`, links the
properties to the settings class for Staffix's tooling. Put `@Secret`, from the same package, on a field holding a
password or a token, in both classes: the admin API then masks it. A contributor wrapping other stores returns a higher
`order()`, so the stores it wraps are already registered. The
[
`memory-spring-boot`](../messages-stores/memory/memory-spring-boot/src/main/java/org/lolaf/staffix/stores/messages/memory/spring)
module is the whole pattern in four classes.

The other contributors work the same way; [Spring Boot](spring-boot.md#extending-it) lists them.

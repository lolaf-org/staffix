# Components stores

A components store holds the components an engine creates for its sessions: message stores, message loggers, messages
pipelines, alerts publishers and session plugins. An engine has at least one, and the ids of the components of one kind
are unique across all its stores.

| store | module | components come from | changes are kept |
|-------|--------|----------------------|------------------|
| memory | `staffix-components-store-memory-impl` | Java, or Spring properties | until the engine restarts |
| file | `staffix-components-store-file-impl` | YAML files, one per component | in the files |

[Getting started](getting-started.md#the-engine) shows the memory store.

## The file store

```java
FixEngineBuilder.builder()
        .componentsStore(FileComponentsStoreSettings.builder()
                .directory(new File("/etc/myapp/components"))
                .build())
        // …
```

Every `*.yaml` file of the directory is one component:

```yaml
schemaVersion: 1
type: JdbcMessageStoreSettings
instanceId: orders
dataSource: ordersDb
tablePrefix: ${env:TABLE_PREFIX:fix_}
```

- **`schemaVersion`** is the version of the file format, required so that a later Staffix can still read the file.
- **`type`** is the simple name of the component's settings class, whose module must be on the classpath.
- **The other fields are the component's settings**, named as in Java. What is left out has its default. See
  [Writing the settings](#writing-the-settings).

The files are read once, when the engine is built, in the order of their names. File names are free: the component is
known by its content. **A file that cannot be used stops the engine from being built**, with an error naming the file and
the problem: an unknown type or setting, a placeholder nothing resolves, a component that two files define.

### Writing the settings

```yaml
schemaVersion: 1
type: AsyncMessagesPipelineSettings
instanceId: async
queue:
  directory: ${env:QUEUES_DIRECTORY:/var/lib/myapp/queues}
```

| setting | written as |
|---------|------------|
| duration | ISO-8601, such as `PT30S` |
| one of a list of values | its Java name, such as `MICROSECONDS` |
| a group of settings, as `queue` here | its fields, indented |
| a component wrapped by this one | its fields and its own `type`, without `schemaVersion` |
| an [object of your application](getting-started.md#objects-of-your-application), an `ObjectRef` in Java | the name it is registered under, as `ordersDb` above |

- **Any value may hold `${...}` placeholders**, whatever its type: `${env:KEY:default}` for an environment variable,
  `${sysprop:key:default}` for a system property, or what the `configValueResolver`s of the store resolve. One that
  nothing resolves and that has no default is an error.
- **Give secrets as placeholders**, such as `password: ${env:DB_PASSWORD}`: the file keeps them as written, and the
  password is only in memory.

## Changing components while the engine runs

`AdminApi`, which an [admin API exporter](runtime-administration.md#writing-your-own-exporter) is given, changes the
components of a running engine and saves the change to their store. The
[HTTP API](runtime-administration.md#http-for-the-staffix-admin-console) offers these operations too; JMX does not.

| operation | |
|-----------|---|
| `getChangeableComponents()` | the components that can change, each with its store |
| `getSessionsUsing(component)`, `isUsedByHighAvailability(component)` | the sessions whose settings choose it, by name or by default, and whether high availability uses it |
| `testComponent(component, timeout)` | tries one before it is added, or before it replaces another, without starting it: tells what works, or that there is nothing to try, and throws when it does not work |
| `addComponent(storeId, component)` | adds one, which sessions can then name |
| `replaceComponent(component, restartLiveSessions, acceptMessagesLoss)` | replaces the one of the same type and id; for another type, add one under another id |
| `removeComponent(component)` | removes one that nothing uses |

- **A component is started before it is saved.** If it fails to start, or if the engine stops meanwhile, the engine and the
  store are left as they were.
- **A connected session keeps the replaced component until it next connects**, or until `restartLiveSessions` restarts
  it. The old component stops once no session uses it.
- **A session that fails to start on the new component is reported, and the component stays.** An acceptor's session
  starts again once the component is replaced by one that works. An initiator is stopped: call `start()` on it, until
  which each replacement reports its session again.
- **A message store is only replaced by one that stores in the same place**, since its sessions would lose their stored
  messages and sequence numbers. `acceptMessagesLoss` accepts that loss. A memory store always needs it.
- **The first component of its kind is refused while sessions name another one of that kind.** Until then the name was
  ignored; with it, those sessions could no longer be built. The error lists them.
- **What is in use is not removed**: a component that session settings name, or that a connected session still runs on.
  Neither is the last message store.
- **What [high availability](high-availability.md) itself uses is neither replaced nor removed**: its monitoring plugin
  and its alerts publisher. See also [Components on every node](high-availability.md#components-on-every-node).
- **A messages pipeline named `default` takes the place of the engine's own.**

A component given with its document is saved as that document, comments and placeholders included. Given only settings
built in code, the file store writes them with their secrets in clear. The HTTP API exchanges documents as JSON, so
replacing a component through it loses the comments of its file.

The file store follows the [rules of the session settings stores](session-settings-stores.md#values-from-system-properties-and-environment-variables)
for placeholders: a replacement keeps those whose value is unchanged, may bring new ones or plain values, and is refused if it
gives a plain value for a secret that had one. `AbstractPersistentComponentsStorePlaceholdersTest`, in the `tests` jar of
`staffix-components-store-test-kit`, checks that a store of your own does the same.

## In Spring Boot

Add `staffix-components-store-file-spring-boot` and set the directory:

```properties
staffix.components-store-file.directory=/etc/myapp/components
```

The components of the files join those of the other properties. The names of objects are bean names, and placeholders are
also read from Spring's environment. `config-value-resolver-beans` names `ConfigValueResolver` beans of your own.

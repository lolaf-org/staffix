# Components stores

A components store holds the components an engine creates for its sessions: message stores, message loggers, messages
pipelines, alerts publishers and session plugins. An engine has at least one, and the ids of the components of one kind
are unique across all its stores.

| store | module | components come from | changes are kept |
|-------|--------|----------------------|------------------|
| memory | `staffix-components-store-memory-impl` | Java, or Spring properties | until the engine restarts |
| file | `staffix-components-store-file-impl` | YAML files, one per component | in the files |
| JDBC | `staffix-components-store-jdbc-impl` | a database table, one row per component | in the table |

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

## The JDBC store

The components are rows of a `fix_components` table, reached through a `DataSource` you
[register on the engine](getting-started.md#objects-of-your-application):

```java
ObjectRef<DataSource> componentsDb = ObjectRef.of("components-db", DataSource.class)
        .forComponents(JdbcComponentsStoreSettings.class);

FixEngineBuilder.builder()
        .instanceId("gateway-1")
        .registerObject(componentsDb, dataSource)
        .componentsStore(JdbcComponentsStoreSettings.builder()
                .dataSource(componentsDb)
                .tablePrefix("gateway") // optional: the table is then gateway_fix_components
                .build())
        // …
```

Each row holds one component as a JSON document, with the same fields as [a file](#writing-the-settings), `schemaVersion`
and `type` included, and the same `${...}` placeholders. Its key is:

| column | holds |
|--------|-------|
| `engine_id` | the engine's instance id |
| `store_instance_id` | the store's instance id, `default` unless set |
| `component` | the kind and the instance id of the component, such as `messages-store.orders`; for a session plugin, its type too: `session-plugin.<type>.<id>` |

```sql
INSERT INTO gateway_fix_components (engine_id, store_instance_id, component, settings, version, updated_at)
VALUES ('gateway-1', 'default', 'messages-store.orders',
        '{"schemaVersion": 1, "type": "JdbcMessageStoreSettings", "instanceId": "orders", "dataSource": "ordersDb"}',
        1, CURRENT_TIMESTAMP);
```

- **An engine needs a message store to start**, so on an empty table it does not. Insert the rows first, or declare one
  in a memory store beside this one.
- **Give the engine and the store fixed instance ids**: started under another id, they find none of their components.
- **Several engines can share the table**, each seeing only its own components. Give each its own instance id, the two nodes
  of a [high availability](high-availability.md#components-on-every-node) pair included: two engines under the same id, as
  the default one, would share their rows.
- **The rows are read once, when the engine is built.** A row edited in the database is read at the next start, and one
  that cannot be used stops the engine from being built, with an error naming the row and the problem.
- **Two writers cannot overwrite each other.** Every row carries a version that each write checks and increments. When
  another engine or a person changed the row since this engine read it, replacing the component fails with an error saying
  so, and the engine keeps the one it has. Removing a component always deletes its row.

**Create the table with the DDL plugin**, which writes the script for your database, as for
[the session settings](session-settings-stores.md#the-jdbc-store), with `<schema>COMPONENTS</schema>` and the same
`<tablePrefix>` as the store. **The script drops the table first, and the components in it**, unless
`createDropStatements` is `false`: run again on a table that exists, it then fails instead.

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
- **A session that fails to start on the new component is reported, and the component stays.** The session starts again
  once the component is replaced by one that works.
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
built in code, the file and JDBC stores write them with their secrets in clear. Comments only stay in a file: the HTTP API
exchanges documents as JSON, so replacing a component through it loses them, and the JDBC store holds JSON.

The file and JDBC stores follow the [rules of the session settings stores](session-settings-stores.md#values-from-system-properties-and-environment-variables)
for placeholders: a replacement keeps those whose value is unchanged, may bring new ones or plain values, and is refused if it
gives a plain value for a secret that had one. `AbstractPersistentComponentsStorePlaceholdersTest`, in the `tests` jar of
`staffix-components-store-test-kit`, checks that a store of your own does the same.

## In Spring Boot

**The memory store needs no module and no property of its own.** The starter always creates it, under the id `default`, and
fills it with the message stores, loggers, pipelines, alerts publishers and session plugins of
[the other properties](spring-boot.md). A component added to it while the engine runs is gone at the next start.

To keep components in files or in a database, add the module of the store and its property:

| module | property |
|--------|----------|
| `staffix-components-store-file-spring-boot` | `staffix.components-store-file.directory`, the directory of the files |
| `staffix-components-store-jdbc-spring-boot` | `staffix.components-store-jdbc.data-source-bean`, the name of the `DataSource` bean; `.table-prefix` is optional |

```properties
staffix.engine.instance-id=gateway-1
staffix.components-store-jdbc.data-source-bean=componentsDb
```

- **Their components join those of the other properties**, so one kind cannot have the same id in both.
- **The names of objects are bean names**, and placeholders are also read from Spring's environment.
  `config-value-resolver-beans`, under either prefix, names `ConfigValueResolver` beans of your own.
- **The id of the JDBC store is `jdbc`**, which is what the `store_instance_id` of its rows must hold.

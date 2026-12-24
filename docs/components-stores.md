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
- **The other fields are the component's settings**, named as in Java. What is left out has its default.
- **An object of your application is given by its name**, as `dataSource` here; see
  [Objects of your application](getting-started.md#objects-of-your-application).
- **`${...}` placeholders** are read from system properties (`sysprop:`) and environment variables (`env:`), or by the
  `configValueResolver`s of the store. Use them for secrets: they stay in the file as written.

The files are read once, when the engine is built, in the order of their names. File names are free: the component is
known by its content. **A file that cannot be used stops the engine from being built**, with an error naming the file and
the problem: an unknown type or setting, a placeholder nothing resolves, a component that two files define.

## In Spring Boot

Add `staffix-components-store-file-spring-boot` and set the directory:

```properties
staffix.components-store-file.directory=/etc/myapp/components
```

The components of the files join those of the other properties. The names of objects are bean names, and placeholders are
also read from Spring's environment. `config-value-resolver-beans` names `ConfigValueResolver` beans of your own.

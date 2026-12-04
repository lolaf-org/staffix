# Staffix JDBC DDL generator Maven plugin

Writes the SQL that creates the tables of the JDBC message store or the JDBC session settings store, for the database
you name, from the stores' JPA entities through Hibernate's schema export.

| `schema`            | tables                                                                    | used by                                                                                       |
|---------------------|---------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------|
| `MESSAGES`          | `fix_messages`, `fix_messages_session_state`                              | [the JDBC message store](https://staffix.lolaf.org/stores-and-loggers/#over-jdbc)                                 |
| `SESSIONS_SETTINGS` | `fix_sessions_settings`, one row per session and engine, its settings as JSON | [the JDBC session settings store](https://staffix.lolaf.org/session-settings-stores/)                          |

```xml
<plugin>
    <groupId>org.lolaf.staffix</groupId>
    <artifactId>staffix-jdbc-ddl-generator-maven-plugin</artifactId>
    <version>${staffix.version}</version>
    <configuration>
        <schema>MESSAGES</schema>
        <dialect>org.hibernate.dialect.PostgreSQLDialect</dialect>
    </configuration>
</plugin>
```

`mvn staffix-jdbc-ddl:generate-ddl` then writes `target/generated-ddl/schema.sql`. To write it with every build, add
an execution of the `generate-ddl` goal, which binds to `generate-resources`; one execution per database or schema,
each with its own `outputFileName`.

## Parameters

| parameter              | default                                    | what it is for                                                                  |
|------------------------|--------------------------------------------|---------------------------------------------------------------------------------|
| `schema`               | required                                   | `MESSAGES` or `SESSIONS_SETTINGS`                                               |
| `dialect`              | none                                       | the Hibernate dialect of your database, see below                               |
| `outputDirectory`      | `${project.build.directory}/generated-ddl` | where the script is written                                                    |
| `outputFileName`       | `schema.sql`                               | the script's name                                                               |
| `tablePrefix`          | none                                       | prefixes every table name, `myapp_fix_messages`; the store's `tablePrefix` must match |
| `formatSql`            | `true`                                     | one clause per line                                                             |
| `createDropStatements` | `true`                                     | drops the tables before creating them                                           |
| `delimiter`            | `;`                                        | ends each statement                                                             |

| database   | `dialect`                                       |
|------------|-------------------------------------------------|
| PostgreSQL | `org.hibernate.dialect.PostgreSQLDialect`       |
| MySQL      | `org.hibernate.dialect.MySQLDialect`            |
| MariaDB    | `org.hibernate.dialect.MariaDBDialect`          |
| Oracle     | `org.hibernate.dialect.OracleDialect`           |
| SQL Server | `org.hibernate.dialect.SQLServerDialect`        |
| H2         | `org.hibernate.dialect.H2Dialect`               |

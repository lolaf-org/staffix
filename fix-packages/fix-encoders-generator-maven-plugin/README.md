# Staffix FIX encoders generator Maven plugin

Generates, from a FIX dictionary, the package an application codes against: a class per field, the message types,
an encoder per application message, and the registries the engine finds through `ServiceLoader`. Session-level
messages and BusinessMessageReject get no encoder: the session sends those itself.

How to use it, with the shipped dictionaries or your own: [Generating the encoders](https://staffix.lolaf.org/fix-versions-and-dictionaries/#generating-the-encoders)
([source](../../docs/fix-versions-and-dictionaries.md)).

## Parameters

Goal `code-generator`, bound to `generate-sources`.

| parameter                      | default                              | what it is for                                                                                   |
|--------------------------------|--------------------------------------|--------------------------------------------------------------------------------------------------|
| `dictionaryFile`               | required                             | the dictionary: `classpath:<resource>` from the plugin's dependencies, or a path in the project  |
| `sourcesOutputDirectory`       | required                             | where the Java sources are written                                                               |
| `packageName`                  | required                             | the base package of the generated classes                                                        |
| `resourcesOutputDirectory`     | `${project.build.directory}/classes` | where the field validation data, the dictionary copy and the `ServiceLoader` registrations go  |
| `dictionaryId`                 | `default`                            | the id an application returns from `getDictionaryId()` to use this dictionary                    |
| `addFIXEngineAndAppInfoFields` | `true`                               | adds the engine and application information fields (1600 to 1605)                               |
| `testSources`                  | `false`                              | adds the sources to the test compilation; set `resourcesOutputDirectory` to the test output too  |

# Staffix FIX dictionary sanitizer Maven plugin

Removes from a FIX dictionary what nothing in it refers to: unused components, then unused fields. Run before the
encoders generator, it keeps the generated package to what your messages use.

How and when to use it: [Sanitizing a dictionary](https://staffix.lolaf.org/fix-versions-and-dictionaries/#sanitizing-a-dictionary)
([source](../../docs/fix-versions-and-dictionaries.md)).

## Parameters

Goal `sanitize`.

| parameter              | default  | what it is for                                                                                       |
|------------------------|----------|------------------------------------------------------------------------------------------------------|
| `inputFile`            | required | the dictionary: a path, or `classpath:<resource>` from the plugin's dependencies                     |
| `outputFile`           | required | where the sanitized dictionary is written                                                            |
| `keepFields`           | none     | field names kept even when unreferenced; needed from FIX 5.0, whose header and trailer are empty     |
| `sanitizeMsgTypeField` | `true`   | prunes MsgType(35)'s values to the messages the dictionary defines; turn it off for FIX 5.0 and later |

From the command line:

```bash
mvn org.lolaf.staffix:staffix-fix-dictionary-sanitizer-maven-plugin:sanitize -DinputFile=src/main/dictionaries/MYFIX44.xml -DoutputFile=target/MYFIX44-sanitized.xml
```

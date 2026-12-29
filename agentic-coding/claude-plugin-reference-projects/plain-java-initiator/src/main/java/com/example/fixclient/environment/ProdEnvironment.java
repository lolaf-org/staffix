package com.example.fixclient.environment;

import lombok.RequiredArgsConstructor;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.loggers.file.FileMessagesLoggerSettings;
import org.lolaf.staffix.stores.messages.file.FileMessageStoreSettings;

import java.nio.file.Path;

/**
 * Messages stored on file with synchronous writes so a restart resumes the sequence numbers, and logged to file,
 * all under one data directory.
 */
@RequiredArgsConstructor
public class ProdEnvironment implements StaffixEnvironment {

    private final Path dataDirectory;

    @Override
    public void addComponents(FixEngineBuilder.FixEngineBuilderBuilder engine) {
        engine.componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(FileMessageStoreSettings.builder()
                                .storageDirectoryPath(dataDirectory.resolve("store").toString())
                                .build())
                        .fixMessagesLogger(FileMessagesLoggerSettings.builder()
                                .logDirectory(dataDirectory.resolve("log").toString())
                                .build())
                        .build())
                .fixSessionsSettingsStore(SessionsSettings.fromClasspath());
    }
}

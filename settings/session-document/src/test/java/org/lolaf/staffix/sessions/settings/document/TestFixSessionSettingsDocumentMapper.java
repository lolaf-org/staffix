/*
 * Copyright © 2024-2026 Lolaf.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.lolaf.staffix.sessions.settings.document;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TimeZone;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestFixSessionSettingsDocumentMapper {

    private final ObjectMapper mapper;

    TestFixSessionSettingsDocumentMapper() {
        this.mapper = FixSessionSettingsDocumentMapper.configure(new ObjectMapper());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Europe/Pariss", "Paris", "CET+1", "GMT+25"})
    void anUnknownTimeZoneFailsInsteadOfBecomingGmt(String id) {
        assertThatThrownBy(() -> mapper.readValue("\"" + id + "\"", TimeZone.class))
                .isInstanceOf(InvalidFormatException.class)
                .hasMessageContaining(id);
    }

    @Test
    void aBlankAddressFailsInsteadOfBecomingTheLoopbackOne() {
        assertThatThrownBy(() -> mapper.readValue("\" \"", InetAddress.class)).isInstanceOf(InvalidFormatException.class);
    }

    @Test
    void everyZoneTimeZoneKnowsIsReadAsBefore() {
        assertThat(TimeZone.getAvailableIDs()).allSatisfy(id ->
                assertThat(mapper.readValue("\"" + id + "\"", TimeZone.class).getID()).isEqualTo(TimeZone.getTimeZone(id).getID()));
    }

    @Test
    void anOffsetIsReadAsTheZoneOfThatOffset() throws Exception {
        assertThat(mapper.readValue("\"+01:00\"", TimeZone.class).getID()).isEqualTo("GMT+01:00");
    }

    @Test
    void aSettingLeftOutIsNeverTakenForAValue() {
        assertThat(settingsOf(FixSessionSettingsDocument.class)).isNotEmpty()
                .noneMatch(setting -> setting.getType().isPrimitive());
    }

    private static List<Field> settingsOf(Class<?> document) {
        List<Field> settings = Arrays.stream(document.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()) && !field.isSynthetic())
                .collect(Collectors.toCollection(ArrayList::new));
        Arrays.stream(document.getDeclaredClasses())
                .filter(nested -> !nested.getSimpleName().endsWith("Builder"))
                .forEach(nested -> settings.addAll(settingsOf(nested)));
        return settings;
    }
}

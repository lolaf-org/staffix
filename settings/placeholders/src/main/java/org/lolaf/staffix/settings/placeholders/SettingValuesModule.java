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
package org.lolaf.staffix.settings.placeholders;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;

import java.io.IOException;
import java.net.InetAddress;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.TimeZone;

/**
 * Reads the values whose Jackson deserializer refuses or misreads what a settings document may hold.
 */
public final class SettingValuesModule extends SimpleModule {

    public SettingValuesModule() {
        addDeserializer(InetAddress.class, new AddressDeserializer());
        addDeserializer(TimeZone.class, new TimeZoneDeserializer());
    }

    /**
     * Jackson's own refuses a host name. The JDK reads a blank one as the loopback address.
     */
    private static final class AddressDeserializer extends JsonDeserializer<InetAddress> {

        @Override
        public InetAddress deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            String host = parser.getValueAsString().trim();
            return host.isEmpty() ? (InetAddress) context.handleWeirdStringValue(InetAddress.class, host, "blank address")
                    : InetAddress.getByName(host);
        }
    }

    /**
     * Jackson's own reads an id it does not know as GMT. A legacy short id such as {@code EST} keeps its name, so a document
     * read and written back is unchanged.
     */
    private static final class TimeZoneDeserializer extends JsonDeserializer<TimeZone> {

        @Override
        public TimeZone deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            String id = parser.getValueAsString().trim();
            try {
                ZoneId zone = ZoneId.of(id, ZoneId.SHORT_IDS);
                return ZoneId.SHORT_IDS.containsKey(id) ? TimeZone.getTimeZone(id) : TimeZone.getTimeZone(zone);
            } catch (DateTimeException e) {
                return (TimeZone) context.handleWeirdStringValue(TimeZone.class, id, "unknown time zone id");
            }
        }
    }
}

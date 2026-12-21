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
package org.lolaf.staffix.codec.encoders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.staffix.api.codec.FixFieldsEncoder;
import org.lolaf.staffix.api.fields.FieldLocation;
import org.lolaf.staffix.api.fields.FieldType;
import org.lolaf.staffix.api.fields.FixField;
import org.lolaf.staffix.api.msg.MessageType;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class TestAbstractGroupEncoder {

    private static final FixField SYMBOL = FixField.of(55, FieldType.STRING, FieldLocation.BODY);
    private static final FixField NO_MD_ENTRIES = FixField.of(268, FieldType.NUMINGROUP, FieldLocation.BODY);
    private static final FixField MD_ENTRY_TYPE = FixField.of(269, FieldType.CHAR, FieldLocation.BODY);
    private static final FixField MD_ENTRY_PX = FixField.of(270, FieldType.PRICE, FieldLocation.BODY);

    static Stream<Method> fieldsEncoderMethods() {
        return Arrays.stream(FixFieldsEncoder.class.getMethods());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fieldsEncoderMethods")
    void forwardsEveryCallToTheSameMethodOfItsMessageEncoder(Method method) throws Exception {
        FixMessageEncoderImpl<?> message = mock(FixMessageEncoderImpl.class);
        TestingGroupEncoder group = new TestingGroupEncoder(message);
        Object[] arguments = distinctArguments(method);

        Object returned = method.invoke(group, arguments);

        assertThat(returned).isSameAs(group);
        method.invoke(verify(message), arguments);
        verifyNoMoreInteractions(message);
    }

    @Test
    void encodesGroupFieldsIntoTheMessageBodyInCallOrder() {
        TestingMessageEncoder message = new TestingMessageEncoder();
        TestingGroupEncoder group = new TestingGroupEncoder(message);

        message.begin().addString(SYMBOL, "EUR/USD").addInt(NO_MD_ENTRIES, 2);
        group.addChar(MD_ENTRY_TYPE, '0').addBigDecimal(MD_ENTRY_PX, new BigDecimal("1.0842"));
        group.addChar(MD_ENTRY_TYPE, '1').addBigDecimal(MD_ENTRY_PX, new BigDecimal("1.0843"));

        assertThat(encodedBody(message))
                .isEqualTo("55=EUR/USD\u0001268=2\u0001269=0\u0001270=1.0842\u0001269=1\u0001270=1.0843\u0001");
    }

    @Test
    void writesOnlyIntoTheMessageEncoderItWasBuiltWith() {
        TestingMessageEncoder first = new TestingMessageEncoder();
        TestingMessageEncoder second = new TestingMessageEncoder();
        first.begin();
        second.begin();

        new TestingGroupEncoder(first).addChar(MD_ENTRY_TYPE, '0');
        new TestingGroupEncoder(second).addChar(MD_ENTRY_TYPE, '1');

        assertThat(encodedBody(first)).isEqualTo("269=0\u0001");
        assertThat(encodedBody(second)).isEqualTo("269=1\u0001");
    }

    private static Object[] distinctArguments(Method method) {
        Class<?>[] types = method.getParameterTypes();
        return IntStream.range(0, types.length).mapToObj(index -> argument(types[index], index)).toArray();
    }

    private static Object argument(Class<?> type, int index) {
        if (type == int.class) {
            return 10 + index;
        }
        if (type == long.class) {
            return 100L + index;
        }
        if (type == double.class) {
            return 0.5 + index;
        }
        if (type == boolean.class) {
            return true;
        }
        if (type == char.class) {
            return (char) ('a' + index);
        }
        if (type == FixField.class) {
            return SYMBOL;
        }
        if (type == String.class || type == Object.class) {
            return "value" + index;
        }
        if (type == byte[].class) {
            return new byte[]{1, 2, 3};
        }
        if (type == UUID.class) {
            return new UUID(1, 2);
        }
        if (type == TimeUnit.class) {
            return TimeUnit.MICROSECONDS;
        }
        if (type == BigDecimal.class) {
            return new BigDecimal("1.25");
        }
        if (type == Instant.class) {
            return Instant.ofEpochSecond(1_000_000);
        }
        if (type == LocalDate.class) {
            return LocalDate.of(2026, 12, 21);
        }
        if (type == LocalTime.class) {
            return LocalTime.of(12, 30);
        }
        if (type == OffsetTime.class) {
            return OffsetTime.of(12, 30, 0, 0, ZoneOffset.ofHours(1));
        }
        if (type == OffsetDateTime.class) {
            return OffsetDateTime.of(2026, 12, 21, 12, 30, 0, 0, ZoneOffset.ofHours(1));
        }
        return mock(type);
    }

    private static String encodedBody(TestingMessageEncoder message) {
        ByteBuffer body = message.getEncodedBody().duplicate().flip();
        byte[] bytes = new byte[body.remaining()];
        body.get(bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    private static class TestingGroupEncoder extends AbstractGroupEncoder<TestingGroupEncoder> {

        TestingGroupEncoder(FixMessageEncoderImpl<?> target) {
            super(target);
        }
    }

    private static class TestingMessageEncoder extends FixMessageEncoderImpl<TestingMessageEncoder> {

        TestingMessageEncoder() {
            super(null, MessageType.of("W", false), null, null, null);
        }
    }
}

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
package org.lolaf.staffix.spring.boot.mapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.lolaf.staffix.spring.boot.props.IoWorkersGroupProps.IoThreadGroupProps.SelectStrategy;

import static org.assertj.core.api.Assertions.assertThat;

class IoWorkersGroupPropsMapperTest {

    @ParameterizedTest
    @CsvSource({
            "WAKEUP, WakeupSelectStrategy",
            "BUSY_SPIN, IdleStrategySelectStrategy",
            "YIELDING, IdleStrategySelectStrategy",
            "BACKOFF, IdleStrategySelectStrategy",
            "BUSY_POLL, BusyPollSelectStrategy"})
    void mapsEachSelectStrategy(SelectStrategy property, String expected) {
        assertThat(IoWorkersGroupPropsMapper.toSelectStrategy(property, 10).getClass().getSimpleName()).isEqualTo(expected);
    }
}

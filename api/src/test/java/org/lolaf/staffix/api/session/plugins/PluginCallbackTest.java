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
package org.lolaf.staffix.api.session.plugins;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;

import java.util.Arrays;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class PluginCallbackTest {

    @Test
    void aPluginUsesNoneOfTheCallbacksItLeavesAsTheyAre() {
        assertThat(PluginCallback.values()).noneMatch(new SilentPlugin()::isUsing);
    }

    @Test
    void aPluginUsesTheCallbacksItOverridesWhateverItsTokenType() {
        assertThat(Arrays.stream(PluginCallback.values()).filter(new EncodingFinishedPlugin()::isUsing))
                .containsExactly(PluginCallback.MESSAGE_ENCODING_FINISHED);
    }

    private static class SilentPlugin implements FixSessionPlugin<Void, String> {

        @Override
        public boolean isForPluginContext(Class<? extends PluginContext> pluginClass) {
            return false;
        }

        @Override
        public void onSessionDestroyed(String fixInstanceId, FixSessionId fixSessionId) {
        }

        @Override
        public Optional<Void> getPluginContext() {
            return Optional.empty();
        }
    }

    private static final class EncodingFinishedPlugin extends SilentPlugin {

        @Override
        public void onMessageEncodingFinished(MessageType messageType, long encodingStartTimeInNanos, String encodingToken,
                                              long endTimeInNanos) {
        }
    }
}

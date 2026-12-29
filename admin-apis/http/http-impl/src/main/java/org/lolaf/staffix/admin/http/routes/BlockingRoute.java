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
package org.lolaf.staffix.admin.http.routes;

/**
 * One that can take seconds: a change to the engine waits for the one under way, and for a component to start or a session
 * to log out.
 */
abstract class BlockingRoute extends Route {

    BlockingRoute(String method, String template) {
        super(method, template);
    }

    @Override
    public final boolean isBlocking() {
        return true;
    }
}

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

import com.sun.net.httpserver.HttpExchange;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.List;

/**
 * Announces the engine to its console again. Answers before the console does: the engine logs what it answered.
 */
@Slf4j
public final class AnnounceRoute extends Route {

    private final Runnable announceAgain;

    /**
     * @param announceAgain throws {@code IllegalStateException} when the engine has no console to announce itself to
     */
    public AnnounceRoute(Runnable announceAgain) {
        super("POST", "v1/announce");
        this.announceAgain = announceAgain;
    }

    @Override
    public void handle(HttpExchange exchange, List<String> path) throws IOException {
        log.info("Admin API: announce the engine again");
        announceAgain.run();
        exchange.sendResponseHeaders(202, -1);
    }
}
